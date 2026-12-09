package org.siloserver.silo.common.player.debug

/**
 * Process-wide mirror of the player screen's error banner for
 * [PlaybackDebugReceiver]. Screen-level failures (e.g. a terminal server plan
 * like `no_alternate_version`) never reach the Media3 [androidx.media3.common.Player],
 * which just sits idle — so a scripted test polling player state alone can't
 * distinguish "starting up" from "failed with an on-screen error". The player
 * ViewModels publish their `uiState.error` here; the receiver reports it as
 * `screenError` in the status JSON.
 */
object PlaybackDebugState {
    @Volatile
    var screenError: String? = null

    // The seek bar renders from the ViewModel's uiState, not from the raw
    // Media3 player — a growing transcode manifest makes the two disagree, so
    // scripted tests need the screen's view of position/duration too.
    @Volatile
    var screenPositionSec: Double? = null

    @Volatile
    var screenDurationSec: Double? = null

    /**
     * What subtitle brightness the player is drawing at, for scripted HDR and
     * Dolby Vision checks over adb: the decoder's standard, the range it
     * resolved to on this display, the stored per-range values and the
     * effective percentage. Null while no player is open.
     */
    data class SubtitleBrightness(
        val decodedDynamicRange: String,
        val activeDynamicRange: String,
        val sdr: Int,
        val hdr: Int,
        val dolbyVision: Int,
        val effectivePercent: Int,
    )

    @Volatile
    var subtitleBrightness: SubtitleBrightness? = null
}
