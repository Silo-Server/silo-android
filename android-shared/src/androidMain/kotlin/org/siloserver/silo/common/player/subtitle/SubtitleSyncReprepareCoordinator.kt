package org.siloserver.silo.common.player.subtitle

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val SUBTITLE_SYNC_REPREPARE_DEBOUNCE_MS = 350L

@UnstableApi
internal fun isSsaOrAssTextFormat(format: Format): Boolean =
    format.sampleMimeType == MimeTypes.TEXT_SSA || format.codecs == MimeTypes.TEXT_SSA

/**
 * Whether Media3's cue-based text pipeline is actively rendering at least one
 * selected subtitle track whose already-parsed cues require a MediaItem
 * reprepare to reflect a new subtitle sync offset.
 *
 * Returns `false` when text tracks are disabled, when no text track is
 * selected, or when every selected text track is ASS/SSA currently rendered
 * live by libass (which applies the offset on every rendered frame).
 */
@UnstableApi
internal fun shouldReprepareForSubtitleSync(
    textDisabled: Boolean,
    selectedTextFormats: List<Format>,
    libassRenderingSelectedTrack: Boolean,
): Boolean {
    if (textDisabled || selectedTextFormats.isEmpty()) return false
    if (libassRenderingSelectedTrack && selectedTextFormats.all(::isSsaOrAssTextFormat)) {
        return false
    }
    return true
}

@UnstableApi
internal fun shouldReprepareForSubtitleSync(
    player: Player,
    libassRenderingSelectedTrack: Boolean,
): Boolean {
    val textDisabled = C.TRACK_TYPE_TEXT in player.trackSelectionParameters.disabledTrackTypes
    if (textDisabled) return false
    val selectedTextFormats = buildList {
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (trackIndex in 0 until group.length) {
                if (group.isTrackSelected(trackIndex)) {
                    add(group.getTrackFormat(trackIndex))
                }
            }
        }
    }
    return shouldReprepareForSubtitleSync(
        textDisabled = false,
        selectedTextFormats = selectedTextFormats,
        libassRenderingSelectedTrack = libassRenderingSelectedTrack,
    )
}

/**
 * Coordinates debounced and deferred MediaItem reparses when the subtitle sync
 * offset changes.
 *
 * - Never reprepares while subtitles are Off or rendered live by libass.
 * - Tracks the offset with which the currently mounted item was parsed, so an
 *   adjustment made while Off or on libass triggers a single reparse if the
 *   viewer later enables a cue-based track (SRT/VTT/PGS) on the same item.
 * - Debounces rapid sync stepping into one reprepare, and cancels pending work
 *   across media transitions so a step on one item never reloads the next.
 */
@UnstableApi
internal class SubtitleSyncReprepareCoordinator(
    private val scope: CoroutineScope,
    private val debounceMs: Long = SUBTITLE_SYNC_REPREPARE_DEBOUNCE_MS,
    private val isPlayerActive: () -> Boolean,
    private val hasMountedMedia: () -> Boolean = isPlayerActive,
    private val needsCueReparseNow: () -> Boolean,
    private val onReprepare: (Int) -> Unit,
) {
    private var currentOffsetMs: Int = 0
    private var parsedOffsetMs: Int = 0
    private var debounceJob: Job? = null

    fun initializeOffset(offsetMs: Int) {
        currentOffsetMs = offsetMs
        parsedOffsetMs = offsetMs
    }

    fun onOffsetChanged(offsetMs: Int) {
        currentOffsetMs = offsetMs
        debounceJob?.cancel()
        debounceJob = null
        if (!hasMountedMedia()) {
            parsedOffsetMs = offsetMs
            return
        }
        if (!isPlayerActive()) return
        if (currentOffsetMs == parsedOffsetMs) return
        if (!needsCueReparseNow()) return
        scheduleDebouncedReprepare()
    }

    fun onMediaItemTransition() {
        debounceJob?.cancel()
        debounceJob = null
        parsedOffsetMs = currentOffsetMs
    }

    fun onTracksChanged() {
        reparseIfDirtyAndActive()
    }

    fun onPlaybackStateChanged() {
        if (!hasMountedMedia()) {
            debounceJob?.cancel()
            debounceJob = null
            parsedOffsetMs = currentOffsetMs
            return
        }
        reparseIfDirtyAndActive()
    }

    fun cancel() {
        debounceJob?.cancel()
        debounceJob = null
    }

    private fun reparseIfDirtyAndActive() {
        if (!isPlayerActive()) return
        if (currentOffsetMs == parsedOffsetMs) return
        if (debounceJob?.isActive == true) return
        if (!needsCueReparseNow()) return
        executeReprepareNow()
    }

    private fun scheduleDebouncedReprepare() {
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(debounceMs)
            debounceJob = null
            if (!hasMountedMedia()) {
                parsedOffsetMs = currentOffsetMs
                return@launch
            }
            if (!isPlayerActive()) return@launch
            if (currentOffsetMs == parsedOffsetMs) return@launch
            if (!needsCueReparseNow()) return@launch
            executeReprepareNow()
        }
    }

    private fun executeReprepareNow() {
        val offsetToApply = currentOffsetMs
        parsedOffsetMs = offsetToApply
        onReprepare(offsetToApply)
    }
}
