@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.container.Mp4Box
import java.nio.ByteBuffer
import java.util.concurrent.Future

/**
 * A stretch of an MP4 film with an [index] of its own: a complete `moov`, for as many samples of each
 * track as the stretch has. Every track keeps the film's times and places in it.
 */
internal class Mp4Stretch(
    val index: ByteArray,
    /** The tracks in [index], in order. One that has ended is no longer there. */
    val tracks: List<Mp4Track>,
    /** The chunk of each of the film's tracks to go on from. */
    val ends: IntArray,
    /** The times that can be sought without a new stretch. */
    val seekable: LongRange,
    /** When the first of the tracks goes on after this stretch, or [Long.MAX_VALUE] at the end of the film. */
    val endUs: Long,
    /** Where the stretch starts in the film. */
    val start: Long,
    /** The place in the film to ask for the next stretch at. */
    val loadNextAt: Long,
    private val parts: List<Mp4StretchLoad.Part>,
) {
    fun reachesEnd(track: Mp4Track) = part(track).let { it.end >= it.chunkCount }

    fun bitrate(track: Mp4Track): Long = part(track).bitrate()

    /** The time of each picture to start from, and where its chunk is. */
    fun pictures(): List<Pair<Long, Long>> =
        parts.firstOrNull { it.track.info.type == C.TRACK_TYPE_VIDEO }?.pictures().orEmpty()

    /** Where the pictures and sounds to play from [timeUs] on start. */
    fun position(timeUs: Long): Long =
        parts.filter { it.isPictureOrSound }.ifEmpty { parts }.mapNotNull { it.sampleAt(timeUs)?.first }.minOrNull() ?: 0

    /** The place and size of each subtitle on screen at [timeUs] that lies before [position] in the film. */
    fun subtitlesBefore(position: Long, timeUs: Long): List<Pair<Long, Int>> =
        parts.filter { !it.isPictureOrSound }.mapNotNull { it.sampleAt(timeUs) }.filter { it.first < position }

    private fun part(track: Mp4Track) = parts.first { it.track === track }

    companion object {
        /** Where Media3 finds [index]: past any film, so that all samples lie before it. */
        const val PLACE = 1L shl 60

        /** A track with nothing in a stretch gets a sample here, which is never read: Media3 drops empty tracks. */
        const val PARKED = 1L shl 59
    }
}

