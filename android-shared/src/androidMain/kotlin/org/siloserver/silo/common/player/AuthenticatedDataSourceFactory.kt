package org.siloserver.silo.common.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import org.siloserver.silo.common.io.checkedLimitedByteCount
import org.siloserver.silo.common.player.subtitle.normalizeSubripPayloadIfNeeded
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.siloserver.silo.network.isSameHttpOrigin
import org.siloserver.silo.network.CleartextOriginNotApprovedException
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.AuthorizedMediaOrigin
import org.siloserver.silo.network.apiv2.ProxyAuxiliaryRequestHeaders
import org.siloserver.silo.network.localroute.LocalRouteHeaders

/**
 * DataSource.Factory that resolves relative stream URLs against the server
 * base URL and wraps an arbitrary [HttpDataSource.Factory] with Silo's shared
 * auth/refresh contract. The backend is currently OkHttp, but neither routing
 * nor credentials depend on it; HttpEngine or Cronet can be selected later
 * without duplicating token refresh behavior.
 *
 * For offline playback the `streamUrl` is `file://…` (the downloaded media
 * file on disk); the routed source below delegates those to a [FileDataSource]
 * instead of OkHttp.
 */
@UnstableApi
class AuthenticatedDataSourceFactory(
    private val context: Context,
    private val httpDataSourceFactory: HttpDataSource.Factory,
    private val authSession: MediaAuthSession,
    private val serverUrlProvider: () -> String,
    private val requestHeadersProvider: (Uri) -> Map<String, String> = { emptyMap() },
    private val isResumableDirectPlayUri: (Uri) -> Boolean = { false },
    /** Added to every data source this factory creates, such as [PlaybackThroughputMeter]. */
    private val transferListener: TransferListener? = null,
    /** Supplied only for original video, never for sidecars or auxiliary downloads. */
    private val rangeFactory: RangeDataSourceFactory? = null,
    /**
     * The proxy origin the stream on screen may send the session's bearer to,
     * if its attempt negotiated one. Supplied only for the video itself.
     */
    private val authorizedMediaOrigin: () -> AuthorizedMediaOrigin? = { null },
    /** Transport metadata stays separate from captured proxy credentials. */
    private val routeHeadersProvider: (Uri) -> Map<String, String> = { emptyMap() },
) : DataSource.Factory {

    override fun createDataSource(): DataSource {
        val http = RefreshingHttpDataSource(
            factory = httpDataSourceFactory,
            authSession = authSession,
            isResumableDirectPlayUri = isResumableDirectPlayUri,
            rangeFactory = rangeFactory,
            authorizedMediaOrigin = authorizedMediaOrigin,
        )
        val file = FileDataSource()
        val content = ContentDataSource(context)
        return RoutedDataSource(
            http = http,
            file = file,
            content = content,
            serverUrl = serverUrlProvider(),
            requestHeadersProvider = requestHeadersProvider,
            routeHeadersProvider = routeHeadersProvider,
        ).also { routed -> transferListener?.let(routed::addTransferListener) }
    }
}

/**
 * Applies fresh credentials to every HTTP open and retries one 401 after the
 * process-wide single-flight refresh. This is deliberately implemented at the
 * Media3 boundary instead of in an OkHttp interceptor so all HTTP backends get
 * identical long-session behavior.
 */
