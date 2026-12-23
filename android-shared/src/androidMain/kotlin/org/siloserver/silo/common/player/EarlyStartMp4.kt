@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future

/**
 * Starts a long MP4 film without reading all of its index.
 *
 * The index (moov) lists every sample of every track. For a two hour film that is often more than
 * 10 MB, and Media3 reads and keeps all of it before the first picture. This extractor reads only
 * the parts that describe the place being played, with requests beside the one for the film, and
 * makes a small index of them ([Mp4Stretch]). Media3's own extractor then reads the samples by that
 * one, so what comes out is the same. Each further stretch of the film gets a new one.
 */
internal class EarlyStartMp4Extractor(
    private val media3: Extractor,
    private val parts: FilmParts,
    private val newMedia3: () -> Extractor,
) : Extractor {
    private lateinit var output: ExtractorOutput

    /** Set for a film whose index is short, or has something in it that [Mp4Index] does not know. */
    private var leftToMedia3 = false
    private var place: IndexPlace? = null
    private var shortIndex: ShortIndex? = null
    private var indexPart: FilmPart<Mp4Index>? = null
    private val nearlyRead = CompletableFuture<Unit>()

    // The playback thread looks at these when it seeks.
    @Volatile private var index: Mp4Index? = null
    @Volatile private var stretch: Mp4Stretch? = null
    @Volatile private var ahead: Ahead? = null

    private var reader: Extractor? = null
    private var next: Mp4StretchLoad? = null

    /** Media3 reads a sample whole, and otherwise remembers which one it asked for. */
    private var betweenSamples = false
    private var seekUs = C.TIME_UNSET

    /** Where in the film the player has enough of it to play, so that other reads are no longer in its way. */
    private var settledAt = 0L
    private val outputs = HashMap<Mp4Track, StretchTrackOutput>()

    /** How far before a picture the sound that goes with it can start. */
    @Volatile private var lead = 0L

    /** The subtitles on screen where the film was sought to, on their way. */
    private var subtitles = emptyList<Subtitle>()

    private class ShortIndex(val position: Long, val bytes: FilmPart<ByteArray>) {
        /** Media3 has passed over the media before it. */
        var isNext = false
    }

    private class Subtitle(val position: Long, val sample: Future<ByteArray>)

    private class Ahead(val timeUs: Long, val load: Mp4StretchLoad)

    override fun sniff(input: ExtractorInput) = media3.sniff(input)

    override fun getSniffFailureDetails() = media3.sniffFailureDetails

    override fun getUnderlyingImplementation(): Extractor = media3.underlyingImplementation

    override fun init(output: ExtractorOutput) {
        this.output = output
    }

    override fun seek(position: Long, timeUs: Long) {
        if (leftToMedia3) media3.seek(position, timeUs) else if (index != null) seekUs = timeUs
    }

    override fun release() {
        parts.release()
        media3.release()
        reader?.release()
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (leftToMedia3) return media3.read(input, seekPosition)
        shortIndex?.let { return startWithShortIndex(it, input, seekPosition) }
        val place = place ?: return findIndex(input, seekPosition)
        if (index == null && place.page != null && input.position == POSITION_AWAITING_INDEX) {
            // The media follows an index at the start, so the film can be opened there before the index is in.
            nearlyRead.await()
            seekPosition.position = place.end
            return Extractor.RESULT_SEEK
        }
        val current = stretch ?: return start(place, input, seekPosition)
        val index = index!!
        if (seekUs != C.TIME_UNSET) return seekTo(index, current, input, seekPosition)

        if (subtitles.isNotEmpty() && betweenSamples) readSubtitles(seekPosition)
        if (next == null && input.position >= current.loadNextAt && index.isPlaced(current.endUs)) next = index.after(current)
        if (input.position >= settledAt) index.loadPictureOffsets()
        betweenSamples = false
        val result = reader!!.read(input, seekPosition)
        betweenSamples = result == Extractor.RESULT_CONTINUE
        val finished = result == Extractor.RESULT_END_OF_INPUT ||
            result == Extractor.RESULT_SEEK && seekPosition.position >= Mp4Stretch.PARKED
        if (!finished) return result
        val load = next ?: index.after(current) ?: return Extractor.RESULT_END_OF_INPUT
        next = null
        return open(load.await(), input, seekPosition)
    }

    private fun start(place: IndexPlace, input: ExtractorInput, seekPosition: PositionHolder): Int {
        val start = try {
            val index = indexPart!!.await()
            index.first().await().also {
                index.estimateBitrates(it, place.filmLength)
                this.index = index
            }
        } catch (interrupted: InterruptedIOException) {
            throw interrupted
        } catch (_: Exception) {
            // Media3 may read what this cannot, and reports what neither can.
            leaveToMedia3()
            seekPosition.position = 0
            return Extractor.RESULT_SEEK
        }
        return open(start, input, seekPosition)
    }

    /** Media3 reads the made-up index, then asks for the first sample in it. */
    private fun open(stretch: Mp4Stretch, input: ExtractorInput, seekPosition: PositionHolder): Int {
        val first = this.stretch == null
        val reader = newMedia3()
        reader.init(StretchOutput(stretch, first))
        val result = reader.readFromMemory(stretch.index, Mp4Stretch.PLACE, seekPosition)
        check(result == Extractor.RESULT_SEEK) { "MP4 reader did not ask for a sample" }
        // Not before now: another seek can interrupt the reader, which cannot go on from there.
        this.reader = reader
        this.stretch = stretch
        if (first) {
            settledAt = stretch.start + index!!.bytesOf(SETTLED_US, place!!.filmLength).coerceAtMost(SETTLED_BYTES)
            lead = stretch.pictures().maxOfOrNull { (timeUs, chunk) -> chunk - stretch.position(timeUs) }?.coerceIn(0, MAX_LEAD) ?: 0
        }
        subtitles = emptyList()
        return goTo(input, seekPosition)
    }

    private fun seekTo(index: Mp4Index, current: Mp4Stretch, input: ExtractorInput, seekPosition: PositionHolder): Int {
        val timeUs = seekUs
        if (timeUs !in current.seekable) {
            val load = ahead?.takeIf { it.timeUs == timeUs }?.load ?: index.at(timeUs)
            ahead = null
            next = null
            if (input.position == POSITION_AWAITING_INDEX) {
                load.awaitPictureChunk(timeUs)?.let {
                    ahead = Ahead(timeUs, load)
                    seekPosition.position = maxOf(0, it - lead)
                    return Extractor.RESULT_SEEK
                }
            }
            val found = load.await().takeIf { timeUs in it.seekable } ?: index.exactlyAt(timeUs).await()
            open(found, input, seekPosition)
        }
        seekUs = C.TIME_UNSET
        val position = stretch!!.position(timeUs)
        reader!!.seek(position, timeUs)
        betweenSamples = true
        // Media3 would open the film at the subtitle on screen, which can be minutes back, and then again here.
        subtitles = stretch!!.subtitlesBefore(position, timeUs).map { (place, size) ->
            Subtitle(place, parts.load(place, size.toLong()) { it.readFully(size) })
        }
        // One skip is often followed by another.
        settledAt = position + PICTURE_BYTES
        seekPosition.position = position
        return goTo(input, seekPosition)
    }

    /** Between two samples of the film, Media3 gets each subtitle that has come in from memory. */
    private fun readSubtitles(seekPosition: PositionHolder) {
        subtitles = subtitles.filter { subtitle ->
            if (!subtitle.sample.isDone) return@filter true
            // Without it, Media3 goes back for the subtitle itself before long.
            val sample = runCatching(subtitle.sample::get).getOrNull() ?: return@filter false
            val fromMemory = DefaultExtractorInput(ByteArrayDataReader(sample), subtitle.position, subtitle.position + sample.size)
            reader!!.read(fromMemory, seekPosition)
            false
        }
    }

    /** Media3 passes over a short gap itself. */
    private fun goTo(input: ExtractorInput, seekPosition: PositionHolder): Int =
        if (seekPosition.position - input.position in 0 until MEDIA3_RELOAD_BYTES) Extractor.RESULT_CONTINUE else Extractor.RESULT_SEEK

    /** Looks for the index among the first boxes, without taking anything from [input]. */
    private fun findIndex(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val found = try {
            IndexPlace.find(input)
        } finally {
            input.resetPeekPosition()
        }
        val afterMedia = if (found == null) 0 else found.filmLength - found.position
        return when {
            found == null -> {
                leaveToMedia3()
                Extractor.RESULT_CONTINUE
            }
            found.page == null && afterMedia < PARTIAL_INDEX_BYTES -> {
                shortIndex = ShortIndex(
                    found.position,
                    FilmPart { parts.load(found.position, afterMedia) { it.readFully(afterMedia.toInt()) } },
                )
                media3.init(output)
                Extractor.RESULT_CONTINUE
            }
            else -> {
                place = found
                indexPart = FilmPart {
                    parts.submit {
                        try {
                            Mp4Index.read(parts, found) { nearlyRead.complete(Unit) }
                        } finally {
                            nearlyRead.complete(Unit)
                        }
                    }
                }
                if (found.page == null) return Extractor.RESULT_CONTINUE
                // This request would go on with all of the index, in the way of the parts that are needed.
                seekPosition.position = POSITION_AWAITING_INDEX
                Extractor.RESULT_SEEK
            }
        }
    }

    /** An index at the end that is quickly read: Media3 gets all of it from memory, and the film stays open. */
    private fun startWithShortIndex(index: ShortIndex, input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!index.isNext) {
            val result = media3.read(input, seekPosition)
            if (result != Extractor.RESULT_SEEK) return result
            index.isNext = true
        }
        val bytes = try {
            index.bytes.await()
        } catch (interrupted: InterruptedIOException) {
            throw interrupted
        } catch (_: IOException) {
            leftToMedia3 = true
            seekPosition.position = index.position
            return Extractor.RESULT_SEEK
        }
        val result = media3.readFromMemory(bytes, index.position, seekPosition)
        leftToMedia3 = true
        shortIndex = null
        return if (result == Extractor.RESULT_SEEK) goTo(input, seekPosition) else result
    }

    /** Gives [bytes], which are at [position] in the film, to an extractor until it wants others. */
    private fun Extractor.readFromMemory(bytes: ByteArray, position: Long, seekPosition: PositionHolder): Int {
        val fromMemory = DefaultExtractorInput(ByteArrayDataReader(bytes), position, position + bytes.size)
        var result: Int
        do result = read(fromMemory, seekPosition) while (result == Extractor.RESULT_CONTINUE)
        return result
    }

    private fun leaveToMedia3() {
        leftToMedia3 = true
        media3.init(output)
    }

    private inner class StretchOutput(private val stretch: Mp4Stretch, private val first: Boolean) : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            val track = stretch.tracks[id]
            return outputs.getOrPut(track) { StretchTrackOutput(output.track(index!!.tracks.indexOf(track), type), track) }
                .also { it.reachesEnd = stretch.reachesEnd(track) }
        }

        override fun endTracks() {
            if (first) output.endTracks()
        }

        override fun seekMap(seekMap: SeekMap) {
            if (first) output.seekMap(FilmSeekMap(seekMap.durationUs))
        }
    }

    /** Media3 describes a track by the stretch it can see. The film's own values take their place. */
    private class StretchTrackOutput(private val film: TrackOutput, private val track: Mp4Track) : TrackOutput by film {
        var reachesEnd = false
        private var described = false

        override fun durationUs(durationUs: Long) {
            if (!described) film.durationUs(durationUs)
        }

        override fun format(format: Format) {
            if (!described) film.format(track.describe(format))
            described = true
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val filmFlags = if (reachesEnd) flags else flags and C.BUFFER_FLAG_LAST_SAMPLE.inv()
            film.sampleMetadata(timeUs, filmFlags, size, offset, cryptoData)
        }
    }

    private inner class FilmSeekMap(private val durationUs: Long) : SeekMap {
        override fun isSeekable() = true

        override fun getDurationUs() = durationUs

        /**
         * Asked on the playback thread just before the film is opened for a seek, so the parts of the
         * index that place needs are asked for here too. They then arrive together.
         */
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val index = index!!
            val known = stretch?.takeIf { timeUs in it.seekable }
            if (known == null && index.isPlaced(timeUs) && ahead?.timeUs != timeUs) ahead = Ahead(timeUs, index.at(timeUs))
            val position = index.pictureChunkAt(timeUs)?.let { maxOf(0, it - lead) } ?: POSITION_AWAITING_INDEX
            return SeekMap.SeekPoints(SeekPoint(timeUs, position))
        }
    }

    private companion object {
        /** A shorter index is read sooner in one go than by asking for parts of it. */
        const val PARTIAL_INDEX_BYTES = 2L * 1024 * 1024
        const val SETTLED_US = 2_000_000L
        const val SETTLED_BYTES = 8L * 1024 * 1024
        const val PICTURE_BYTES = 256L * 1024
        const val MAX_LEAD = 1024L * 1024
    }
}

/** Media3 reads on over a gap shorter than this, and asks for the place after a longer one. */
internal const val MEDIA3_RELOAD_BYTES = 256L * 1024

/** The film's index is laid out in a way only Media3 itself reads. */
internal class UnsupportedMp4Exception(reason: String, cause: Throwable? = null) : IOException(reason, cause)

internal fun <T> completed(value: T): Future<T> = CompletableFuture.completedFuture(value)
