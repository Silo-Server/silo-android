package org.siloserver.silo.common.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec

/** At least the 8 KiB segment OkHttp hands over at a time, and small beside a player's buffer. */
private const val SMALL_READ_BUFFER_BYTES = 32 * 1024

/**
 * Answers an extractor's small reads from memory.
 *
 * Media3 keeps no read buffer of its own: its Matroska extractor asks for each field of the seek
 * index with separate reads of one to eight bytes, and each went through every layer below this
 * one, transfer listeners and their locks included. A remux with dozens of picture subtitle tracks
 * has an index of several MB, which kept a Shield busy past the startup stall limit (#1139).
 *
 * Reads as large as the buffer go straight through, so sample data is not copied twice. A read
 * never waits for more than the layers below have ready. Bytes held here when a load fails are
 * dropped with it; Media3 resumes from the byte its extractor reached.
 */
@UnstableApi
internal class SmallReadDataSource(private val upstream: DataSource) : DataSource by upstream {
    private val buffer = ByteArray(SMALL_READ_BUFFER_BYTES)
    private var position = 0
    private var limit = 0

    override fun open(dataSpec: DataSpec): Long {
        position = 0
        limit = 0
        return upstream.open(dataSpec)
    }

    // `by` does not forward Java default methods; Media3 chooses extractors by these.
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position == limit) {
            if (length >= buffer.size) return upstream.read(target, offset, length)
            val count = upstream.read(buffer, 0, buffer.size)
            if (count <= 0) return count
            position = 0
            limit = count
        }
        val count = minOf(length, limit - position)
        System.arraycopy(buffer, position, target, offset, count)
        position += count
        return count
    }

    override fun close() {
        position = 0
        limit = 0
        upstream.close()
    }
}