@UnstableApi
internal class RefreshingHttpDataSource(
    private val factory: HttpDataSource.Factory,
    private val authSession: MediaAuthSession,
    private val isResumableDirectPlayUri: (Uri) -> Boolean = { false },
    private val rangeFactory: RangeDataSourceFactory? = null,
    private val authorizedMediaOrigin: () -> AuthorizedMediaOrigin? = { null },
) : HttpDataSource {
    private val transferListeners = mutableListOf<TransferListener>()
    private val requestProperties = linkedMapOf<String, String>()
    private var active: HttpDataSource? = null
    private var entityUri: Uri? = null
    private var entityEtag: String? = null
    private var entityOwner: AuthScopeSnapshot? = null
    private var parallelRequest: DataSpec? = null
    private var delivered = 0L
    private var singleOnlyUri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        active?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (!runBlocking { authSession.isTransportApproved(dataSpec.uri.toString()) }) {
            throw CleartextOriginNotApprovedException(dataSpec.uri.toString())
        }
        val auxiliary = org.siloserver.silo.network.apiv2.isProxyAuxiliaryUrl(dataSpec.uri.toString())
        if (auxiliary) {
            val captured = dataSpec.customData as? ProxyAuxiliaryRequestHeaders
                ?: throw IOException("Proxy subtitle request has no captured playback authority")
            if (dataSpec.uri.toString() !in captured.references || !runBlocking { captured.isCurrent() })
                throw IOException("Proxy subtitle authority is no longer current")
        }
        val guardEnabled = isResumableDirectPlayUri(dataSpec.uri)
        if (guardEnabled) {
            prepareEntityGuard(dataSpec.uri)
        }
        // Keep the entity's identity through seeks, Media3 retries and the
        // ordinary ranged reopen after a failed parallel request.
        val origin = authorizedMediaOrigin()
        val failedSnapshot = snapshotFor(entityOwner.takeIf { entityUri == dataSpec.uri }, origin)
        val opening = dataSpec.withAuthHeaders(failedSnapshot, origin)
        val usesSessionBearer = AUTHORIZATION_HEADER in opening.httpRequestHeaders &&
            dataSpec.httpRequestHeaders.keys.none { it.equals(AUTHORIZATION_HEADER, ignoreCase = true) }
        val owner = failedSnapshot.authScope.takeIf { usesSessionBearer }
        if (guardEnabled && owner != null) entityOwner = owner
        val useRanges = rangeFactory != null && guardEnabled && !auxiliary && singleOnlyUri != dataSpec.uri &&
            dataSpec.customData !is ProxyAuxiliaryRequestHeaders && (!usesSessionBearer || owner != null) &&
            dataSpec.usesRangeConnections()
        val authorization: ((String) -> String)? = if (useRanges && owner != null) {
            { url ->
                snapshotFor(owner, origin).authorizationFor(url, origin) ?: throw IOException("Media authorization expired")
            }
        } else null
        parallelRequest = dataSpec.takeIf { useRanges }
        delivered = 0L
        val first = newDataSource(useRanges, authorization)
        active = first
        return try {
            first.openWithGuards(opening, guardEnabled)
        } catch (error: HttpDataSource.InvalidResponseCodeException) {
            val gateway = DirectGatewayRoutes.routeFor(dataSpec.uri.toString())?.takeIf { error.responseCode == 401 }
            if (gateway != null) {
                // The gateway sends the bearer its route holds, never this
                // request's: refresh, hand the route its own identity's new
                // bearer, retry once. Stream and sidecar subtitles alike, since
                // both are opened through this source.
                val authorized = runBlocking {
                    authSession.refreshIfStale(failedSnapshot) && gateway.reauthorize()
                }
                if (!authorized) throw error
            } else if (
                auxiliary || !shouldRefreshMediaRequest(
                    serverUrl = failedSnapshot.serverUrl,
                    requestUrl = dataSpec.uri.toString(),
                    responseCode = error.responseCode,
                    authorizedOrigin = origin,
                    sessionScope = failedSnapshot.authScope,
                ) ||
                !runBlocking { authSession.refreshIfStale(failedSnapshot) }
            ) {
                throw error
            }
            close()
            val retrySpec = dataSpec.withAuthHeaders(snapshotFor(owner, origin), origin)
            val retry = newDataSource(useRanges, authorization)
            active = retry
            try {
                retry.openWithGuards(retrySpec, guardEnabled)
            } catch (again: HttpDataSource.InvalidResponseCodeException) {
                // The server just issued this token. A proxy that still answers 401 will
                // answer it to the next one too; without this, every open would refresh.
                if (again.responseCode == 401) {
                    origin?.takeIf { it.covers(dataSpec.uri.toString()) }?.noteFreshTokenRefused()
                }
                throw again
            }
        }
    }

    private fun snapshotFor(owner: AuthScopeSnapshot?, origin: AuthorizedMediaOrigin?): MediaAuthSnapshot {
        val current = runBlocking { authSession.snapshotFor(owner) }
        if (origin != null && authorizedMediaOrigin() !== origin) throw IOException("Media origin changed")
        return current
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val source = active ?: return C.RESULT_END_OF_INPUT
        val request = parallelRequest ?: return source.read(buffer, offset, length)
        try {
            val count = source.read(buffer, offset, length)
            if (count > 0) delivered += count
            return count
        } catch (error: IOException) {
            // OkHttpDataSource wraps body failures. Reopen through the normal auth and
            // refresh path, starting at the byte Media3 needs, not the end of read ahead.
            val failure = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<RangeReadException>()
                .firstOrNull() ?: throw error
            val tag = entityEtag ?: throw error
            val rest = request.subrange(delivered)
            singleOnlyUri = request.uri
            close()
            val remaining = open(rest)
            val expected = "bytes ${rest.position}-${failure.size - 1}/${failure.size}"
            if (responseCode != 206 || responseHeaders.headerValue("ETag") != tag ||
                responseHeaders.headerValue("Content-Range") != expected || remaining != failure.size - rest.position
            ) {
                failEntityChanged()
            }
            return checkNotNull(active).read(buffer, offset, length)
        }
    }

    override fun getUri(): Uri? = active?.uri

    override fun getResponseCode(): Int = active?.responseCode ?: -1

    override fun getResponseHeaders(): Map<String, List<String>> =
        active?.responseHeaders.orEmpty()

    override fun setRequestProperty(name: String, value: String) {
        requestProperties[name] = value
        active?.setRequestProperty(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
        active?.clearRequestProperty(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
        active?.clearAllRequestProperties()
    }

    override fun close() {
        active?.close()
        active = null
    }

    private fun newDataSource(parallel: Boolean, authorization: ((String) -> String)?): HttpDataSource {
        val source = if (parallel) checkNotNull(rangeFactory).createDataSource(authorization) else factory.createDataSource()
        return source.also { dataSource ->
            requestProperties.forEach(dataSource::setRequestProperty)
            transferListeners.forEach { listener ->
                // Keep multi-connection rates out of the single-connection speed estimate.
                dataSource.addTransferListener(
                    if (parallel && listener is PlaybackThroughputMeter) listener.activityOnly() else listener,
                )
            }
        }
    }

    private fun prepareEntityGuard(openedUri: Uri) {
        if (openedUri != entityUri) {
            entityUri = openedUri
            entityEtag = null
            entityOwner = null
        }
    }

    private fun HttpDataSource.openWithGuards(
        dataSpec: DataSpec,
        guardEnabled: Boolean,
    ): Long {
        if (!guardEnabled) {
            return open(dataSpec)
        }

        val previousEtag = entityEtag
        val guardedDataSpec = dataSpec.withIfRangeHeader()
        val length = open(guardedDataSpec)
        val responseEtag = responseHeaders.headerValue("ETag")
        if (previousEtag != null && dataSpec.position > 0L) {
            if (responseEtag != null && responseEtag != previousEtag) {
                failEntityChanged()
            }
            if (responseCode == 200 && responseEtag != previousEtag) {
                failEntityChanged()
            }
        }
        if (responseEtag != null) {
            entityEtag = responseEtag
        }
        return length
    }

    private fun DataSpec.withIfRangeHeader(): DataSpec {
        val etag = entityEtag
        if (position <= 0L || etag == null || !etag.isStrongEtagValidator()) return this
        return buildUpon()
            .setHttpRequestHeaders(httpRequestHeaders.withHeader("If-Range", etag))
            .build()
    }

    private fun HttpDataSource.failEntityChanged(): Nothing {
        runCatching(::close)
        active = null
        throw EntityChangedException()
    }

    private fun DataSpec.withAuthHeaders(snapshot: MediaAuthSnapshot, origin: AuthorizedMediaOrigin?): DataSpec {
        // A declined proxy grant must not fall back to the bearer captured
        // for the plan's subtitle references on that cleartext origin.
        if (customData is ProxyAuxiliaryRequestHeaders && !uri.scheme.equals("https", ignoreCase = true) &&
            !isSameHttpOrigin(snapshot.serverUrl, uri.toString())
        ) throw IOException("Proxy credentials require HTTPS")
        // A V3 plan may carry a stream-scoped credential (for example, a
        // signed CDN Authorization value). Treat those explicit DataSpec
        // headers as authoritative while filling only missing auth/profile
        // headers from the refreshable Silo session.
        return buildUpon()
            .setHttpRequestHeaders(
                authenticatedHeadersFor(
                    serverUrl = snapshot.serverUrl,
                    requestUrl = uri.toString(),
                    sessionHeaders = snapshot.asRequestHeaders(),
                    explicitHeaders = httpRequestHeaders,
                    authorizedOrigin = origin,
                    sessionScope = snapshot.authScope,
                ),
            )
            .build()
    }
}

internal class EntityChangedException :
    IOException("HTTP entity changed during ranged resume")

internal fun Map<String, List<String>>.headerValue(name: String): String? =
    entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }
        ?.value
        ?.firstOrNull()
        ?.trim()
        ?.takeIf(String::isNotEmpty)

