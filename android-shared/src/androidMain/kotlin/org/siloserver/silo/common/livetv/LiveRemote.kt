package org.siloserver.silo.common.livetv

import android.content.Intent
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.session.MediaSession

enum class LiveRemoteAction { Channels, Controls, Next, Previous }

enum class LiveTransportAction { Guide, Toggle, Stop, Consume }

/** Consume the whole press so Media3 never handles the release or repeats a command. */
fun liveTransportAction(key: Int, action: Int, repeats: Int, paused: Boolean): LiveTransportAction? {
    val command = when (key) {
        KeyEvent.KEYCODE_GUIDE -> LiveTransportAction.Guide
        KeyEvent.KEYCODE_MEDIA_STOP -> LiveTransportAction.Stop
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> LiveTransportAction.Toggle
        KeyEvent.KEYCODE_MEDIA_PLAY -> if (paused) LiveTransportAction.Toggle else LiveTransportAction.Consume
        KeyEvent.KEYCODE_MEDIA_PAUSE -> if (paused) LiveTransportAction.Consume else LiveTransportAction.Toggle
        else -> return null
    }
    return if (action == KeyEvent.ACTION_DOWN && repeats == 0) command else LiveTransportAction.Consume
}

/** Directional navigation never changes stations. Only physical channel keys may do that. */
fun liveRemoteAction(key: Int, repeats: Int, visible: Boolean): LiveRemoteAction? {
    if (repeats != 0) return null
    return when (key) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> LiveRemoteAction.Next
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> LiveRemoteAction.Previous
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> LiveRemoteAction.Channels.takeUnless { visible }
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> LiveRemoteAction.Controls.takeUnless { visible }
        else -> null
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
