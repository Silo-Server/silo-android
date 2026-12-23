@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.ParserException
import androidx.media3.common.util.LongArray as LongList
import androidx.media3.common.util.Util
import androidx.media3.extractor.ChunkIndexProvider
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackAwareSeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayOutputStream
import java.util.concurrent.Future

/**
 * Starts a Matroska film without waiting for its seek index.
 *
 * The index (Cues) usually sits at the end of the file, and Media3 reads it before the first
 * picture: it drops the request it has just opened, asks for the index, then asks for the start of
 * the film again. On a slow link that is most of the time a film takes to open. This extractor
 * answers that request for the index from memory, so the first request carries on into the film, and
 * reads the real index beside it. Only a seek made before the index is in waits for it.
 */
internal class EarlyStartMatroskaExtractor(
    private val delegate: Extractor,
    private val parts: FilmParts,
) : Extractor by delegate {
    private lateinit var output: ExtractorOutput
    private val trackIds = LinkedHashSet<Int>()

    /** Media3 looks for the index at most once, when it reaches the first cluster. */
    private var lookedForIndex = false

    /** Where the index is and how much of the film follows, while Media3 reads the stand-in for it. */
    private var indexPosition = C.INDEX_UNSET.toLong()
    private var indexLength = C.LENGTH_UNSET.toLong()
    private var earlySeekMap: EarlySeekMap? = null
    private var indexChecked = false
    private var awaitingTimeUs = C.TIME_UNSET

    override fun getSniffFailureDetails() = delegate.sniffFailureDetails

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation

    override fun init(output: ExtractorOutput) {
        this.output = output
        delegate.init(object : ExtractorOutput by output {
            override fun track(id: Int, type: Int): TrackOutput {
                trackIds += id
                return output.track(id, type)
            }

            override fun seekMap(seekMap: SeekMap) {
                lookedForIndex = true
                output.seekMap(if (indexPosition == C.INDEX_UNSET.toLong()) seekMap else early(seekMap))
            }
        })
    }

    override fun seek(position: Long, timeUs: Long) {
        awaitingTimeUs = if (position == POSITION_AWAITING_INDEX) timeUs else C.TIME_UNSET
        delegate.seek(position, timeUs)
    }

    override fun release() {
        parts.release()
        delegate.release()
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (awaitingTimeUs != C.TIME_UNSET) return seekWithIndex(seekPosition)
        if (!indexChecked) withdrawUselessIndex()
        val result = delegate.read(input, seekPosition)
        if (result != Extractor.RESULT_SEEK || lookedForIndex) return result
        lookedForIndex = true
        // With no track known yet, Media3 is looking for those instead. Leave such a file to it.
        return if (trackIds.isEmpty()) result else startWithoutIndex(input, seekPosition)
    }

    /** Media3 gets the stand-in at the place it asked to read, then asks to go back to the film. */
    private fun startWithoutIndex(input: ExtractorInput, seekPosition: PositionHolder): Int {
        indexPosition = seekPosition.position
        if (input.length != C.LENGTH_UNSET.toLong()) indexLength = maxOf(0, input.length - indexPosition)
        val standIn = standInIndex(trackIds)
        val fromMemory = DefaultExtractorInput(
            ByteArrayDataReader(standIn), indexPosition, indexPosition + standIn.size,
        )
        var result: Int
        do result = delegate.read(fromMemory, seekPosition) while (result == Extractor.RESULT_CONTINUE)
        indexPosition = C.INDEX_UNSET.toLong()
        check(result == Extractor.RESULT_SEEK) { "Matroska reader did not return to the film" }
        return if (seekPosition.position == input.position) Extractor.RESULT_CONTINUE else result
    }

    /**
     * The seek map to hand out in place of [standIn], which Media3 made of the points of
     * [standInIndex]. How it read those says what the real index needs: the file's unit of time,
     * where its positions count from, and which track Media3 would seek by.
     */
    private fun early(standIn: SeekMap): SeekMap {
        // Media3 does not seek in a film without a duration, index or not.
        if (standIn !is TrackAwareSeekMap || standIn !is ChunkIndexProvider) return standIn
        val points = standIn.chunkIndex
        // A file cut short has lost its index.
        if (points == null || indexLength == 0L) return SeekMap.Unseekable(standIn.durationUs)
        val anyTrack = trackIds.first()
        val segmentStart = standIn.getSeekPoints(0, anyTrack).first.position - anyTrack
        val seekTrack = points.offsets[0] - segmentStart
        val nsPerUnit = points.timesUs[0] * 1000 / STAND_IN_TIME
        val position = indexPosition
        return EarlySeekMap(standIn.durationUs) {
            parts.load(position, indexLength) {
                readMatroskaIndex(it, seekTrack, nsPerUnit, segmentStart, standIn.durationUs)
            }
        }.also { earlySeekMap = it }
    }

    private fun seekWithIndex(seekPosition: PositionHolder): Int {
        val index = checkNotNull(earlySeekMap).await()
        // Media3 plays such a film from its start. Reading on from there to the time sought takes a remote one too long.
        if (index.isEmpty && !parts.isLocal) throw ParserException.createForMalformedContainer("The Matroska index has no entries", null)
        val timeUs = awaitingTimeUs
        awaitingTimeUs = C.TIME_UNSET
        seekPosition.position = index.getSeekPoints(timeUs).first.position
        delegate.seek(seekPosition.position, timeUs)
        return Extractor.RESULT_SEEK
    }

    /** An index without entries for the picture is no use: say so, as Media3 does for such a file. */
    private fun withdrawUselessIndex() {
        val index = earlySeekMap?.loaded() ?: return
        indexChecked = true
        if (index.isEmpty) output.seekMap(SeekMap.Unseekable(earlySeekMap!!.durationUs))
    }
}

