package dk.kaliv.visionrig.producer

import java.io.IOException
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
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
    private val callGate: ProducerCallGate? = null,
) {
    private val baseUrl: HttpUrl
    private val bearerToken: String
    private val callerClient: OkHttpClient
    private val originGuard: GatewayOriginGuard
    private var chainHooks: ChainHooks = ChainHooks.NONE
    private val client: OkHttpClient by lazy { pinnedToGateway(callerClient, originGuard, chainHooks) }

    /** Test seam only: code that runs inside the OkHttp chain, as a hostile interceptor would. */
    internal constructor(
        gatewayUrl: String,
        token: String,
        sourceId: String,
        sourceType: String,
        device: String?,
        stateStore: ProducerStateStore,
        client: OkHttpClient,
        callGate: ProducerCallGate?,
        chainHooks: ChainHooks,
    ) : this(
        gatewayUrl = gatewayUrl,
        token = token,
        sourceId = sourceId,
        sourceType = sourceType,
        device = device,
        stateStore = stateStore,
        client = client,
        callGate = callGate,
    ) {
        this.chainHooks = chainHooks
    }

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
        require(client.interceptors.isEmpty() && client.networkInterceptors.isEmpty()) {
            "VisionRigGatewayClient runs no caller interceptors: since OkHttp 5.4 an " +
                "interceptor can change DNS, proxy, socket factory or TLS for a call. " +
                "Use callGate for stop and cancel checks."
        }
        originGuard = GatewayOriginGuard(parsed)
        callerClient = client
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
     * Runs one gateway call. The optional [callGate] runs here, outside OkHttp's
     * interceptor chain, so it can stop a call but not redirect it. The origin
     * guard records a refusal against this exact [Call]; it is checked whether
     * the call threw or returned, so a refusal stays a refusal whatever code
     * inside the chain did with it (reviews of #211, P2.2a).
     */
    private fun callGateway(request: Request): Response {
        callGate?.beforeCall()
        val call = client.newCall(request)
        try {
            val response = try {
                call.execute()
            } catch (exc: Exception) {
                val refused = originGuard.refusalFor(call) ?: throw exc
                if (refused !== exc) {
                    refused.addSuppressed(exc)
                }
                throw refused
            }
            originGuard.refusalFor(call)?.let {
                response.close()
                throw it
            }
            try {
                callGate?.afterCall()
            } catch (exc: Exception) {
                response.close()
                throw exc
            }
            return response
        } finally {
            originGuard.forget(call)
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
         * The transport is built here from a fresh builder. From the caller's
         * client it takes only what cannot move the destination: timeouts,
         * retry-on-connection-failure and the dispatcher (so an app can cancel
         * calls). Everything else is OkHttp's default: system DNS, the default
         * socket factory, platform TLS trust and hostname verification, no
         * authenticators, no cache; plus no redirects and [Proxy.NO_PROXY].
         *
         * No caller code runs inside the chain: a client carrying interceptors
         * is refused at construction, because since OkHttp 5.4 an interceptor
         * can swap DNS, proxy, socket factory, authenticator or TLS for one
         * call. Stop and cancel checks go through [ProducerCallGate] instead.
         *
         * [guard] is the last application interceptor (origin and per-call
         * transport, before a connection is opened) and the last network
         * interceptor (origin of the request on the wire). [hooks] exist only
         * so tests can stand in for hostile code inside the chain.
         */
        internal fun pinnedToGateway(
            caller: OkHttpClient,
            guard: GatewayOriginGuard,
            hooks: ChainHooks = ChainHooks.NONE,
        ): OkHttpClient {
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
            hooks.application.forEach { builder.addInterceptor(it) }
            builder.addInterceptor(guard)
            hooks.network.forEach { builder.addNetworkInterceptor(it) }
            builder.addNetworkInterceptor(guard)
            return builder.build().also { guard.pin(it) }
        }
    }
}

/**
 * Stop and cancel checks around each gateway call. The client runs them itself,
 * outside OkHttp's interceptor chain, so they can stop a call but cannot change
 * where it goes. Throw an [IOException] to stop: from [beforeCall] nothing is
 * sent; from [afterCall] the response is closed. Either is classified like a
 * connection failure (a frame becomes DROPPED_UNAVAILABLE). To cancel calls in
 * flight, pass a client whose dispatcher you control and call cancelAll().
 */
interface ProducerCallGate {
    @Throws(IOException::class)
    fun beforeCall()

    @Throws(IOException::class)
    fun afterCall()
}

/** Code placed inside the OkHttp chain. Test seam only; production uses NONE. */
internal data class ChainHooks(
    val application: List<Interceptor> = emptyList(),
    val network: List<Interceptor> = emptyList(),
) {
    companion object {
        val NONE = ChainHooks()
    }
}

/** Thrown by [GatewayOriginGuard]; an IOException so OkHttp aborts the call cleanly. */
class GatewayOriginRefusedException(message: String) : IOException(message)

internal class GatewayOriginGuard(private val gateway: HttpUrl) : Interceptor {
    @Volatile
    private var pinned: OkHttpClient? = null
    private val refusals = ConcurrentHashMap<Call, GatewayOriginRefusedException>()

    fun pin(client: OkHttpClient) {
        pinned = client
    }

    fun refusalFor(call: Call): GatewayOriginRefusedException? = refusals[call]

    fun forget(call: Call) {
        refusals.remove(call)
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val onWire = chain.connection() != null
        val reason = originMismatch(chain.request().url)
            ?: if (onWire) null else transportMismatch(chain)
        if (reason != null) {
            val refused = GatewayOriginRefusedException(
                "VisionRig producer refused a request: " + reason
            )
            refusals.putIfAbsent(chain.call(), refused)
            throw refused
        }
        return chain.proceed(chain.request())
    }

    private fun originMismatch(url: HttpUrl): String? =
        if (url.scheme != gateway.scheme || url.host != gateway.host || url.port != gateway.port) {
            "outside the configured gateway origin"
        } else {
            null
        }

    /** The call's transport must still be exactly the pinned client's (OkHttp 5.4+ lets a chain swap it). */
    private fun transportMismatch(chain: Interceptor.Chain): String? {
        val p = pinned ?: return "transport not pinned"
        val pinnedSsl = runCatching { p.sslSocketFactory }.getOrNull()
        return when {
            chain.dns !== p.dns -> "per-call DNS override"
            chain.socketFactory !== p.socketFactory -> "per-call socket factory override"
            chain.proxy != p.proxy -> "per-call proxy override"
            chain.proxySelector !== p.proxySelector -> "per-call proxy selector override"
            chain.authenticator !== p.authenticator -> "per-call authenticator override"
            chain.proxyAuthenticator !== p.proxyAuthenticator -> "per-call proxy authenticator override"
            chain.sslSocketFactoryOrNull !== pinnedSsl -> "per-call TLS socket factory override"
            chain.x509TrustManagerOrNull !== p.x509TrustManager -> "per-call trust manager override"
            chain.hostnameVerifier !== p.hostnameVerifier -> "per-call hostname verifier override"
            chain.certificatePinner != p.certificatePinner -> "per-call certificate pinner override"
            chain.connectionPool !== p.connectionPool -> "per-call connection pool override"
            chain.cache !== p.cache -> "per-call cache override"
            chain.followRedirects || chain.followSslRedirects -> "per-call redirect override"
            else -> null
        }
    }
}
