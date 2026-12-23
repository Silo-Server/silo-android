package org.siloserver.silo.common.player

import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.siloserver.silo.common.direct.SiloDirect
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.CleartextOriginNotApprovedException
import org.siloserver.silo.network.isSameHttpOrigin
import org.siloserver.silo.network.localroute.asRoutedFor
import org.siloserver.silo.network.localroute.localRoute
import org.siloserver.silo.network.requiresApproval
import org.siloserver.silo.network.siloUserAgent
import java.util.concurrent.TimeUnit

/**
 * Pooled OkHttp transport used by Media3 and authenticated reader requests.
 *
 * Lives as a Koin singleton so the underlying connection pool, dispatcher,
 * and HTTP/2 session survive across playback sessions. Keep it separate from
 * the app-level Ktor client — this one only serves media; the auth/refresh
 * chain on the Ktor client must not see media traffic. Media3 auth lives above
 * this transport in [RefreshingHttpDataSource].
 *
 * Video requests marked by [SiloPlayerFactory] take the active server's local
 * route ([org.siloserver.silo.network.localroute.LocalRouteInterceptor]);
 * everything else here stays on the address it names.
 */
internal fun buildPlayerOkHttpClient(
    cleartextOriginConsent: CleartextOriginConsent? = null,
): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        // A Silo Direct gateway URL never goes to the device's proxy. Every
        // client built from this one (HTTP/1.1, sidecar subtitles, parallel
        // ranges) keeps the selector.
        .proxySelector(LoopbackDirectProxySelector())
        .addInterceptor(playerFetchLog)
        // Network interceptors run once for the initial request and again for
        // every redirect follow-up. This is the last boundary before bytes
        // leave the process, so arbitrary plan headers and query credentials
        // cannot ride an HTTPS→HTTP or approved→unapproved redirect.
        .addNetworkInterceptor(CleartextConsentNetworkInterceptor(cleartextOriginConsent))
        .addNetworkInterceptor { chain ->
            val networkRequest = chain.request()
            val callUrl = chain.call().request().url
            val networkUrl = networkRequest.url.toString()
            // A request on the local route stands in for the saved address, so
            // either origin is the call's own.
            val sameOrigin = isSameHttpOrigin(callUrl.toString(), networkUrl) ||
                isSameHttpOrigin(callUrl.asRoutedFor(networkRequest).toString(), networkUrl)
            // A proxy's header-authenticated route gets the account's bearer for
            // that one session path. A redirect from it, even one that stays on
            // the proxy, names a URL no plan issued, so the bearer stops there.
            val redirectedFromProxyGrant = callUrl.isProxyGrantRoute() && networkRequest.url != callUrl
            val safeRequest = if (sameOrigin && !redirectedFromProxyGrant) {
                networkRequest
            } else {
                networkRequest.withoutCrossOriginCredentials()
            }
            chain.proceed(safeRequest)
        }
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .socketFactory(PromptSockets)
        // FilmParts reads a film's index with several short requests at once. OkHttp's default is five.
        .connectionPool(ConnectionPool(maxIdleConnections = 12, keepAliveDuration = 5, timeUnit = TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
        .localRoute(media = true) { SiloDirect.isDirectOnly }
        .siloUserAgent()
        .build()

internal class CleartextConsentNetworkInterceptor(
    private val consent: CleartextOriginConsent?,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url.toString()
        // A live Silo Direct gateway's loopback origin is the app's own, never the user's to approve.
        if (!DirectGatewayRoutes.approves(url) && runBlocking { consent?.requiresApproval(url) == true }) {
            throw CleartextOriginNotApprovedException(url)
        }
        return chain.proceed(chain.request())
    }
}

/** `/stream/v3/...`: the routes a proxy serves to a bearer alone (`authorized_media_origins_v1`). */
private fun okhttp3.HttpUrl.isProxyGrantRoute(): Boolean = encodedPath.startsWith("/stream/v3/")

private fun Request.withoutCrossOriginCredentials(): Request =
    newBuilder()
        .removeHeader("Authorization")
        .removeHeader("X-Profile-Id")
        .removeHeader("X-Profile-Token")
        .apply {
            headers.names()
                .filter { name -> name.startsWith("X-Silo-", ignoreCase = true) }
                .forEach(::removeHeader)
        }
        .build()

/**
 * Bounded bootstrap client for the token-refresh RPC. It intentionally has no
 * auth interceptor so a rejected refresh cannot recurse through the media
 * authentication path.
 */
internal fun buildPlayerRefreshOkHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .siloUserAgent()
        .build()

/**
 * Auxiliary GETs must surface denial/redirect/lost response without a transport replay.
 *
 * Non-auxiliary streaming responses are also wrapped with fast-cancel close handling:
 * when a progressive extractor (e.g. Matroska/MP4) reads headers at offset 0 and seeks
 * to EOF for Cues/moov, OkHttp's HTTP/1.1 FixedLengthSource.close() otherwise blocks for
 * 100ms (DISCARD_STREAM_TIMEOUT_MILLIS) draining megabytes from the socket to preserve
 * keep-alive. Canceling the call immediately when >256 KiB remain unread avoids both the
 * 100ms startup/seek stall and the wasted server transfer while keeping connection reuse
 * intact for normal completed responses (playlists, HLS segments, small Range reads).
 */
internal fun auxiliaryAwareCallFactory(client: OkHttpClient): okhttp3.Call.Factory {
    val auxiliary = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    return okhttp3.Call.Factory { request ->
        if (org.siloserver.silo.network.apiv2.isProxyAuxiliaryUrl(request.url.toString())) {
            auxiliary.newCall(request)
        } else {
            FastCancelStreamingCall(client.newCall(request))
        }
    }
}

private const val FAST_CANCEL_REMAINING_BYTES = 256L * 1024L

private class FastCancelStreamingCall(
    private val delegate: Call,
) : Call {
    override fun request(): Request = delegate.request()

    override fun execute(): Response = wrapResponse(delegate.execute())

    override fun enqueue(responseCallback: Callback) {
        delegate.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = responseCallback.onFailure(this@FastCancelStreamingCall, e)

            override fun onResponse(call: Call, response: Response) =
                responseCallback.onResponse(this@FastCancelStreamingCall, wrapResponse(response))
        })
    }

    override fun cancel() = delegate.cancel()
    override fun isExecuted(): Boolean = delegate.isExecuted()
    override fun isCanceled(): Boolean = delegate.isCanceled()
    override fun timeout(): Timeout = delegate.timeout()
    override fun clone(): Call = FastCancelStreamingCall(delegate.clone())

    private fun wrapResponse(response: Response): Response {
        val body = response.body ?: return response
        val contentLength = body.contentLength()
        if (contentLength in 0L..FAST_CANCEL_REMAINING_BYTES) return response
        return response.newBuilder()
            .body(FastCancelResponseBody(delegate, body, contentLength))
            .build()
    }
}

