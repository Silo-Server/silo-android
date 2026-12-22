package org.siloserver.silo.common.remote

import androidx.media3.common.Player
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate

class RemoteEngineTest {
    private var playWhenReady = true
    private var suppressed = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private var paused = false
    private var state = Player.STATE_READY
    private val gate = PlayWhenReadyReconciliationGate(nowMs = { 0L })
    private val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { _, method, args ->
        when (method.name) {
            "getPlayWhenReady" -> playWhenReady
            "setPlayWhenReady" -> {
                playWhenReady = args[0] as Boolean
                gate.onPlayWhenReadyChanged(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                null
            }
            "getPlaybackSuppressionReason" -> suppressed
            "getPlaybackState" -> state
            else -> error(method.name)
        }
    } as Player
    private val engine = RemoteEngine(paused = { paused }, sourcePosition = { null }).apply {
        bind(player, gate)
    }

    @Test fun aPictureThatIsHeldPlaysAgainWhenItIsFreed() {
        engine.hold(true)
        assertFalse(playWhenReady)
        assertFalse(engine.interrupted(), "nobody took its sound")
        engine.hold(false)
        assertTrue(playWhenReady)
    }

    @Test fun aPlayerTheDeviceStoppedStaysSilentWhateverACorrectionDoes() {
        // Headphones came out. The player stops, and its screen still says that it plays.
        playWhenReady = false
        assertTrue(engine.interrupted())
        engine.hold(true)
        engine.hold(false)
        assertFalse(playWhenReady, "it would play aloud")
        assertTrue(engine.start())
        assertTrue(playWhenReady, "a person pressed Play")
    }

    @Test fun aCallTakesTheSoundOnlyFromAPlayerThatPlays() {
        suppressed = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        assertTrue(engine.interrupted())
        assertFalse(engine.start(), "it goes on by itself when the call ends")
        paused = true
        assertFalse(engine.interrupted(), "its group paused meanwhile")
    }

    @Test fun aStreamThatIsBeingReplacedHasNotLostItsSound() {
        playWhenReady = false
        state = Player.STATE_BUFFERING
        assertFalse(engine.interrupted())
    }

    @Test fun aPauseDuringAHoldLasts() {
        engine.hold(true)
        paused = true
        engine.hold(false)
        assertFalse(playWhenReady)
        assertFalse(engine.interrupted())
    }
}