/** Knows how long the film is at once, and where its pictures are as soon as [load] has read that. */
private class EarlySeekMap(private val durationUs: Long, load: () -> Future<MatroskaIndex>) : SeekMap {
    private val index = FilmPart(load)

    override fun isSeekable() = true

    override fun getDurationUs() = durationUs

    /** Asked on the playback thread, which must not wait. */
    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints =
        loaded()?.getSeekPoints(timeUs) ?: SeekMap.SeekPoints(SeekPoint(timeUs, POSITION_AWAITING_INDEX))

    fun loaded(): MatroskaIndex? = index.loaded()

    /** Waits on the loader thread. */
    fun await(): MatroskaIndex = index.await()
}

/** Where each indexed picture is, in the order Media3 would list them. */
internal class MatroskaIndex(private val timesUs: LongArray, private val positions: LongArray) {
    val isEmpty get() = timesUs.isEmpty()

    fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        if (isEmpty) return SeekMap.SeekPoints(SeekPoint.START)
        val index = Util.binarySearchFloor(timesUs, timeUs, true, true)
        val first = SeekPoint(timesUs[index], positions[index])
        if (first.timeUs >= timeUs || index == timesUs.lastIndex) return SeekMap.SeekPoints(first)
        return SeekMap.SeekPoints(first, SeekPoint(timesUs[index + 1], positions[index + 1]))
    }
}

private const val CLUSTER = 0x1F43B675L
private const val CUES = 0x1C53BB6BL
private const val CUE_POINT = 0xBBL
private const val CUE_TIME = 0xB3L
private const val CUE_TRACK_POSITIONS = 0xB7L
private const val CUE_TRACK = 0xF7L
private const val CUE_CLUSTER_POSITION = 0xF1L

/** Late enough that Media3 does not take the stand-in for a picture worth a thumbnail. */
private const val STAND_IN_TIME = 1_000_000L

/** An index with one entry per track, placed as many bytes into the film as the track's number. */
private fun standInIndex(trackIds: Set<Int>): ByteArray {
    val points = ByteArrayOutputStream()
    for (id in trackIds) {
        val track = ebml(CUE_TRACK, number(id.toLong())) + ebml(CUE_CLUSTER_POSITION, number(id.toLong()))
        points.write(ebml(CUE_POINT, ebml(CUE_TIME, number(STAND_IN_TIME)) + ebml(CUE_TRACK_POSITIONS, track)))
    }
    return ebml(CUES, points.toByteArray())
}

private fun number(value: Long) = ByteArray(Long.SIZE_BYTES) { (value ushr (56 - 8 * it)).toByte() }

/** Sizes are always written in full: a marker bit, then seven bytes. */
private fun ebml(id: Long, content: ByteArray): ByteArray =
    number(id).dropWhile { it == 0.toByte() }.toByteArray() + number(content.size.toLong() or (1L shl 56)) + content

