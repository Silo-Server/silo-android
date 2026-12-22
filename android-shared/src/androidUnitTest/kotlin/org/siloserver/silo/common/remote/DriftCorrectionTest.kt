package org.siloserver.silo.common.remote

import org.siloserver.silo.common.remote.DriftCorrection.Step
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DriftCorrectionTest {
    private val drift = DriftCorrection(SyncTimings())
    private var now = 100_000L
    private fun step(behind: Double, paused: Boolean = false, nudge: Boolean = false, leader: Double = 500.0, duration: Double = 7_200.0) =
        drift.step("session", now, leader - behind, leader, paused, duration, nudge)

    @Test fun aTvStandsStillWhenAheadAndSeeksPastTheLeaderWhenBehind() {
        assertNull(step(behind = 0.0))
        assertNull(step(behind = -0.14))
        assertNull(step(behind = 0.24))
        assertEquals(Step.Hold, step(behind = -0.16))
        assertEquals(Step.Hold, step(behind = -1.4))
        assertEquals(Step.SeekAhead, step(behind = -1.6), "too long to stand still")
        assertEquals(Step.SeekAhead, step(behind = 0.26))
        assertEquals(Step.Meet, step(behind = -0.4, paused = true))
        assertNull(step(behind = 0.2, paused = true))
    }

    @Test fun aPhoneChangesItsSpeedForGapsATvLeavesAlone() {
        assertNull(step(behind = 0.11, nudge = true))
        assertEquals(Step.Nudge, step(behind = 0.13, nudge = true))
        assertEquals(Step.Nudge, step(behind = -0.9, nudge = true))
        assertEquals(Step.SeekAhead, step(behind = 1.1, nudge = true))
    }

    @Test fun eachCorrectionIsMeasuredAfterTenSecondsAndMissesWaitLonger() {
        val at = mutableListOf<Long>()
        repeat(400) {
            if (step(behind = 0.6) != null) { at += now; drift.corrected(now) }
            now += 1_000
        }
        val gaps = at.zipWithNext { a, b -> b - a }
        assertTrue(gaps.first() >= 10_000 && gaps == gaps.sorted() && gaps.last() == 60_000L, "$gaps")
        now += 60_000
        assertNull(step(behind = 0.0), "it landed")
        now += 1_000
        assertEquals(Step.Hold, step(behind = -0.5), "a hit clears the wait")
    }

    @Test fun aGroupCommandSettlesBeforeAnythingIsComparedAndClearsTheBackoff() {
        repeat(40) { step(behind = 0.6)?.let { drift.corrected(now) }; now += 1_000 }
        drift.commandApplied(now)
        assertTrue(drift.commandSettling(now + 3_999))
        assertNull(step(behind = 0.6))
        now += 4_000
        assertEquals(Step.SeekAhead, step(behind = 0.6))
    }

    @Test fun aPlayerThatIsSlowToStartAgainDoesNotTradeOneGapForAnother() {
        val slow = SyncTimings().apply { repeat(6) { learnRelease(0.8) } }
        val drift = DriftCorrection(slow)
        assertNull(drift.step("session", now, 500.2, 500.0, false, 7_200.0, canNudge = false))
        assertEquals(Step.Hold, drift.step("session", now, 500.6, 500.0, false, 7_200.0, canNudge = false))
    }

    @Test fun aCorrectionNeverSeeksPastTheEnd() {
        assertNull(step(behind = 9.0, leader = 98.0, duration = 100.0))
    }
}
