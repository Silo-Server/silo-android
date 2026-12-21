package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TvPlayerPresentationStateTest {
    @Test
    fun automaticReplacementKeepsCurrentPositionAndPauseIntentOnlyForItsSession() {
        val retries = mutableListOf<Pair<Double?, Boolean>>()
        val current = TvPlayerViewModel.UiState(sessionId = "active", position = 120.0, isPaused = true)
        fun restart(position: Double?, paused: Boolean) {
            retries += position to paused
        }
        current.restartReplacementIfCurrent("retired", ::restart)
        current.restartReplacementIfCurrent("active", ::restart)
        current.copy(position = 143.0, isPaused = false).restartReplacementIfCurrent("active", ::restart)

        assertEquals(2, retries.size)
        assertEquals(120.0, retries[0].first)
        assertTrue(tvPausedWhenReady(inWatchParty = false, preservePaused = retries[0].second))
        assertEquals(143.0, retries[1].first)
        assertFalse(tvPausedWhenReady(inWatchParty = false, preservePaused = retries[1].second))
    }

    @Test
    fun positionOnlyChangesProduceEqualPresentationState() {
        val first = TvPlayerViewModel.UiState(position = 12.0, duration = 100.0)
        val second = first.copy(position = 12.5)

        assertEquals(first.withoutPlaybackClock(), second.withoutPlaybackClock())
        assertEquals(PlaybackClock(12.0, 100.0), first.toPlaybackClock())
        assertEquals(PlaybackClock(12.5, 100.0), second.toPlaybackClock())
    }

    @Test
    fun durationOnlyChangesProduceEqualPresentationState() {
        val first = TvPlayerViewModel.UiState(position = 12.0, duration = 100.0)
        val second = first.copy(duration = 101.0)

        assertEquals(first.withoutPlaybackClock(), second.withoutPlaybackClock())
        assertEquals(PlaybackClock(12.0, 100.0), first.toPlaybackClock())
        assertEquals(PlaybackClock(12.0, 101.0), second.toPlaybackClock())
    }
}
