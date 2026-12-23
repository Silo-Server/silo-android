@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Reads parts of a film beside the request the player has open for it, so that request can carry on. */
internal class FilmParts(private val sources: DataSource.Factory, private val uri: Uri) {
    /** The film's `ETag`, once the player's request has one: parts of a file that has changed since are refused. */
    @Volatile var entityTag: String? = null

    /** Whether all of the film is soon read. */
    val isLocal get() = uri.isLocalMediaUri()

    private val threads = lazy {
        // Work can wait for other work here, so it must never queue for a thread.
        ThreadPoolExecutor(0, Int.MAX_VALUE, IDLE_SECONDS, TimeUnit.SECONDS, SynchronousQueue()) { work ->
            Thread(work, "Silo:FilmParts").apply { isDaemon = true }
        }
    }
    private val requests = Semaphore(MAX_REQUESTS)
    private var tail: Future<Tail?>? = null

    /**
     * Asks for the film's last bytes at the moment the player opens it, when neither its length nor its
     * layout is known. An index that fits in them then comes in along with the film. A server that
     * does not know such a request costs nothing but the try.
     */
    fun loadTail() {
        val opened = CompletableFuture<Tail?>()
        tail = opened
        submit {
            val spec = DataSpec.Builder().setUri(uri).setHttpRequestHeaders(mapOf("Range" to "bytes=-$TAIL_BYTES")).build()
            try {
                read(spec) { source ->
                    val start = source.responseHeaders.headerValue("Content-Range")
                        ?.let(tailStart::matchEntire)?.groupValues?.get(1)?.toLongOrNull() ?: return@read
                    val tail = Tail(start, source.responseHeaders.headerValue("ETag"))
                    opened.complete(tail)
                    tail.fill(source)
                }
            } finally {
                opened.complete(null)
            }
        }
    }

    /** Starts reading [length] bytes at [position], or to the end when it is [C.LENGTH_UNSET]. */
    fun <T> load(position: Long, length: Long, read: (DataReader) -> T): Future<T> = submit { read(position, length, read) }

    /** Reads [length] bytes at [position] on this thread, which must be one of [submit]'s. */
    fun bytes(position: Long, length: Int): ByteArray = read(position, length.toLong()) { it.readFully(length) }

    fun <T> submit(work: () -> T): Future<T> = threads.value.submit(Callable(work))

    fun <T> read(position: Long, length: Long, read: (DataReader) -> T): T {
        val held = runCatching { tail?.await() }.getOrNull()
        if (held != null && position >= held.start && held.isOf(entityTag)) return read(held.reader(position))
        val spec = DataSpec.Builder().setUri(uri).setPosition(position).setLength(length)
        if (length >= LONG_PART_BYTES) spec.setCustomData(OwnConnection)
        return read(spec.build()) { source ->
            if (!sameEntity(source.responseHeaders.headerValue("ETag"), entityTag)) throw EntityChangedException()
            read(source)
        }
    }

    fun release() {
        if (threads.isInitialized()) threads.value.shutdownNow()
    }

    private fun <T> read(spec: DataSpec, use: (DataSource) -> T): T {
        requests.acquire()
        val source = sources.createDataSource()
        try {
            source.open(spec)
            return use(source)
        } finally {
            runCatching { source.close() }
            requests.release()
        }
    }

    /** The end of the film, which can be read while it comes in. */
    private class Tail(val start: Long, private val entityTag: String?) {
        private val bytes = ByteArray(TAIL_BYTES)
        private val lock = Object()
        private var size = 0
        private var isWhole = false
        private var hasFailed = false

        fun isOf(film: String?) = sameEntity(entityTag, film) && synchronized(lock) { !hasFailed }

        fun fill(source: DataReader) {
            var ended = false
            try {
                while (size < bytes.size) {
                    val count = source.read(bytes, size, bytes.size - size)
                    if (count == C.RESULT_END_OF_INPUT) break
                    synchronized(lock) {
                        size += count
                        lock.notifyAll()
                    }
                }
                ended = true
            } finally {
                synchronized(lock) {
                    isWhole = ended
                    hasFailed = !ended
                    lock.notifyAll()
                }
            }
        }

        fun reader(position: Long): DataReader {
            var next = (position - start).toInt()
            return DataReader { buffer, offset, length ->
                val held = synchronized(lock) {
                    lock.waitUntil { next < size || isWhole || hasFailed }
                    size - next
                }
                if (held <= 0) return@DataReader if (isWhole) C.RESULT_END_OF_INPUT else throw EOFException("The end of the film was cut off")
                minOf(length, held).also {
                    bytes.copyInto(buffer, offset, next, next + it)
                    next += it
                }
            }
        }
    }

    companion object {
        private const val MAX_REQUESTS = 12

        /** Over HTTP/2, the parts share a connection, and short ones would wait behind one of these. */
        private const val LONG_PART_BYTES = 64 * 1024
        private const val IDLE_SECONDS = 5L

        /** A two hour film's index is near 100 KB, and what may follow it, such as tags, a few more. */
        private const val TAIL_BYTES = 128 * 1024
        private val tailStart = Regex("bytes ([0-9]+)-[0-9]+/[0-9]+")

        private fun sameEntity(received: String?, film: String?) = received == null || film == null || received == film

        /** Whether [uri] can be read from any position: a server that ignores ranges would send it whole. */
        fun available(uri: Uri, headers: Map<String, List<String>>): Boolean =
            uri.isLocalMediaUri() || headers.headerValue("Content-Range") != null ||
                headers.headerValue("Accept-Ranges").equals("bytes", ignoreCase = true)
    }
}

/** A part that is asked for again when it is needed after a failure, so that the loader's retries work. */
internal class FilmPart<T : Any>(private val load: () -> Future<T>) {
    @Volatile private var loading = load()

    /** The part if it is in, without waiting. */
    fun loaded(): T? = loading.loaded()

    fun await(): T {
        if (loading.isDone && loaded() == null) loading = load()
        return loading.await()
    }
}

internal fun DataReader.readFully(size: Int): ByteArray =
    readUpTo(size).also { if (it.size < size) throw EOFException("A part of the film ended early") }

private fun DataReader.readUpTo(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var size = 0
    while (size < limit) {
        val count = read(bytes, size, limit - size)
        if (count == C.RESULT_END_OF_INPUT) break
        size += count
    }
    return if (size == limit) bytes else bytes.copyOf(size)
}

internal fun <T : Any> Future<T>.loaded(): T? = if (isDone) runCatching(::get).getOrNull() else null

/** The part's result on a loader thread, with failures and cancellation as the loader expects them. */
internal fun <T> Future<T>.await(): T = try {
    get()
} catch (error: ExecutionException) {
    throw error.cause as? IOException ?: IOException(error.cause)
} catch (_: InterruptedException) {
    throw waitInterrupted()
}

/** Waits on a loader thread, which holds this lock, until what others do under it makes it [isDone]. */
internal inline fun Object.waitUntil(isDone: () -> Boolean) = try {
    while (!isDone()) wait()
} catch (_: InterruptedException) {
    throw waitInterrupted()
}

internal fun waitInterrupted(): IOException {
    Thread.currentThread().interrupt()
    return InterruptedIOException("Waiting for a part of the film was interrupted")
}

internal class ByteArrayDataReader(private val bytes: ByteArray, private var position: Int = 0) : DataReader {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position == bytes.size) return C.RESULT_END_OF_INPUT
        val count = minOf(length, bytes.size - position)
        bytes.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }
}
