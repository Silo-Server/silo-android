@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import java.util.concurrent.atomic.AtomicReference

/**
 * Where an extractor sends the player when a seek has to wait for the film's index. No film is this
 * long, and [EarlyStart] opens nothing for it: the extractor's next read waits for the index and
 * answers with the real position.
 */
internal const val POSITION_AWAITING_INDEX = 1L shl 62

/**
 * Lets a progressive film start before its seek index has been read ([EarlyStartMatroskaExtractor],
 * [EarlyStartMp4Extractor]).
 * One instance serves one media source: its [dataSources] open the film and its [extractors] read it,
 * while [parts] fetches the index beside them.
 */
internal class EarlyStart(
    private val parts: DataSource.Factory,
    /** The film is known to be a Matroska one, whose index is most likely at its end. */
    private val indexAtEnd: Boolean,
) {
    /** Passed from the request that opens the film to the extractors made for its answer. */
    private val opening = AtomicReference<FilmParts?>()

    fun dataSources(film: DataSource.Factory) = DataSource.Factory { FilmDataSource(film.createDataSource()) }

    fun extractors(delegate: ExtractorsFactory): ExtractorsFactory = object : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> = delegate.createExtractors()

        override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
            val film = opening.getAndSet(null) ?: FilmParts(parts, uri)
            film.entityTag = responseHeaders.headerValue("ETag")
            val extractors = delegate.createExtractors(uri, responseHeaders)
            if (!FilmParts.available(uri, responseHeaders)) return extractors
            return Array(extractors.size) { index ->
                when (val extractor = extractors[index]) {
                    is MatroskaExtractor -> EarlyStartMatroskaExtractor(extractor, film)
                    is Mp4Extractor -> EarlyStartMp4Extractor(extractor, film) {
                        delegate.createExtractors(uri, responseHeaders).first { it is Mp4Extractor }
                    }
                    else -> extractor
                }
            }
        }
    }

    private inner class FilmDataSource(private val upstream: DataSource) : DataSource by upstream {
        private var awaitingIndex: Uri? = null
        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            if (dataSpec.position == POSITION_AWAITING_INDEX) {
                awaitingIndex = dataSpec.uri
                return C.LENGTH_UNSET.toLong()
            }
            // On a home network the index arrives soon enough without a guess that competes with the film.
            if (!opened && indexAtEnd && dataSpec.position == 0L && dataSpec.uri.isRemoteMediaUri()) {
                opening.getAndSet(FilmParts(parts, dataSpec.uri).apply { loadTail() })?.release()
            }
            opened = true
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            if (awaitingIndex == null) upstream.read(buffer, offset, length) else C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = awaitingIndex ?: upstream.uri

        // `by` does not forward Java default methods; Media3 chooses extractors by these.
        override fun getResponseHeaders(): Map<String, List<String>> =
            if (awaitingIndex == null) upstream.responseHeaders else emptyMap()

        override fun close() {
            if (awaitingIndex == null) upstream.close() else awaitingIndex = null
        }
    }
}
