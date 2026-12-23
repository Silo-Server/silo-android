package org.siloserver.silo.common.player

import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

/**
 * Logs how the first requests of each mounted stream went: when each was
 * sent, how long its response took to begin, how many bytes had been read at
 * fixed times after that, and how it ended. A device run reads from it
 * whether a slow start waited for a first byte or for the bytes after it, on
 * the regular path and through the Silo Direct gateway alike.
 *
 * It never logs a URL, a header other than `Range`, or a body: a gateway URL
 * and a signed stream URL carry a token. The host is named only as `gateway`
 * (loopback) or `remote`.
 */
internal class PlayerFetchLog(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : Interceptor {
    private class Mount(val id: Long, val at: Long) {
        val requests = AtomicInteger()
    }

    @Volatile
    private var mount: Mount? = null

    /** A stream was mounted: its first [MAX_REQUESTS] requests sent within [WINDOW_MS] are logged. */
    fun mounted(mountInstanceId: Long) {
        mount = Mount(mountInstanceId, now())
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val mount = mount
        val sent = now()
        if (mount == null || sent - mount.at > WINDOW_MS) return chain.proceed(request)
        val n = mount.requests.incrementAndGet()
        if (n > MAX_REQUESTS) return chain.proceed(request)
        val name = "fetch mount=${mount.id} n=$n"
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            log("$name failed after ${now() - sent} ms: ${e::class.simpleName}")
            throw e
        }
        val began = now()
        val host = if (isLoopbackMediaUrl(request.url.toString())) "gateway" else "remote"
        log(
            "$name $host sent=+${sent - mount.at}ms range=${request.header("Range") ?: "none"} " +
                "status=${response.code} first_byte_ms=${began - sent} protocol=${response.protocol}",
        )
        val body = response.body ?: return response
        return response.newBuilder().body(Measured(body, name, began)).build()
    }

    /** Counts what the player reads of [delegate]; logs the counts at [MARKS_MS] once, and the total at the close. */
    private inner class Measured(
        private val delegate: ResponseBody,
        private val name: String,
        private val began: Long,
    ) : ResponseBody() {
        private val lock = Any()
        private var bytes = 0L
        private val atMark = LongArray(MARKS_MS.size) { UNSET }
        private var marksLogged = false
        private var closed = false

        private val source: BufferedSource = object : ForwardingSource(delegate.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val read = super.read(sink, byteCount)
                synchronized(lock) {
                    mark()
                    if (read > 0) bytes += read
                }
                return read
            }

            override fun close() {
                synchronized(lock) {
                    if (!closed) {
                        closed = true
                        mark()
                        logMarks()
                        log("$name ended bytes=$bytes ms=${now() - began}")
                    }
                }
                super.close()
            }
        }.buffer()

        /** Records the bytes read so far for every mark the clock has passed. */
        private fun mark() {
            val elapsed = now() - began
            for (i in MARKS_MS.indices) {
                if (atMark[i] == UNSET && elapsed >= MARKS_MS[i]) atMark[i] = bytes
            }
            if (atMark.last() != UNSET) logMarks()
        }

        private fun logMarks() {
            if (marksLogged) return
            marksLogged = true
            val counts = MARKS_MS.indices.filter { atMark[it] != UNSET }
                .joinToString(" ") { "at_${MARKS_MS[it]}ms=${atMark[it]}" }
            if (counts.isNotEmpty()) log("$name read $counts")
        }

        override fun contentType(): MediaType? = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        override fun source(): BufferedSource = source
    }

    companion object {
        const val TAG = "PlayerFetch"

        /** A start's opening reads: the container's header, its index, and the first media ranges. */
        const val MAX_REQUESTS = 16
        const val WINDOW_MS = 20_000L
        private val MARKS_MS = longArrayOf(250, 500, 1_000, 2_000)
        private const val UNSET = -1L
    }
}

/** The process's one fetch log: the player's transport reports to it, and each mount starts its window. */
internal val playerFetchLog = PlayerFetchLog()
