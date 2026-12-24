package org.siloserver.silo.common.player

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.domain.player.BufferingWaitCause

/**
 * A lost connection as the viewer sees it, shared by the phone and TV players:
 * [reconnecting] while playback stands still because of one, then [onLost]
 * once the wait has used up [BUDGET_MS].
 *
 * It listens to the same player events as the buffering-quality controller. A
 * wait counts when media requests fail or the device is offline, so nothing
 * shows while playback still runs from its buffer. It lasts until playback
 * runs again, also across the player giving up and the same route reopening.
 *
 * The time counts only while the viewer wants to play and the connection is
 * still away, not while the buffer fills again. A drop soon after a recovery
 * goes on with what is left of it. Main thread only.
 */
class PlaybackReconnect(
    private val scope: CoroutineScope,
    private val playback: () -> Playback,
    private val onLost: () -> Unit,
) : BufferingPlaybackEventSink {

    /** What the wait depends on besides the player's events. */
    class Playback(
        /** False for a download, which needs no connection, and once playback has failed. */
        val streams: Boolean,
        val paused: Boolean,
        /** The player gave up on its requests, and the app waits before it opens the route again. */
        val waitsForServer: Boolean,
        /** A Watch Party decides itself when a member who lost the connection leaves. */
        val inWatchParty: Boolean,
    )

    private val _reconnecting = MutableStateFlow(false)
    val reconnecting: StateFlow<Boolean> = _reconnecting.asStateFlow()

    private var waiting = false
    private var trouble = false
    private var remainingMs = BUDGET_MS
    private var countdown: Job? = null
    private var settling: Job? = null

    override fun onWaiting(cause: BufferingWaitCause) {
        waiting = true
        if (trouble) begin()
    }

    override fun onTransportErrorStart() {
        trouble = true
        if (waiting) begin()
    }

    override fun onTransportErrorEnd() {
        trouble = false
        if (playback().paused) end()
    }

    override fun onPlaying() {
        waiting = false
        end()
        if (remainingMs == BUDGET_MS || settling?.isActive == true) return
        settling = scope.launch {
            delay(SETTLED_AFTER_MS)
            remainingMs = BUDGET_MS
        }
    }

    /** Also the player giving up after an error, which ends nothing: the route reopens. */
    override fun onPause(ended: Boolean) {
        waiting = false
        if (ended || playback().paused) end()
    }

    override fun onSeek() = Unit

    /** The player gave up on its media requests, and the app now waits for the server. */
    fun onOutage() = begin()

    /**
     * A new load gets the whole budget, and the old stream's trouble isn't its own.
     * A device that is still offline is announced again with the new stream.
     */
    fun reset() {
        end()
        waiting = false
        trouble = false
        settling?.cancel()
        remainingMs = BUDGET_MS
    }

    private fun begin() {
        val now = playback()
        if (_reconnecting.value || !now.streams) return
        Log.i(TAG, "reconnecting: playback waits for the connection, ${remainingMs / 1000} s left")
        settling?.cancel()
        _reconnecting.value = true
        if (now.inWatchParty) return
        countdown = scope.launch {
            while (remainingMs > 0) {
                delay(TICK_MS)
                val current = playback()
                if (!current.streams) return@launch end()
                if (!current.paused && (trouble || current.waitsForServer)) remainingMs -= TICK_MS
            }
            Log.w(TAG, "reconnecting: gave up")
            onLost()
        }
    }

    private fun end() {
        countdown?.cancel()
        _reconnecting.value = false
    }

    companion object {
        /** How long Apple's player keeps trying, its twelve waits added up. */
        const val BUDGET_MS: Long = 135_000L

        /** Playback that runs this long after a recovery earns the whole budget again. */
        const val SETTLED_AFTER_MS: Long = 30_000L

        private const val TICK_MS = 1_000L
        private const val TAG = "PlaybackReconnect"

        val NOTICE = PlayerNotice(
            message = "The connection to the server was lost. Playback will continue where you left off.",
            tone = NoticeTone.Warning,
            messageRes = R.string.player_notice_reconnectingBody,
            titleRes = R.string.player_notice_reconnectingTitle,
        )
    }
}
