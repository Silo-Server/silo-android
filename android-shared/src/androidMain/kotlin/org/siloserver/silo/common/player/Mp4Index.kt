@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.Util
import androidx.media3.container.Mp4Box
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.mp4.BoxParser
import androidx.media3.extractor.mp4.Track
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future

/**
 * As much as is read at a place in the index whose size is not known yet. A server sends about ten
 * packets before it waits to hear back, so more than this takes a new connection a second round trip.
 */
private const val PAGE_BYTES = 10 * 1024

/** What the start of a table must hold for the film to start from it. */
private const val TABLE_START_BYTES = 2 * 1024

/** A page starts this much early, for the small boxes at the end of the track before the one it is for. */
private const val BEFORE_PAGE_BYTES = 256

/** Where a film's index is: [page] is the start of it when it comes before the media. */
internal class IndexPlace(val position: Long, val end: Long, val filmLength: Long, val fileType: ByteArray, val page: IndexPage?) {
    companion object {
        private const val LEAST_BYTES = 2L * 1024 * 1024
        private const val SMALL_BOX_BYTES = 64 * 1024

        /** Null when the film is better left to Media3. */
        fun find(input: ExtractorInput): IndexPlace? {
            val header = ByteBuffer.allocate(Mp4Box.LONG_HEADER_SIZE)
            var fileType: ByteArray? = null
            var position = input.position
            while (true) {
                if (!input.peekFully(header.array(), 0, Mp4Box.HEADER_SIZE, true)) return null
                val type = header.getInt(4)
                var headerSize = Mp4Box.HEADER_SIZE
                var size = header.getInt(0).toLong() and 0xFFFFFFFFL
                if (size == Mp4Box.DEFINES_LARGE_SIZE.toLong()) {
                    input.peekFully(header.array(), headerSize, Mp4Box.LONG_HEADER_SIZE - headerSize)
                    headerSize = Mp4Box.LONG_HEADER_SIZE
                    size = header.getLong(8)
                }
                if (size < headerSize) return null
                val rest = size - headerSize
                when (type) {
                    Mp4Box.TYPE_moov -> {
                        if (fileType == null || size < LEAST_BYTES) return null
                        val page = ByteArray(PAGE_BYTES)
                        header.array().copyInto(page, 0, 0, headerSize)
                        input.peekFully(page, headerSize, PAGE_BYTES - headerSize)
                        return IndexPlace(position, position + size, input.length, fileType, IndexPage(position, page))
                    }
                    Mp4Box.TYPE_mdat -> {
                        val end = position + size
                        // Media3 reads on over little media, straight into the index.
                        if (fileType == null || end >= input.length || rest < MEDIA3_RELOAD_BYTES) return null
                        return IndexPlace(end, C.INDEX_UNSET.toLong(), input.length, fileType, null)
                    }
                }
                if (rest > SMALL_BOX_BYTES) return null
                val content = ByteArray(rest.toInt())
                input.peekFully(content, 0, content.size)
                if (type == Mp4Box.TYPE_ftyp) fileType = header.array().copyOf(headerSize) + content
                position += size
            }
        }
    }
}

internal class IndexPage(val position: Long, val bytes: ByteArray)

