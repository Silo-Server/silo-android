package org.siloserver.silo.domain.player

import org.siloserver.silo.domain.player.PlaybackEnd.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackEndTest {
    @Test
    fun onlyTheEndOfTheTitleFinishesIt() {
        val end = PlaybackEnd()
        assertEquals(Outcome.FINISHED, end.outcome(position = 52.0, duration = 60.0, endCreditsStart = null, canReopen = true))
        // Two hours: the last 1.5% can be longer than eight seconds.
        assertEquals(Outcome.FINISHED, end.outcome(position = 7_100.0, duration = 7_200.0, endCreditsStart = null, canReopen = true))
        assertEquals(Outcome.FINISHED, end.outcome(position = 30.0, duration = 0.0, endCreditsStart = null, canReopen = true))
        assertEquals(Outcome.FINISHED, end.outcome(position = 1_700.0, duration = 1_800.0, endCreditsStart = 1_690.0, canReopen = true))

        assertEquals(Outcome.STOPPED_EARLY, end.outcome(position = 900.0, duration = 1_800.0, endCreditsStart = null, canReopen = false))
        // A stream reopens once per place, so one that always stops there ends too.
        assertEquals(Outcome.REOPEN, end.outcome(position = 900.0, duration = 1_800.0, endCreditsStart = null, canReopen = true))
        assertEquals(Outcome.STOPPED_EARLY, end.outcome(position = 901.0, duration = 1_800.0, endCreditsStart = null, canReopen = true))
        assertEquals(Outcome.REOPEN, end.outcome(position = 1_200.0, duration = 1_800.0, endCreditsStart = null, canReopen = true))
    }
}
