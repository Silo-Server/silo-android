package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Media3's own MP4 extractor is the reference: only the requests may differ. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class EarlyStartMp4Test {
    @Test
    fun aFilmWithItsIndexFirstPlaysAsMedia3ReadsIt() = comparePlayback(film())

    @Test
    fun aFilmWithItsIndexLastPlaysAsMedia3ReadsIt() = comparePlayback(film(indexFirst = false))

    @Test
    fun anEditMovesTheStartOfATrack() =
        comparePlayback(film(pictureEdits = listOf(LENGTH_MS to 120L), soundEdits = listOf(700L to -1L, LENGTH_MS to 0L)))

    /** Such a film is cut at one time instead of at one place, so its tracks take turns at other places. */
    @Test
    fun tracksThatLieApartAreReadBackAndForth() = comparePlayback(film(secondsTogether = 40), inOrder = false)

    @Test
    fun aPictureCanBeShownLongAfterItIsDecoded() = comparePlayback(film(drift = 50))

    /** Media3 goes back for them each time it is 10 MB ahead. */
    @Test
    fun subtitlesStoredAfterTheFilmComeNoLater() {
        val film = film(largePictures = 3_000, subtitlesApart = true)
        val (media3, early) = listOf(false, true).map { player(film, it).apply { start(); readPictures(3_000) } }
        assertTrue(subtitleDelayUs(early) <= subtitleDelayUs(media3), "${subtitleDelayUs(early)} us late")
        media3.readToEnd()
        early.readToEnd()
        assertEquals(byTrack(media3.events), byTrack(early.events))
    }

    /** By how much the pictures were ahead of the next subtitle at most. */
    private fun subtitleDelayUs(player: EarlyStartPlayer): Long {
        var pictureUs = 0L
        var nextSubtitleUs = 0L
        return player.events.maxOf { event ->
            val timeUs = event.split(' ')[1].toLongOrNull() ?: return@maxOf 0
            if (event.startsWith("$PICTURES ")) pictureUs = maxOf(pictureUs, timeUs)
            if (event.startsWith("$SUBTITLES ")) nextSubtitleUs = timeUs + SUBTITLE_SECONDS * 1_000_000
            pictureUs - nextSubtitleUs
        }
    }

    /** Media3 reads on through so little media and into the index, without asking for its place. */
    @Test
    fun aShortClipIsLeftToMedia3() = comparePlayback(film(indexFirst = false, seconds = 20))

    @Test
    fun aFilmIsOpenedOnceMoreForItsStartAndOnceForASeek() {
        val film = film()
        val early = player(film).apply { start() }
        assertEquals(2, early.opens.size, "the index, then the media after it")
        early.opens.clear()
        early.seek(1_234_567_000)
        assertEquals(1, early.opens.size)
        assertTrue(early.partOpens.all { it.length < film.size / 4 }, "the index is read in parts")
    }

    @Test
    fun aFilmWhoseIndexCannotBeReadInPartsIsLeftToMedia3() {
        val cutTogether = film(pictureEdits = listOf(400_000L to 0L, 400_000L to 1_000_000L))
        assertEquals(startOf(player(cutTogether, early = false)), startOf(player(cutTogether)))
        for (film in listOf(film(), film(indexFirst = false), film(indexFirst = false, seconds = 1_200))) {
            val refused = player(film, beforePart = { throw IOException("refused") })
            assertEquals(startOf(player(film, early = false)), startOf(refused))
        }
    }

    @Test
    fun aSeekThatFailsWorksWhenTheLoaderRetries() {
        val film = film()
        val failures = AtomicInteger(0)
        val expected = player(film, early = false).apply { start() }.seek(1_234_567_000)
        val early = player(film, beforePart = { if (failures.getAndDecrement() > 0) throw IOException("dropped") }).apply { start() }
        early.awaitIndex()
        failures.set(100)
        assertFailsWith<IOException> { early.seek(1_234_567_000) }
        failures.set(0)
        assertEquals(expected, early.resumeAfterError())
    }

    @Test
    fun aSeekCanInterruptTheOneBefore() {
        val film = film()
        val expected = player(film, early = false).apply { start() }.seek(1_235_000_000)
        val early = player(film).apply { start() }
        early.awaitIndex()
        early.seekMap!!.getSeekPoints(1_234_567_000)
        // With all it needs there, the interruption comes while the index made for the first one is read.
        Thread.sleep(100)
        Thread.currentThread().interrupt()
        assertFailsWith<InterruptedIOException> { early.seek(1_234_567_000) }
        assertEquals(byTrack(expected), byTrack(early.seek(1_235_000_000)))
    }

    private fun comparePlayback(film: ByteArray, inOrder: Boolean = true) {
        val media3 = player(film, early = false)
        val early = player(film)
        val expected = startOf(media3)
        val actual = startOf(early)
        if (inOrder) assertEquals(expected, actual) else assertEquals(byTrack(expected), byTrack(actual))
        assertEquals(media3.seekMap!!.durationUs, early.seekMap!!.durationUs)
        // The first two of these are asked for while the rest of the index is still on its way.
        for (timeUs in listOf(1_234_567_000, 3_000_000, 0, 119_999, 120_000, 29_990_000, 777_777_777, LENGTH_MS * 1_000 - 1, LENGTH_MS * 1_000 + 5_000_000)) {
            assertEquals(byTrack(media3.seek(timeUs)), byTrack(early.seek(timeUs)), "after a seek to $timeUs")
        }
        media3.seek(LENGTH_MS * 1_000 - 100_000_000)
        early.seek(LENGTH_MS * 1_000 - 100_000_000)
        media3.readToEnd()
        early.readToEnd()
        assertEquals(byTrack(media3.events), byTrack(early.events), "up to the end")
    }

    /** More than one stretch, so that going on to the next one is part of it. */
    private fun startOf(player: EarlyStartPlayer): List<String> = player.apply {
        start()
        readPictures(4_000)
    }.events.toList()

    /** Seeking does not settle which track goes first where two have a sample at the same place. */
    private fun byTrack(events: List<String>) = events.groupBy { it.substringBefore(' ') }

    private fun player(film: ByteArray, early: Boolean = true, beforePart: () -> Unit = {}) =
        EarlyStartPlayer(film, { Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED) }, early, beforePart = beforePart)

    /** Forty minutes of pictures and two sound tracks, whose samples have next to nothing in them. The index has over 3 MB. */
    private fun film(
        indexFirst: Boolean = true,
        pictureEdits: List<Pair<Long, Long>> = emptyList(),
        soundEdits: List<Pair<Long, Long>> = emptyList(),
        secondsTogether: Int = 1,
        drift: Int = 0,
        seconds: Int = LENGTH_MS.toInt() / 1_000,
        largePictures: Int = 0,
        subtitlesApart: Boolean = false,
    ): ByteArray {
        val random = Random(1)
        val pictureCount = PICTURES_PER_SECOND * seconds
        val soundCount = SOUNDS_PER_SECOND * seconds
        // P b b: a picture the two after it refer to is shown after them. One in 99 can be started from.
        val pictures = TrackData(
            type = "vide", timescale = 25, durations = IntArray(pictureCount) { 1 }, perChunk = { 1 },
            sizes = IntArray(pictureCount) { (if (it < largePictures) 8_000 else 5) + it % 7 },
            shifts = IntArray(pictureCount) { (if (it % 3 == 0) 3 else 0) + if (drift > 0) it / 3 * 3 / drift else 0 },
            keys = (0 until pictureCount step 99).toList(), edits = pictureEdits,
        )
        val sounds = List(2) {
            TrackData(
                type = "soun", timescale = 8_000, durations = IntArray(soundCount) { 159 + it % 3 }, perChunk = { 2 + it / 50 % 2 },
                sizes = IntArray(soundCount) { 1 + it % 5 }, shifts = null, keys = null, edits = soundEdits,
            )
        }
        val media = ByteArrayOutputStream()
        for (second in 0 until seconds + 1 step secondsTogether) {
            for (track in listOf(pictures) + sounds) track.addMedia(media, random, untilSecond = second + secondsTogether)
        }
        val subtitles = TrackData(
            type = "text", timescale = 1, durations = IntArray(seconds / SUBTITLE_SECONDS) { SUBTITLE_SECONDS }, perChunk = { 1 },
            sizes = IntArray(seconds / SUBTITLE_SECONDS) { 20 }, shifts = null, keys = null, edits = emptyList(),
        )
        if (subtitlesApart) subtitles.addMedia(media, random, untilSecond = seconds)
        val tracks = listOf(pictures) + sounds + if (subtitlesApart) listOf(subtitles) else emptyList()
        // The place of the media depends on the size of the index, which does not depend on what is in it.
        fun index(from: Long) = box("moov", movieHeader(), *tracks.mapIndexed { index, track -> track.write(index + 1, from) }.toTypedArray())
        val type = box("ftyp", "isom".toByteArray(), int(0), "isom".toByteArray())
        val head = type.size + 8L
        val data = box("mdat", media.toByteArray())
        return if (indexFirst) type + index(head + index(0).size) + data else type + data + index(head)
    }

    private class TrackData(
        val type: String,
        val timescale: Int,
        val durations: IntArray,
        val perChunk: (chunk: Int) -> Int,
        val sizes: IntArray,
        val shifts: IntArray?,
        val keys: List<Int>?,
        val edits: List<Pair<Long, Long>>,
    ) {
        private val chunks = mutableListOf<Long>()
        private var sample = 0
        private var time = 0L

        fun addMedia(media: ByteArrayOutputStream, random: Random, untilSecond: Int) {
            while (sample < sizes.size && time < untilSecond.toLong() * timescale) {
                chunks += media.size().toLong()
                repeat(minOf(perChunk(chunks.size - 1), sizes.size - sample)) {
                    media.write(random.nextBytes(sizes[sample]))
                    time += durations[sample++]
                }
            }
        }

        fun write(id: Int, from: Long): ByteArray {
            val table = box(
                "stbl",
                box("stsd", int(0), int(1), sample()),
                table("stts", durations.size) { int(1); int(durations[it]) },
                shifts?.let { table("ctts", it.size) { n -> int(1); int(it[n]) } } ?: byteArrayOf(),
                keys?.let { table("stss", it.size) { n -> int(it[n] + 1) } } ?: byteArrayOf(),
                table("stsc", chunks.size) { int(it + 1); int(perChunk(it)); int(1) },
                box("stsz", int(0), int(0), int(sizes.size), ints(sizes)),
                table("co64", chunks.size) { long(from + chunks[it]) },
            )
            val media = box(
                "mdia",
                box("mdhd", int(0), int(0), int(0), int(timescale), int(durations.sum()), int(0x55C40000)),
                box("hdlr", int(0), int(0), type.toByteArray(), ByteArray(13)),
                box("minf", table),
            )
            val edit = if (edits.isEmpty()) byteArrayOf() else {
                box("edts", table("elst", edits.size) { int(edits[it].first.toInt()); int(edits[it].second.let { ms -> if (ms < 0) -1 else (ms * timescale / 1_000).toInt() }); int(1 shl 16) })
            }
            return box("trak", box("tkhd", int(7), int(0), int(0), int(id), int(0), int(LENGTH_MS.toInt()), ByteArray(60)), edit, media)
        }

        private fun sample() = when (type) {
            "vide" -> picture()
            "soun" -> sound()
            else -> box("tx3g", ByteArray(6) + short(1) + ByteArray(30))
        }

        private fun picture() = box("s263", ByteArray(6) + short(1) + ByteArray(16) + short(320) + short(240) + ByteArray(50), box("d263", ByteArray(7)))
        private fun sound() = box("samr", ByteArray(6) + short(1) + ByteArray(8) + short(1) + short(16) + int(0) + int(8_000 shl 16))
    }

    private companion object {
        const val LENGTH_MS = 2_400_000L
        const val PICTURES_PER_SECOND = 25
        const val SOUNDS_PER_SECOND = 50
        const val SUBTITLE_SECONDS = 2

        /** What these tracks are called, with two sound tracks between them. */
        const val PICTURES = 0
        const val SUBTITLES = 3

        fun movieHeader() = box("mvhd", int(0), int(0), int(0), int(1_000), int(LENGTH_MS.toInt()), ByteArray(76), int(4))

        fun box(type: String, vararg content: ByteArray): ByteArray = written {
            writeInt(8 + content.sumOf { it.size })
            writeBytes(type)
            content.forEach(::write)
        }

        fun table(type: String, count: Int, entry: DataOutputStream.(Int) -> Unit) = box(
            type, int(0), int(count),
            written { repeat(count) { entry(it) } },
        )

        fun DataOutputStream.int(value: Int) = writeInt(value)
        fun DataOutputStream.long(value: Long) = writeLong(value)
        fun int(value: Int) = written { writeInt(value) }
        fun ints(values: IntArray) = written { values.forEach(::writeInt) }
        fun short(value: Int) = written { writeShort(value) }
        fun written(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
    }
}