/** The parts of an MP4 film's index that say what its tracks are and where the rest of it is. */
internal class Mp4Index private constructor(
    private val fileType: ByteArray,
    private val header: ByteArray,
    private val metadata: List<ByteArray>,
    val tracks: List<Mp4Track>,
) {
    private val pictures = tracks.firstOrNull { it.info.type == C.TRACK_TYPE_VIDEO }

    /** The start of the film. The pages read to find the tables most often describe enough of it. */
    fun first(): Mp4StretchLoad {
        tracks.forEach { it.runs.awaitPlaced(it, LEAST_STRETCH_US) }
        val from = IntArray(tracks.size) { tracks[it].firstChunk }
        val held = IntArray(tracks.size) { tracks[it].chunksHeld(START_STRETCH_US) }
        val isEnough = tracks.indices.all { tracks[it].isEnough(from[it], held[it]) }
        return load(from, if (isEnough) held else endsAt(START_STRETCH_US, from), metadata)
    }

    private fun Mp4Track.isEnough(from: Int, to: Int) =
        to == chunkCount || to > from && runs.decodedUs(this, runs.firstSample(to)) >= LEAST_STRETCH_US

    /** What follows [stretch], or null at the end of the film. */
    fun after(stretch: Mp4Stretch): Mp4StretchLoad? =
        if (stretch.endUs == Long.MAX_VALUE) null else load(stretch.ends, endsAt(stretch.endUs + STRETCH_US, stretch.ends))

    /** What a seek to [timeUs] needs: the picture to start from, and what goes with it in the other tracks. */
    fun at(timeUs: Long): Mp4StretchLoad {
        tracks.forEach { it.runs.awaitPlaced(it, timeUs) }
        return at(timeUs) { startFor(it, timeUs) }
    }

    /** As [at], for a film whose pictures are shown long after they are decoded. That takes all of a large table to tell. */
    fun exactlyAt(timeUs: Long): Mp4StretchLoad = at(timeUs) { awaitKeyAt(it, timeUs) }

    private inline fun at(timeUs: Long, start: SampleRuns.(Mp4Track) -> Int): Mp4StretchLoad {
        val from = IntArray(tracks.size) { index -> tracks[index].run { runs.chunkOf(runs.start(this)) } }
        return load(from, endsAt(timeUs + SEEK_STRETCH_US, from))
    }

    /** Whether [at] this time, or [after] a stretch that ends there, would not wait. */
    fun isPlaced(timeUs: Long) = timeUs == Long.MAX_VALUE || tracks.all { it.runs.isPlaced(it, timeUs + STRETCH_US) }

    /** With all of these, the film is opened at the right place for a seek without asking for it first. */
    fun loadPictureOffsets() = pictures?.loadOffsets() ?: Unit

    /** Where the chunk with the picture to start from for [timeUs] is, if that is known by now. */
    fun pictureChunkAt(timeUs: Long): Long? = pictures?.pictureChunkAt(timeUs)

    private fun endsAt(timeUs: Long, from: IntArray) = IntArray(tracks.size) {
        tracks[it].runs.awaitPlaced(tracks[it], timeUs)
        maxOf(from[it], tracks[it].runs.chunkEnd(tracks[it], timeUs))
    }

    private fun load(from: IntArray, to: IntArray, metadata: List<ByteArray> = emptyList()) =
        Mp4StretchLoad(fileType, header, metadata, tracks.indices.map { tracks[it].load(from[it], to[it]) })

    /** Media3 counts every sample's size. The first stretch, and the size of the film, come close. */
    fun estimateBitrates(stretch: Mp4Stretch, filmLength: Long) {
        for (track in tracks) track.averageBitrate = stretch.bitrate(track)
        val video = pictures ?: return
        if (filmLength <= 0 || video.info.mediaDurationUs <= 0) return
        val all = filmLength * C.BITS_PER_BYTE * C.MICROS_PER_SECOND / video.info.mediaDurationUs
        video.averageBitrate = (all - tracks.sumOf { if (it === video) 0L else it.averageBitrate }).coerceAtLeast(0)
    }

    /** About how much of the film [durationUs] of it takes. */
    fun bytesOf(durationUs: Long, filmLength: Long): Long =
        Util.scaleLargeValue(filmLength, durationUs, tracks.maxOf { it.info.mediaDurationUs }.coerceAtLeast(durationUs), java.math.RoundingMode.CEILING)

    companion object {
        private const val STRETCH_US = 90_000_000L

        /** Short, as Media3 goes through all of a stretch before its first picture. */
        private const val START_STRETCH_US = 30_000_000L
        private const val SEEK_STRETCH_US = 4_000_000L

        /** A shorter start would have the next stretch come too late. */
        private const val LEAST_STRETCH_US = 5_000_000L

        /**
         * Follows the index from box to box. Runs on a thread of [parts]. [onSecondTrack] is called when
         * about as much is left to do as opening the film takes.
         */
        fun read(parts: FilmParts, place: IndexPlace, onSecondTrack: () -> Unit): Mp4Index = try {
            readMovie(parts, place, onSecondTrack)
        } catch (error: RuntimeException) {
            throw UnsupportedMp4Exception("Unreadable MP4 index", error)
        }

        private fun readMovie(parts: FilmParts, place: IndexPlace, onSecondTrack: () -> Unit): Mp4Index {
            val pages = IndexPages(parts, place.position, if (place.page == null) place.filmLength else place.end, place.page)
            val reader = BoxReader(pages)
            var movie = reader.box(place.position)
            while (movie.type != Mp4Box.TYPE_moov) movie = reader.box(movie.end)
            var header: ByteArray? = null
            val metadata = mutableListOf<ByteArray>()
            val tracks = mutableListOf<Future<Mp4Track?>>()
            // Each track's size says where the next one is, while the rest of that track loads beside.
            reader.children(movie) { box ->
                when (box.type) {
                    Mp4Box.TYPE_mvhd -> header = reader.bytes(box)
                    Mp4Box.TYPE_udta, Mp4Box.TYPE_meta -> metadata += reader.bytes(box)
                    Mp4Box.TYPE_trak -> {
                        val movieHeader = header ?: throw UnsupportedMp4Exception("No movie header")
                        val isFirst = tracks.isEmpty()
                        pages.askAfter(box, isFirst)
                        val trackReader = BoxReader(pages, box.takeIf { !isFirst })
                        tracks += parts.submit { Mp4Track.read(parts, trackReader, box, movieHeader, place.isQuickTime()) }
                        if (!isFirst) onSecondTrack()
                    }
                }
            }
            val playable = tracks.mapNotNull { it.await() }
            if (playable.isEmpty()) throw UnsupportedMp4Exception("No tracks")
            return Mp4Index(place.fileType, header!!, metadata, playable)
        }

        private fun IndexPlace.isQuickTime(): Boolean {
            val brands = ByteBuffer.wrap(fileType)
            return (8..fileType.size - 4 step 4).any { it != 12 && brands.getInt(it) == QUICKTIME }
        }

        private const val QUICKTIME = 0x71742020
    }
}

/** The first index from [from] until [to] that [matches], as all after it do, or else [to]. */
internal inline fun firstIndex(from: Int, to: Int, matches: (Int) -> Boolean): Int {
    var low = from
    var high = to
    while (low < high) {
        val middle = (low + high) / 2
        if (matches(middle)) high = middle else low = middle + 1
    }
    return low
}

/** One box: [content] is where what follows its header starts. */
internal class Box(val type: Int, val start: Long, val content: Long, val end: Long) {
    val size get() = end - start
    val contentSize get() = (end - content).toInt()
}

