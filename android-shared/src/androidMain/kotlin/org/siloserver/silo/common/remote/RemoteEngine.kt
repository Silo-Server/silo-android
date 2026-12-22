package org.siloserver.silo.common.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.media3.common.Player
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate

/**
 * The Media3 player behind a [RemotePlayer]: its exact position, and short stops that leave the
 * screen's own Play and Pause alone. The player UI reads its position twice a second, which is far
 * too coarse for two rooms that can hear each other.
 */
class RemoteEngine(
    private val paused: () -> Boolean,
    /** Maps a player position to the title's own clock. Null while a new stream takes over. */
    private val sourcePosition: (playerMs: Long) -> Double?,
) {
    private var engine: Player? = null
    private var gate: PlayWhenReadyReconciliationGate? = null
    private var held = false

    /** [gate] tells the changes made here from those of a headset or the lock screen. */
    fun bind(engine: Player?, gate: PlayWhenReadyReconciliationGate) {
        this.engine = engine
        this.gate = gate
    }

    fun position(): Double? = engine?.takeIf { it.mediaItemCount > 0 }?.let { sourcePosition(it.currentPosition) }

    fun ready(): Boolean = engine?.playbackState == Player.STATE_READY

    fun speed(): Double = engine?.playbackParameters?.speed?.toDouble() ?: 1.0

    /** Letting go of a picture that was never held must not resume a player that lost the sound to a call. */
    fun hold(held: Boolean) {
        if (this.held == held) return
        this.held = held
        setPlaying(!held && !paused())
    }

    /** Plays this instant. The screen's own Play state follows, a frame or two later. */
    fun start() = setPlaying(true)

    /** Straight to the player, because every hop on the way there takes a different time. */
    private fun setPlaying(playing: Boolean) {
        val player = engine ?: return
        if (player.playWhenReady != playing && gate?.requestProgrammaticChange(playing) == true) player.playWhenReady = playing
    }
}

/** Follows engine swaps. */
@Composable
fun RemoteEngine.Bind(engine: Player?, gate: PlayWhenReadyReconciliationGate) {
    SideEffect { bind(engine, gate) }
}