private class FastCancelResponseBody(
    private val call: Call,
    private val delegate: ResponseBody,
    private val contentLength: Long,
) : ResponseBody() {
    @Volatile private var bytesRead: Long = 0L
    @Volatile private var eofReached: Boolean = false
    @Volatile private var closed: Boolean = false

    private val wrappedSource: BufferedSource by lazy {
        val upstream = delegate.source()
        object : ForwardingSource(upstream) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = super.read(sink, byteCount)
                if (n < 0L) {
                    eofReached = true
                } else {
                    bytesRead += n
                }
                return n
            }

            override fun close() {
                cancelIfAbortedEarly()
                super.close()
            }
        }.buffer()
    }

    override fun contentType(): MediaType? = delegate.contentType()
    override fun contentLength(): Long = contentLength
    override fun source(): BufferedSource = wrappedSource

    override fun close() {
        cancelIfAbortedEarly()
        delegate.close()
    }

    private fun cancelIfAbortedEarly() {
        if (closed) return
        closed = true
        val abortedEarly = if (contentLength >= 0L) {
            (contentLength - bytesRead) > FAST_CANCEL_REMAINING_BYTES
        } else {
            !eofReached
        }
        if (abortedEarly) {
            call.cancel()
        }
    }
}

/**
 * How long after warming an origin a later call skips it. Shorter than the
 * pool's keep-alive and common server idle timeouts, so a skipped origin still
 * has its sockets; a call after it only sends the tiny probes again.
 */
private const val PREWARM_REPEAT_WINDOW_NANOS = 30_000_000_000L

/** Bounds each probe end to end, so a dead origin never holds a thread for the full read timeout. */
private const val PREWARM_CALL_TIMEOUT_SECONDS = 10L

/**
 * An MP4 file takes four: one for its start, which is dropped, one for its pictures, and one for each
 * of two long tables in its index. The fifth is ready for a skip.
 */
private const val PREWARM_RANGE_CONNECTIONS = 5

/** A short answer that any server gives without a sign-in. */
internal const val MEDIA_PROBE_PATH = "/api/v2/system/info"

/** When each origin (`scheme://host:port`) was last warmed, by [System.nanoTime]. */
private val prewarmedOrigins = ConcurrentHashMap<String, Long>()