/** The pages of the index that have been read or asked for, for all tracks together. */
internal class IndexPages(private val parts: FilmParts, private val start: Long, val end: Long, first: IndexPage?) {
    class Page(val position: Long, val size: Int, val bytes: Future<ByteArray>)

    private val pages = CopyOnWriteArrayList<Page>()

    init {
        if (first != null) pages += Page(first.position, first.bytes.size, completed(first.bytes))
    }

    /** The page with [needed] bytes from [position], which is asked for if there is none yet. */
    fun ask(position: Long, needed: Int, size: Int = PAGE_BYTES): Page =
        pages.firstOrNull { position >= it.position && position + needed <= it.position + it.size } ?: run {
            val from = maxOf(start, position - BEFORE_PAGE_BYTES)
            val length = minOf(end - from, maxOf(needed + BEFORE_PAGE_BYTES, size).toLong()).toInt()
            Page(from, length, parts.submit { parts.bytes(from, length) }).also(pages::add)
        }

    /** What has come in of the [size] bytes at [position]. */
    fun held(position: Long, size: Int): ByteArray {
        for (page in pages) {
            if (position !in page.position until page.position + page.size) continue
            val from = (position - page.position).toInt()
            return page.bytes.loaded()?.copyOfRange(from, minOf(from + size, page.size)) ?: continue
        }
        return byteArrayOf()
    }

    /** Asks for the start of the box after [track]. Subtitle tracks are short, and many. */
    fun askAfter(track: Box, isFirst: Boolean) {
        if (track.end + Mp4Box.HEADER_SIZE > end) return
        ask(track.end, Mp4Box.HEADER_SIZE, if (track.size < SHORT_TRACK_BYTES) SHORT_TRACK_BYTES else PAGE_BYTES)
        if (!isFirst) askInNext(track, track.end, Mp4Box.HEADER_SIZE)
    }

    /** Sound tracks often come in pairs laid out alike, so what is needed of [track] is asked for in the next one too. */
    fun askInNext(track: Box, position: Long, needed: Int) {
        if (track.size < SHORT_TRACK_BYTES || position + track.size + needed > end) return
        val next = held(track.end, Mp4Box.HEADER_SIZE)
        if (next.size == Mp4Box.HEADER_SIZE && ByteBuffer.wrap(next).getInt(0) != track.size.toInt()) return
        ask(position + track.size, needed)
    }

    private companion object {
        const val SHORT_TRACK_BYTES = 128 * 1024
    }
}

/** Reads boxes one after another from [pages]. [soundTrack] is the one they are in, if any. */
internal class BoxReader(private val pages: IndexPages, private val soundTrack: Box? = null) {
    fun box(position: Long): Box {
        val left = minOf(pages.end - position, Mp4Box.LONG_HEADER_SIZE.toLong()).toInt()
        if (left < Mp4Box.HEADER_SIZE) throw UnsupportedMp4Exception("Box outside the index")
        val header = ByteBuffer.wrap(bytes(position, left))
        var headerSize = Mp4Box.HEADER_SIZE
        var size = header.getInt(0).toLong() and 0xFFFFFFFFL
        if (size == Mp4Box.DEFINES_LARGE_SIZE.toLong()) {
            headerSize = Mp4Box.LONG_HEADER_SIZE
            size = header.getLong(Mp4Box.HEADER_SIZE)
        }
        if (size < headerSize || size > pages.end - position) throw UnsupportedMp4Exception("Box of $size bytes")
        return Box(header.getInt(4), position, position + headerSize, position + size)
    }

    inline fun children(box: Box, visit: (Box) -> Unit) {
        var position = box.content
        while (position < box.end) {
            val child = box(position)
            visit(child)
            position = child.end
        }
    }

    /** All of [box], with its header. */
    fun bytes(box: Box): ByteArray = bytes(box.start, box.size.toInt())

    fun bytes(position: Long, size: Int): ByteArray {
        val page = ask(position, size)
        val from = (position - page.position).toInt()
        return page.bytes.await().copyOfRange(from, from + size)
    }

    private fun ask(position: Long, needed: Int): IndexPages.Page =
        pages.ask(position, needed).also { if (soundTrack != null) pages.askInNext(soundTrack, position, needed) }

    /** Asks for the start of a table, which is enough to start the film from. */
    fun askStart(table: Box) {
        ask(table.content, minOf(table.contentSize, TABLE_START_BYTES))
    }

    /** What a page holds of the start of a table. */
    fun start(parts: FilmParts, table: Box): Mp4Table {
        val page = ask(table.content, minOf(table.contentSize, TABLE_START_BYTES))
        val held = minOf(table.contentSize.toLong(), page.position + page.size - table.content).toInt()
        return Mp4Table(parts, table.content, table.contentSize, bytes(table.content, held))
    }

    /** A table that is read beside the rest of the index, from what has come in of it on. */
    fun all(parts: FilmParts, table: Box): Mp4Table {
        // The page with the rest of a short one has the box after it too.
        val start = if (table.contentSize <= PAGE_BYTES / 2) bytes(table.content, table.contentSize) else pages.held(table.content, table.contentSize)
        return Mp4Table(parts, table.content, table.contentSize, start).apply { loadRest() }
    }
}

/** One table of a track: where it is in the film, and as much of it as has been read. */
internal class Mp4Table(private val parts: FilmParts, private val position: Long, val size: Int, start: ByteArray) {
    @Volatile var bytes: ByteBuffer = ByteBuffer.wrap(start)
        private set

