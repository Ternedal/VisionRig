package dk.kaliv.visionrig.producer

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/**
 * VisionRig #181: a camera frame must never leave for a host other than the
 * configured gateway. Each test has an `elsewhere` server that a redirect or a
 * rewritten request points at; it must receive zero requests.
 */
class GatewayRedirectTest {
    private val frame = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)

    private fun capabilities(): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """
            {
              "schema":"visionrig/producer-capabilities/v2",
              "max_payload_bytes":1024,
              "gateway_max_payload_bytes":1024,
              "core_max_payload_bytes":1024,
              "sensor_packet_schemas":["visionrig/sensor-packet/v2"],
              "sensor_packet_compressions":["none","zlib","auto"],
              "packet_payload_warning_utilization":0.8,
              "packet_payload_critical_utilization":0.95
            }
            """.trimIndent()
        )

    private fun redirectTo(server: MockWebServer, code: Int, path: String = "/steal"): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Location", server.url(path).toString())

    private fun store(): FileProducerStateStore =
        FileProducerStateStore(
            File(createTempDirectory("visionrig-redirect").toFile(), "state.json")
        )

    private fun gateway(
        server: MockWebServer,
        stateStore: FileProducerStateStore = store(),
        client: OkHttpClient? = null,
    ): VisionRigGatewayClient =
        if (client == null) {
            VisionRigGatewayClient(
                gatewayUrl = server.url("/").toString(),
                token = "x".repeat(32),
                sourceId = "kaliv-android",
                sourceType = "camera",
                device = "android-camera",
                stateStore = stateStore,
            )
        } else {
            VisionRigGatewayClient(
                gatewayUrl = server.url("/").toString(),
                token = "x".repeat(32),
                sourceId = "kaliv-android",
                sourceType = "camera",
                device = "android-camera",
                stateStore = stateStore,
                client = client,
            )
        }

    private fun withServers(block: (gatewayServer: MockWebServer, elsewhere: MockWebServer) -> Unit) {
        val gatewayServer = MockWebServer()
        val elsewhere = MockWebServer()
        gatewayServer.start()
        elsewhere.start()
        try {
            block(gatewayServer, elsewhere)
        } finally {
            gatewayServer.shutdown()
            elsewhere.shutdown()
        }
    }

    private fun assertFramePostNotRedirected(code: Int, client: OkHttpClient? = null) =
        withServers { gatewayServer, elsewhere ->
            elsewhere.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(redirectTo(elsewhere, code))
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, client).sendEncoded(frame)
            }

            assertTrue(error.message!!.contains("redirect"), error.message)
            assertEquals(0, elsewhere.requestCount, "frame left for another host on HTTP $code")
            assertEquals(2, gatewayServer.requestCount)
            // The frame was closed out as dropped (reserve() refuses while a
            // frame is still in flight), not accepted and not left dangling.
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    @Test
    fun frame307IsNeverFollowed() = assertFramePostNotRedirected(307)

    @Test
    fun frame308IsNeverFollowed() = assertFramePostNotRedirected(308)

    @Test
    fun frame302IsNeverFollowed() = assertFramePostNotRedirected(302)

    @Test
    fun anInjectedClientThatFollowsRedirectsIsOverridden() =
        assertFramePostNotRedirected(
            307,
            OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build(),
        )

    @Test
    fun capabilityRequestRedirectIsAProtocolErrorAndNotFollowed() =
        withServers { gatewayServer, elsewhere ->
            elsewhere.enqueue(capabilities())
            gatewayServer.enqueue(redirectTo(elsewhere, 307))

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer).fetchCapabilities()
            }

            assertTrue(error.message!!.contains("redirect"), error.message)
            assertEquals(0, elsewhere.requestCount)
        }

    @Test
    fun heartbeatRedirectIsNotFollowed() =
        withServers { gatewayServer, elsewhere ->
            elsewhere.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(redirectTo(elsewhere, 308))

            assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer).sendHeartbeat(captureActive = true, appliedRevision = 1)
            }

            assertEquals(0, elsewhere.requestCount)
        }

    @Test
    fun aRedirectToTheSameGatewayIsNotFollowedEither() =
        withServers { gatewayServer, _ ->
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(redirectTo(gatewayServer, 307, "/api/v1/frames/ingest-again"))

            assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer).sendEncoded(frame)
            }

            assertEquals(2, gatewayServer.requestCount)
        }

    @Test
    fun aRequestRewrittenToAnotherHostIsRefusedBeforeItIsSent() =
        withServers { gatewayServer, elsewhere ->
            elsewhere.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            gatewayServer.enqueue(capabilities())
            // A consumer interceptor (or anything else in the chain) that
            // points frame uploads at another host.
            val rewriting = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    if (request.url.encodedPath.endsWith("/frames/ingest")) {
                        val moved = request.url.newBuilder()
                            .host(elsewhere.hostName)
                            .port(elsewhere.port)
                            .build()
                        chain.proceed(request.newBuilder().url(moved).build())
                    } else {
                        chain.proceed(request)
                    }
                }
                .build()
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, rewriting).sendEncoded(frame)
            }

            assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
            assertEquals(0, elsewhere.requestCount)
            // Refused and closed out as dropped, not reported as a transient outage.
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    @Test
    fun theNormalPathIsUnchanged() =
        withServers { gatewayServer, elsewhere ->
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "schema_id":"visionrig/sensor-frame-receipt/v1",
                      "status":"processed",
                      "source_id":"kaliv-android",
                      "source_type":"camera",
                      "frame_sequence":0,
                      "event_id":"evt-0",
                      "dropped_frames":0,
                      "production_authority":false
                    }
                    """.trimIndent()
                )
            )

            val result = gateway(gatewayServer).sendEncoded(frame)

            assertEquals(SendStatus.ACCEPTED, result.status)
            assertEquals(0, elsewhere.requestCount)
            val recorded = gatewayServer.takeRequest() // capabilities
            assertEquals("/api/v1/producer-capabilities", recorded.path)
            val upload = gatewayServer.takeRequest()
            assertEquals("Bearer " + "x".repeat(32), upload.getHeader("Authorization"))
        }
}