/**
 * Opens up to [count] idle HTTP keep-alive connections in [client]'s pool for
 * [originUrl] so Media3's first stream/manifest GET and MKV Cues-at-EOF range
 * seek avoid paying cold TCP/TLS handshake RTTs.
 *
 * A remote original file is read by [parallelRangeClient], and OkHttp only
 * reuses a connection between clients that offer the same protocols. Such an
 * origin therefore also gets [PREWARM_RANGE_CONNECTIONS] HTTP/1.1 connections.
 *
 * Skips an origin warmed within [PREWARM_REPEAT_WINDOW_NANOS]. The pool's own
 * idle count covers every origin, so it cannot say whether this one is warm.
 */
suspend fun prewarmMediaConnections(
    client: OkHttpClient,
    originUrl: String,
    count: Int = 2,
    path: String = MEDIA_PROBE_PATH,
    useHead: Boolean = false,
) {
    // A live Silo Direct gateway's origin is this device's own loopback:
    // nothing to warm, and a probe there would only reach its token-guarded path.
    if (count <= 0 || originUrl.isBlank() || DirectGatewayRoutes.approves(originUrl.trim())) return
    val base = originUrl.trim().toHttpUrlOrNull() ?: return
    val probeUrl = base.newBuilder()
        .encodedPath(if (path.startsWith("/")) path else "/$path")
        .query(null)
        .fragment(null)
        .build()
    val now = System.nanoTime()
    val origin = "${base.scheme}://${base.host}:${base.port}"
    var claimed = false
    prewarmedOrigins.compute(origin) { _, last ->
        if (last != null && now - last < PREWARM_REPEAT_WINDOW_NANOS) last else now.also { claimed = true }
    }
    if (!claimed) return
    val warmed = AtomicBoolean(false)
    try {
        withContext(Dispatchers.IO) {
            val rangeClient = http11Only(client)
            val rangeProbes = if (base.isRemoteMedia()) PREWARM_RANGE_CONNECTIONS else 0
            val transports = List(count) { client } + List(rangeProbes) { rangeClient }
            coroutineScope {
                transports.map { transport ->
                    async {
                        try {
                            val reqBuilder = Request.Builder().url(probeUrl)
                            if (useHead) reqBuilder.head() else reqBuilder.get()
                            if (executeProbe(transport.newCall(reqBuilder.build()), drainBody = !useHead)) warmed.set(true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Best effort: the player opens its own connection.
                        }
                    }
                }.awaitAll()
            }
        }
    } finally {
        // A warmup that reached nothing (offline, refused, or cancelled) gives
        // the origin back, so the next start tries again.
        if (!warmed.get()) prewarmedOrigins.remove(origin, now)
    }
}

/** Runs the prewarms [launchMediaPrewarm] starts; each is tied to its caller's job instead. */
private val mediaPrewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Starts [prewarmMediaConnections] beside the calling coroutine without making
 * it wait. Cancelling the caller cancels the prewarm, so an abandoned playback
 * start stops opening connections for a stream nobody will play.
 */
suspend fun launchMediaPrewarm(
    client: OkHttpClient,
    originUrl: String,
    count: Int = 2,
    path: String = MEDIA_PROBE_PATH,
    useHead: Boolean = false,
) {
    val caller = currentCoroutineContext().job
    val prewarm = mediaPrewarmScope.launch {
        try {
            prewarmMediaConnections(client, originUrl, count, path, useHead)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort: the player opens its own connection.
        }
    }
    val link = caller.invokeOnCompletion { cause -> if (cause != null) prewarm.cancel() }
    prewarm.invokeOnCompletion { link.dispose() }
}

/**
 * Runs [call] on this thread, canceling it when the calling coroutine is
 * canceled: a blocking [Call.execute] does not notice cancellation on its own.
 * Returns whether the response left a reusable connection in the pool: a
 * 5xx or a `Connection: close` answer warms nothing.
 * Not [Call.enqueue]: an interceptor failure that is not an IOException, such
 * as an unapproved cleartext origin, is rethrown on OkHttp's dispatcher thread
 * there and crashes the app.
 */
private suspend fun executeProbe(call: Call, drainBody: Boolean): Boolean = coroutineScope {
    call.timeout().timeout(PREWARM_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    val finished = AtomicBoolean(false)
    val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!finished.get()) call.cancel()
        }
    }
    try {
        call.execute().use { response ->
            // Drain tiny probe payload so OkHttp marks EOF and returns
            // the socket to the ConnectionPool as reusable.
            if (drainBody) response.body?.bytes()
            response.code < 500 && !response.header("Connection").equals("close", ignoreCase = true)
        }
    } finally {
        finished.set(true)
        canceller.cancel()
    }
}