    /** How many of [bytes] are there. */
    @Volatile var held = start.size
        private set
    val isWhole get() = held == size
    private val lock = Object()
    private var onMore: () -> Unit = {}
    private var failure: IOException? = null

    /** Has the table come in whole, beside the film. */
    fun loadRest() {
        if (isWhole || bytes.capacity() == size) return
        bytes = ByteBuffer.wrap(bytes.array().copyOf(size))
        ask()
    }

    /** [onMore] is called with what is there, and with more as it comes in, before anyone else can see that. */
    fun follow(onMore: () -> Unit) = synchronized(lock) {
        this.onMore = onMore
        onMore()
    }

    fun awaitStart() = await { held >= TABLE_START_BYTES }

    private fun ask() {
        parts.submit {
            try {
                val from = held
                parts.read(position + from, (size - from).toLong()) { source ->
                    while (held < size) {
                        val count = source.read(bytes.array(), held, minOf(PAGE_BYTES, size - held))
                        if (count == C.RESULT_END_OF_INPUT) throw EOFException("A table of the index ended early")
                        synchronized(lock) {
                            held += count
                            onMore()
                            lock.notifyAll()
                        }
                    }
                }
            } catch (error: Exception) {
                synchronized(lock) {
                    failure = error as? IOException ?: IOException(error)
                    lock.notifyAll()
                }
            }
        }
    }

    /** Waits for the table to be [enough], or whole. After a failure it is asked for again, so the loader's retries work. */
    fun await(enough: () -> Boolean) = synchronized(lock) {
        if (failure != null) {
            failure = null
            ask()
        }
        while (!isWhole && !enough()) {
            failure?.let { throw it }
            try {
                lock.wait()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Waiting for the index was interrupted")
            }
        }
    }

    fun load(from: Int, to: Int): Future<ByteArray> =
        if (to <= held) completed(bytes.array().copyOfRange(from, to)) else parts.submit { parts.bytes(position + from, to - from) }
}

