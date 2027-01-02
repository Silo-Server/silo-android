package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.siloserver.silo.common.player.MAX_SUBTITLE_BYTES
import org.siloserver.silo.common.player.SidecarSubtitleLoadErrorHandlingPolicy
import org.siloserver.silo.common.player.SubDiag
import org.siloserver.silo.model.playback.PlayerSubtitleInfo

/** Reads a whole text subtitle file, with the sign-in and retries of a sidecar the player mounts. */
@UnstableApi
class SecondarySubtitleLoader(
    private val dataSourceFactory: DataSource.Factory,
    private val source: (PlayerSubtitleInfo) -> Source,
) {
    class Source(val url: String, val mimeType: String)

    /**
     * Returns once all of [row]'s track is read, and throws when it has no text
     * to show or is too large. [onTrack] gets what has arrived so far, off the
     * main thread: the server can take minutes to extract a track from a large
     * file, and its first lines come in seconds.
     */
    suspend fun load(row: () -> PlayerSubtitleInfo, onTrack: (ClockedCueTrack) -> Unit) {
        val retries = SidecarSubtitleLoadErrorHandlingPolicy()
        val taskId = LoadEventInfo.getNewId()
        var failures = 0
        var published = 0
        var publishedAt = 0L
        // Over all attempts, as the retry policy counts them.
        var bytesRead = 0L
        while (true) {
            val source = source(row())
            val spec = DataSpec(Uri.parse(source.url))
            val startedAt = SystemClock.elapsedRealtime()
            val bytesReadBefore = bytesRead
            try {
                return runInterruptible(Dispatchers.IO) {
                    val dataSource = dataSourceFactory.createDataSource()
                    val cues = SubtitleFileReader(source.mimeType)
                    val buffer = ByteArray(READ_BUFFER_BYTES)
                    // A retry starts over, so it shows nothing until it has caught up.
                    fun publish() {
                        if (cues.read.size <= published) return
                        published = cues.read.size
                        publishedAt = SystemClock.elapsedRealtime()
                        onTrack(ClockedCueTrack(cues.read.toList()))
                    }
                    try {
                        dataSource.open(spec)
                        while (true) {
                            val count = dataSource.read(buffer, 0, buffer.size)
                            if (count == C.RESULT_END_OF_INPUT) break
                            bytesRead += count
                            if (bytesRead - bytesReadBefore > MAX_SUBTITLE_BYTES) throw IOException("Subtitle file is too large")
                            cues.append(buffer, count)
                            // Every update sorts the whole track again.
                            if (published == 0 || SystemClock.elapsedRealtime() - publishedAt >= PUBLISH_INTERVAL_MS) publish()
                        }
                        cues.finish()
                        if (cues.read.isEmpty()) throw IOException("Subtitle file has no text")
                        publish()
                    } finally {
                        dataSource.close()
                    }
                }
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                failures++
                val now = SystemClock.elapsedRealtime()
                val retryDelayMs = retries.getRetryDelayMsFor(
                    LoadErrorHandlingPolicy.LoadErrorInfo(
                        LoadEventInfo(taskId, spec, spec.uri, emptyMap(), now, now - startedAt, bytesRead),
                        MediaLoadData(C.DATA_TYPE_MEDIA),
                        error,
                        failures,
                    ),
                )
                if (retryDelayMs == C.TIME_UNSET) throw error
                delay(retryDelayMs)
            }
        }
    }

    private companion object {
        const val READ_BUFFER_BYTES = 16 * 1024
        const val PUBLISH_INTERVAL_MS = 1_000L
    }
}

/**
 * Turns a subtitle file into cues as its bytes arrive. WebVTT and ASS, the
 * formats the server extracts from a video while it sends them, are parsed one
 * complete piece at a time. Other formats wait for the end of the file.
 */
@UnstableApi
private class SubtitleFileReader(private val mimeType: String) {
    val read = ArrayList<ClockedCueTrack.TimedCue>()

