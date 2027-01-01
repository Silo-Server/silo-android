package org.siloserver.silo.android.ui.screens.player

import androidx.compose.runtime.Composable
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate
import org.siloserver.silo.common.player.video.ChannelPlaybackContext

/**
 * What a Live TV channel screen hands the player for one program: the tuned
 * file and the channel's position, and where the player reports back. The
 * channel screen mounts one player per program, so a late report from the
 * program before can never reach the next one.
 */
class MobileChannelPlayback(
    val context: ChannelPlaybackContext,
    /** The file played to its end. */
    val onEnded: () -> Unit,
    /**
     * The play did not start, or broke; [transient] when the same start may work in a moment. [reason] is for the viewer.
     * [noStream]: every stream is taken.
     */
    val onStartFailed: (transient: Boolean, reason: String?, noStream: Boolean) -> Unit,
    /** Where the player is in the file and whether it plays, once it shows a picture. */
    val onPlayback: (positionSeconds: Double, playing: Boolean) -> Unit,
    /** Hands out "go to live" while this player is mounted, null when it leaves. */
    val onTransport: (goToLive: (() -> Unit)?) -> Unit,
    /** Play or Pause from a headset or the lock screen. True when the rooms that play along take it. */
    val onSystemPress: (playing: Boolean) -> Boolean,
    /** As [onSystemPress], for a seek. Rooms that play together stay at live. */
    val onSystemSeek: () -> Unit,
)

/**
 * A pause or play from outside the app, such as a headset's, is the viewer's as much as one on its own button.
 * The channel has to know, or its next program starts by itself. A pause the system makes, for a call or for
 * another app's sound, and the player's own changes are none of the viewer's: [change] says which it is.
 */
internal fun PlayerViewModel.takeOutsidePlayPause(
    playWhenReady: Boolean,
    change: PlayWhenReadyReconciliationGate.CallbackDecision,
) {
    if (!change.shouldReconcile || uiState.value.isPaused != playWhenReady) return
    if (playWhenReady) remoteUnpause() else remotePause()
}