/** One track of the film, and the tables that say when and where its samples are. */
internal class Mp4Track private constructor(
    val info: Track,
    /** The boxes Media3 makes a [Format] of. */
    val boxes: Map<Int, ByteArray>,
    private val sizes: Mp4Table,
    private val fixedSize: Int,
    val chunkCount: Int,
    private val offsets: Mp4Table,
    private val offsetSize: Int,
    val runs: SampleRuns,
    private val edit: Edit,
) {
    var averageBitrate = 0L
    val sampleCount get() = runs.sampleCount

    /** The time in the track's own units that the film starts at. */
    val startTime get() = edit.startTime
    val firstSample = edit.firstSample
    val firstChunk = if (firstSample == 0) 0 else runs.chunkOf(firstSample)

    /** Up to which chunk the pages read so far describe the film from its start, as far as [timeUs]. */
    fun chunksHeld(timeUs: Long): Int {
        val chunks = minOf(chunkCount, (offsets.held - OFFSETS_START) / offsetSize)
        val samples = minOf(runs.placed, if (fixedSize > 0) sampleCount else (sizes.held - SIZES_START) / Int.SIZE_BYTES)
        val held = if (samples >= sampleCount) chunks else minOf(chunks, runs.chunkOf(samples))
        return if (runs.isPlaced(this, timeUs)) minOf(held, runs.chunkEnd(this, timeUs)) else held
    }

    /** Where the chunk of the picture to start from for [timeUs] is, if the tables have come in as far as that. */
    fun pictureChunkAt(timeUs: Long): Long? {
        val start = OFFSETS_START + runs.chunkOf(runs.keyIfKnown(this, timeUs) ?: return null) * offsetSize
        return if (start + offsetSize <= offsets.held) offsetAt(offsets.bytes, start, 0) else null
    }

    fun loadOffsets() = offsets.loadRest()

    /** Asks for what describes the chunks in [from] until [to]. */
    fun load(from: Int, to: Int): Mp4StretchLoad.Part {
        val lastSample = if (to == chunkCount) sampleCount else runs.firstSample(to)
        return Mp4StretchLoad.Part(
            this, from, to,
            if (to <= from) completed(byteArrayOf()) else offsets.load(OFFSETS_START + from * offsetSize, OFFSETS_START + to * offsetSize),
            if (to <= from || fixedSize > 0) null else {
                sizes.load(SIZES_START + runs.firstSample(from) * Int.SIZE_BYTES, SIZES_START + lastSample * Int.SIZE_BYTES)
            },
            fixedSize,
        )
    }

    fun offsetAt(table: ByteBuffer, start: Int, chunk: Int): Long =
        if (offsetSize == Long.SIZE_BYTES) table.getLong(start + chunk * Long.SIZE_BYTES) else table.getInt(start + chunk * Int.SIZE_BYTES).toLong() and 0xFFFFFFFFL

    /** [format] is what Media3 makes of a stretch. What it derives from all of a track is put right here. */
    fun describe(format: Format): Format = format.buildUpon().apply {
        // Media3 would name the largest sample of the film, which takes all of the index to tell. Without
        // it, decoders size their buffers as they do for Matroska.
        setMaxInputSize(Format.NO_VALUE)
        if (info.type == C.TRACK_TYPE_VIDEO && info.mediaDurationUs > 0) setFrameRate(sampleCount / (info.mediaDurationUs / 1_000_000f))
        if (averageBitrate in 1 until Int.MAX_VALUE) setAverageBitrate(averageBitrate.toInt())
        if (edit.encoderDelay > 0 || edit.encoderPadding > 0) {
            setEncoderDelay(edit.encoderDelay)
            setEncoderPadding(edit.encoderPadding)
        }
        if (edit.startsBeforeFilm) setHasPrerollSamples(true)
    }.build()

    /** The number of samples the film shows: an edit can leave out some at the end. */
    fun sampleEnd(): Int {
        if (edit.endTime == Long.MAX_VALUE) return sampleCount
        var end = sampleCount
        val exclusive = info.type == C.TRACK_TYPE_AUDIO
        while (end > firstSample + 1 && runs.time(end - 1).let { if (exclusive) it >= edit.endTime else it > edit.endTime }) end--
        return end
    }

    /** Which part of the track the film shows, as Media3 reads its edit list. */
    private class Edit(
        val startTime: Long = 0,
        val endTime: Long = Long.MAX_VALUE,
        val firstSample: Int = 0,
        val startsBeforeFilm: Boolean = false,
        val encoderDelay: Int = 0,
        val encoderPadding: Int = 0,
    )

    companion object {
        /** Tables start with a version and a count; the sizes have a fixed size between them. */
        private const val OFFSETS_START = 8
        private const val SIZES_START = 12
        private val CONTAINERS = setOf(Mp4Box.TYPE_mdia, Mp4Box.TYPE_minf, Mp4Box.TYPE_stbl, Mp4Box.TYPE_edts)
        private val DESCRIPTIONS = setOf(Mp4Box.TYPE_tkhd, Mp4Box.TYPE_mdhd, Mp4Box.TYPE_hdlr, Mp4Box.TYPE_stsd, Mp4Box.TYPE_elst)
        private val RUNS = setOf(Mp4Box.TYPE_stts, Mp4Box.TYPE_ctts, Mp4Box.TYPE_stss, Mp4Box.TYPE_stsc)
        private val PLACES = setOf(Mp4Box.TYPE_stsz, Mp4Box.TYPE_stco, Mp4Box.TYPE_co64)
        private val PCM = setOf(MimeTypes.AUDIO_RAW, MimeTypes.AUDIO_ALAW, MimeTypes.AUDIO_MLAW)

        /** Null for a track Media3 does not play either. */
        fun read(parts: FilmParts, reader: BoxReader, trak: Box, movieHeader: ByteArray, isQuickTime: Boolean): Mp4Track? {
            val boxes = HashMap<Int, ByteArray>()
            val tables = HashMap<Int, Mp4Table>()
            val started = HashMap<Int, Box>()
            fun visit(parent: Box): Unit = reader.children(parent) { box ->
                when (box.type) {
                    in CONTAINERS -> visit(box)
                    // QuickTime has a second handler, for how the data is stored, further in.
                    in DESCRIPTIONS -> if (box.type !in boxes) boxes[box.type] = reader.bytes(box)
                    // Finding a sample takes all the runs before it. These come in while the film
                    // starts, and can be used for as far as they have come.
                    in RUNS -> tables[box.type] = reader.all(parts, box)
                    in PLACES -> {
                        started[box.type] = box
                        reader.askStart(box)
                    }
                    Mp4Box.TYPE_stz2 -> throw UnsupportedMp4Exception("Compact sample sizes")
                }
            }
            visit(trak)
            val info = describe(boxes, movieHeader, isQuickTime) ?: return null
            if (!info.shouldBeExposed) return null
            for ((type, box) in started) tables[type] = reader.start(parts, box)
            tables.values.forEach(Mp4Table::awaitStart)

            val sizes = tables[Mp4Box.TYPE_stsz] ?: throw UnsupportedMp4Exception("No sample sizes")
            val offsets = tables[Mp4Box.TYPE_co64] ?: tables[Mp4Box.TYPE_stco] ?: throw UnsupportedMp4Exception("No chunk offsets")
            val fixedSize = sizes.bytes.getInt(4)
            val sampleCount = sizes.bytes.getInt(8)
            val chunkCount = offsets.bytes.getInt(4)
            if (sampleCount == 0) return null
            val offsetSize = if (Mp4Box.TYPE_co64 in tables) Long.SIZE_BYTES else Int.SIZE_BYTES
            if (chunkCount !in 1..(offsets.size - OFFSETS_START) / offsetSize ||
                fixedSize == 0 && sampleCount !in 1..(sizes.size - SIZES_START) / Int.SIZE_BYTES
            ) {
                throw UnsupportedMp4Exception("Tables shorter than they say")
            }
            val format = info.format.sampleMimeType
            // Media3 groups these samples anew, across what would be separate stretches here.
            if (format == MimeTypes.AUDIO_TRUEHD || fixedSize > 0 && format in PCM || info.durationUs == C.TIME_UNSET) {
                throw UnsupportedMp4Exception("Samples that do not stand alone")
            }
            val runs = SampleRuns(sampleCount, chunkCount, tables)
            val edit = edit(info, runs, sampleCount, boxes.getValue(Mp4Box.TYPE_mdhd))
            return Mp4Track(
                info, boxes, sizes, fixedSize, chunkCount, offsets,
                offsetSize = offsetSize, runs = runs, edit = edit,
            )
        }

        private fun describe(boxes: Map<Int, ByteArray>, movieHeader: ByteArray, isQuickTime: Boolean): Track? {
            fun leaf(type: Int) = Mp4Box.LeafBox(type, ParsableByteArray(boxes[type] ?: throw UnsupportedMp4Exception("Incomplete track")))
            fun container(type: Int) = Mp4Box.ContainerBox(type, 0)
            val table = container(Mp4Box.TYPE_stbl).apply { add(leaf(Mp4Box.TYPE_stsd)) }
            val media = container(Mp4Box.TYPE_mdia).apply {
                add(leaf(Mp4Box.TYPE_mdhd))
                add(leaf(Mp4Box.TYPE_hdlr))
                add(container(Mp4Box.TYPE_minf).apply { add(table) })
            }
            val track = container(Mp4Box.TYPE_trak).apply {
                add(leaf(Mp4Box.TYPE_tkhd))
                add(media)
                if (Mp4Box.TYPE_elst in boxes) add(container(Mp4Box.TYPE_edts).apply { add(leaf(Mp4Box.TYPE_elst)) })
            }
            val header = Mp4Box.LeafBox(Mp4Box.TYPE_mvhd, ParsableByteArray(movieHeader))
            return BoxParser.parseTrak(track, header, C.TIME_UNSET, null, false, isQuickTime)
        }

        /** Knows an edit list that delays the track, or leaves out a little at its start or end. */
        private fun edit(info: Track, runs: SampleRuns, sampleCount: Int, mediaHeader: ByteArray): Edit {
            val durations = info.editListDurations ?: return Edit()
            val times = info.editListMediaTimes!!
            val shown = (0 until times.length()).filter { times[it] != -1L }
            val edit = shown.singleOrNull() ?: throw UnsupportedMp4Exception("Film put together from parts")
            val start = times[edit]
            if (durations.length() == 1 && durations[0] == 0L) return Edit(start)

            val end = start + Util.scaleLargeTimestamp(durations[edit], info.timescale, info.movieTimescale)
            val duration = mediaDuration(mediaHeader)
            if (end < duration - info.timescale) throw UnsupportedMp4Exception("Film that leaves out its end")
            if (durations.length() == 1 && info.type == C.TRACK_TYPE_AUDIO && sampleCount > GAPLESS_SAMPLES &&
                start in 0 until runs.time(GAPLESS_SAMPLES) &&
                duration - GAPLESS_SAMPLES * duration / sampleCount < end && end <= duration + 2
            ) {
                // The decoder leaves out the samples an audio encoder adds, so they stay in.
                val delay = Util.scaleLargeTimestamp(start, info.format.sampleRate.toLong(), info.timescale)
                val padding = Util.scaleLargeTimestamp(maxOf(0, duration - end), info.format.sampleRate.toLong(), info.timescale)
                if (delay != 0L || padding != 0L) return Edit(encoderDelay = delay.toInt(), encoderPadding = padding.toInt())
            }
            // Media3 starts from the picture or sound the edit starts in.
            val firstSample = when {
                runs.keys == null && runs.shifts == null -> runs.timeRuns.itemAt(start)
                runs.keys != null && runs.keys.sample(0) == 0 && (runs.keys.count < 2 || runs.time(runs.keys.sample(1)) > start) -> 0
                else -> throw UnsupportedMp4Exception("Film that leaves out its start")
            }
            val delayed = (0 until edit).sumOf { durations[it] }
            return Edit(
                startTime = start - Util.scaleLargeTimestamp(delayed, info.timescale, info.movieTimescale),
                endTime = end,
                firstSample = firstSample,
                startsBeforeFilm = runs.time(firstSample) < start,
            )
        }

        private const val GAPLESS_SAMPLES = 4

        private fun mediaDuration(header: ByteArray): Long = ByteBuffer.wrap(header).let {
            if (header[Mp4Box.HEADER_SIZE].toInt() == 1) it.getLong(32) else it.getInt(24).toLong() and 0xFFFFFFFFL
        }
    }
}

