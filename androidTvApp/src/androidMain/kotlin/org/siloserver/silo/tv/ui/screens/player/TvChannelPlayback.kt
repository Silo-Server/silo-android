package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.common.player.ChannelDisplayMode
import org.siloserver.silo.common.player.video.ChannelPlaybackContext
import org.siloserver.silo.tv.cast.TvSiloCastPlayer
import kotlin.math.abs

/**
 * What a Live TV channel screen hands the TV player for one program: the
 * tuned file and the channel's position, where the player reports back, and
 * the channel's own remote keys. The channel screen mounts one player per
 * program, so a late report from the program before can never reach the next.
 */
class TvChannelPlayback(
    val context: ChannelPlaybackContext,
    /** The channel screen's display mode. It outlives this player, so the screen gives it back. */
    val display: ChannelDisplayMode,
    /** The file played to its end. */
    val onEnded: () -> Unit,
    /**
     * The play did not start, or broke; [transient] when the same start may work in a moment. [reason] is for the viewer.
     * [noStream]: every stream is taken.
     */
    val onStartFailed: (transient: Boolean, reason: String?, noStream: Boolean) -> Unit,
    /** Where the player is in the file and whether it plays, once it shows a picture. */
    val onPlayback: (positionSeconds: Double, playing: Boolean) -> Unit,
    /** The picture moves, or the viewer paused it, or it stood too long. Until then it can look like a frozen channel. */
    val onPictureMoves: () -> Unit,
    /** Hands out "go to live" while this player is mounted, null when it leaves. */
    val onTransport: (goToLive: (() -> Unit)?) -> Unit,
    /** Play or Pause from a headset or the lock screen. True when the rooms that play along take it. */
    val onSystemPress: (playing: Boolean) -> Boolean,
    /** As [onSystemPress], for a seek. Rooms that play together stay at live. */
    val onSystemSeek: () -> Unit,
    /** Hands out the player as a phone would see it in a film, null when it leaves. The channel is what phones control. */
    val onRemote: (TvSiloCastPlayer?) -> Unit,
)

/**
 * The player of a channel's program for a phone that knows only the program. Rooms that play the channel together take
 * Play and Pause, and don't rewind: they go by the channel, and not by the program's own session.
 */
internal class TvChannelProgram(
    private val player: TvSiloCastPlayer,
    private val channel: TvChannelPlayback,
    private val isPaused: () -> Boolean,
) : TvSiloCastPlayer by player {
    override fun handle(command: SiloCastControlCommand): Boolean {
        if (command.name == SiloCastControlCommand.Seek && !channel.context.maySeek()) return false
        val taken = when (command.name) {
            SiloCastControlCommand.Play -> channel.onSystemPress(true)
            SiloCastControlCommand.Pause -> channel.onSystemPress(false)
            SiloCastControlCommand.PlayPause -> channel.onSystemPress(isPaused())
            else -> false
        }
        return taken || player.handle(command)
    }
}

/** Reports from the player of one channel program back to its channel. */
@Composable
internal fun TvChannelPlaybackEffects(channel: TvChannelPlayback, viewModel: TvPlayerViewModel, player: Player?) {
    val latest by rememberUpdatedState(channel)
    val state by viewModel.presentationState.collectAsState()
    LaunchedEffect(viewModel) { viewModel.channelEnded.collect { latest.onEnded() } }
    // A stream that ended short of its file is a play that failed.
    LaunchedEffect(viewModel) { viewModel.channelBroke.collect { latest.onStartFailed(true, null, false) } }
    // A start that failed, or a play that broke and could not recover: the
    // channel screen takes over and tries again by its own rules.
    val failed = state.error != null && !state.isLoading
    val reason = state.error?.let { tvPlayerErrorText(it, state.errorRes) }
    LaunchedEffect(failed) { if (failed) latest.onStartFailed(viewModel.channelFailureTransient, reason, viewModel.channelHasNoStream) }
    LaunchedEffect(viewModel) {
        viewModel.playbackClock.collect { clock ->
            val current = viewModel.uiState.value
            if (!current.awaitingFirstFrame) latest.onPlayback(clock.position, current.isPlaying && !current.isPaused)
        }
    }
    // The first frame can be there seconds before the next one, while the TV changes its display mode and the
    // sound waits for it. The player's clock stands still then.
    LaunchedEffect(viewModel, player) {
        if (player == null) return@LaunchedEffect
        viewModel.uiState.first { !it.awaitingFirstFrame }
        player.awaitMovingPicture()
        latest.onPictureMoves()
    }
    DisposableEffect(viewModel) {
        latest.onTransport(viewModel::goToLive)
        onDispose { latest.onTransport(null) }
    }
}

/** Returns once the player's clock runs or the viewer has paused, at the latest after [PICTURE_WAIT_MS]. */
internal suspend fun Player.awaitMovingPicture() {
    val start = currentPosition
    withTimeoutOrNull(PICTURE_WAIT_MS) {
        while (playWhenReady && abs(currentPosition - start) < MOVED_MS) delay(MOVED_MS)
    }
}

private const val PICTURE_WAIT_MS = 10_000L

/** About one frame of a film. */
private const val MOVED_MS = 40L
