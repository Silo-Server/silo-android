package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReplayableSubtitleDataSourceTest {
    @Test
    fun `cached sidecar honors a ranged extractor reopen`() {
        val upstream = RecordingDataSourceFactory("0123456789".encodeToByteArray())
        val factory = ReplayableSubtitleDataSourceFactory(upstream)
        val uri = Uri.parse("https://example.test/subtitles/2.vtt")
        factory.createDataSource().run {
            open(DataSpec(uri))
            readAll()
            close()
        }

        val ranged = factory.createDataSource()
        val rangeSpec = DataSpec.Builder()
            .setUri(uri)
            .setPosition(4)
            .setLength(3)
            .build()
        assertEquals(3L, ranged.open(rangeSpec))
        assertContentEquals("456".encodeToByteArray(), ranged.readAll())
        ranged.close()

        assertEquals(1, upstream.openCount)
    }
}

private class RecordingDataSourceFactory(
    val payload: ByteArray,
) : DataSource.Factory {
    var openCount = 0

    override fun createDataSource(): DataSource = object : DataSource {
        private var uri: Uri? = null
        private var position = 0
        private var limit = 0

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            openCount++
            uri = dataSpec.uri
            position = dataSpec.position.toInt()
            limit = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                payload.size
            } else {
                minOf(payload.size, position + dataSpec.length.toInt())
            }
            return (limit - position).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= limit) return C.RESULT_END_OF_INPUT
            val count = minOf(length, limit - position)
            payload.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        override fun getUri(): Uri? = uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            mapOf("ETag" to listOf("\"subtitle\""))

        override fun close() {
            uri = null
        }
    }
}

private fun DataSource.readAll(): ByteArray {
    val chunks = ArrayList<Byte>()
    val buffer = ByteArray(7)
    while (true) {
        val read = read(buffer, 0, buffer.size)
        if (read == C.RESULT_END_OF_INPUT) break
        repeat(read) { chunks += buffer[it] }
    }
    return chunks.toByteArray()
}