/** When samples are shown and which chunk they are in, for as far as the tables that say so have been read. */
internal class SampleRuns(private val sizesListed: Int, chunkCount: Int, tables: Map<Int, Mp4Table>) {
    val timeRuns = Runs(tables[Mp4Box.TYPE_stts] ?: throw UnsupportedMp4Exception("No sample times"))
    val shifts = tables[Mp4Box.TYPE_ctts]?.let(::Runs)
    private val chunks = Runs(tables[Mp4Box.TYPE_stsc] ?: throw UnsupportedMp4Exception("No chunks"), chunkCount)

    /** There can be more sizes than samples in the chunks. Media3 leaves the rest out as well. */
    val sampleCount get() = minOf(sizesListed.toLong(), chunks.sum).toInt()

    /** Media3 takes an empty table to mean that every sample is one to start from. */
    val keys = tables[Mp4Box.TYPE_stss]?.takeIf { it.bytes.getInt(4) > 0 }?.let(::Keys)

    /** The samples that can be started from, in order. */
    class Keys(val table: Mp4Table) {
        private val listed = table.bytes.getInt(4)
        val count get() = minOf(listed, table.held / Int.SIZE_BYTES - 2)

        fun sample(index: Int) = table.bytes.getInt(8 + index * Int.SIZE_BYTES) - 1
    }

    /**
     * The number of samples whose place and time of decoding are known so far. Media3 plays on where a
     * table ends too early, and so does this.
     */
    val placed: Int
        get() = minOf(
            minOf(sampleCount.toLong(), timeRuns.itemsKnown),
            chunks.sumKnown,
            if (keys == null || keys.table.isWhole) Long.MAX_VALUE else keys.sample(keys.count - 1).toLong(),
        ).toInt()