private fun String.isStrongEtagValidator(): Boolean =
    !startsWith("W/", ignoreCase = true)

private fun Map<String, String>.withHeader(name: String, value: String): Map<String, String> =
    buildMap {
        putAll(this@withHeader)
        keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(::remove)
        put(name, value)
    }

internal fun mergeSessionAuthHeaders(
    sessionHeaders: Map<String, String>,
    explicitHeaders: Map<String, String>,
): Map<String, String> = buildMap {
    putAll(sessionHeaders)
    explicitHeaders.forEach { (name, value) ->
        keys.firstOrNull { it.equals(name, ignoreCase = true) }?.let(::remove)
        put(name, value)
    }
}

internal fun authenticatedHeadersFor(
    serverUrl: String,
    requestUrl: String,
    sessionHeaders: Map<String, String>,
    explicitHeaders: Map<String, String>,
    authorizedOrigin: AuthorizedMediaOrigin? = null,
    /** The identity [sessionHeaders] belong to, when the token manager names one. */
    sessionScope: AuthScopeSnapshot? = null,
): Map<String, String> {
    val resolvedRequestUrl = resolveRoutedDataSourceUrl(serverUrl, requestUrl)
    // A borrowed identity does not participate in the device's Direct policy.
    val headers = if (sessionScope?.credentialGenerationId != null) explicitHeaders - LocalRouteHeaders.REQUIRE_LOCAL else explicitHeaders
    if (org.siloserver.silo.network.apiv2.isProxyAuxiliaryUrl(resolvedRequestUrl)) {
        val captured = org.siloserver.silo.network.apiv2.capturedProxyAuxiliaryHeaders(headers)
        val policy = headers[LocalRouteHeaders.REQUIRE_LOCAL] ?: return captured
        return captured + (LocalRouteHeaders.REQUIRE_LOCAL to policy)
    }
    return mergeSessionAuthHeaders(
        sessionHeadersFor(serverUrl, resolvedRequestUrl, sessionHeaders, authorizedOrigin, sessionScope),
        headers,
    )
}

