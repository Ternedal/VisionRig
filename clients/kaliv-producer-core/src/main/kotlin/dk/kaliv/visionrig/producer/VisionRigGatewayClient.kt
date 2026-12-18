package dk.kaliv.visionrig.producer

import java.io.IOException
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl

class VisionRigGatewayClient(
    gatewayUrl: String,
    token: String,
    private val sourceId: String,
    private val sourceType: String,
    private val device: String? = null,
    private val stateStore: ProducerStateStore,
    client: OkHttpClient = OkHttpClient(),
    private val capabilityRefreshSeconds: Double = 30.0,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val utcNow: () -> String = { Instant.now().toString() },
    private val json: Json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = true
    },
) {
    private val baseUrl: HttpUrl
    private val bearerToken: String
    private val client: OkHttpClient
    private val originGuard: GatewayOriginGuard

    private data class CapabilitySnapshot(
        val capabilities: ProducerCapabilities,
        val refreshedMonotonicMillis: Long,
        val refreshedUtc: String,
    )

    private val capabilityLock = Any()
    @Volatile
    private var capabilitySnapshot: CapabilitySnapshot? = null

    init {
        require(token.length >= 32) { "producer token must be at least 32 characters" }
        require(sourceId.isNotBlank() && sourceId.length <= 128)
        require(sourceType in setOf("camera", "screen", "vr", "image"))
        require(device == null || device.length <= 256)
        require(capabilityRefreshSeconds in 1.0..3600.0)
        val parsed = gatewayUrl.toHttpUrl()
        require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
            "gateway URL must not contain credentials"
        }
        require(parsed.query == null && parsed.fragment == null) {
            "gateway URL must not contain query or fragment"
        }
        baseUrl = parsed
        bearerToken = token
        originGuard = GatewayOriginGuard(parsed)
        this.client = pinnedToGateway(client, originGuard)
        stateStore.recover()
    }

    fun fetchCapabilities(): ProducerCapabilities =
        synchronized(capabilityLock) {
            val url = baseUrl.newBuilder()
                .addPathSegments("api/v1/producer-capabilities")
                .build()
            val response = execute(
                Request.Builder().url(url).get().authorized().build()
            )
            response.use {
                requireSuccess(it.code, "producer-capabilities")
                val body = try {
                    it.body?.string()
                } catch (exc: IOException) {
                    throw ProducerProtocolException(
                        "VisionRig producer-capabilities response I/O failed",
                        exc,
                    )
                } ?: throw ProducerProtocolException(
                    "producer-capabilities response has no body"
                )

                val capabilities = decode<ProducerCapabilities>(
                    body,
                    "producer-capabilities",
                )
                try {
                    capabilities.validate()
                } catch (exc: IllegalArgumentException) {
                    throw ProducerProtocolException(
                        "invalid VisionRig producer capabilities",
                        exc,
                    )
                }

                capabilitySnapshot = CapabilitySnapshot(
                    capabilities = capabilities,
                    refreshedMonotonicMillis = monotonicMillis(),
                    refreshedUtc = utcNow(),
                )
                capabilities
            }
        }

    fun fetchDesiredState(): DesiredState {
        val url = baseUrl.newBuilder()
            .addPathSegments("api/v1/sensors")
            .addPathSegment(sourceId)
            .addPathSegment("desired-state")
            .build()
        val response = execute(Request.Builder().url(url).get().authorized().build())
        response.use {
            requireSuccess(it.code, "desired-state")
            val body = try {
                it.body?.string()
            } catch (exc: IOException) {
                throw ProducerProtocolException(
                    "VisionRig desired-state response I/O failed",
                    exc,
                )
            } ?: throw ProducerProtocolException(
                "desired-state response has no body"
            )
            val state = decode<DesiredState>(body, "desired-state")
            try {
                state.validate(sourceId)
            } catch (exc: IllegalArgumentException) {
                throw ProducerProtocolException("invalid VisionRig desired state", exc)
            }
            return state
        }
    }

    fun sendHeartbeat(
        captureActive: Boolean,
        appliedRevision: Long,
        capabilities: List<String> = emptyList(),
    ): HeartbeatReceipt {
        require(appliedRevision >= 0)
        val negotiated = ensureCapabilitySnapshot()
        val payload = HeartbeatRequest(
            sourceId = sourceId,
            sourceType = sourceType,
            device = device,
            capabilities = capabilities,
            captureActive = captureActive,
            appliedRevision = appliedRevision,
            negotiatedMaxPayloadBytes = negotiated.capabilities.maxPayloadBytes,
            capabilityRefreshedUtc = negotiated.refreshedUtc,
            capabilityRefreshSeconds = capabilityRefreshSeconds,
        )
        val url = baseUrl.newBuilder()
            .addPathSegments("api/v1/sensors/heartbeat")
            .build()
        val request = Request.Builder()
            .url(url)
            .post(
                json.encodeToString(payload)
                    .toRequestBody("application/json".toMediaType())
            )
            .authorized()
            .build()
        val response = execute(request)
        response.use {
            requireSuccess(it.code, "heartbeat")
            val body = try {
                it.body?.string()
            } catch (exc: IOException) {
                throw ProducerProtocolException(
                    "VisionRig heartbeat response I/O failed",
                    exc,
                )
            } ?: throw ProducerProtocolException(
                "heartbeat response has no body"
            )
            val receipt = decode<HeartbeatReceipt>(body, "heartbeat")
            try {
                receipt.validate(sourceId)
            } catch (exc: IllegalArgumentException) {
                throw ProducerProtocolException("invalid VisionRig heartbeat receipt", exc)
            }
            return receipt
        }
    }

    fun sendEncoded(
        payload: ByteArray,
        contentType: String = "image/jpeg",
    ): SendResult {
        require(payload.isNotEmpty()) { "frame payload must not be empty" }
        require(contentType in setOf("image/jpeg", "image/png", "image/webp"))

        val reservation = stateStore.reserve()
        val maxPayload = try {
            ensureCapabilitySnapshot().capabilities.maxPayloadBytes
        } catch (exc: RuntimeException) {
            stateStore.markDropped(reservation.sequence)
            throw exc
        }
        if (payload.size.toLong() > maxPayload) {
            stateStore.markDropped(reservation.sequence)
            throw ProducerProtocolException(
                "frame payload exceeds negotiated VisionRig limit"
            )
        }

        val urlBuilder = baseUrl.newBuilder()
            .addPathSegments("api/v1/frames/ingest")
            .addQueryParameter("source_id", sourceId)
            .addQueryParameter("source_type", sourceType)
            .addQueryParameter("frame_sequence", reservation.sequence.toString())
            .addQueryParameter("dropped_frames", reservation.pendingDropped.toString())
        device?.let { urlBuilder.addQueryParameter("device", it) }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .post(payload.toRequestBody(contentType.toMediaType()))
            .authorized()
            .build()

        val response = try {
            callGateway(request)
        } catch (exc: GatewayOriginRefusedException) {
            stateStore.markDropped(reservation.sequence)
            throw ProducerProtocolException(exc.message ?: "gateway origin refused", exc)
        } catch (exc: IOException) {
            val state = stateStore.markDropped(reservation.sequence)
            return SendResult(
                SendStatus.DROPPED_UNAVAILABLE,
                reservation.sequence,
                state.pendingDropped,
            )
        }

        response.use {
            if (it.code == 429) {
                val state = stateStore.markDropped(reservation.sequence)
                return SendResult(
                    SendStatus.DROPPED_OVERLOAD,
                    reservation.sequence,
                    state.pendingDropped,
                )
            }
            if (it.code == 401 || it.code == 403) {
                stateStore.markDropped(reservation.sequence)
                throw ProducerAuthenticationException(
                    "VisionRig gateway rejected producer credentials"
                )
            }
            if (it.code in 300..399) {
                stateStore.markDropped(reservation.sequence)
                throw ProducerProtocolException(
                    "VisionRig frame endpoint answered with a redirect (HTTP " +
                        it.code + "); redirects are never followed"
                )
            }
            if (it.code != 200) {
                stateStore.markDropped(reservation.sequence)
                throw ProducerProtocolException(
                    "VisionRig frame endpoint returned HTTP " + it.code
                )
            }

            val body = try {
                it.body?.string()
            } catch (exc: IOException) {
                val state = stateStore.markDropped(reservation.sequence)
                return SendResult(
                    SendStatus.DROPPED_UNAVAILABLE,
                    reservation.sequence,
                    state.pendingDropped,
                )
            } ?: run {
                stateStore.markDropped(reservation.sequence)
                throw ProducerProtocolException("frame response has no body")
            }
            val receipt = try {
                decode<FrameReceipt>(body, "frame")
            } catch (exc: RuntimeException) {
                stateStore.markDropped(reservation.sequence)
                throw exc
            }
            try {
                receipt.validate(
                    sourceId,
                    sourceType,
                    reservation.sequence,
                    reservation.pendingDropped,
                )
            } catch (exc: IllegalArgumentException) {
                stateStore.markDropped(reservation.sequence)
                throw ProducerProtocolException("VisionRig frame receipt mismatch", exc)
            }
            stateStore.markAccepted(reservation.sequence)
            return SendResult(
                SendStatus.ACCEPTED,
                reservation.sequence,
                0,
                receipt.eventId,
            )
        }
    }

    private fun ensureCapabilitySnapshot(): CapabilitySnapshot {
        val now = monotonicMillis()
        val cached = capabilitySnapshot
        if (
            cached != null &&
            now - cached.refreshedMonotonicMillis <
            (capabilityRefreshSeconds * 1_000.0).toLong()
        ) {
            return cached
        }

        synchronized(capabilityLock) {
            val lockedNow = monotonicMillis()
            val lockedCached = capabilitySnapshot
            if (
                lockedCached != null &&
                lockedNow - lockedCached.refreshedMonotonicMillis <
                (capabilityRefreshSeconds * 1_000.0).toLong()
            ) {
                return lockedCached
            }
            fetchCapabilities()
            return capabilitySnapshot
                ?: throw ProducerProtocolException(
                    "VisionRig capability refresh did not publish a snapshot"
                )
        }
    }

    private inline fun <reified T> decode(body: String, label: String): T =
        try {
            json.decodeFromString<T>(body)
        } catch (exc: Exception) {
            throw ProducerProtocolException("invalid VisionRig " + label + " response", exc)
        }

    /**
     * Runs one call and decides on our own evidence whether the gateway origin
     * guard refused it. Caller interceptors run inside the call and may wrap
     * or flatten the guard's exception; the guard records the refusal for this
     * thread, so a refusal stays a refusal whatever reaches us (review P2.2a).
     */
    private fun callGateway(request: Request): Response {
        originGuard.beginCall()
        try {
            return client.newCall(request).execute()
        } catch (exc: IOException) {
            val refused = originGuard.refusalInCall()
            if (refused != null && refused !== exc) {
                refused.addSuppressed(exc)
            }
            throw refused ?: exc
        } finally {
            originGuard.endCall()
        }
    }

    private fun execute(request: Request) =
        try {
            callGateway(request)
        } catch (exc: GatewayOriginRefusedException) {
            throw ProducerProtocolException(exc.message ?: "gateway origin refused", exc)
        } catch (exc: IOException) {
            throw ProducerProtocolException("VisionRig gateway unavailable", exc)
        }

    private fun requireSuccess(code: Int, label: String) {
        if (code == 401 || code == 403) {
            throw ProducerAuthenticationException(
                "VisionRig gateway rejected producer credentials"
            )
        }
        if (code in 300..399) {
            throw ProducerProtocolException(
                "VisionRig " + label + " endpoint answered with a redirect (HTTP " +
                    code + "); redirects are never followed"
            )
        }
        if (code != 200) {
            throw ProducerProtocolException(
                "VisionRig " + label + " endpoint returned HTTP " + code
            )
        }
    }

    private fun Request.Builder.authorized(): Request.Builder =
        header("Authorization", "Bearer " + bearerToken)

    companion object {
        /**
         * The client every gateway call goes through (VisionRig #181, reviews of
         * #211). A frame is a camera image sent with the gateway's bearer token,
         * so it must reach the configured gateway and nothing else.
         *
         * The transport is built here, from a fresh builder, not cloned from
         * the caller's client. Everything that decides where bytes go, or makes
         * extra requests, is therefore OkHttp's default and not the caller's:
         * system DNS, the default socket factory, the platform's TLS trust and
         * hostname verification, no authenticators, no cache. On top of that:
         * no redirects, and no proxy ([Proxy.NO_PROXY] wins over any selector,
         * the system one included).
         *
         * Taken from the caller's client, because none of them can move the
         * destination: the timeouts, retry-on-connection-failure, the
         * dispatcher (so an app can cancel calls) and its interceptors. Caller
         * interceptors are fenced by [guard] twice: as the last application
         * interceptor, before a connection is opened, and as the last network
         * interceptor, on the request that goes on the wire (OkHttp only makes
         * network interceptors keep host and port, not the scheme).
         */
        internal fun pinnedToGateway(caller: OkHttpClient, guard: GatewayOriginGuard): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(caller.connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(caller.readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                .writeTimeout(caller.writeTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout(caller.callTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(caller.retryOnConnectionFailure)
                .dispatcher(caller.dispatcher)
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(Proxy.NO_PROXY)
            caller.interceptors.forEach { builder.addInterceptor(it) }
            builder.addInterceptor(guard)
            caller.networkInterceptors.forEach { builder.addNetworkInterceptor(it) }
            builder.addNetworkInterceptor(guard)
            return builder.build()
        }
    }
}

/** Thrown by [GatewayOriginGuard]; an IOException so OkHttp aborts the call cleanly. */
class GatewayOriginRefusedException(message: String) : IOException(message)

internal class GatewayOriginGuard(private val gateway: HttpUrl) : Interceptor {
    // OkHttp runs a synchronous call's whole interceptor chain on the calling
    // thread, so a thread-local scope is exactly one gateway call.
    private val refusal = ThreadLocal<GatewayOriginRefusedException?>()

    fun beginCall() = refusal.set(null)

    fun refusalInCall(): GatewayOriginRefusedException? = refusal.get()

    fun endCall() = refusal.remove()

    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (url.scheme != gateway.scheme || url.host != gateway.host || url.port != gateway.port) {
            val refused = GatewayOriginRefusedException(
                "VisionRig producer refused a request outside the configured gateway origin"
            )
            if (refusal.get() == null) {
                refusal.set(refused)
            }
            throw refused
        }
        return chain.proceed(chain.request())
    }
}
