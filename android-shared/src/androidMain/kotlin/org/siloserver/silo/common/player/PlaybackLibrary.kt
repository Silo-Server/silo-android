package org.siloserver.silo.common.player

import android.content.Intent
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession

/**
 * What an app adds to [SiloPlaybackService]: a library other apps can browse
 * and play from, such as Android Auto. The phone binds one; TV binds none, and
 * its session then answers every library request with "not supported".
 */
@UnstableApi
interface PlaybackLibrary {
    val callback: PlaybackLibraryCallback

    /** The service's session is up; it lasts until [onSessionReleased]. */
    fun onSessionCreated(session: MediaLibrarySession)

    fun onSessionReleased()

    /** Whether what is playing goes on after the app is swiped away. */
    fun keepsPlayingWithoutApp(): Boolean
}

/**
 * The service's session callback. It swallows a media-key pause that reaches
 * the session while the HDMI link is settling after a display mode switch; see
 * [DisplayModeSwitchGuard]. Every other media button falls through to Media3's
 * own handling.
 */
@UnstableApi
open class PlaybackLibraryCallback : MediaLibrarySession.Callback {
    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent,
    ): Boolean {
        val key = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            ?: return false
        return DisplayModeSwitchGuard.shouldIgnorePauseKey(
            event = key,
            playWhenReady = session.player.playWhenReady,
            controllerPackage = controllerInfo.packageName,
        )
    }
}