/**
 * Which of the session's headers a request to [resolvedRequestUrl] carries: all
 * of them on the server's own origin, the bearer alone on the proxy origin
 * [authorizedOrigin] covers for the identity [sessionScope] (a proxy reads no
 * profile header), none anywhere else.
 */
private fun sessionHeadersFor(
    serverUrl: String,
    resolvedRequestUrl: String,
    sessionHeaders: Map<String, String>,
    authorizedOrigin: AuthorizedMediaOrigin?,
    sessionScope: AuthScopeSnapshot?,
): Map<String, String> = when {
    authorizedOrigin?.covers(resolvedRequestUrl) == true ->
        if (authorizedOrigin.authorizes(serverUrl, resolvedRequestUrl, sessionScope)) {
            sessionHeaders.filterKeys { it.equals(AUTHORIZATION_HEADER, ignoreCase = true) }
        } else emptyMap()
    isSameHttpOrigin(serverUrl, resolvedRequestUrl) -> sessionHeaders
    else -> emptyMap()
}

/**
 * The `Authorization` header a new open of [requestUrl] would take from this
 * session, or null when the session's bearer does not belong on that URL.
 */
internal fun MediaAuthSnapshot.authorizationFor(requestUrl: String, authorizedOrigin: AuthorizedMediaOrigin?): String? =
    sessionHeadersFor(
        serverUrl, resolveRoutedDataSourceUrl(serverUrl, requestUrl), asRequestHeaders(), authorizedOrigin, authScope,
    )[AUTHORIZATION_HEADER]

