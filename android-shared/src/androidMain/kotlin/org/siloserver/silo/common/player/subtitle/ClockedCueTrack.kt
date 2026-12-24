package org.siloserver.silo.common.player.subtitle

import android.text.Html
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.siloserver.silo.playback.LiveSubtitleCoordinator
import org.siloserver.silo.playback.LiveSubtitleCue

/**
 * Text that isn't a track of the playing media, so the player's clock says
 * when each cue shows rather than Media3's text renderer. Times are the source
 * file's, as in a sidecar.
 */
@UnstableApi
class ClockedCueTrack(cues: List<TimedCue>) {
    class TimedCue(val startUs: Long, val endUs: Long, val cue: Cue)

    private val cues = cues.sortedBy(TimedCue::startUs)

    /** The latest end among each cue and those before it, which ends the walk back in [cuesAt]. */
    private val latestEndUs = LongArray(this.cues.size).also { latest ->
        this.cues.forEachIndexed { i, cue -> latest[i] = maxOf(cue.endUs, if (i == 0) Long.MIN_VALUE else latest[i - 1]) }
    }

    /** The cues on screen at [sourceTimeUs], the earliest first. */
    fun cuesAt(sourceTimeUs: Long): List<Cue> {
        val firstLater = -1 - cues.binarySearch { if (it.startUs <= sourceTimeUs) -1 else 1 }
        val showing = ArrayList<Cue>()
        for (i in firstLater - 1 downTo 0) {
            if (latestEndUs[i] <= sourceTimeUs) break
            if (cues[i].endUs > sourceTimeUs) showing += cues[i].cue
        }
        return showing.asReversed()
    }
}

/**
 * The lines to draw, null while there are none. Each is parsed once, off the
 * main thread, although every batch comes with all the lines before it.
 */
@UnstableApi
fun Flow<LiveSubtitleCoordinator.State>.liveCueTracks(
    parseOn: CoroutineDispatcher = Dispatchers.Default,
): Flow<ClockedCueTrack?> {
    val lines = map { it.track?.cues }.distinctUntilChanged().conflate()
    return flow {
        var parsed = emptyMap<LiveSubtitleCue, ClockedCueTrack.TimedCue>()
        lines.collect { cues ->
            parsed = cues.orEmpty().associateWith { parsed[it] ?: it.parse() }
            emit(cues?.let { ClockedCueTrack(parsed.values.toList()) })
        }
    }.flowOn(parseOn)
}

/** Position and style codes such as {\an8}, which SubRip files carry and the finished subtitle doesn't show. */
private val OverrideCodes = Regex("""\{\\[^}]*\}""")

/** The line keeps the markup of the subtitle it was made from, as SubRip does. */
@UnstableApi
private fun LiveSubtitleCue.parse() = ClockedCueTrack.TimedCue(
    startUs = (startSeconds * 1_000_000).toLong(),
    endUs = (endSeconds * 1_000_000).toLong(),
    cue = Cue.Builder().setText(Html.fromHtml(text.replace(OverrideCodes, "").replace("\n", "<br>"), Html.FROM_HTML_MODE_LEGACY)).build(),
)
