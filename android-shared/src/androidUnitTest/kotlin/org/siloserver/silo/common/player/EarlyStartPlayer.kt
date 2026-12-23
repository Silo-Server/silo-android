package org.siloserver.silo.common.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch

/** Reads a film the way ProgressiveMediaPeriod does, and writes down what comes out. */
@OptIn(UnstableApi::class)
internal class EarlyStartPlayer(
    private val film: ByteArray,
    newExtractor: () -> Extractor,
    early: Boolean = true,
    private val lengthSeen: Int = film.size,
    private val server: Server? = null,
    private val beforePart: () -> Unit = {},
    private val beforePartRead: (position: Int) -> Unit = {},
) : ExtractorOutput {
    val opens: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    val partOpens: MutableList<DataSpec> = Collections.synchronizedList(mutableListOf())
    val events = mutableListOf<String>()
    var seekMap: SeekMap? = null
    var pictures = 0
    private val indexAttempted = CountDownLatch(1)
    private val uri = Uri.parse(if (server == null) "file:///film" else "https://media.example/film")
    private val earlyStart = EarlyStart(
        parts = { FilmSource(beforePartRead) { partOpens += it; attempt() } },
        indexAtEnd = server != null,
    )
    private val source = earlyStart.dataSources { FilmSource { opens += it.position } }.createDataSource()
    private val plain = ExtractorsFactory { arrayOf(newExtractor()) }
    private val extractors = if (early) earlyStart.extractors(plain) else plain
    private lateinit var extractor: Extractor
    private val holder = PositionHolder()
    private lateinit var input: DefaultExtractorInput

    private fun attempt() = try { beforePart() } finally { indexAttempted.countDown() }

    fun start() {
        open(0)
        extractor = extractors.createExtractors(uri, source.responseHeaders).single()
        extractor.init(this)
        extractor.seek(0, 0)
        while (pictures == 0) check(step() != Extractor.RESULT_END_OF_INPUT) { "no picture in the film, only $events" }
    }

    fun readToEnd() {
        if (seekMap == null) start()
        while (step() != Extractor.RESULT_END_OF_INPUT) Unit
    }

    fun readPictures(count: Int) {
        while (pictures < count && step() != Extractor.RESULT_END_OF_INPUT) Unit
    }

    /** The next few events after a seek. */
    fun seek(timeUs: Long): List<String> {
        source.close()
        val position = seekMap!!.getSeekPoints(timeUs).first.position
        events.clear()
        pictures = 0
        open(position)
        extractor.seek(position, timeUs)
        return resumeAfterError()
    }

    fun resumeAfterError(): List<String> {
        readPictures(2)
        return events.toList()
    }

    fun awaitIndexAttempt() {
        indexAttempted.await()
        Thread.sleep(50)
    }

    fun awaitIndex() {
        while (seekMap!!.getSeekPoints(1).first.position == POSITION_AWAITING_INDEX) Thread.sleep(1)
    }

    private fun step(): Int = extractor.read(input, holder).also {
        if (it == Extractor.RESULT_SEEK) {
            source.close()
            open(holder.position)
        }
    }

    private fun open(position: Long) {
        val length = source.open(DataSpec(uri, position, C.LENGTH_UNSET.toLong()))
        input = DefaultExtractorInput(source, position, if (length < 0) length else position + length)
    }

    override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
        private val data = ByteArrayOutputStream()

        // These come from all of the index: a picture for a thumbnail, the largest sample and the average rate.
        override fun format(format: Format) {
            events += "$id ${format.buildUpon().setMetadata(null).setMaxInputSize(Format.NO_VALUE).setAverageBitrate(Format.NO_VALUE).build()}"
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val bytes = ByteArray(length)
            return input.read(bytes, 0, length).also { if (it > 0) data.write(bytes, 0, it) }
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val bytes = ByteArray(length)
            data.readBytes(bytes, 0, length)
            this.data.write(bytes)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            events += "$id $timeUs $flags $size $offset ${data.toByteArray().contentHashCode()}"
            data.reset()
            if (type == C.TRACK_TYPE_VIDEO) pictures++
        }
    }

    override fun endTracks() { events += "end of tracks" }
    override fun seekMap(seekMap: SeekMap) { this.seekMap = seekMap }

    private inner class FilmSource(
        private val beforeRead: (position: Int) -> Unit = {},
        private val opening: (DataSpec) -> Unit,
    ) : BaseDataSource(false) {
        private var position = 0
        private var end = 0
        private var headers = emptyMap<String, List<String>>()
        override fun open(dataSpec: DataSpec): Long {
            opening(dataSpec)
            position = dataSpec.position.toInt()
            val suffix = dataSpec.httpRequestHeaders["Range"]?.substringAfter("bytes=-")?.toInt()
            if (server != null) {
                headers = mapOf("accept-ranges" to listOf("bytes"), "etag" to listOf(server.tag))
                if (suffix != null && server.knowsSuffixes) {
                    position = maxOf(0, film.size - suffix)
                    headers = mapOf(
                        "content-range" to listOf("bytes $position-${film.size - 1}/${film.size}"),
                        "etag" to listOf(server.tailTag),
                    )
                }
            }
            end = if (dataSpec.length < 0) film.size else minOf(film.size, position + dataSpec.length.toInt())
            return (minOf(end, lengthSeen) - position).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            beforeRead(position)
            if (position >= end) return C.RESULT_END_OF_INPUT
            val count = minOf(length, end - position, 1_000)
            film.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }
        override fun getUri(): Uri = uri
        override fun getResponseHeaders() = headers
        override fun close() = Unit
    }
}

internal class Server(
    val knowsSuffixes: Boolean = true,
    val tag: String = "\"film\"",
    val tailTag: String = tag,
)