/** A stretch whose part of the film's index is on its way. */
internal class Mp4StretchLoad(
    private val fileType: ByteArray,
    private val movieHeader: ByteArray,
    private val metadata: List<ByteArray>,
    private val parts: List<Part>,
) {
    /** Where the picture to start from for [timeUs] is, or null without pictures. The rest can still be on its way. */
    fun awaitPictureChunk(timeUs: Long): Long? =
        parts.firstOrNull { it.track.info.type == C.TRACK_TYPE_VIDEO }?.awaitChunkAt(timeUs)

    fun await(): Mp4Stretch {
        parts.forEach(Part::await)
        val going = parts.filter { it.to > it.from && it.to < it.chunkCount }
        val leading = going.filter(Part::isPictureOrSound).ifEmpty { going }
        // Cut at one place in the film, so that reading on into the next stretch never goes back.
        val byteEnd = leading.minOfOrNull { it.offset(it.to - 1) } ?: Long.MAX_VALUE
        parts.forEach { part -> part.end = (part.from until part.to).firstOrNull { part.offset(it) >= byteEnd } ?: part.to }
        val timeEnd = leading.minOfOrNull { it.timeUsOf(it.to - 1) } ?: Long.MAX_VALUE
        val interleaved = parts.any { it.end > it.from } && parts.none { it.liesApart(leading, timeEnd) }
        if (!interleaved) {
            // The tracks lie apart, and Media3 goes back and forth between them. Cut at one time instead.
            val cutUs = going.minOfOrNull { it.timeUsOf(it.to) } ?: Long.MAX_VALUE
            parts.forEach { it.end = it.firstChunkAt(cutUs) }
        }

        val present = parts.filter { it.from < it.chunkCount }
        val index = BoxWriter().apply {
            bytes(fileType)
            box(Mp4Box.TYPE_moov) {
                bytes(movieHeader)
                metadata.forEach(::bytes)
                present.forEach { it.write(this) }
            }
        }
        val start = present.filter { it.end > it.from }.minOf { it.offset(it.from) }
        val endUs = parts.filter { !it.hasEnded }.minOfOrNull { it.timeUsOf(it.end) } ?: Long.MAX_VALUE
        return Mp4Stretch(
            index = index.toByteArray(),
            tracks = present.map(Part::track),
            ends = IntArray(parts.size) { parts[it].end },
            seekable = parts.maxOf(Part::seekableFromUs) until endUs,
            endUs = endUs,
            start = start,
            loadNextAt = if (interleaved && byteEnd != Long.MAX_VALUE) start + (byteEnd - start) / 2 else Long.MAX_VALUE,
            parts = parts,
        )
    }

    /** Whether Media3 goes back for what follows [Part.end], instead of reading up to it. */
    private fun Part.liesApart(leading: List<Part>, timeEnd: Long): Boolean {
        if (hasEnded) return false
        val timeUs = timeUsOf(end)
        if (timeUs >= timeEnd - SPREAD_US) return false
        // Subtitles often lie a little after the pictures they belong to.
        return isPictureOrSound || end < to && offset(end) >= leading.minOf { it.offsetAt(timeUs) } + READ_AHEAD_BYTES
    }

    /** What describes the chunks of [track] in [from] until [to]; the stretch has those before [end]. */
    class Part(
        val track: Mp4Track,
        val from: Int,
        to: Int,
        private val offsets: Future<ByteArray>,
        private val sizes: Future<ByteArray>?,
        private val fixedSize: Int,
    ) {
        private val runs = track.runs

        // Settled once the tables are in, as an edit can leave out some of the end.
        var chunkCount = track.chunkCount
            private set
        var to = to
            private set
        var end = to
        private lateinit var offsetTable: ByteBuffer
        private var sizeTable: ByteBuffer? = null
        private val tableStart = runs.firstSample(from)

        private val firstSample get() = maxOf(tableStart, track.firstSample)
        private val lastSample get() = if (hasEnded) track.sampleEnd() else runs.firstSample(end)
        val hasEnded get() = end >= chunkCount
        val isPictureOrSound = track.info.type == C.TRACK_TYPE_VIDEO || track.info.type == C.TRACK_TYPE_AUDIO

        fun awaitChunkAt(timeUs: Long): Long {
            val chunk = runs.chunkOf(runs.awaitKeyAt(track, timeUs))
            offsetTable = ByteBuffer.wrap(offsets.await())
            return offset(chunk.coerceIn(from, to - 1))
        }

        fun await() {
            runs.awaitKnown(if (to == track.chunkCount) track.sampleCount else runs.firstSample(to) + 1)
            chunkCount = runs.chunkCount(track)
            to = minOf(to, chunkCount)
            end = to
            offsetTable = ByteBuffer.wrap(offsets.await())
            sizeTable = sizes?.await()?.let(ByteBuffer::wrap)
        }

        fun offset(chunk: Int): Long = track.offsetAt(offsetTable, 0, chunk - from)

        fun offsetAt(timeUs: Long): Long = offset(minOf(firstChunkAt(timeUs), to - 1))

        fun timeUsOf(chunk: Int): Long = runs.chunkTimeUs(track, chunk)

        private fun size(sample: Int) = sizeTable?.getInt((sample - tableStart) * Int.SIZE_BYTES) ?: fixedSize

        /** The place and size of the sample to start from for [timeUs], if the stretch has it. */
        fun sampleAt(timeUs: Long): Pair<Long, Int>? {
            val sample = runs.keyAt(track, timeUs)
            val chunk = runs.chunkOf(sample)
            if (chunk !in from until end) return null
            return offset(chunk) + (runs.firstSample(chunk) until sample).sumOf { size(it).toLong() } to size(sample)
        }

        fun firstChunkAt(timeUs: Long): Int = firstIndex(from, to) { timeUsOf(it) >= timeUs }

        /** Before this, a seek needs samples from before the stretch. */
        fun seekableFromUs(): Long = when {
            from <= track.firstChunk -> Long.MIN_VALUE
            end <= from -> Long.MAX_VALUE
            runs.keys != null -> keys().firstOrNull()?.let { runs.timeUs(track, it) } ?: Long.MAX_VALUE
            runs.shifts != null -> Long.MAX_VALUE
            else -> timeUsOf(from)
        }

        private fun keys(): Sequence<Int> {
            val keys = runs.keys ?: return emptySequence()
            val first = firstIndex(0, keys.count) { keys.sample(it) >= firstSample }
            val last = lastSample
            return (first until keys.count).asSequence().map(keys::sample).takeWhile { it < last }
        }

        fun pictures(): List<Pair<Long, Long>> = keys().map { runs.timeUs(track, it) to offset(runs.chunkOf(it)) }.toList()

        fun bitrate(): Long {
            if (end <= from) return 0
            val durationUs = runs.timeUs(track, lastSample) - runs.timeUs(track, firstSample)
            val bytes = (firstSample until lastSample).sumOf { size(it).toLong() }
            return if (durationUs > 0) bytes * C.BITS_PER_BYTE * C.MICROS_PER_SECOND / durationUs else 0
        }

        fun write(to: BoxWriter) = with(to) {
            val empty = end <= from
            val first = firstSample
            val count = if (empty) 1 else lastSample - first
            // An edit moves the stretch from the start of the track to its own time.
            val startTime = if (empty) -PARKED_SECONDS * track.info.timescale else track.startTime - runs.timeRuns.sumBefore(first)
            box(Mp4Box.TYPE_trak) {
                bytes(track.boxes.getValue(Mp4Box.TYPE_tkhd))
                box(Mp4Box.TYPE_edts) {
                    table(Mp4Box.TYPE_elst, version = 1) {
                        long(0)
                        long(startTime)
                        int(1 shl 16)
                        1
                    }
                }
                box(Mp4Box.TYPE_mdia) {
                    bytes(track.boxes.getValue(Mp4Box.TYPE_mdhd))
                    bytes(track.boxes.getValue(Mp4Box.TYPE_hdlr))
                    box(Mp4Box.TYPE_minf) {
                        box(Mp4Box.TYPE_stbl) {
                            bytes(track.boxes.getValue(Mp4Box.TYPE_stsd))
                            if (empty) parked() else samples(first, count)
                        }
                    }
                }
            }
        }

        private fun BoxWriter.parked() {
            table(Mp4Box.TYPE_stts) { int(1); int(1); 1 }
            table(Mp4Box.TYPE_stsc) { int(1); int(1); int(1); 1 }
            box(Mp4Box.TYPE_stsz) { int(0); int(1); int(1) }
            table(Mp4Box.TYPE_co64) { long(Mp4Stretch.PARKED); 1 }
        }

        private fun BoxWriter.samples(first: Int, count: Int) {
            runs(Mp4Box.TYPE_stts, runs.timeRuns, first, count)
            runs.shifts?.let { runs(Mp4Box.TYPE_ctts, it, first, count) }
            if (runs.keys != null) table(Mp4Box.TYPE_stss) {
                var keys = 0
                for (key in keys()) {
                    int(key - first + 1)
                    keys++
                }
                // Media3 takes an empty table to mean that every sample is one to start from.
                if (keys == 0) int(count + 1)
                maxOf(1, keys)
            }
            // An edit can start or end the track within a chunk.
            val before = first - tableStart
            val counts = runs.samplesPerChunk(from, end)
            counts[0] -= before
            counts[counts.lastIndex] -= counts.sum() - count
            table(Mp4Box.TYPE_stsc) {
                var entries = 0
                for (chunk in counts.indices) {
                    if (chunk > 0 && counts[chunk] == counts[chunk - 1]) continue
                    int(chunk + 1)
                    int(counts[chunk])
                    int(1)
                    entries++
                }
                entries
            }
            box(Mp4Box.TYPE_stsz) {
                int(0)
                int(fixedSize)
                int(count)
                sizeTable?.let { bytes(it.array(), before * Int.SIZE_BYTES, count * Int.SIZE_BYTES) }
            }
            table(Mp4Box.TYPE_co64) {
                long(offset(from) + (tableStart until first).sumOf { size(it).toLong() })
                for (chunk in from + 1 until end) long(offset(chunk))
                end - from
            }
        }

        private fun BoxWriter.runs(type: Int, runs: Runs, first: Int, count: Int) = table(type) {
            var entries = 0
            runs.forEachRun(first, first + count) { items, value ->
                int(items)
                int(value)
                entries++
            }
            entries
        }
    }

    private companion object {
        /** Tracks further apart than this in one place of the film are not interleaved. */
        const val SPREAD_US = 5_000_000L

        /** Media3 goes back for a track when it has read this much of the others. */
        const val READ_AHEAD_BYTES = 10L * 1024 * 1024

        /** Later than anything else in the stretch. */
        const val PARKED_SECONDS = 1_000_000L
    }
}