    private val parser: SubtitleParser =
        DefaultSubtitleParserFactory().create(Format.Builder().setSampleMimeType(mimeType).build())

    /** The bytes not parsed yet, one character for each: the parsers decode the text. */
    private val pending = StringBuilder()

    /** What comes before the first cue. A later piece can't be parsed without it. */
    private var header: String? = null

    fun append(bytes: ByteArray, count: Int) {
        pending.append(String(bytes, 0, count, Charsets.ISO_8859_1))
        val complete = completeLength(added = count)
        if (complete == 0) return
        val cuesAt = if (header == null) firstCueAt(complete) ?: return else 0
        header = header ?: pending.substring(0, cuesAt)
        parse(header + pending.substring(cuesAt, complete))
        pending.delete(0, complete)
    }

    fun finish() {
        if (pending.isNotEmpty()) parse(header.orEmpty() + pending)
    }

    /** How much of [pending] ends in a cue that its last [added] bytes finished. */
    private fun completeLength(added: Int): Int {
        val end = when (mimeType) {
            MimeTypes.TEXT_VTT -> BLANK_LINE
            MimeTypes.TEXT_SSA -> LINE_END
            else -> return 0
        }
        // A blank line can begin in the piece before.
        val from = (pending.length - added - 3).coerceAtLeast(0)
        return end.findAll(pending, from).lastOrNull()?.range?.last?.plus(1) ?: 0
    }

    private fun firstCueAt(end: Int): Int? = when (mimeType) {
        MimeTypes.TEXT_VTT -> pending.indexOf("-->").takeIf { it in 0 until end }
            ?.let { arrow -> BLANK_LINE.findAll(pending.substring(0, arrow)).lastOrNull()?.range?.last?.plus(1) ?: 0 }
        MimeTypes.TEXT_SSA -> ASS_LINE.find(pending)?.range?.first?.takeIf { it < end }
        else -> null
    }

    private fun parse(text: String) {
        val document = (if (mimeType == MimeTypes.TEXT_SSA) withoutDrawings(text) else text)
            .toByteArray(Charsets.ISO_8859_1)
            .let { if (mimeType == MimeTypes.APPLICATION_SUBRIP) normalizeSubripPayloadIfNeeded(it, 0, it.size) ?: it else it }
        try {
            parser.parse(document, SubtitleParser.OutputOptions.allCues()) { timed ->
                timed.cues.mapNotNullTo(read) { cue ->
                    // An authored place is for a track that has the picture to itself.
                    cue.text?.takeIf(CharSequence::isNotBlank)?.let { ClockedCueTrack.TimedCue(timed.startTimeUs, timed.endTimeUs, Cue.Builder().setText(it).build()) }
                }
            }
        } catch (error: RuntimeException) {
            SubDiag.log("secondary subtitle piece rejected: ${error::class.simpleName}: ${error.message}")
        }
    }

    /** A drawn shape's text is its coordinates, from a tag like \p1 up to \p0 or the end of the line. */
    private fun withoutDrawings(ass: String): String = buildString {
        var drawing = false
        var at = 0
        for (block in ASS_BLOCK_OR_LINE_END.findAll(ass)) {
            if (!drawing) append(ass, at, block.range.first)
            append(block.value)
            at = block.range.last + 1
            if (block.value == "\n") drawing = false
            ASS_DRAWING_TAG.findAll(block.value).lastOrNull()?.let { drawing = it.groupValues[1] != "0" }
        }
        if (!drawing) append(ass, at, ass.length)
    }

    private companion object {
        val BLANK_LINE = Regex("""\r?\n\r?\n""")
        val LINE_END = Regex("\n")
        val ASS_LINE = Regex("""^Dialogue:""", RegexOption.MULTILINE)

        val ASS_BLOCK_OR_LINE_END = Regex("""\{[^{}\n]*\}|\n""")
        val ASS_DRAWING_TAG = Regex("""\\p(\d)""")
    }
}
