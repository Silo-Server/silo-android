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
    /** The viewer looks at the player itself, not at the lock screen or the notifications. */
    private val watched: () -> Boolean = { true },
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
    /** It was to play during a call. Media3 would not get the sound then, and would give up for good. */
    private var playsAfterCall = false

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Nothing here starts a player that lost its sound, so somebody pressed Play on this device.
            if (playWhenReady) soundLost = false else if (reason in soundLosses) soundLost = true
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE || !playsAfterCall && !grouped()) return
            if (!paused() && !held && !soundLost) setPlaying(true)
        }
    }

    /** [gate] tells the changes made here from those of a headset or the lock screen. */
    fun bind(engine: Player?, gate: PlayWhenReadyReconciliationGate) {
        this.gate = gate
        if (this.engine === engine) return
        this.engine?.removeListener(listener)
        this.engine = engine
        soundLost = false
        playsAfterCall = false
        engine?.addListener(listener)
    }

    fun position(): Double? = engine?.takeIf { it.mediaItemCount > 0 }?.let { sourcePosition(it.currentPosition) }

    fun ready(): Boolean = engine?.playbackState == Player.STATE_READY

    fun ended(): Boolean = engine?.playbackState == Player.STATE_ENDED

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

    /**
     * What the player should be told. In a group the others can press Play while this device has no
     * sound. It stays silent then until somebody presses Play here, or the call ends.
     */
    fun plays(): Boolean = !paused() && !held && !(grouped() && (soundLost || onCall()))

    /**
     * What a headset or lock-screen button asks for. A held player looks stopped to them, so their Pause
     * comes in as Play. The lock screen also shows it as stopped, and whoever presses Play there means
     * it. The group plays already, so that is null.
     */
    fun pressed(playing: Boolean): String? = when {
        !playing -> "pause"
        !held -> "play"
        else -> "pause".takeIf { watched() }
    }

    /** Plays this instant. The screen's own Play state follows, a frame or two later. */
    fun start() { if (!soundLost) setPlaying(true) }

    /**
     * Somebody pressed Play here after the sound was lost. False when it was not, or comes back by
     * itself, or when the others have paused meanwhile: then it plays again together with them.
     */
    fun regain(): Boolean {
        if (paused()) soundLost = false
        return interrupted() && setPlaying(true)
    }

    /** Stops this instant. The screen's own Play state does not reach the player while the screen is off. */
    fun pause() { setPlaying(false) }

    private fun onCall() = engine?.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS

    /** Straight to the player, because every hop on the way there takes a different time. */
    private fun setPlaying(playing: Boolean): Boolean {
        playsAfterCall = false
        val player = engine?.takeIf { it.playWhenReady != playing } ?: return false
        if (playing && onCall()) {
            playsAfterCall = true
            return false
        }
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
