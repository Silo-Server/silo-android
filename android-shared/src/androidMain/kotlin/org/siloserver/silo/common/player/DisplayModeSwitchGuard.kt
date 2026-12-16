package org.siloserver.silo.common.player

import android.os.SystemClock
import android.view.KeyEvent

/**
 * Ignores a media-key pause that arrives while the HDMI link is settling after
 * Silo switches the display mode.
 *
 * Applying a mode makes most sinks re-handshake HDMI. On a Fire TV Cube into
 * an AV receiver, that re-handshake was seen to deliver a pause key to the
 * media session about half a second later, with nobody touching the remote
 * (most likely HDMI-CEC). Playback then sat paused behind a black or frozen
 * frame until the viewer pressed play. While solo playback is advancing, a
 * deliberate pause during this window also requires a second press later.
 */
object DisplayModeSwitchGuard {
    const val LOG_TAG = "SiloModeSwitchGuard"

    /** How long after a mode switch a media-key pause is treated as noise. */
    const val SETTLE_WINDOW_MS = 3_000L

    @Volatile
    private var lastSwitchAtMs: Long? = null

    private var soloPlaybackActive = false

    /** Called on the main thread when the TV installs or releases its key handler. */
    fun setSoloPlaybackActive(active: Boolean) {
        soloPlaybackActive = active
        lastSwitchAtMs = null
    }

    /** Records a switch only while the solo player owns the remote. */
    fun markSwitched(nowMs: Long = SystemClock.elapsedRealtime()) {
        if (soloPlaybackActive) lastSwitchAtMs = nowMs
    }

    fun isSettling(nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val at = lastSwitchAtMs ?: return false
        return nowMs - at in 0 until SETTLE_WINDOW_MS
    }

    /**
     * Only filter while playback is advancing. A viewer can still cancel
     * pending playback during startup or a rebuffer.
     */
    fun shouldIgnorePauseKey(
        keyCode: Int,
        isPlaying: Boolean,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean =
        isPlaying &&
            (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) &&
            isSettling(nowMs)
}
