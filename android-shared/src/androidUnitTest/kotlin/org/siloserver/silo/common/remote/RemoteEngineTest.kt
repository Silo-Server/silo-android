package org.siloserver.silo.common.remote

import androidx.media3.common.Player
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate

class RemoteEngineTest {
    private var playWhenReady = true
    private var suppressed = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private var paused = false
    private var grouped = true
    private var listener: Player.Listener? = null
    private val gate = PlayWhenReadyReconciliationGate(nowMs = { 0L })
    private val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { player, method, args ->
        when (method.name) {
            "getPlayWhenReady" -> playWhenReady
            "setPlayWhenReady" -> set(args[0] as Boolean, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            "getPlaybackSuppressionReason" -> suppressed
            "addListener" -> { listener = args[0] as Player.Listener; null }
            "removeListener" -> { listener = null; null }
            "equals" -> player === args[0]
            else -> error(method.name)
        }
    } as Player
    private val engine = RemoteEngine(paused = { paused }, grouped = { grouped }, sourcePosition = { null }).apply { bind(player, gate) }

    private fun set(playing: Boolean, reason: Int): Any? {
        playWhenReady = playing
        listener?.onPlayWhenReadyChanged(playing, reason)
        gate.onPlayWhenReadyChanged(playing, reason)
        return null
    }
    private fun unplugHeadphones() = set(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)

    @Test fun aPictureThatIsHeldPlaysAgainWhenItIsLetGo() {
        engine.hold(true)
        assertFalse(playWhenReady)
        assertFalse(engine.interrupted(), "nobody took its sound")
        engine.hold(false)
        assertTrue(playWhenReady)
    }

    @Test fun aPlayerThatLostItsSoundStaysSilentUntilSomebodyPressesPlay() {
        unplugHeadphones()
        assertTrue(engine.interrupted())
        engine.hold(true)
        engine.hold(false)
        assertFalse(playWhenReady, "it would play aloud")
        assertTrue(engine.start())
        assertTrue(playWhenReady)
        assertFalse(engine.interrupted())
    }

    @Test fun headphonesUnpluggedWhileThePictureIsHeldKeepItSilent() {
        engine.hold(true)
        unplugHeadphones()
        assertTrue(engine.interrupted())
        engine.hold(false)
        assertFalse(playWhenReady, "it would play aloud")
    }

    @Test fun aPlayerThatOnlyHasNotStartedYetHasNotLostItsSound() {
        paused = true
        set(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        // The screen says Play a moment before the player does.
        paused = false
        assertFalse(engine.interrupted())
    }

    @Test fun aCallTakesTheSoundOnlyFromAPlayerThatPlays() {
        suppressed = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        assertTrue(engine.interrupted())
        assertFalse(engine.start(), "it goes on by itself when the call ends")
        paused = true
        assertFalse(engine.interrupted(), "its group paused meanwhile")
    }

    @Test fun aPauseDuringAHoldLasts() {
        engine.hold(true)
        paused = true
        engine.hold(false)
        assertFalse(playWhenReady)
        assertFalse(engine.interrupted())
    }

    @Test fun aNewStreamStartsOnlyWhenThePlayerMayPlay() {
        assertTrue(engine.mountsPlaying())
        engine.hold(true)
        assertFalse(engine.mountsPlaying(), "it would run ahead of its leader")
        engine.hold(false)
        unplugHeadphones()
        assertFalse(engine.mountsPlaying(), "it would play aloud")
        grouped = false
        assertTrue(engine.mountsPlaying(), "alone it does what it always did")
        paused = true
        assertFalse(engine.mountsPlaying())
    }

    @Test fun aPauseOnTheHeadsetIsAPauseWhileThePictureIsHeld() {
        assertEquals("pause", engine.pressed(playing = false))
        assertEquals("play", engine.pressed(playing = true))
        engine.hold(true)
        assertEquals("pause", engine.pressed(playing = true), "the headset saw a player that stands still")
    }
}
