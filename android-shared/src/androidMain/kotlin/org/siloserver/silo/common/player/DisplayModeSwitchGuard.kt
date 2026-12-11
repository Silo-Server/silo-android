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
 * frame until the viewer pressed play. A pause the viewer means to make in
 * the first moments after a mode switch is rare, and they can press it again.
 */
object DisplayModeSwitchGuard {
    const val LOG_TAG = "SiloModeSwitchGuard"

    /** How long after a mode switch a media-key pause is treated as noise. */
    const val SETTLE_WINDOW_MS = 3_000L

    @Volatile
    private var lastSwitchAtMs: Long? = null

    /** Records that a display mode was just applied. */
    fun markSwitched(nowMs: Long = SystemClock.elapsedRealtime()) {
        lastSwitchAtMs = nowMs
    }

    fun isSettling(nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val at = lastSwitchAtMs ?: return false
        return nowMs - at in 0 until SETTLE_WINDOW_MS
    }

    /**
     * True when [keyCode] would pause playback that should be running and the
     * link is still settling. Play keys, other keys and an already paused
     * player are never affected.
     */
    fun shouldIgnorePauseKey(
        keyCode: Int,
        playWhenReady: Boolean,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean =
        playWhenReady &&
            (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) &&
            isSettling(nowMs)

    /** Test hook: forgets the last switch. */
    internal fun reset() {
        lastSwitchAtMs = null
    }
}
