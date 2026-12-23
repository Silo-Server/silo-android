@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.localroute.LocalRouteHeaders

private const val CONNECTIONS = 4
private const val CHUNK = 4 * 1024 * 1024

/** Enough for the tracks and a first picture. A player that resumes elsewhere then still finds a connection for it. */
private const val PREFETCH_AFTER_BYTES = 512 * 1024
// While the extractor consumes a piece, the next four can be in flight.
internal const val RANGE_READ_AHEAD_BYTES = (CONNECTIONS + 1) * CHUNK

/** Only ordinary remote origins. Local routing and the Direct gateway keep their own transport. */
internal fun Uri.isRemoteMediaUri(): Boolean = toString().toHttpUrlOrNull()?.isRemoteMedia() == true

internal fun HttpUrl.isRemoteMedia(): Boolean {
    // OkHttp canonicalizes IPv6 literals (including expanded loopback) without a DNS lookup.
    val name = host.trimEnd('.')
    if (':' in name) {
        val prefix = name.substringBefore(':').toIntOrNull(16) ?: return false
        return prefix !in 0xfc00..0xfdff && prefix !in 0xfe80..0xfebf
    }
    return '.' in name && !name.endsWith(".local") && !name.endsWith(".localhost") &&
        !name.startsWith("127.") && !name.startsWith("169.254.") && !LocalRoute.isPrivateIPv4(name)
}

internal fun DataSpec.canSplitRanges(): Boolean =
    httpMethod == DataSpec.HTTP_METHOD_GET && length == C.LENGTH_UNSET.toLong() &&
        LocalRouteHeaders.MEDIA !in httpRequestHeaders && httpRequestHeaders[LocalRouteHeaders.REQUIRE_LOCAL] != "1" &&
        uri.isRemoteMediaUri()

/** Return a failed piece to the authenticated Media3 source for one ordinary ranged reopen. */
internal class RangeReadException(val size: Long, cause: IOException) : IOException("Range read failed", cause)

private val openRange = Regex("bytes=([0-9]+)-")
private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
private val strongTag = Regex("\"[^\"]*\"")

/**
 * A single open owns its authorization lookup. A signed URL or explicit plan
 * credential has none. A session lookup must return that identity's current
 * bearer or throw, never fall back to the opening bearer.
 */
fun interface RangeDataSourceFactory {
    fun createDataSource(sessionAuthorization: ((requestUrl: String) -> String)?): HttpDataSource
}

private class RangeAuthorization(val current: (String) -> String)

internal fun parallelRangeFactory(base: OkHttpClient): RangeDataSourceFactory =
    rangeDataSourceFactory(auxiliaryAwareCallFactory(parallelRangeClient(base)))

internal fun rangeDataSourceFactory(calls: Call.Factory): RangeDataSourceFactory =
    RangeDataSourceFactory { sessionAuthorization ->
        val authorization = sessionAuthorization?.let(::RangeAuthorization)
        OkHttpDataSource.Factory { request ->
            // Bind the opening identity before the first GET, including when
            // the token rotates while that response is in flight.
            calls.newCall(request.newBuilder().tag(RangeAuthorization::class.java, authorization).build())
        }.createDataSource()
    }

/**
 * HTTP/2 would put all requests on one TCP connection. Keep the player's network interceptors.
 *
 * A slice inherits the opening request's headers. Only a session credential
 * carries a [RangeAuthorization] tag that can replace its bearer.
 */
internal fun parallelRangeClient(base: OkHttpClient): OkHttpClient {
    val transport = http11Only(base).newBuilder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = CONNECTIONS })
        .build()
    return transport.newBuilder().apply {
        // Run before local routing and user agent decoration, so child calls start with the same request.
        interceptors().add(0) { chain ->
            val original = chain.request()
            val range = original.header("Range")
            val start = if (range == null) 0L else openRange.matchEntire(range)?.groupValues?.get(1)?.toLongOrNull()
            if (start == null || start > Long.MAX_VALUE - CHUNK || original.method != "GET") {
                return@add chain.proceed(original)
            }
            val first = chain.proceed(original.slice(start, start + CHUNK - 1, null))
            if (first.code == 400 || first.code == 416 || first.code == 501) {
                first.close()
                return@add chain.proceed(original.withCurrentAuthorization())
            }
            if (first.code != 206) return@add first
            val tag = first.header("ETag")
            val size = first.header("Content-Range")?.let { contentRange.matchEntire(it) }
                ?.groupValues?.get(3)?.toLongOrNull()
            if (tag == null || !strongTag.matches(tag) || size == null || size <= start ||
                !first.matchesRange(original, start, minOf(size - 1, start + CHUNK - 1), size, tag)
            ) {
                first.close()
                return@add chain.proceed(original.withCurrentAuthorization())
            }
            if (size - start <= CHUNK) return@add first

            // The extractor sees the complete requested suffix, never an artificial EOF at a chunk boundary.
            val body = checkNotNull(first.body)
            val source = RangeSource(transport, original, body, start, size, tag).buffer()
            first.newBuilder()
                .request(original)
                .header("Content-Length", (size - start).toString())
                .header("Content-Range", "bytes $start-${size - 1}/$size")
                .body(object : ResponseBody() {
                    override fun contentLength() = size - start
                    override fun contentType() = body.contentType()
                    override fun source() = source
                }).build()
        }
    }.build()
}

private fun Request.withCurrentAuthorization(): Request {
    val authorization = tag(RangeAuthorization::class.java) ?: return this
    val value = try {
        authorization.current(url.toString())
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException("Range read interrupted")
    }
    return newBuilder().header(AUTHORIZATION_HEADER, value).build()
}

