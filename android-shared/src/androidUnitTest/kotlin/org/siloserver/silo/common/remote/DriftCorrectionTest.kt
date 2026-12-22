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
        drift.step("session", now, behind, leader, paused, duration, nudge)

    @Test fun aTvStandsStillWhenAheadAndSeeksPastTheLeaderWhenBehind() {
        assertNull(step(behind = 0.0))
        assertNull(step(behind = -0.14))
        assertNull(step(behind = 0.24))
        assertEquals(Step.Hold, step(behind = -0.16))
        assertEquals(Step.Hold, step(behind = -1.4))
        assertEquals(Step.SeekAhead, step(behind = -1.6), "too long to stand still")
        assertEquals(Step.SeekAhead, step(behind = 0.26))
        assertEquals(Step.Meet, step(behind = -0.4, paused = true))
        assertEquals(Step.Meet, step(behind = 0.16, paused = true))
        assertNull(step(behind = 0.14, paused = true), "a seek would make it start that much later")
    }

    @Test fun aScreenThatJustStartedStandsStillOnceForASmallGapAndThenLeavesItAlone() {
        drift.joined(now)
        assertNull(step(behind = -0.05))
        assertNull(step(behind = 0.2), "behind costs a seek, which is worse than the gap")
        assertNull(step(behind = -0.06), "it needs 0.1 s to start again")
        assertEquals(Step.Hold, step(behind = -0.08))
        drift.corrected(now, Step.Hold)
        now += 60_000
        assertNull(step(behind = -0.08))
        drift.joined(now)
        now += 10_000
        assertNull(step(behind = -0.08), "a gap that opens later is left alone")
    }

    @Test fun aPhoneChangesItsSpeedForGapsATvLeavesAlone() {
        assertNull(step(behind = 0.025, nudge = true))
        assertEquals(Step.Nudge, step(behind = 0.035, nudge = true))
        assertEquals(Step.Nudge, step(behind = -0.39, nudge = true))
        assertEquals(Step.Hold, step(behind = -0.7, nudge = true), "it would take too long by speed")
        assertEquals(Step.SeekAhead, step(behind = 0.7, nudge = true))
    }

    @Test fun eachCorrectionIsMeasuredAfterTenSecondsAndMissesWaitLonger() {
        val at = mutableListOf<Long>()
        repeat(400) {
            if (step(behind = 0.6) != null) { at += now; drift.corrected(now, Step.SeekAhead) }
            now += 1_000
        }
        val gaps = at.zipWithNext { a, b -> b - a }
        assertTrue(gaps.first() >= 10_000 && gaps == gaps.sorted() && gaps.last() == 60_000L, "$gaps")
        now += 60_000
        assertNull(step(behind = 0.0), "it landed")
        now += 1_000
        assertEquals(Step.Hold, step(behind = -0.5), "a hit clears the wait")
    }

    @Test fun aChangeOfSpeedIsFollowedUpSooner() {
        drift.corrected(now, Step.Nudge)
        now += 4_000
        assertEquals(Step.Nudge, step(behind = 0.05, nudge = true))
    }

    @Test fun aGroupCommandSettlesBeforeAnythingIsComparedAndClearsTheBackoff() {
        repeat(40) { step(behind = 0.6)?.let { drift.corrected(now, it) }; now += 1_000 }
        drift.commandApplied(now)
        assertTrue(drift.commandSettling(now + 3_999))
        now += 1_000
        assertNull(step(behind = 30.0), "the leader is still shown where it was before the seek")
        assertEquals(Step.Hold, step(behind = -0.3), "a small gap is a real one")
        now += 3_000
        assertEquals(Step.SeekAhead, step(behind = 30.0))
    }

    @Test fun aPlayerThatIsSlowToStartAgainDoesNotTradeOneGapForAnother() {
        val slow = SyncTimings().apply { repeat(6) { learnRelease(0.8) } }
        val drift = DriftCorrection(slow)
        fun step(behind: Double) = drift.step("session", now, behind, 500.0, false, 7_200.0, canNudge = false)
        assertNull(step(-0.2))
        assertNull(step(-0.6), "it would let go so late that it has to seek instead")
        assertEquals(Step.Hold, step(-0.75))
    }

    @Test fun onlyReadingsThatAgreeCount() {
        val gap = SteadyGap()
        fun read(vararg gaps: Double) = gaps.map { now += 100; gap.add(it, now) }
        assertEquals(listOf(null, null, null, null, 0.04), read(0.04, 0.03, 0.05, 0.04, 0.06))
        // The leader reported again, a third of a second away.
        assertEquals(listOf(null, null, null, null, 0.37), read(0.37, 0.36, 0.37, 0.38, 0.37))
        gap.clear()
        assertTrue(read(*DoubleArray(40) { if (it % 2 == 0) 0.0 else 0.2 }).any { it != null }, "a jumpy clock is not waited for without end")
    }

    @Test fun aCorrectionNeverSeeksPastTheEnd() {
        assertNull(step(behind = 9.0, leader = 98.0, duration = 100.0))
    }
}
