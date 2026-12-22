package org.siloserver.silo.common.remote

import androidx.media3.common.Player
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate

class RemoteEngineTest {
    private var playWhenReady = true
    private var suppressed = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private var paused = false
    private var grouped = true
    private var watched = true
    private var listener: Player.Listener? = null
    private val gate = PlayWhenReadyReconciliationGate(nowMs = { 0L })
    private val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Player::class.java)) { player, method, args ->
        when (method.name) {
            "getPlayWhenReady" -> playWhenReady
            // Nobody gets the sound during a call. Media3 gives up then.
            "setPlayWhenReady" -> if (args[0] as Boolean && suppressed != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                set(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
            } else {
                set(args[0] as Boolean, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            }
            "getPlaybackSuppressionReason" -> suppressed
            "addListener" -> { listener = args[0] as Player.Listener; null }
            "removeListener" -> { listener = null; null }
            "equals" -> player === args[0]
            else -> error(method.name)
        }
    } as Player
    private val engine = RemoteEngine(paused = { paused }, grouped = { grouped }, watched = { watched }, sourcePosition = { null }).apply { bind(player, gate) }

    private fun set(playing: Boolean, reason: Int): Any? {
        playWhenReady = playing
        listener?.onPlayWhenReadyChanged(playing, reason)
        gate.onPlayWhenReadyChanged(playing, reason)
        return null
    }
    /** Media3 keeps a call in mind even while it stands still. */
    private fun call(on: Boolean) {
        suppressed = if (on) Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else Player.PLAYBACK_SUPPRESSION_REASON_NONE
        listener?.onPlaybackSuppressionReasonChanged(suppressed)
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
        engine.start()
        assertFalse(playWhenReady, "it would play aloud")
        assertTrue(engine.regain())
        assertTrue(playWhenReady)
        assertFalse(engine.interrupted())
        assertFalse(engine.regain(), "now the press is for the group")
    }

    @Test fun pauseAndPlayOnAnotherScreenDoNotMakeASilentPhonePlayAloud() {
        unplugHeadphones()
        paused = true
        assertFalse(engine.plays())
        paused = false
        assertFalse(engine.plays(), "nobody pressed Play here")
        assertTrue(engine.interrupted())
        // The lock screen or the headset, plugged in again.
        set(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        assertTrue(engine.plays())
    }

    @Test fun onePressBringsTheSoundBackAlsoWhenTheOthersHavePausedMeanwhile() {
        unplugHeadphones()
        paused = true
        assertFalse(engine.regain(), "the press is for the group, which plays it a moment later")
        paused = false
        assertTrue(engine.plays(), "somebody pressed Play here")
        assertFalse(engine.interrupted())
    }

    @Test fun aCallThatComesWhileThePictureIsHeldEndsWithSound() {
        engine.hold(true)
        call(true)
        assertTrue(engine.interrupted())
        engine.hold(false)
        assertFalse(playWhenReady)
        call(false)
        assertTrue(playWhenReady, "the call is over")
        assertFalse(engine.interrupted())
    }

    @Test fun aGroupThatGoesOnDuringACallIsHeardAfterIt() {
        paused = true
        engine.pause()
        call(true)
        paused = false
        assertFalse(engine.plays(), "Media3 would not get the sound, and would stay silent for good")
        call(false)
        assertTrue(playWhenReady)
        // A Pause during the call lasts.
        call(true)
        paused = true
        engine.pause()
        call(false)
        assertFalse(playWhenReady)
    }

    @Test fun aPauseReachesThePlayerAtOnce() {
        engine.pause()
        assertFalse(playWhenReady, "the screen is off and passes nothing on")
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
        assertFalse(engine.regain(), "it goes on by itself when the call ends")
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
        assertTrue(engine.plays())
        engine.hold(true)
        assertFalse(engine.plays(), "it would run ahead of its leader")
        engine.hold(false)
        unplugHeadphones()
        assertFalse(engine.plays(), "it would play aloud")
        grouped = false
        assertTrue(engine.plays(), "alone it does what it always did")
        paused = true
        assertFalse(engine.plays())
    }

    @Test fun aPauseOnTheHeadsetIsAPauseWhileThePictureIsHeld() {
        assertEquals("pause", engine.pressed(playing = false))
        assertEquals("play", engine.pressed(playing = true))
        engine.hold(true)
        assertEquals("pause", engine.pressed(playing = true), "the headset saw a player that stands still")
        watched = false
        assertNull(engine.pressed(playing = true), "the lock screen showed Play, and the others play already")
        assertEquals("pause", engine.pressed(playing = false))
    }
}