internal const val AUTHORIZATION_HEADER = "Authorization"

/**
 * A 401 is worth one token refresh and retry where the request carried the
 * session's bearer: the server's own origin, and the proxy origin
 * [authorizedOrigin] covers for [sessionScope], until that proxy has refused a
 * token the server had just issued.
 */
internal fun shouldRefreshMediaRequest(
    serverUrl: String,
    requestUrl: String,
    responseCode: Int,
    authorizedOrigin: AuthorizedMediaOrigin? = null,
    sessionScope: AuthScopeSnapshot? = null,
): Boolean {
    if (responseCode != 401) return false
    val resolvedRequestUrl = resolveRoutedDataSourceUrl(serverUrl, requestUrl)
    if (authorizedOrigin?.covers(resolvedRequestUrl) == true) {
        return !authorizedOrigin.refusesFreshTokens && authorizedOrigin.authorizes(serverUrl, resolvedRequestUrl, sessionScope)
    }
    return isSameHttpOrigin(serverUrl, resolvedRequestUrl)
}

/**
 * Picks between a [FileDataSource] (offline media playback) and the shared
 * [OkHttpDataSource] (every other scheme) based on the DataSpec's URI. Also
 * folds in the relative-URL resolution that used to live in
 * `RelativeUrlDataSource`: a URI with no scheme is prefixed with the server
 * base URL and routed via OkHttp.
 */
@UnstableApi
private class RoutedDataSource(
    private val http: DataSource,
    private val file: DataSource,
    private val content: DataSource,
    private val serverUrl: String,
    private val requestHeadersProvider: (Uri) -> Map<String, String>,
    private val routeHeadersProvider: (Uri) -> Map<String, String>,
) : DataSource {

    /** Which downstream the most recent [open] call delegated to. Both
     *  [read]/[getUri]/[close] need to hit the same one to avoid double-
     *  closing or pulling from a stale stream. */
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        http.addTransferListener(transferListener)
        file.addTransferListener(transferListener)
        content.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val resolved = resolveDataSpec(dataSpec)
        val downstream = when {
            resolved.uri.scheme.equals("file", ignoreCase = true) -> file
            resolved.uri.scheme.equals("content", ignoreCase = true) -> content
            else -> http
        }
        val routed = if (shouldNormalizeSubripDataSpec(resolved)) {
            SubripNormalizingDataSource(downstream)
        } else {
            downstream
        }
        active = routed
        return routed.open(resolved)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        (active ?: http).read(buffer, offset, length)

    override fun getUri(): Uri? = active?.uri

    // DataSource's default answers no headers. Media3 picks a progressive extractor by
    // Content-Type, so without them an AVI whose CBR MP3 audio sniffs as MP3 plays without video.
    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()

    override fun close() {
        active?.close()
        active = null
    }

    private fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val uri = dataSpec.uri
        val resolved = if (uri.scheme == null || uri.scheme!!.isEmpty()) {
            val absoluteUrl = resolveRoutedDataSourceUrl(serverUrl, uri.toString())
            dataSpec.buildUpon()
                .setUri(Uri.parse(absoluteUrl))
                .build()
        } else {
            dataSpec
        }
        val isHttp = resolved.uri.scheme.equals("http", ignoreCase = true) ||
            resolved.uri.scheme.equals("https", ignoreCase = true)
        if (!isHttp) return resolved

        val headers = requestHeadersProvider(resolved.uri)
        val route = routeHeadersProvider(resolved.uri)
        return if (headers.isEmpty() && route.isEmpty()) {
            resolved
        } else {
            resolved.buildUpon()
                .setHttpRequestHeaders(resolved.httpRequestHeaders + headers + route)
                .apply { if (headers is ProxyAuxiliaryRequestHeaders) setCustomData(headers) }
                .build()
        }
    }
}

internal fun resolveRoutedDataSourceUrl(serverUrl: String, rawUri: String): String {
    val trimmed = rawUri.trim()
    return when {
        trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("file://", ignoreCase = true) ||
            trimmed.startsWith("content://", ignoreCase = true) -> trimmed
        "://" in trimmed -> trimmed
        trimmed.startsWith("/") -> resolvePlaybackStreamUrl(serverUrl, trimmed)
        else -> "${serverUrl.trimEnd('/')}/${trimmed.trimStart('/')}"
    }
}

