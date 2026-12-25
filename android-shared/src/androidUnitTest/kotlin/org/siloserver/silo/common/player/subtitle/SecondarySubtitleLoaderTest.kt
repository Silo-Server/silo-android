package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.model.playback.PlayerSubtitleInfo

@RunWith(RobolectricTestRunner::class)
class SecondarySubtitleLoaderTest {
    @Test
    fun `an ASS track keeps its text and leaves out drawn shapes`() {
        val header = "[Script Info]\nScriptType: v4.00+\n\n[Events]\n" +
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
        val published = load(
            MimeTypes.TEXT_SSA,
            listOf(
                header + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,{\\i1}First{\\i0}\nDialogue: 0,0:00:01.00,",
                "0:00:02.00,Sign,,0,0,0,,{\\p1}m 0 0 l 100 0 100 100{\\p0}\n",
                "Dialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,{\\p1}m 0 0 l 20 0 20 20{\\p0}Second",
            ),
        )

        assertEquals(listOf("First"), published.first().textAt(1.5))
        assertEquals(listOf("First"), published.last().textAt(1.5))
        assertEquals(listOf("Second"), published.last().textAt(3.5))
    }

    @Test
    fun `a track that broke off is read again without going back to fewer lines`() {
        val whole = "WEBVTT\n\n00:01.000 --> 00:02.000\nOne\n\n00:03.000 --> 00:04.000\nTwo\n\n"
        val attempts = ArrayDeque(
            listOf(listOf(whole.substringBefore("00:03"), null), listOf(whole.take(10), null), whole.chunked(20)),
        )
        val published = mutableListOf<ClockedCueTrack>()
        // Skips the waits between the attempts.
        runTest { loader(MimeTypes.TEXT_VTT) { attempts.removeFirst() }.load(::row, published::add) }

        assertEquals(listOf(listOf("One"), listOf("One")), published.map { it.textAt(1.5) })
        assertEquals(listOf("Two"), published.last().textAt(3.5))
    }

    private fun load(mimeType: String, chunks: List<String>): List<ClockedCueTrack> {
        val published = mutableListOf<ClockedCueTrack>()
        runBlocking { loader(mimeType) { chunks }.load(::row, published::add) }
        return published
    }

    /** Serves each attempt's chunks in one read apiece; a null chunk drops the connection. */
    private fun loader(mimeType: String, attempt: () -> List<String?>) = SecondarySubtitleLoader(
        dataSourceFactory = { ChunkDataSource(ArrayDeque(attempt())) },
        source = { SecondarySubtitleLoader.Source("https://silo.test/subtitles/1", mimeType) },
    )

    private fun row() = PlayerSubtitleInfo(index = 1, url = "/subtitles/1")

    private fun ClockedCueTrack.textAt(seconds: Double): List<String> =
        cuesAt((seconds * 1_000_000).toLong()).map { it.text.toString() }

    private class ChunkDataSource(private val chunks: ArrayDeque<String?>) : BaseDataSource(false) {
        private var uri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (chunks.isEmpty()) return C.RESULT_END_OF_INPUT
            val bytes = (chunks.removeFirst() ?: throw SocketException("Connection reset")).encodeToByteArray()
            bytes.copyInto(buffer, offset)
            return bytes.size
        }

        override fun getUri(): Uri? = uri

        override fun close() = Unit
    }
}