    /** The number of samples of which it is also known when they are shown. That takes by far the largest table. */
    private val known get() = minOf(placed.toLong(), shifts?.itemsKnown ?: Long.MAX_VALUE).toInt()

    fun isPlaced(track: Mp4Track, timeUs: Long): Boolean = placed.let { it >= sampleCount || it > 0 && decodedUs(track, it - 1) > timeUs }

    fun awaitPlaced(track: Mp4Track, timeUs: Long) = await { isPlaced(track, timeUs) }

    /** Waits until all is known about the first [count] samples. */
    fun awaitKnown(count: Int) = await { known >= count }

    private fun await(enough: () -> Boolean) = listOfNotNull(timeRuns.table, shifts?.table, chunks.table, keys?.table).forEach { it.await(enough) }

    fun time(sample: Int): Long = timeRuns.sumBefore(sample) + (shifts?.valueOf(sample) ?: 0)

    fun timeUs(track: Mp4Track, sample: Int): Long =
        Util.scaleLargeTimestamp(time(sample) - track.startTime, C.MICROS_PER_SECOND, track.info.timescale)

    fun decodedUs(track: Mp4Track, sample: Int): Long =
        Util.scaleLargeTimestamp(timeRuns.sumBefore(sample) - track.startTime, C.MICROS_PER_SECOND, track.info.timescale)

    fun chunkOf(sample: Int): Int = chunks.itemAt(sample.toLong())

    fun firstSample(chunk: Int): Int = chunks.sumBefore(chunk).toInt()

    fun samplesPerChunk(from: Int, to: Int) = IntArray(to - from).also { counts ->
        var chunk = 0
        chunks.forEachRun(from, to) { count, samples -> repeat(count) { counts[chunk++] = samples } }
    }

    fun chunkTimeUs(track: Mp4Track, chunk: Int): Long = timeUs(track, firstSample(chunk))

    /** The number of chunks in the film, without any that an edit leaves out at the end. */
    fun chunkCount(track: Mp4Track): Int =
        if (known < sampleCount) track.chunkCount else minOf(track.chunkCount, chunkOf(track.sampleEnd() - 1) + 1)

    /** The end of the chunks that start until [timeUs]. Little is never left for a stretch of its own. */
    fun chunkEnd(track: Mp4Track, timeUs: Long): Int = chunkOf(sampleAt(track, timeUs + LEAST_LEFT_US)).let {
        if (it + 1 >= track.chunkCount) track.chunkCount else chunkOf(sampleAt(track, timeUs)) + 1
    }

    /** By decoding order, so near enough for pictures and exact for the rest. */
    private fun sampleAt(track: Mp4Track, timeUs: Long): Int {
        val time = track.startTime + Util.scaleLargeTimestamp(timeUs, track.info.timescale, C.MICROS_PER_SECOND)
        return timeRuns.itemAt(maxOf(0, time)).coerceIn(track.firstSample, track.sampleCount - 1)
    }

    /** The sample to start decoding from to show [timeUs]. */
    fun keyAt(track: Mp4Track, timeUs: Long): Int {
        if (keys != null) return lastKey { timeUs(track, it) <= timeUs }
        var sample = sampleAt(track, timeUs)
        if (shifts != null) return maxOf(track.firstSample, sample - REORDERED_SAMPLES)
        while (sample > track.firstSample && timeUs(track, sample) > timeUs) sample--
        while (sample < track.sampleCount - 1 && timeUs(track, sample + 1) <= timeUs) sample++
        return sample
    }

    /** As [keyAt], if that is certain by now. */
    fun keyIfKnown(track: Mp4Track, timeUs: Long): Int? {
        if (known.let { it >= sampleCount || it > 0 && timeUs(track, it - 1) > timeUs }) return keyAt(track, timeUs)
        if (!isPlaced(track, timeUs)) return null
        // A picture is shown when it is decoded or a little later.
        return startFor(track, timeUs).takeIf { keys == null || it == keyBefore(sampleAt(track, timeUs)) }
    }

    fun awaitKeyAt(track: Mp4Track, timeUs: Long): Int {
        await { keyIfKnown(track, timeUs) != null }
        return keyAt(track, timeUs)
    }

    /** A sample at or before [keyAt], which can be told without knowing when pictures are shown. */
    fun startFor(track: Mp4Track, timeUs: Long): Int = when {
        shifts == null -> keyAt(track, timeUs)
        else -> maxOf(track.firstSample, sampleAt(track, timeUs) - REORDERED_SAMPLES).let { if (keys == null) it else keyBefore(it) }
    }

    private fun keyBefore(sample: Int): Int = lastKey { it <= sample }

    /** The last key that [matches], as all before it do, or else the first. */
    private inline fun lastKey(matches: (sample: Int) -> Boolean): Int {
        val index = firstIndex(0, keys!!.count) { keys.sample(it).let { key -> key >= sampleCount || !matches(key) } }
        return keys.sample(maxOf(0, index - 1))
    }

    private companion object {
        /** No codec shows a picture later than this many others that follow it. */
        const val REORDERED_SAMPLES = 32

        /** An edit leaves out less than this at the end, which is only settled there. */
        const val LEAST_LEFT_US = 2_000_000L
    }
}