internal class BoxWriter {
    private var buffer = ByteBuffer.allocate(64 * 1024)

    fun int(value: Int) {
        room(Int.SIZE_BYTES).putInt(value)
    }

    fun long(value: Long) {
        room(Long.SIZE_BYTES).putLong(value)
    }

    fun bytes(source: ByteArray) = bytes(source, 0, source.size)

    fun bytes(source: ByteArray, from: Int, count: Int) {
        room(count).put(source, from, count)
    }

    inline fun box(type: Int, content: () -> Unit) {
        val start = position
        int(0)
        int(type)
        content()
        set(start, position - start)
    }

    /** A box with a version and a number of entries, which [entries] writes and returns. */
    inline fun table(type: Int, version: Int = 0, entries: () -> Int) = box(type) {
        int(version shl 24)
        val count = position
        int(0)
        set(count, entries())
    }

    val position get() = buffer.position()

    fun set(position: Int, value: Int) {
        buffer.putInt(position, value)
    }

    fun toByteArray(): ByteArray = buffer.array().copyOf(position)

    private fun room(count: Int): ByteBuffer {
        if (buffer.remaining() < count) {
            buffer.flip()
            buffer = ByteBuffer.allocate(maxOf(buffer.capacity() * 2, buffer.limit() + count)).put(buffer)
        }
        return buffer
    }
}