/**
 * Reads the entries for [track] from a Cues element. A remux with dozens of picture subtitle tracks
 * has an index of several MB, nearly all of it for tracks nobody seeks by, so entries are read
 * straight from a buffer. As in Media3, other elements can come before the index. Empty when there is
 * none at this place or the file ends inside it.
 */
internal fun readMatroskaIndex(
    source: DataReader,
    track: Long,
    nsPerUnit: Long,
    segmentStart: Long,
    durationUs: Long,
): MatroskaIndex {
    val times = LongList()
    val positions = LongList()
    val reader = EbmlReader(source)
    try {
        var id = reader.element()
        while (id != CUES) {
            if (id == CLUSTER) return NO_INDEX
            reader.skip()
            id = reader.element()
        }
        reader.children { cue ->
            if (cue != CUE_POINT) return@children
            var timeUs = C.TIME_UNSET
            reader.children { entry ->
                if (entry == CUE_TIME) timeUs = Util.scaleLargeTimestamp(reader.number(), nsPerUnit, 1000)
                if (entry != CUE_TRACK_POSITIONS) return@children
                var cueTrack = -1L
                var cluster = -1L
                reader.children { field ->
                    if (field == CUE_TRACK) cueTrack = reader.number()
                    if (field == CUE_CLUSTER_POSITION && cluster < 0) cluster = reader.number()
                }
                if (cueTrack == track && cluster >= 0 && timeUs != C.TIME_UNSET) {
                    times.add(timeUs)
                    positions.add(segmentStart + cluster)
                }
            }
        }
    } catch (_: ParserException) {
        return NO_INDEX
    }
    // Media3 sorts the entries, and leaves out any at the end that lie past the film's duration.
    val order = (0 until times.size()).sortedBy(times::get)
    val count = maxOf(1, order.indexOfLast { times[it] < durationUs } + 1).coerceAtMost(order.size)
    return MatroskaIndex(LongArray(count) { times[order[it]] }, LongArray(count) { positions[order[it]] })
}

private val NO_INDEX = MatroskaIndex(LongArray(0), LongArray(0))

/** Reads the elements of one Matroska element, buffered. */
private class EbmlReader(private val source: DataReader) {
    private val buffer = ByteArray(32 * 1024)
    private var next = 0
    private var limit = 0
    private var position = 0L

    /** Where the element being read ends. */
    private var end = 0L

    /** Moves into the next element and returns its ID. */
    fun element(): Long {
        val id = varint(keepMarker = true)
        val size = varint(keepMarker = false)
        end = position + size
        return id
    }

    /** Moves past the element being read. */
    fun skip() = skipTo(end)

    /** Visits each child of the element being read, then moves past whatever [visit] left unread. */
    inline fun children(visit: (id: Long) -> Unit) {
        val parentEnd = end
        while (position < parentEnd) {
            val id = element()
            val childEnd = end
            visit(id)
            skipTo(childEnd)
        }
        end = parentEnd
    }

    /** The element being read, as an unsigned integer. */
    fun number(): Long {
        if (end - position !in 0..Long.SIZE_BYTES) throw malformed()
        var value = 0L
        while (position < end) value = (value shl 8) or byte().toLong()
        return value
    }

    /** The first byte's leading zeros say how many bytes follow, and a marker bit ends them. */
    private fun varint(keepMarker: Boolean): Long {
        val first = byte()
        val following = first.countLeadingZeroBits() - (Int.SIZE_BITS - Byte.SIZE_BITS)
        if (following >= Long.SIZE_BYTES) throw malformed()
        var value = (if (keepMarker) first else first and (0x7F shr following)).toLong()
        repeat(following) { value = (value shl 8) or byte().toLong() }
        return value
    }

    private fun byte(): Int {
        if (next == limit) fill()
        position++
        return buffer[next++].toInt() and 0xFF
    }

    private fun skipTo(target: Long) {
        while (position < target) {
            if (next == limit) fill()
            val count = minOf(target - position, (limit - next).toLong()).toInt()
            next += count
            position += count
        }
    }

    private fun fill() {
        next = 0
        limit = source.read(buffer, 0, buffer.size)
        if (limit == C.RESULT_END_OF_INPUT) {
            limit = 0
            throw malformed()
        }
    }

    private fun malformed() = ParserException.createForMalformedContainer("Unreadable Matroska index", null)
}