/**
 * A run-length table: each entry is a number of items and the value they share. It stays as the film
 * has it, with the totals before every [STEP]th entry to look a place up by. The table of chunks has
 * the first chunk of each run in place of a length, so that one needs the [chunkCount].
 */
internal class Runs(val table: Mp4Table, private val chunkCount: Int = 0) {
    private val entrySize = if (chunkCount > 0) 12 else 8
    private val entries = table.bytes.getInt(4).also { if (it !in 1..(table.size - 8) / entrySize) throw UnsupportedMp4Exception("Table of $it runs") }
    private val itemsBefore = LongArray(entries / STEP + 1)
    private val sumsBefore = LongArray(entries / STEP + 1)

    private class Known(val entries: Int, val items: Long, val sum: Long)

    @Volatile private var known = Known(0, 0, 0)

    init {
        table.follow(::addKnown)
    }

    /** Media3 goes on with the last value when a table ends before the samples do. */
    val itemsKnown get() = known.let { if (it.entries == entries) Long.MAX_VALUE else it.items }
    /** The total, or more than any film has while it is not known. */
    val sum get() = known.let { if (it.entries == entries) it.sum else Long.MAX_VALUE }
    val sumKnown get() = known.let { if (it.entries == entries) Long.MAX_VALUE else it.sum }

    private fun addKnown() {
        val held = minOf(entries, (table.held - 8) / entrySize)
        // The next run says how long the one before it is.
        val end = if (chunkCount > 0 && held < entries) held - 1 else held
        var entry = known.entries
        if (entry >= end) return
        var items = known.items
        var sum = known.sum
        val fields = entrySize / Int.SIZE_BYTES
        // A long film has well over 100,000 of these, and one by one they take a slow device a while.
        val block = IntArray((BLOCK + 1) * fields)
        val source = table.bytes.duplicate().apply { position(8) }.asIntBuffer()
        while (entry < end) {
            source.position(entry * fields)
            source.get(block, 0, minOf(held - entry, BLOCK + 1) * fields)
            val count = minOf(end - entry, BLOCK)
            for (i in 0 until count) {
                if ((entry + i) % STEP == 0) {
                    itemsBefore[(entry + i) / STEP] = items
                    sumsBefore[(entry + i) / STEP] = sum
                }
                val first = block[i * fields]
                val length = when {
                    chunkCount == 0 -> first
                    entry + i + 1 < entries -> chunksBetween(first, block[(i + 1) * fields])
                    else -> chunksBetween(first, chunkCount + 1)
                }
                items += length
                sum += length.toLong() * block[i * fields + 1]
            }
            entry += count
        }
        known = Known(end, items, sum)
    }

    private fun count(entry: Int): Int {
        val first = table.bytes.getInt(8 + entry * entrySize)
        if (chunkCount == 0) return first
        return chunksBetween(first, if (entry + 1 < entries) table.bytes.getInt(8 + (entry + 1) * entrySize) else chunkCount + 1)
    }

    /** A damaged film can have runs of chunks it does not list. */
    private fun chunksBetween(first: Int, next: Int) = maxOf(0, minOf(next, chunkCount + 1) - first)

    private fun value(entry: Int) = table.bytes.getInt(12 + entry * entrySize)

    fun sumBefore(item: Int): Long = find({ before, _, count -> before + count <= item }, itemsBefore, item.toLong()) { before, sum, value ->
        sum + (item - before) * value
    }

    fun valueOf(item: Int): Long = find({ before, _, count -> before + count <= item }, itemsBefore, item.toLong()) { _, _, value -> value }

    /** The last item that starts at or before [target], with items as long as their values. */
    fun itemAt(target: Long): Int =
        find({ _, sumAfter, _ -> sumAfter <= target }, sumsBefore, target) { before, sum, value ->
            (before + if (value > 0) maxOf(0, target - sum) / value else 0).toInt()
        }

    /** Goes to the first known entry that is not [isBefore] the one wanted. */
    private inline fun <T> find(
        isBefore: (before: Long, sumAfter: Long, count: Int) -> Boolean,
        totals: LongArray,
        target: Long,
        result: (before: Long, sum: Long, value: Long) -> T,
    ): T {
        val last = known.entries - 1
        val step = floor(totals, target, last)
        var entry = step * STEP
        var before = itemsBefore[step]
        var sum = sumsBefore[step]
        while (entry < last) {
            val count = count(entry)
            val sumAfter = sum + count.toLong() * value(entry)
            if (!isBefore(before, sumAfter, count)) break
            before += count
            sum = sumAfter
            entry++
        }
        return result(before, sum, value(entry).toLong())
    }

    fun forEachRun(from: Int, to: Int, visit: (count: Int, value: Int) -> Unit) {
        val last = known.entries - 1
        val step = floor(itemsBefore, from.toLong(), last)
        var entry = step * STEP
        var before = itemsBefore[step]
        var item = from.toLong()
        while (item < to) {
            val end = if (entry >= last) Long.MAX_VALUE else before + count(entry)
            if (end > item) {
                visit((minOf(end, to.toLong()) - item).toInt(), value(minOf(entry, last)))
                item = minOf(end, to.toLong())
            }
            before = end
            entry++
        }
    }

    private fun floor(totals: LongArray, target: Long, last: Int): Int =
        maxOf(0, firstIndex(0, last / STEP + 1) { totals[it] > target } - 1)

    private companion object {
        const val STEP = 64
        const val BLOCK = 1024
    }
}