@UnstableApi
internal class SubripNormalizingDataSource(
    private val upstream: DataSource,
    private val maxBytes: Long = MAX_SUBTITLE_BYTES,
) : DataSource {
    private var normalizedData: ByteArray? = null
    private var normalizedPosition: Int = 0
    private var uri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        normalizedData = null
        normalizedPosition = 0

        if (!shouldNormalizeSubripDataSpec(dataSpec)) {
            return upstream.open(dataSpec)
        }

        val declaredLength = upstream.open(dataSpec)
        uri = upstream.uri ?: dataSpec.uri
        val raw = try {
            if (declaredLength >= 0) {
                checkedLimitedByteCount(
                    currentBytes = 0,
                    additionalBytes = declaredLength,
                    maxBytes = maxBytes,
                    limitName = "subtitle",
                )
            }
            readAllFromUpstream()
        } finally {
            upstream.close()
        }
        val normalized = normalizeSubripDataIfNeeded(raw)
        checkedLimitedByteCount(
            currentBytes = 0,
            additionalBytes = normalized.size.toLong(),
            maxBytes = maxBytes,
            limitName = "normalized subtitle",
        )
        normalizedData = normalized
        return normalized.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val data = normalizedData ?: return upstream.read(buffer, offset, length)
        if (normalizedPosition >= data.size) return C.RESULT_END_OF_INPUT

        val count = minOf(length, data.size - normalizedPosition)
        data.copyInto(buffer, offset, normalizedPosition, normalizedPosition + count)
        normalizedPosition += count
        return count
    }

    override fun getUri(): Uri? = normalizedData?.let { uri } ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        if (normalizedData == null) {
            upstream.close()
        }
        normalizedData = null
        normalizedPosition = 0
        uri = null
    }

    private fun readAllFromUpstream(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_SUBRIP_READ_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = upstream.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            if (read > 0) {
                total = checkedLimitedByteCount(
                    currentBytes = total,
                    additionalBytes = read.toLong(),
                    maxBytes = maxBytes,
                    limitName = "subtitle",
                )
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }
}

internal fun shouldNormalizeSubripDataSpec(dataSpec: DataSpec): Boolean =
    shouldNormalizeSubripPath(dataSpec.uri.path, dataSpec.position)

internal fun shouldNormalizeSubripPath(path: String?, position: Long): Boolean =
    position == 0L && path.orEmpty().endsWith(".srt", ignoreCase = true)

internal fun normalizeSubripDataIfNeeded(raw: ByteArray): ByteArray =
    normalizeSubripPayloadIfNeeded(raw, 0, raw.size) ?: raw

internal const val MAX_SUBTITLE_BYTES = 32L * 1024 * 1024
private const val DEFAULT_SUBRIP_READ_BUFFER_SIZE = 16 * 1024

/**
 * Exact issued proxy references retain their captured credentials and lifetime through Media3.
 *
 * The stream itself gets none of them when [authorizedOrigin] covers it: it
 * takes the live session's bearer instead, which a token refresh replaces and
 * a replan does not retire.
 */
internal fun scopedProxyRequestHeaders(
    requestUrl: String,
    captured: ProxyAuxiliaryRequestHeaders,
    authorizedOrigin: AuthorizedMediaOrigin? = null,
): Map<String, String> {
    if (authorizedOrigin?.covers(requestUrl) == true) return emptyMap()
    if (!isSameHttpOrigin(requestUrl, captured.streamUrl)) return emptyMap()
    val issued = Uri.parse(captured.streamUrl)
    val target = Uri.parse(requestUrl)
    val root = "/stream/v3/${captured.sessionId}"
    val headerPrimary = issued.encodedPath == root || issued.encodedPath.orEmpty().startsWith("$root/")
    val permitted = requestUrl in captured.references || (headerPrimary && (
        requestUrl == captured.streamUrl || target.encodedPath == "$root/master.m3u8" ||
            Regex("${Regex.escape(root)}/segment/[A-Za-z0-9_.-]+").matches(target.encodedPath.orEmpty())
        ))
    if (!permitted) return emptyMap()
    if (!runBlocking { captured.isCurrent() }) throw IOException("Playback request authority changed")
    return captured
}
