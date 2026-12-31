package org.siloserver.silo.common.livetv

import android.content.Intent
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class LiveRemoteAction { Controls, Next, Previous, LastChannel, Info, Subtitles, Audio }

enum class LiveTransportAction { Guide, Toggle, Stop, SkipBack, SkipForward, Consume }

/** Consume the whole press so Media3 never handles the release or repeats a command. */
fun liveTransportAction(key: Int, action: Int, repeats: Int, paused: Boolean): LiveTransportAction? {
    val command = when (key) {
        KeyEvent.KEYCODE_GUIDE -> LiveTransportAction.Guide
        KeyEvent.KEYCODE_MEDIA_STOP -> LiveTransportAction.Stop
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> LiveTransportAction.Toggle
        KeyEvent.KEYCODE_MEDIA_PLAY -> if (paused) LiveTransportAction.Toggle else LiveTransportAction.Consume
        KeyEvent.KEYCODE_MEDIA_PAUSE -> if (paused) LiveTransportAction.Consume else LiveTransportAction.Toggle
        // By the profile's own steps, as in the library player.
        KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> LiveTransportAction.SkipBack
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> LiveTransportAction.SkipForward
        else -> return null
    }
    return if (action == KeyEvent.ACTION_DOWN && repeats == 0) command else LiveTransportAction.Consume
}

/**
 * What a key does over the player besides moving focus. Up and Down are [LiveVerticalPress]'s, Left and Right over
 * the bare picture [LiveSidewaysPress]'s, and only the physical channel keys change the station.
 */
fun liveRemoteAction(key: Int, repeats: Int, visible: Boolean): LiveRemoteAction? {
    if (repeats != 0) return null
    return when (key) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> LiveRemoteAction.Next
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> LiveRemoteAction.Previous
        KeyEvent.KEYCODE_LAST_CHANNEL -> LiveRemoteAction.LastChannel
        KeyEvent.KEYCODE_INFO -> LiveRemoteAction.Info
        KeyEvent.KEYCODE_CAPTIONS -> LiveRemoteAction.Subtitles
        KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> LiveRemoteAction.Audio
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
            LiveRemoteAction.Controls.takeUnless { visible }
        else -> null
    }
}

/**
 * A press where a tap and a hold mean different things. A tap acts on release, so nothing moves under a press
 * that turns out to be a hold. The hold is timed here: remotes repeat a held key at their own pace, and some
 * not at all. Everything until the release belongs to the press.
 */
sealed class LiveHeldPress(
    private val scope: CoroutineScope,
    private val keys: Set<Int>,
    private val holdMs: Long,
    private val isActive: () -> Boolean,
    private val onTap: (key: Int) -> Unit,
    private val onHold: (key: Int) -> Unit,
) {
    private var pressed: Int? = null
    private var held = false
    private var timer: Job? = null

    /**
     * Whether the event belongs to such a press, and must go no further. [heldMs] is how long the key was
     * down by the system's own clock: a busy main thread can see the release before the timer here has run.
     */
    fun handle(key: Int, action: Int, repeats: Int, canceled: Boolean = false, heldMs: Long = 0): Boolean {
        if (key !in keys) return false
        if (action == KeyEvent.ACTION_DOWN && repeats == 0) {
            drop()
            if (!isActive()) return false
            pressed = key
            timer = scope.launch {
                awaitHold(holdMs)
                if (!isActive()) return@launch
                held = true
                onHold(key)
            }
            return true
        }
        if (pressed != key) return false
        if (action == KeyEvent.ACTION_UP) {
            val counts = !held && !canceled && isActive()
            drop()
            if (counts) if (heldMs >= holdMs) onHold(key) else onTap(key)
        }
        return true
    }

    /** The press does nothing more, and is still kept from everybody else until its release. */
    fun spend() {
        timer?.cancel()
        timer = null
        held = true
    }

    fun drop() {
        timer?.cancel()
        timer = null
        pressed = null
        held = false
    }

    companion object {
        /** One or two frames, for a release that is already on its way. */
        private const val RELEASE_ROOM_MS = 32L

        /** Returns once a key that went down just now counts as held for [holdMs]. */
        suspend fun awaitHold(holdMs: Long) {
            delay(holdMs)
            // Late means the main thread was busy, and a release may be waiting behind this. Let it in first.
            while (true) {
                val from = System.nanoTime()
                delay(RELEASE_ROOM_MS)
                if ((System.nanoTime() - from) / 1_000_000 < 2 * RELEASE_ROOM_MS) break
            }
        }
    }
}

/** Up and Down over a channel. A hold opens the channel list, which does not scroll with it. */
class LiveVerticalPress(scope: CoroutineScope, isActive: () -> Boolean, onTap: (key: Int) -> Unit, onHold: () -> Unit) :
    LiveHeldPress(scope, setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN), HOLD_MS, isActive, onTap, { onHold() }) {
    companion object {
        /** Longer than the hold on Left and Right: a slow press must stay a press. Apple TV uses the same. */
        const val HOLD_MS = 500L
    }
}

/** Left and Right over the bare picture: a tap skips, and a hold runs along the channel. */
class LiveSidewaysPress(scope: CoroutineScope, isActive: () -> Boolean, onTap: (key: Int) -> Unit, onHold: (key: Int) -> Unit) :
    LiveHeldPress(scope, setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT), HOLD_MS, isActive, onTap, onHold) {
    companion object {
        /** The library player on TV uses the same. */
        const val HOLD_MS = 300L
    }
}

/**
 * Two presses of Play/Pause within a moment go to the last channel. The first has paused already, so an
 * ordinary press never waits.
 */
class LiveDoublePress {
    private var firstAt: Long? = null

    /** Whether the press at [atMs] is the second of two. */
    fun press(atMs: Long): Boolean {
        val first = firstAt
        val double = first != null && atMs - first <= WINDOW_MS
        firstAt = if (double) null else atMs
        return double
    }

    fun forget() {
        firstAt = null
    }

    companion object {
        const val WINDOW_MS = 400L
    }
}

/**
 * Quick skips on a channel. The first press jumps at once, and those that follow
 * within a moment make one more jump together, so a run of them stops only twice.
 */
class LiveSkipBurst(private val scope: CoroutineScope) {
    private var window: Job? = null
    private var waiting = 0.0

    fun press(seconds: Double, skip: (Double) -> Unit) {
        val follows = window?.isActive == true
        if (follows) waiting += seconds else skip(seconds)
        window?.cancel()
        window = scope.launch {
            delay(WINDOW_MS)
            val rest = waiting
            waiting = 0.0
            if (rest != 0.0) skip(rest)
        }
    }

    fun drop() {
        window?.cancel()
        window = null
        waiting = 0.0
    }

    companion object {
        /** The library player on TV uses the same. */
        const val WINDOW_MS = 350L
    }
}

/** Some TV remotes send buttons straight to the active session, skipping Activity.dispatchKeyEvent. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class LiveMediaButtons : MediaSession.Callback {
    var dispatch: ((KeyEvent) -> Boolean)? = null

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent,
    ): Boolean {
        val handle = dispatch ?: return false
        val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
        return handle(key)
    }

    companion object {
        // Scheduled channels use the existing service session. Library playback leaves dispatch unset.
        val scheduled = LiveMediaButtons()
    }
}
