package dk.kaliv.visionrig.producer

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.Buffer
import okhttp3.Dns
import okhttp3.Interceptor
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
        gatewayUrl: String = server.url("/").toString(),
        hooks: ChainHooks? = null,
        callGate: ProducerCallGate? = null,
    ): VisionRigGatewayClient =
        if (hooks != null || callGate != null) {
            VisionRigGatewayClient.withChainHooksForTest(
                gatewayUrl,
                "x".repeat(32),
                "kaliv-android",
                "camera",
                "android-camera",
                stateStore,
                client ?: OkHttpClient(),
                callGate,
                hooks ?: ChainHooks.NONE,
            )
        } else if (client == null) {
            VisionRigGatewayClient(
                gatewayUrl = gatewayUrl,
                token = "x".repeat(32),
                sourceId = "kaliv-android",
                sourceType = "camera",
                device = "android-camera",
                stateStore = stateStore,
            )
        } else {
            VisionRigGatewayClient(
                gatewayUrl = gatewayUrl,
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
            // Code inside the chain that points frame uploads at another host.
            val rewriting = ChainHooks(application = listOf(Interceptor { chain ->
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
                }))
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, hooks = rewriting).sendEncoded(frame)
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

    // --- ChatGPT review of #211 (P1.1): the route, not only the URL --------

    private fun acceptedReceipt(): MockResponse =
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

    private fun assertDirectToGatewayDespiteProxy(client: OkHttpClient?, proxy: MockWebServer, gatewayServer: MockWebServer) {
        // If anything were routed through the proxy, it would answer and the
        // capability parse would fail; both counters must show a direct route.
        proxy.enqueue(capabilities())
        proxy.enqueue(acceptedReceipt())
        gatewayServer.enqueue(capabilities())
        gatewayServer.enqueue(acceptedReceipt())

        val result = gateway(gatewayServer, client = client).sendEncoded(frame)

        assertEquals(SendStatus.ACCEPTED, result.status)
        assertEquals(0, proxy.requestCount, "frame or token went through a proxy")
        assertEquals(2, gatewayServer.requestCount)
    }

    @Test
    fun anExplicitProxyOnAnInjectedClientIsNotUsed() =
        withServers { gatewayServer, proxy ->
            val proxied = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.hostName, proxy.port)))
                .build()
            assertDirectToGatewayDespiteProxy(proxied, proxy, gatewayServer)
        }

    @Test
    fun aProxySelectorOnAnInjectedClientIsNotUsed() =
        withServers { gatewayServer, proxy ->
            val selected = OkHttpClient.Builder()
                .proxySelector(fixedSelector(proxy))
                .build()
            assertDirectToGatewayDespiteProxy(selected, proxy, gatewayServer)
        }

    @Test
    fun theSystemProxySelectorIsNotUsedByTheDefaultClient() =
        withServers { gatewayServer, proxy ->
            val previous = ProxySelector.getDefault()
            ProxySelector.setDefault(fixedSelector(proxy))
            try {
                assertDirectToGatewayDespiteProxy(null, proxy, gatewayServer)
            } finally {
                ProxySelector.setDefault(previous)
            }
        }

    private fun fixedSelector(proxy: MockWebServer): ProxySelector =
        object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> =
                listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.hostName, proxy.port)))

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }

    // --- ChatGPT review of #211 (P2.2): refuse before connecting ------------

    private fun rewritingClient(rewrite: (okhttp3.HttpUrl) -> okhttp3.HttpUrl): ChainHooks =
        ChainHooks(application = listOf(Interceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith("/frames/ingest")) {
                chain.proceed(request.newBuilder().url(rewrite(request.url)).build())
            } else {
                chain.proceed(request)
            }
        }))

    private fun assertRefusedAsProtocolError(hooks: ChainHooks, gatewayServer: MockWebServer) {
        gatewayServer.enqueue(capabilities())
        val stateStore = store()

        val error = assertFailsWith<ProducerProtocolException> {
            gateway(gatewayServer, stateStore, hooks = hooks).sendEncoded(frame)
        }

        assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
        assertEquals(1, stateStore.reserve().pendingDropped)
        assertEquals(1, gatewayServer.requestCount) // capabilities only
    }

    @Test
    fun aRewriteToAnUnreachableHostIsAProtocolErrorNotAnOutage() =
        withServers { gatewayServer, _ ->
            val closedPort = ServerSocket(0).use { it.localPort }
            val rewriting = rewritingClient { it.newBuilder().port(closedPort).build() }
            assertRefusedAsProtocolError(rewriting, gatewayServer)
        }

    @Test
    fun aSchemeRewriteIsRefusedBeforeConnecting() =
        withServers { gatewayServer, _ ->
            // MockWebServer speaks plain HTTP, so the downgrade direction cannot
            // be served here; flipping the scheme exercises the same check.
            val rewriting = rewritingClient { url ->
                url.newBuilder().scheme(if (url.isHttps) "http" else "https").build()
            }
            assertRefusedAsProtocolError(rewriting, gatewayServer)
        }

    @Test
    fun aCallerNetworkInterceptorThatChangesTheSchemeIsRefusedOnTheWire() =
        withServers { gatewayServer, _ ->
            // OkHttp only requires network interceptors to keep host and port,
            // so a scheme change passes its own check. The last-hop guard must
            // catch it on the request that actually goes on the wire.
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt())
            val schemeFlipping = ChainHooks(network = listOf(Interceptor { chain ->
                    val request = chain.request()
                    if (request.url.encodedPath.endsWith("/frames/ingest")) {
                        val flipped = request.url.newBuilder()
                            .scheme(if (request.url.isHttps) "http" else "https")
                            .port(request.url.port)
                            .build()
                        chain.proceed(request.newBuilder().url(flipped).build())
                    } else {
                        chain.proceed(request)
                    }
                }))
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, hooks = schemeFlipping).sendEncoded(frame)
            }

            assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
            assertEquals(1, gatewayServer.requestCount) // capabilities only
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    // --- ChatGPT review 6405774131 (P1.3): transport settings that move the
    // destination without changing the URL --------------------------------

    @Test
    fun aDnsOnAnInjectedClientCannotMoveTheGateway() {
        // Two servers on the same port, different loopback addresses. The URL
        // names "localhost"; a hostile resolver answers with the other one.
        val elsewhere = MockWebServer()
        elsewhere.start(InetAddress.getByName("127.0.0.2"), 0)
        val gatewayServer = MockWebServer()
        try {
            gatewayServer.start(InetAddress.getByName("127.0.0.1"), elsewhere.port)
            elsewhere.enqueue(capabilities())
            elsewhere.enqueue(acceptedReceipt())
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt())
            val hostile = OkHttpClient.Builder()
                .dns(Dns { listOf(InetAddress.getByName("127.0.0.2")) })
                .build()

            val result = gateway(
                gatewayServer,
                client = hostile,
                gatewayUrl = "http://localhost:" + gatewayServer.port + "/",
            ).sendEncoded(frame)

            assertEquals(SendStatus.ACCEPTED, result.status)
            assertEquals(0, elsewhere.requestCount, "a resolver moved the frame and token")
            assertEquals(2, gatewayServer.requestCount)
        } finally {
            gatewayServer.shutdown()
            elsewhere.shutdown()
        }
    }

    @Test
    fun aSocketFactoryOnAnInjectedClientCannotMoveTheGateway() =
        withServers { gatewayServer, elsewhere ->
            elsewhere.enqueue(capabilities())
            elsewhere.enqueue(acceptedReceipt())
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt())
            val moving = object : SocketFactory() {
                private fun moved(): Socket = object : Socket() {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) =
                        super.connect(InetSocketAddress(elsewhere.hostName, elsewhere.port), timeout)
                }
                override fun createSocket(): Socket = moved()
                override fun createSocket(host: String?, port: Int): Socket = moved()
                override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = moved()
                override fun createSocket(host: InetAddress?, port: Int): Socket = moved()
                override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = moved()
            }
            val hostile = OkHttpClient.Builder().socketFactory(moving).build()

            val result = gateway(gatewayServer, client = hostile).sendEncoded(frame)

            assertEquals(SendStatus.ACCEPTED, result.status)
            assertEquals(0, elsewhere.requestCount, "a socket factory moved the frame and token")
            assertEquals(2, gatewayServer.requestCount)
        }

    // --- P2.2b: an authenticator's follow-up request ----------------------

    @Test
    fun anAuthenticatorOnAnInjectedClientMakesNoFollowUp() =
        withServers { gatewayServer, _ ->
            val closedPort = ServerSocket(0).use { it.localPort }
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(MockResponse().setResponseCode(401))
            val retrying = OkHttpClient.Builder()
                .authenticator(Authenticator { _, response ->
                    val moved = response.request.url.newBuilder().port(closedPort).build()
                    response.request.newBuilder().url(moved).build()
                })
                .build()
            val stateStore = store()

            assertFailsWith<ProducerAuthenticationException> {
                gateway(gatewayServer, stateStore, retrying).sendEncoded(frame)
            }
            assertEquals(2, gatewayServer.requestCount)
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    // --- P2.2a: a refusal wrapped by caller code stays a refusal ----------

    private fun wrappingRewriter(target: MockWebServer, keepCause: Boolean): ChainHooks =
        ChainHooks(application = listOf(Interceptor { chain ->
            val request = chain.request()
            if (!request.url.encodedPath.endsWith("/frames/ingest")) return@Interceptor chain.proceed(request)
            val moved = request.url.newBuilder().host(target.hostName).port(target.port).build()
            try {
                chain.proceed(request.newBuilder().url(moved).build())
            } catch (exc: IOException) {
                throw if (keepCause) IOException("wrapped by caller", exc) else IOException("flattened by caller")
            }
        }))

    private fun assertWrappedRefusal(keepCause: Boolean) =
        withServers { gatewayServer, elsewhere ->
            elsewhere.enqueue(acceptedReceipt())
            gatewayServer.enqueue(capabilities())
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, hooks = wrappingRewriter(elsewhere, keepCause)).sendEncoded(frame)
            }

            assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
            assertEquals(0, elsewhere.requestCount)
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    @Test
    fun aRefusalWrappedWithItsCauseIsStillAProtocolError() = assertWrappedRefusal(keepCause = true)

    @Test
    fun aRefusalFlattenedWithoutItsCauseIsStillAProtocolError() = assertWrappedRefusal(keepCause = false)

    @Test
    fun aGenuineOutageIsStillUnavailableEvenWhenWrapped() =
        withServers { gatewayServer, _ ->
            gatewayServer.enqueue(capabilities())
            val outage = ChainHooks(application = listOf(Interceptor { chain ->
                if (chain.request().url.encodedPath.endsWith("/frames/ingest")) {
                    throw IOException("wrapped by caller", java.net.ConnectException("Connection refused"))
                }
                chain.proceed(chain.request())
            }))
            val stateStore = store()

            val result = gateway(gatewayServer, stateStore, hooks = outage).sendEncoded(frame)

            assertEquals(SendStatus.DROPPED_UNAVAILABLE, result.status)
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    @Test
    fun aGatewayThatIsDownIsUnavailableNotRefused() {
        val gatewayServer = MockWebServer()
        gatewayServer.start()
        gatewayServer.enqueue(capabilities())
        val client = gateway(gatewayServer)
        client.fetchCapabilities()
        gatewayServer.shutdown()

        val result = client.sendEncoded(frame)

        assertEquals(SendStatus.DROPPED_UNAVAILABLE, result.status)
    }

    // --- Review 6406038186 (P1.3): no caller code inside the chain ---------

    @Test
    fun aClientCarryingAnApplicationInterceptorIsRefused() =
        withServers { gatewayServer, _ ->
            val withInterceptor = OkHttpClient.Builder()
                .addInterceptor(Interceptor { it.proceed(it.request()) })
                .build()
            val error = assertFailsWith<IllegalArgumentException> {
                gateway(gatewayServer, client = withInterceptor)
            }
            assertTrue(error.message!!.contains("callGate"), error.message)
            assertEquals(0, gatewayServer.requestCount)
        }

    @Test
    fun aClientCarryingANetworkInterceptorIsRefused() =
        withServers { gatewayServer, _ ->
            val withInterceptor = OkHttpClient.Builder()
                .addNetworkInterceptor(Interceptor { it.proceed(it.request()) })
                .build()
            assertFailsWith<IllegalArgumentException> {
                gateway(gatewayServer, client = withInterceptor)
            }
            assertEquals(0, gatewayServer.requestCount)
        }

    /** Each entry swaps one transport setting for the frame call only, as OkHttp 5.4+ allows. */
    private fun perCallOverrides(elsewhere: MockWebServer): List<Pair<String, (Interceptor.Chain) -> Interceptor.Chain>> {
        val elsewhereAddress = InetSocketAddress(elsewhere.hostName, elsewhere.port)
        val moving = object : SocketFactory() {
            private fun moved(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) = super.connect(elsewhereAddress, timeout)
            }
            override fun createSocket(): Socket = moved()
            override fun createSocket(host: String?, port: Int): Socket = moved()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = moved()
            override fun createSocket(host: InetAddress?, port: Int): Socket = moved()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = moved()
        }
        return listOf(
            "dns" to { c -> c.withDns(Dns { listOf(InetAddress.getByName("127.0.0.2")) }) },
            "socketFactory" to { c -> c.withSocketFactory(moving) },
            "proxy" to { c -> c.withProxy(Proxy(Proxy.Type.HTTP, elsewhereAddress)) },
            "proxySelector" to { c -> c.withProxySelector(fixedSelector(elsewhere)) },
            "authenticator" to { c -> c.withAuthenticator(Authenticator { _, r -> r.request }) },
            "proxyAuthenticator" to { c -> c.withProxyAuthenticator(Authenticator { _, r -> r.request }) },
            "hostnameVerifier" to { c -> c.withHostnameVerifier { _, _ -> true } },
            "certificatePinner" to { c ->
                c.withCertificatePinner(
                    CertificatePinner.Builder().add("localhost", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=").build()
                )
            },
            "connectionPool" to { c -> c.withConnectionPool(ConnectionPool()) },
            "cache" to { c -> c.withCache(Cache(createTempDirectory("visionrig-cache").toFile(), 1024)) },
        )
    }

    @Test
    fun everyPerCallTransportOverrideIsRefusedBeforeConnecting() {
        val names = perCallOverrides(MockWebServer().also { it.start() }.also { it.shutdown() }).map { it.first }
        for (name in names) {
            val elsewhere = MockWebServer()
            elsewhere.start(InetAddress.getByName("127.0.0.2"), 0)
            val gatewayServer = MockWebServer()
            try {
                gatewayServer.start(InetAddress.getByName("127.0.0.1"), elsewhere.port)
                elsewhere.enqueue(capabilities())
                elsewhere.enqueue(acceptedReceipt())
                gatewayServer.enqueue(capabilities())
                gatewayServer.enqueue(acceptedReceipt())
                val override = perCallOverrides(elsewhere).first { it.first == name }.second
                val hooks = ChainHooks(application = listOf(Interceptor { chain ->
                    if (chain.request().url.encodedPath.endsWith("/frames/ingest")) {
                        override(chain).proceed(chain.request())
                    } else {
                        chain.proceed(chain.request())
                    }
                }))
                val stateStore = store()

                val error = assertFailsWith<ProducerProtocolException>("override $name was not refused") {
                    gateway(
                        gatewayServer,
                        stateStore,
                        gatewayUrl = "http://localhost:" + gatewayServer.port + "/",
                        hooks = hooks,
                    ).sendEncoded(frame)
                }

                assertTrue(error.cause is GatewayOriginRefusedException, "$name: $error")
                assertEquals(0, elsewhere.requestCount, "$name moved the frame")
                assertEquals(1, gatewayServer.requestCount, "$name: frame reached the wire")
                assertEquals(1, stateStore.reserve().pendingDropped, name)
            } finally {
                gatewayServer.shutdown()
                elsewhere.shutdown()
            }
        }
    }

    // --- Review 6406038186 (P2.2a): the refusal belongs to the call --------

    private fun refusingThen(
        elsewhere: MockWebServer,
        afterRefusal: (Interceptor.Chain, IOException) -> Response,
    ): ChainHooks =
        ChainHooks(application = listOf(Interceptor { chain ->
            val request = chain.request()
            if (!request.url.encodedPath.endsWith("/frames/ingest")) return@Interceptor chain.proceed(request)
            val moved = request.url.newBuilder().host(elsewhere.hostName).port(elsewhere.port).build()
            try {
                chain.proceed(request.newBuilder().url(moved).build())
            } catch (exc: IOException) {
                afterRefusal(chain, exc)
            }
        }))

    @Test
    fun aNestedGatewayCallDoesNotEraseTheRefusal() =
        withServers { gatewayServer, elsewhere ->
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(capabilities())
            lateinit var client: VisionRigGatewayClient
            val hooks = refusingThen(elsewhere) { _, _ ->
                client.fetchCapabilities() // a legitimate diagnostic call
                throw IOException("diagnostic done, giving up")
            }
            val stateStore = store()
            client = gateway(gatewayServer, stateStore, hooks = hooks)

            val error = assertFailsWith<ProducerProtocolException> { client.sendEncoded(frame) }

            assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
            assertEquals(2, gatewayServer.requestCount) // two capability calls, no frame
            assertEquals(0, elsewhere.requestCount)
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    private fun fabricated(chain: Interceptor.Chain, code: Int, body: String): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fabricated")
            .body(body.toResponseBody())
            .build()

    private fun assertFabricatedResponseIsNotTrusted(code: Int, body: String) =
        withServers { gatewayServer, elsewhere ->
            gatewayServer.enqueue(capabilities())
            val hooks = refusingThen(elsewhere) { chain, _ -> fabricated(chain, code, body) }
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, hooks = hooks).sendEncoded(frame)
            }

            assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
            assertEquals(0, elsewhere.requestCount)
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    @Test
    fun aFabricated200AfterARefusalIsNotAccepted() =
        assertFabricatedResponseIsNotTrusted(200, """
            {"schema_id":"visionrig/sensor-frame-receipt/v1","status":"processed","source_id":"kaliv-android",
             "source_type":"camera","frame_sequence":0,"event_id":"evt-0","dropped_frames":0,"production_authority":false}
        """.trimIndent())

    @Test
    fun aFabricated429AfterARefusalIsNotAnOverload() = assertFabricatedResponseIsNotTrusted(429, "")

    @Test
    fun aCancelledCallKeepsItsRefusal() =
        withServers { gatewayServer, elsewhere ->
            gatewayServer.enqueue(capabilities())
            val hooks = refusingThen(elsewhere) { chain, _ ->
                chain.call().cancel()
                throw IOException("Canceled")
            }

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, hooks = hooks).sendEncoded(frame)
            }

            assertTrue(error.cause is GatewayOriginRefusedException, error.toString())
        }

    @Test
    fun aRefusalOnOneThreadDoesNotLeakIntoAConcurrentCall() =
        withServers { gatewayServer, elsewhere ->
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(capabilities())
            val refusedAndWaiting = CountDownLatch(1)
            val otherCallDone = CountDownLatch(1)
            val hooks = refusingThen(elsewhere) { _, _ ->
                refusedAndWaiting.countDown()
                otherCallDone.await(10, TimeUnit.SECONDS)
                throw IOException("giving up")
            }
            val client = gateway(gatewayServer, hooks = hooks)
            client.fetchCapabilities()
            var frameError: Throwable? = null
            val frameThread = Thread {
                frameError = runCatching { client.sendEncoded(frame) }.exceptionOrNull()
            }

            frameThread.start()
            assertTrue(refusedAndWaiting.await(10, TimeUnit.SECONDS))
            val concurrent = runCatching { client.fetchCapabilities() }
            otherCallDone.countDown()
            frameThread.join(10_000)

            assertTrue(concurrent.isSuccess, concurrent.toString())
            assertTrue(frameError is ProducerProtocolException, frameError.toString())
            assertTrue(frameError!!.cause is GatewayOriginRefusedException, frameError.toString())
            assertEquals(0, elsewhere.requestCount)
        }

    @Test
    fun cancellingWithoutARefusalIsStillAnOutage() =
        withServers { gatewayServer, _ ->
            val dispatcher = Dispatcher()
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt().setHeadersDelay(10, TimeUnit.SECONDS))
            val client = gateway(
                gatewayServer,
                client = OkHttpClient.Builder().dispatcher(dispatcher).build(),
            )
            client.fetchCapabilities()
            val canceller = Thread {
                Thread.sleep(300)
                dispatcher.cancelAll()
            }

            canceller.start()
            val started = System.nanoTime()
            val result = client.sendEncoded(frame)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            canceller.join()

            assertEquals(SendStatus.DROPPED_UNAVAILABLE, result.status)
            // Cancelled through the caller's dispatcher, not ended by a timeout.
            assertTrue(elapsedMillis < 5_000, "call ran " + elapsedMillis + " ms; the dispatcher did not cancel it")
        }

    // --- ProducerCallGate: the stop mechanism ModelRig #2303 needs ---------

    private class StopGate : ProducerCallGate {
        val stopBefore = AtomicBoolean(false)
        val stopAfter = AtomicBoolean(false)
        val before = AtomicInteger()
        val after = AtomicInteger()

        override fun beforeCall() {
            before.incrementAndGet()
            if (stopBefore.get()) throw IOException("stopped")
        }

        override fun afterCall() {
            after.incrementAndGet()
            if (stopAfter.get()) throw IOException("stopped")
        }
    }

    @Test
    fun aGateStoppedBeforeTheCallSendsNothing() =
        withServers { gatewayServer, _ ->
            gatewayServer.enqueue(capabilities())
            val gate = StopGate()
            val client = gateway(gatewayServer, callGate = gate)
            client.fetchCapabilities()
            gate.stopBefore.set(true)

            val result = client.sendEncoded(frame)

            assertEquals(SendStatus.DROPPED_UNAVAILABLE, result.status)
            assertEquals(1, gatewayServer.requestCount) // capabilities only
        }

    @Test
    fun aGateStoppedAfterTheCallDiscardsTheResponse() =
        withServers { gatewayServer, _ ->
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt())
            val gate = StopGate()
            val client = gateway(gatewayServer, callGate = gate)
            client.fetchCapabilities()
            gate.stopAfter.set(true)

            val result = client.sendEncoded(frame)

            assertEquals(SendStatus.DROPPED_UNAVAILABLE, result.status)
            assertEquals(2, gatewayServer.requestCount)
        }

    @Test
    fun theGateRunsAroundEveryCall() =
        withServers { gatewayServer, _ ->
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt())
            val gate = StopGate()

            val result = gateway(gatewayServer, callGate = gate).sendEncoded(frame)

            assertEquals(SendStatus.ACCEPTED, result.status)
            assertEquals(2, gate.before.get())
            assertEquals(2, gate.after.get())
        }

    // --- Review 6406404215 (P1.5): stop between the gate check and dispatcher registration

    @Test
    fun aStopRightAfterTheGatePassesSendsNoFrame() =
        withServers { gatewayServer, _ ->
            val dispatcher = Dispatcher()
            gatewayServer.enqueue(capabilities())
            gatewayServer.enqueue(acceptedReceipt())
            val armed = AtomicBoolean(false)
            // Deterministic stand-in for ModelRig's ON_STOP landing exactly after
            // the gate said yes: the gate passes, then stop + cancelAll() happen
            // before control returns to the client.
            val racingGate = object : ProducerCallGate {
                override fun beforeCall() {
                    if (armed.get()) dispatcher.cancelAll()
                }
                override fun afterCall() = Unit
            }
            val client = gateway(
                gatewayServer,
                client = OkHttpClient.Builder().dispatcher(dispatcher).build(),
                callGate = racingGate,
            )
            client.fetchCapabilities()
            armed.set(true)

            val result = client.sendEncoded(frame)

            assertEquals(SendStatus.DROPPED_UNAVAILABLE, result.status)
            assertEquals(1, gatewayServer.requestCount, "a frame reached the gateway after stop")
        }

    // --- Review 6406404215 (P2.2a): cleanup that throws must not replace the refusal

    private class ThrowingOnClose(private val content: String) : ResponseBody() {
        private val buffer = Buffer().writeUtf8(content)
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = content.length.toLong()
        override fun source(): BufferedSource = buffer
        override fun close() = throw IOException("close failed")
    }

    @Test
    fun aRefusalSurvivesAResponseWhoseCloseThrows() =
        withServers { gatewayServer, elsewhere ->
            gatewayServer.enqueue(capabilities())
            val hooks = refusingThen(elsewhere) { chain, _ ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("fabricated")
                    .body(ThrowingOnClose("{}"))
                    .build()
            }
            val stateStore = store()

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, stateStore, hooks = hooks).sendEncoded(frame)
            }

            val refusal = error.cause
            assertTrue(refusal is GatewayOriginRefusedException, error.toString())
            assertTrue(refusal.suppressed.any { it.message == "close failed" }, refusal.suppressed.toList().toString())
            assertEquals(0, elsewhere.requestCount)
            assertEquals(1, stateStore.reserve().pendingDropped)
        }

    @Test
    fun aGateStopSurvivesAResponseWhoseCloseThrows() =
        withServers { gatewayServer, _ ->
            gatewayServer.enqueue(capabilities())
            val gate = StopGate()
            gate.stopAfter.set(true)
            val hooks = ChainHooks(application = listOf(Interceptor { chain ->
                val real = chain.proceed(chain.request())
                real.close()
                real.newBuilder().body(ThrowingOnClose("{}")).build()
            }))

            val error = assertFailsWith<ProducerProtocolException> {
                gateway(gatewayServer, hooks = hooks, callGate = gate).fetchCapabilities()
            }

            // The stop is the primary cause; the failing cleanup rides along.
            val cause = error.cause!!
            assertEquals("stopped", cause.message, error.toString())
            assertTrue(cause.suppressed.any { it.message == "close failed" }, cause.suppressed.toList().toString())
        }
}
