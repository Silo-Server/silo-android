package org.siloserver.silo.common.remote

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The same cases as the Apple apps, which play in the same groups. */
class LeaderLineTest {
    private val line = LeaderLine()

    @Test fun twoReportsThatAgreeMakeALeaderThatPlays() {
        assertFalse(line.steady)
        // The first came just before the leader's picture moved.
        for ((offset, at) in listOf(9.96 to 1_000L, 10.0 to 1_200L)) line.add(offset, at)
        assertTrue(line.steady)
        // It stalled for a second.
        assertTrue(line.add(9.0, 2_000))
        assertFalse(line.steady, "one report says nothing, and silence before it does not count")
        line.add(9.0003, 2_100)
        assertFalse(line.steady, "too close to tell")
        line.add(9.0001, 2_300)
        assertTrue(line.steady)
    }

    @Test fun aLateReportDoesNotLookLikeALeaderThatPlays() {
        for (i in 0L..4L) line.add(700 - i * 0.3, i * 300)
        for (at in listOf(1_400L, 1_600L, 1_800L, 2_000L)) line.add(698.8, at)
        assertFalse(line.steady, "the same report for 0.8 seconds")
        line.add(698.0, 2_100)
        line.add(698.0004, 2_400)
        assertTrue(line.steady, "two reports that agree")
        // A leader that plays along has no reason to say more.
        line.reset()
        for (at in listOf(3_000L, 3_600L)) line.add(700.0, at)
        assertFalse(line.steady)
        line.add(700.0, 4_100)
        assertTrue(line.steady)
    }

    @Test fun whereALeaderWasMeantToBeIsNoReport() {
        for (at in 0L..5_000L step 200) line.add(500.0, at, promised = true)
        assertFalse(line.steady, "it has not said anything yet")
        // Its first report came 40 ms after the jump, and is close to the promise.
        line.add(499.96, 5_200)
        assertFalse(line.steady)
        line.add(499.961, 5_400)
        assertTrue(line.steady)
        // Nor does a clock that runs a little ahead make the first report count.
        line.reset()
        for (at in 6_000L..7_000L step 200) line.add(700.0, at, promised = true)
        line.add(700.02, 7_200)
        assertFalse(line.steady)
        line.add(699.7, 7_500)
        assertFalse(line.steady)
    }

    @Test fun aLoadingScreenCannotLookLikeOneThatPlaysByReportingTwiceInARow() {
        val reports = Reports()
        fun tell(position: Double, read: Long, heard: Long) {
            val told = reports.next(Report(position, read, read, playing = true))
            line.add(told.position - told.serverMs!! / 1_000.0, heard)
        }
        // It stands on the frame it was sent to, and says so 8 ms and 160 ms apart.
        tell(700.0, 50_000, 50_000)
        tell(700.0, 50_008, 50_300)
        tell(700.0, 50_160, 50_600)
        assertFalse(line.steady)
        // It got there and plays. That is news at once, and holds from the next report.
        tell(700.0, 50_900, 50_900)
        tell(700.15, 51_050, 51_050)
        assertFalse(line.steady)
        tell(700.2503, 51_150, 51_150)
        assertTrue(line.steady)
    }

    @Test fun aLeaderWithAnUnsteadyClockStillPlays() {
        // Nobody who loads gets ahead of an earlier report.
        for (i in 0L..9L) line.add(if (i % 2 == 0L) 10.0 else 9.92, i * 250)
        line.add(10.0, 2_500)
        assertTrue(line.steady)
        for (i in 0L..9L) line.add(10 - i * 0.25, 3_000 + i * 250)
        assertFalse(line.steady)
    }

    @Test fun aReportThatSaysTheSameStillCountsAsNew() {
        val reports = Reports()
        for (read in listOf(1_000L, 1_200L)) {
            val told = reports.next(Report(700 + read / 1_000.0, read, read, playing = true))
            line.add(told.position - told.serverMs!! / 1_000.0, read)
        }
        assertTrue(line.steady, "it plays exactly along its line")
    }

    @Test fun aScreenSpeaksUpWhenItsLastReportNoLongerHolds() {
        val reports = Reports()
        /** Looks every tenth of a second, and says when it had to report. */
        fun reported(from: Long, until: Long, busy: Boolean = false, position: (Long) -> Double) = (from until until step 100).filter { now ->
            val here = Report(position(now), now, now, playing = true)
            reports.due(here, 0.05, busy, loads = position(now) == 500.0).also { if (it) reports.next(here) }
        }
        fun List<Long>.gaps() = zipWithNext { a, b -> b - a }
        reports.next(Report(500.0, 0, 0, playing = true))
        assertTrue(reported(100, 3_000) { 500.0 }.gaps().all { it == 200L }, "it loads")
        assertTrue(reported(3_000, 6_000, busy = true) { 500.0 }.gaps().all { it in 400L..500L }, "over a slow network")
        val from = reported(6_000, 6_250) { 500.0 }.last()
        val landed = reported(from + 100, 9_000) { 500 + (it - from - 70) / 1_000.0 }
        assertEquals(from + 100, landed.first(), "that it moves is news at once")
        assertTrue(landed.zipWithNext { a, b -> b - a }.all { it >= 200 }, "$landed")
        assertTrue(landed.size in 3..5 && landed.last() < from + 1_000, "a few more, and then silence: $landed")
        // A clock that reads a little too early and too late in turns is no reason to speak.
        assertEquals(emptyList(), reported(9_000, 15_000) { 500 + (it - from - 70) / 1_000.0 + if (it / 100 % 2 == 0L) 0.04 else -0.04 })
    }
}
