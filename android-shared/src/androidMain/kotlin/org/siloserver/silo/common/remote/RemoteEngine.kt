package org.siloserver.silo.common.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate

/**
 * The Media3 player behind a [RemotePlayer]: its exact position, and short stops that leave the
 * screen's own Play and Pause alone. The player UI reads its position twice a second, which is far
 * too coarse for two rooms that can hear each other.
 */
class RemoteEngine(
    private val paused: () -> Boolean,
    /** This player's title plays on other screens too. */
    private val grouped: () -> Boolean,
    /** Maps a player position to the title's own clock. Null while a new stream takes over. */
    private val sourcePosition: (playerMs: Long) -> Double?,
) {
    private var engine: Player? = null
    private var gate: PlayWhenReadyReconciliationGate? = null

    /** The picture waits for its leader. The viewer sees a player that plays, and its buttons should say so. */
    var held by mutableStateOf(false)
        private set
    /** Unplugged headphones or another app stopped the player for good. Media3 says so even while it stands still. */
    private var soundLost = false

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) soundLost = false else if (reason in soundLosses) soundLost = true
        }
    }

    /** [gate] tells the changes made here from those of a headset or the lock screen. */
    fun bind(engine: Player?, gate: PlayWhenReadyReconciliationGate) {
        this.gate = gate
        if (this.engine === engine) return
        this.engine?.removeListener(listener)
        this.engine = engine
        soundLost = false
        engine?.addListener(listener)
    }

    fun position(): Double? = engine?.takeIf { it.mediaItemCount > 0 }?.let { sourcePosition(it.currentPosition) }

    fun ready(): Boolean = engine?.playbackState == Player.STATE_READY

    fun speed(): Double = engine?.playbackParameters?.speed?.toDouble() ?: 1.0

    /** The device took the sound away. The player's own Play state does not show that. */
    fun interrupted(): Boolean {
        val player = engine?.takeIf { !paused() } ?: return false
        return soundLost || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
    }

    /** A picture that is let go plays again, unless it lost its sound meanwhile. It would play aloud. */
    fun hold(held: Boolean) {
        if (this.held == held || held && interrupted()) return
        this.held = held
        setPlaying(!held && !paused() && !soundLost)
    }

    /** Whether a stream that replaces the current one starts to play. */
    fun mountsPlaying(): Boolean = !paused() && !held && !(soundLost && grouped())

    /** What a headset or lock-screen button asks for. A held player looks stopped to them, so their Pause comes in as Play. */
    fun pressed(playing: Boolean): String = if (playing && !held) "play" else "pause"

    /** Plays this instant. The screen's own Play state follows, a frame or two later. False when it was told to already. */
    fun start(): Boolean = setPlaying(true)

    /** Straight to the player, because every hop on the way there takes a different time. */
    private fun setPlaying(playing: Boolean): Boolean {
        val player = engine?.takeIf { it.playWhenReady != playing } ?: return false
        if (gate?.requestProgrammaticChange(playing) == true) player.playWhenReady = playing
        return true
    }

    private companion object {
        val soundLosses = setOf(
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
            Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG,
        )
    }
}

/** Follows engine swaps. */
@Composable
fun RemoteEngine.Bind(engine: Player?, gate: PlayWhenReadyReconciliationGate) {
    DisposableEffect(this, engine, gate) {
        bind(engine, gate)
        onDispose { bind(null, gate) }
    }
}