private fun Request.slice(start: Long, end: Long, tag: String?) = newBuilder()
    .header("Range", "bytes=$start-$end")
    .header("Accept-Encoding", "identity")
    .apply { if (tag != null) header("If-Range", tag) }
    .build()

private fun Response.matchesRange(original: Request, start: Long, end: Long, size: Long, tag: String) =
    code == 206 && request.url == original.url && header("ETag") == tag &&
        header("Content-Range") == "bytes $start-$end/$size" &&
        body?.contentLength() == end - start + 1 && (header("Content-Encoding") ?: "identity") == "identity"

/** The first range streams immediately. Only the reader owns the queue and advances the file position. */
private class RangeSource(
    private val client: OkHttpClient,
    private val original: Request,
    private val first: ResponseBody,
    start: Long,
    private val size: Long,
    private val tag: String,
) : Source {
    private val queue = ArrayDeque<Piece>()
    private var next = start + CHUNK
    private var position = start
    private val firstEnd = next
    private val prefetchAfter = start + PREFETCH_AFTER_BYTES
    private var current = Buffer()
    private var closed = false

    private inner class Piece(private val offset: Long, private val end: Long) : Callback {
        val call = client.newCall(original.slice(offset, end, tag).withCurrentAuthorization())
        val data = Buffer()
        private val done = CountDownLatch(1)
        private var failure: IOException? = null

        override fun onResponse(call: Call, response: Response) {
            try {
                response.use {
                    if (!it.matchesRange(original, offset, end, size, tag)) {
                        val received = it.header("ETag")
                        // An error page can have its own ETag. Let the authenticated source retry it.
                        val mediaResponse = it.request.url == original.url && (it.code == 200 || it.code == 206)
                        if (mediaResponse && received != null && received != tag) throw EntityChangedException()
                        throw IOException("Invalid range response")
                    }
                    it.body!!.source().readFully(data, end - offset + 1)
                }
            } catch (e: IOException) {
                failure = e
            } finally {
                done.countDown()
            }
        }

        override fun onFailure(call: Call, e: IOException) {
            failure = e
            done.countDown()
        }

        fun await() {
            try {
                done.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Range read interrupted")
            }
            failure?.let { throw it }
        }
    }

    private fun fill(limit: Int) {
        while (queue.size < limit && next < size) {
            val end = next + minOf(CHUNK.toLong(), size - next) - 1
            // Check each piece, even within one batch. A sign-out or token
            // rotation can happen between any two enqueues.
            val piece = try {
                Piece(next, end)
            } catch (e: Exception) {
                close()
                throw e
            }
            queue.addLast(piece)
            next = end + 1
            piece.call.enqueue(piece)
        }
    }

    private fun cancelAhead() {
        while (queue.isNotEmpty()) queue.removeFirst().call.cancel()
    }

    override fun read(sink: Buffer, byteCount: Long): Long {
        check(!closed)
        if (byteCount == 0L) return 0
        if (position == size) return -1
        if (position < firstEnd) {
            // Don't send a wave of requests for a header-only extractor seek.
            if (position >= prefetchAfter) fill(CONNECTIONS - 1)
            val n = first.source().read(sink, minOf(byteCount, firstEnd - position))
            if (n < 0) throw EOFException()
            position += n
            return n
        }
        if (current.exhausted()) {
            fill(CONNECTIONS)
            val piece = queue.first
            try {
                piece.await()
            } catch (e: IOException) {
                cancelAhead()
                if (e is EntityChangedException || Thread.currentThread().isInterrupted) throw e
                throw RangeReadException(size, e)
            }
            current = queue.removeFirst().data
            fill(CONNECTIONS)
        }
        val n = current.read(sink, byteCount)
        if (n < 0) throw EOFException()
        position += n
        return n
    }

    override fun timeout() = Timeout.NONE

    override fun close() {
        if (closed) return
        closed = true
        cancelAhead()
        first.close()
        current.clear()
    }
}

/**
 * [base] restricted to HTTP/1.1: the parallel range reads, and the media of a
 * session Silo Direct moved to the regular path with `require_http11`. Same
 * interceptors and pool; a connection it opens never negotiates HTTP/2.
 */
internal fun http11Only(base: OkHttpClient): OkHttpClient =
    base.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()

/**
 * The player's data sources for a session pinned to HTTP/1.1 ([Http11SwitchingDataSourceFactory]):
 * [transport]'s calls, on [http11Only], with the same auxiliary handling as every other.
 */
internal fun http11DataSourceFactory(transport: OkHttpClient): HttpDataSource.Factory =
    androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(auxiliaryAwareCallFactory(http11Only(transport)))

/**
 * Creates each data source from [http11] while [useHttp11] says so, else from
 * [default]: the player asks it once per stream it mounts.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Http11SwitchingDataSourceFactory(
    private val default: HttpDataSource.Factory,
    private val http11: HttpDataSource.Factory?,
    private val useHttp11: () -> Boolean,
) : HttpDataSource.Factory {
    override fun createDataSource(): HttpDataSource =
        (http11?.takeIf { useHttp11() } ?: default).createDataSource()

    override fun setDefaultRequestProperties(defaultRequestProperties: Map<String, String>): HttpDataSource.Factory {
        default.setDefaultRequestProperties(defaultRequestProperties)
        http11?.setDefaultRequestProperties(defaultRequestProperties)
        return this
    }
}
