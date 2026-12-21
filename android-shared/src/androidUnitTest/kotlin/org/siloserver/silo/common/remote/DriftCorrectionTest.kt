package org.siloserver.silo.common.remote

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DriftCorrectionTest {
    private val drift = DriftCorrection()
    private var now = 100_000L
    private fun target(local: Double, leader: Double, paused: Boolean = false, duration: Double = 7_200.0) =
        drift.target("session", now, local, leader, paused, duration)

    @Test fun onlyARealGapIsCorrectedAndAPausedLeaderIsMetExactly() {
        assertNull(target(local = 102.5, leader = 102.5))
        assertNull(target(local = 101.6, leader = 102.5))
        assertEquals(100.0, target(local = 102.5, leader = 100.0, paused = true))
    }

    @Test fun aPlayerThatNeedsSecondsToSeekLandsBesideTheLeaderOnTheSecondTry() {
        val seekSeconds = 3.0
        var leader = 500.0
        var local = 480.0
        val seeks = mutableListOf<Double>()
        repeat(12) {
            target(local, leader)?.let { aim ->
                seeks += aim
                // The leader plays on while this player prepares the new position.
                local = aim - seekSeconds
            }
            now += 10_000; leader += 10; local += 10
        }
        assertEquals(listOf(500.0, 513.0), seeks)
        assertEquals(leader, local, 0.001)
    }

    @Test fun anUnpredictablePlayerIsLeftAloneForLongerEachTime() {
        var leader = 500.0
        val at = mutableListOf<Long>()
        repeat(300) {
            // It never lands where it was sent.
            if (target(leader - 5 - at.size * 4, leader) != null) at += now
            now += 1_000; leader += 1
        }
        val gaps = at.zipWithNext { a, b -> b - a }
        assertTrue(gaps.size >= 4 && gaps == gaps.sorted() && gaps.last() >= 30_000, "$gaps")
    }

    @Test fun aGroupCommandSettlesBeforeAnythingIsComparedAndClearsTheBackoff() {
        repeat(40) { target(local = 0.0, leader = 100.0); now += 1_000 }
        drift.commandApplied(now)
        assertTrue(drift.commandSettling(now + 3_999))
        assertNull(target(local = 0.0, leader = 100.0))
        now += 4_000
        assertTrue(target(local = 0.0, leader = 100.0) != null)
    }

    @Test fun aCorrectionNeverSeeksPastTheEnd() {
        assertNull(target(local = 90.0, leader = 99.0, duration = 100.0))
    }
}
