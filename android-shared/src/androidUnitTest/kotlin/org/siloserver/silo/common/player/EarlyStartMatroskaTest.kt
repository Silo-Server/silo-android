package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Media3's own Matroska extractor is the reference: only the requests may differ. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class EarlyStartMatroskaTest {
    @Test
    fun aFilmPlaysFromItsFirstRequestExactlyAsMedia3ReadsIt() {
        val film = film()
        val media3 = Player(film, early = false).apply { readToEnd() }
        val early = Player(film).apply { readToEnd() }
        assertEquals(media3.events, early.events)
        assertEquals(media3.seekMap!!.durationUs, early.seekMap!!.durationUs)
        assertEquals(3, media3.opens.size, "Media3 now starts without the index itself")
        assertEquals(listOf(0L), early.opens)
    }

    @Test
    fun everySeekLandsWhereMedia3Lands() {
        val film = film()
        val media3 = Player(film, early = false).apply { start() }
        val early = Player(film).apply { start() }
        early.awaitIndex()
        for (timeUs in listOf(0L, 1L, 1_999_999L, 2_000_000L, 13_370_000L, 38_000_000L, 39_999_999L, 90_000_000L)) {
            assertEquals(media3.seekMap!!.getSeekPoints(timeUs), early.seekMap!!.getSeekPoints(timeUs))
            assertEquals(media3.seek(timeUs), early.seek(timeUs), "after a seek to $timeUs")
        }
    }

    @Test
    fun aSeekBeforeTheIndexIsInWaitsForItAndOpensOnce() {
        val film = film()
        val expected = Player(film, early = false).apply { start() }.seek(13_370_000)
        val early = Player(film, beforeIndex = untilTheLoaderWaits())
        early.start()
        early.opens.clear()
        assertEquals(expected, early.seek(13_370_000))
        assertEquals(1, early.opens.size)
    }

    @Test
    fun aSeekWaitsOnlyForThePartOfTheIndexThatSaysWhereItGoes() {
        val film = film()
        val media3 = Player(film, early = false).apply { start() }
        val rest = CountDownLatch(1)
        val early = Player(film, server = Server(), beforePartRead = { if (it > film.size - 700) rest.await() }).apply { start() }
        assertEquals(media3.seek(6_500_000), early.seek(6_500_000))
        assertEquals(POSITION_AWAITING_INDEX, early.seekMap!!.getSeekPoints(38_000_000).first.position)
        rest.countDown()
        assertEquals(media3.seek(38_000_000), early.seek(38_000_000))
    }

    @Test
    fun theIndexOfARemoteFilmComesWithTheRequestThatOpensIt() {
        val film = film()
        val expected = Player(film, early = false).apply { start() }.seek(13_370_000)
        // A server that ignores such a request, or a film replaced in between, costs one more request.
        for ((server, requests) in mapOf(Server() to 1, Server(knowsSuffixes = false) to 2, Server(tailTag = "\"old\"") to 2)) {
            val early = Player(film, server = server).apply { start() }
            assertEquals(expected, early.seek(13_370_000))
            assertEquals(listOf(0L), early.opens.take(1))
            assertEquals(requests, early.partOpens.size)
            assertEquals("bytes=-131072", early.partOpens[0].httpRequestHeaders["Range"])
        }
    }

    @Test
    fun aFailedIndexIsReadAgainWhenTheLoaderRetries() {
        val film = film()
        var failures = 1
        val early = Player(film, beforeIndex = { if (failures-- > 0) throw IOException("dropped") }).apply { start() }
        early.awaitIndexAttempt()
        val expected = Player(film, early = false).apply { start() }.seek(20_000_000)
        assertEquals(expected, early.seek(20_000_000))
        failures = 1
        val untilTheLoaderWaits = untilTheLoaderWaits()
        val second = Player(film, beforeIndex = {
            if (failures-- > 0) {
                untilTheLoaderWaits()
                throw IOException("dropped")
            }
        }).apply { start() }
        assertFailsWith<IOException> { second.seek(20_000_000) }
        assertEquals(expected, second.resumeAfterError())
    }

    @Test
    fun anIndexWithoutThePictureTrackLeavesTheFilmUnseekable() {
        val early = Player(film(cueTrack = AUDIO)).apply { start() }
        early.awaitIndex()
        early.readToEnd()
        assertFalse(early.seekMap!!.isSeekable)
        // Sought before that is known, a film on the device reads on from its start, and a remote one gives up.
        val local = Player(film(cueTrack = AUDIO), beforeIndex = untilTheLoaderWaits()).apply { start() }
        local.seek(13_370_000)
        assertEquals(0L, local.opens.last())
        val remote = Player(film(cueTrack = AUDIO), server = Server(), beforeIndex = untilTheLoaderWaits()).apply { start() }
        assertFailsWith<ParserException> { remote.seek(13_370_000) }
        val cutShort = film().let { it.copyOf(it.size - 400) }
        val truncated = Player(cutShort, lengthSeen = cutShort.size).apply { start() }
        assertTrue(truncated.pictures > 0)
    }

    @Test
    fun filesMedia3StartsAtOnceAreLeftToIt() {
        for (film in listOf(film(index = Index.FIRST), film(index = Index.NONE), film(durationMs = null))) {
            val media3 = Player(film, early = false).apply { readToEnd() }
            val early = Player(film).apply { readToEnd() }
            assertEquals(media3.events, early.events)
            assertEquals(media3.seekMap!!.isSeekable, early.seekMap!!.isSeekable)
            assertEquals(media3.seekMap!!.getSeekPoints(5_000_000), early.seekMap!!.getSeekPoints(5_000_000))
        }
    }

    /** The test's own thread is the loader. */
    private fun untilTheLoaderWaits(): () -> Unit {
        val loader = Thread.currentThread()
        return { while (loader.state != Thread.State.WAITING) Thread.sleep(1) }
    }

    private fun Player(
        film: ByteArray,
        early: Boolean = true,
        lengthSeen: Int = film.size,
        server: Server? = null,
        beforePartRead: (position: Int) -> Unit = {},
        beforeIndex: () -> Unit = {},
    ) = EarlyStartPlayer(film, { MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, 0) }, early, lengthSeen, server, beforeIndex, beforePartRead)

    private enum class Index { FIRST, LAST, NONE }

    /** Forty seconds of a picture, a sound and a subtitle track, with a cluster every two seconds. */
    private fun film(index: Index = Index.LAST, durationMs: Int? = 40_000, cueTrack: Int = PICTURE): ByteArray {
        val random = Random(1)
        val info = element(0x1549A966, element(0x2AD7B1, uint(500_000)) + (durationMs?.let { element(0x4489, float(it * 2f)) } ?: byteArrayOf()))
        val tracks = element(
            0x1654AE6B,
            track(3, 0x11, "S_TEXT/UTF8", byteArrayOf()) +
                track(PICTURE, 1, "V_VP9", element(0xE0, element(0xB0, uint(1920)) + element(0xBA, uint(1080)))) +
                track(AUDIO, 2, "A_AC3", element(0xE1, element(0xB5, float(48_000f)) + element(0x9F, uint(6)))),
        )
        val clusters = (0 until 20).map { n ->
            val blocks = (0 until 10).map { block ->
                val key = if (block == 0) 0x80 else 0
                element(0xA3, byteArrayOf((0x80 or PICTURE).toByte()) + short(block * 400) + key.toByte() + random.nextBytes(3_000)) +
                    element(0xA3, byteArrayOf((0x80 or AUDIO).toByte()) + short(block * 400) + 0x80.toByte() + random.nextBytes(300))
            }
            element(0x1F43B675, element(0xE7, uint(n * 4_000L)) + blocks.reduce(ByteArray::plus))
        }
        fun cues(firstCluster: Int): ByteArray {
            var position = firstCluster
            val points = clusters.mapIndexed { n, cluster ->
                val at = element(0xF7, uint(cueTrack.toLong())) + element(0xF1, uint(position.toLong())) + element(0xF0, uint(10))
                val subtitle = element(0xF7, uint(3)) + element(0xF1, uint(position.toLong()))
                position += cluster.size
                element(0xBB, element(0xB3, uint(n * 4_000L)) + element(0xB7, subtitle) + element(0xB7, at))
            }
            return element(0x1C53BB6B, element(0xEC, ByteArray(200)) + points.reduce(ByteArray::plus))
        }
        fun seekHead(cues: Int) = element(0x114D9B74, element(0x4DBB, element(0x53AB, bytes(0x1C53BB6B)) + element(0x53AC, uint(cues.toLong()))))
        val head = (if (index == Index.NONE) 0 else seekHead(0).size) + info.size + tracks.size
        val media = clusters.reduce(ByteArray::plus)
        val body = when (index) {
            Index.NONE -> info + tracks + media
            // Some muxers leave room before the index.
            Index.LAST -> seekHead(head + media.size) + info + tracks + media + element(0xEC, ByteArray(60)) + cues(head)
            Index.FIRST -> seekHead(head) + info + tracks + cues(head + cues(0).size) + media
        }
        return element(0x1A45DFA3, element(0x4282, "matroska".toByteArray())) + element(0x18538067, body)
    }

    private fun track(number: Int, type: Int, codec: String, more: ByteArray) = element(
        0xAE, element(0xD7, uint(number.toLong())) + element(0x73C5, uint(number.toLong())) + element(0x83, uint(type.toLong())) +
            element(0x86, codec.toByteArray()) + more,
    )

    private fun element(id: Long, content: ByteArray) = bytes(id) + uint(content.size.toLong() or (1L shl 56)) + content
    private fun bytes(id: Long) = uint(id).dropWhile { it == 0.toByte() }.toByteArray()
    private fun uint(value: Long) = ByteArray(8) { (value ushr (56 - 8 * it)).toByte() }
    private fun short(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
    private fun float(value: Float) = uint(value.toRawBits().toLong() and 0xFFFFFFFFL).copyOfRange(4, 8)

    private companion object {
        const val PICTURE = 7
        const val AUDIO = 2
    }
}
