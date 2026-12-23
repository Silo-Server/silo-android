package org.siloserver.silo.tv.ui.screens.player

import androidx.media3.common.Player
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TvAwayPauseTest {
    private val gate = PlayWhenReadyReconciliationGate(nowMs = { 0L })
    private var playing = true

    private val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
        when (method.name) {
            "getPlayWhenReady" -> playing
            "pause" -> playing = false
            "play" -> playing = true
            else -> error("unexpected ${method.name}")
        }
    } as Player
    private val away = TvAwayPause(gate)

    /** The player answers a command later, on its own turn. */
    private fun answered() {
        gate.onPlayWhenReadyChanged(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .followUpProgrammaticValue?.let { playing = it }
    }

    @Test
    fun aFilmGoesOnAfterAShortTripToHome() {
        away.leave(player)
        answered()
        assertFalse(playing)
        away.comeBack(player, pausedByViewer = false)
        answered()
        assertTrue(playing)
    }

    @Test
    fun itGoesOnAlsoWhenTheViewerIsBackBeforeThePlayerAnswered() {
        away.leave(player)
        away.comeBack(player, pausedByViewer = false)
        answered()
        assertTrue(playing)
    }

    @Test
    fun whatTheViewerPausedStaysPaused() {
        playing = false
        away.leave(player)
        away.comeBack(player, pausedByViewer = true)
        assertFalse(playing)

        // Paused from a phone while the TV showed Home.
        playing = true
        away.leave(player)
        answered()
        away.comeBack(player, pausedByViewer = true)
        assertFalse(playing)
    }

    @Test
    fun aPauseThatWasNotTheTripsIsNotUndone() {
        away.leave(player)
        answered()
        away.comeBack(player, pausedByViewer = false)
        answered()
        // The player lost the sound to another app, then came back once more.
        playing = false
        away.leave(player)
        away.comeBack(player, pausedByViewer = false)
        assertFalse(playing)
    }
}
