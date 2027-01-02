package org.siloserver.silo.common.player.subtitle

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.playback.isBitmapSubtitleCodecFamily

/**
 * The second subtitle, drawn above the selected one. The app reads and times
 * it itself, so choosing one changes neither the player's tracks nor the
 * server's plan. It lasts for one media file and is never saved.
 */
@OptIn(UnstableApi::class)
class SecondarySubtitles(
    private val scope: CoroutineScope,
    private val loader: SecondarySubtitleLoader,
    playback: Flow<Playback>,
    private val onLoadFailed: () -> Unit,
) {
    data class Playback(
        /** Names the media file; null while the next one loads. */
        val file: Any?,
        val rows: List<PlayerSubtitleInfo>,
        /** Whether a first subtitle shows, saved or live. */
        val primaryOn: Boolean,
        /** Its row; null when only the player lists that track, or while an AI subtitle has no file yet. */
        val primary: PlayerSubtitleInfo?,
        /** False while the first subtitle can still go back to what it was. */
        val primarySettled: Boolean,
        /** How often the timing of each sync key has changed. */
        val cueRevisions: Map<String, Int>,
    )

    data class State(
        /** The rows that can be second, the primary among them; empty while there is none to choose. */
        val choices: List<PlayerSubtitleInfo> = emptyList(),
        val primary: PlayerSubtitleInfo? = null,
        val selected: PlayerSubtitleInfo? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _shownTrack = MutableStateFlow<ClockedCueTrack?>(null)

    /** What has been read of [State.selected] so far. Apart from [state], so a file that is still arriving redraws no menu. */
    val shownTrack: StateFlow<ClockedCueTrack?> = _shownTrack.asStateFlow()

    private var playing: Playback? = null

    /** The viewer's choice. A first subtitle that isn't settled can hide it, but not end it. */
    @Volatile
    private var choice: PlayerSubtitleInfo? = null
    private var track: ClockedCueTrack? = null
    private var cueRevision = 0
    private var loading: Job? = null

    init {
        scope.launch { playback.distinctUntilChanged().collect(::onPlayback) }
    }

    fun select(row: PlayerSubtitleInfo) {
        val state = _state.value
        val chosen = state.choices.firstOrNull { it.isSameTrackAs(row) } ?: return
        if (chosen.isSameTrackAs(state.primary) || chosen.isSameTrackAs(state.selected)) return
        clear()
        choice = chosen
        load(chosen)
        publish()
    }

    fun clear() {
        loading?.cancel()
        choice = null
        track = null
        publish()
    }

    private fun load(row: PlayerSubtitleInfo) {
        loading?.cancel()
        cueRevision = cueRevisionOf(row)
        // Lines already on screen stay until all the new ones are there.
        val replaces = track != null
        loading = scope.launch {
            var read: ClockedCueTrack? = null
            try {
                // The row can be republished under a new session while it loads.
                loader.load(row = { choice ?: row }) { soFar ->
                    read = soFar
                    if (!replaces) launch { show(soFar) }
                }
                show(read)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                fail()
            } catch (_: OutOfMemoryError) {
                // As Media3's own loader does: a file too big for this device costs only the subtitle.
                fail()
            }
        }
    }

    private fun fail() {
        clear()
        onLoadFailed()
    }

    private fun show(read: ClockedCueTrack?) {
        track = read
        publish()
    }

    private fun onPlayback(now: Playback) {
        if (now.file == null) return
        val sameFile = now.file == playing?.file
        playing = now
        val chosen = now.rows.firstOrNull { it.canBeSecondary() && it.isSameTrackAs(choice) }
        if (chosen == null || !sameFile) return clear()
        if (now.primarySettled && !now.leavesRoomFor(chosen)) return clear()
        choice = chosen
        if (cueRevisionOf(chosen) != cueRevision) load(chosen)
        publish()
    }

    private fun publish() {
        val now = playing ?: return
        val choices = if (now.primaryOn) now.rows.filter(PlayerSubtitleInfo::canBeSecondary) else emptyList()
        val shown = choice?.takeIf { now.leavesRoomFor(it) }
        _state.value = State(
            choices = if (choices.all { it.isSameTrackAs(now.primary) }) emptyList() else choices,
            primary = now.primary,
            selected = shown,
        )
        _shownTrack.value = track.takeIf { shown != null }
    }

    private fun Playback.leavesRoomFor(row: PlayerSubtitleInfo) = primaryOn && !row.isSameTrackAs(primary)

    private fun cueRevisionOf(row: PlayerSubtitleInfo) = row.syncKey?.let { playing?.cueRevisions?.get(it) } ?: 0
}

/** Where the whole track can be read as a file, apart from the stream. */
internal val PlayerSubtitleInfo.fileUrl: String?
    get() = sidecarUrl ?: url.ifBlank { null }

private fun PlayerSubtitleInfo.canBeSecondary(): Boolean =
    fileUrl != null && !unplayable && !isBitmapSubtitleCodecFamily(codec)

/** The same track, also after a replan gave it another address or place in the list. */
private fun PlayerSubtitleInfo.isSameTrackAs(other: PlayerSubtitleInfo?): Boolean = other != null && when {
    // First: a new plan names a downloaded track by this alone.
    serverTrackId != null && other.serverTrackId != null -> serverTrackId == other.serverTrackId
    downloadId != null || other.downloadId != null -> downloadId == other.downloadId
    else -> index == other.index && url == other.url
}
