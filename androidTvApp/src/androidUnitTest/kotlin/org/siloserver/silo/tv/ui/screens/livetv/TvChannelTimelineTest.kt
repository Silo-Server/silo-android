package org.siloserver.silo.tv.ui.screens.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.livetv.LiveSkipLimit
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.withRecentChannel
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.tv.ui.screens.player.TvSeekRateLadder
import org.siloserver.silo.tv.ui.screens.player.sleepTimerChoice

@OptIn(ExperimentalCoroutinesApi::class)
class TvChannelTimelineTest {
    private val program = OnNowProgram(
        TvProgram(id = "p", title = "Film", startAt = "", endAt = ""), null, startMs = 0L, endMs = 3_600_000L,
    )

    @Test
    fun theTimelineCoversTheProgramAndFollowsAViewerBeforeItsStart() {
        // Ten minutes into the program, with half an hour to go back through.
        val atLive = LiveSpan(start = 1_000.0, live = 2_800.0, position = 2_800.0)
        assertEquals(TvChannelStretch(2_200.0, 5_800.0), tvChannelStretch(atLive, program, 600_000L))
        assertEquals(1_500.0, tvChannelStretch(atLive.copy(position = 1_500.0), program, 600_000L).start)
        assertEquals(TvChannelStretch(1_000.0, 2_800.0), tvChannelStretch(atLive, null, 600_000L))
    }

    @Test
    fun aPlacePickedBeforeTheProgramWidensTheTimelineToTheOldestMoment() {
        val atLive = LiveSpan(start = 1_000.0, live = 2_800.0, position = 2_800.0, room = 10.0)
        assertEquals(2_200.0, tvChannelStretch(atLive, program, 600_000L, picked = 2_300.0).start)
        assertEquals(1_010.0, tvChannelStretch(atLive, program, 600_000L, picked = 2_100.0).start)
    }

    @Test
    fun aSkipSaysWhyOnlyWhereItGoesNowhere() {
        val span = LiveSpan(start = 0.0, live = 100.0, position = 60.0, room = 10.0)
        assertNull(span.limit(30.0))
        assertNull(span.limit(60.0), "It reaches live, and that is a move")
        assertEquals(LiveSkipLimit.Live, span.copy(position = 96.0).limit(30.0))
        assertNull(span.copy(position = 20.0).limit(-30.0), "Part of the way is a move")
        assertEquals(LiveSkipLimit.Unavailable, span.copy(position = 10.0).limit(-10.0))
        assertEquals(10.0, span.clamped(-5.0))
    }

    @Test
    fun oneSkipBackOnAScheduledChannelIsStillLive() {
        val live = LiveSpan(start = 0.0, live = 100.0, position = 88.0)
        assertTrue(live.isBehind)
        val scheduled = live.copy(lag = LiveSpan.SCHEDULED_LAG)
        assertFalse(scheduled.isBehind)
        assertNull(scheduled.limit(30.0), "It can go forward again all the same")
        assertTrue(scheduled.copy(position = 79.0).isBehind)
    }

    @Test
    fun aRunGoesOnFromWhereItIsAndStopsAtTheEndsOfTheChannel() = runTest {
        val span = LiveSpan(start = 0.0, live = 100.0, position = 60.0, room = 10.0)
        val run = TvChannelRun(backgroundScope, { span }, { testScheduler.currentTime })
        run.start(forward = false, speedsUp = false)
        advanceTimeBy(1_001)
        assertEquals(40.0, run.at)
        // Right slows a run back down, and then turns it.
        run.changeSpeed(forward = true)
        assertEquals(1, run.rate)
        advanceTimeBy(10_000)
        assertEquals(100.0, run.at)
        run.stop()
        assertFalse(run.isRunning)

        run.start(forward = false, speedsUp = true)
        advanceTimeBy(TvSeekRateLadder.RAMP_STEP_MILLIS * 3 + 1)
        assertEquals(-8, run.rate)
        advanceTimeBy(10_000)
        assertEquals(10.0, run.at)
    }

    @Test
    fun theSleepTimerIsCheckedAtTheShortestChoiceThatCoversWhatIsLeft() {
        assertEquals(0, sleepTimerChoice(0))
        assertEquals(5, sleepTimerChoice(1))
        assertEquals(15, sleepTimerChoice(15 * 60))
        assertEquals(30, sleepTimerChoice(15 * 60 + 1))
        assertEquals(120, sleepTimerChoice(120 * 60))
    }

    @Test
    fun aChannelWatchedAgainMovesToTheFrontOfTheRecentOnes() {
        assertEquals(listOf("b", "a", "c"), withRecentChannel(listOf("a", "b", "c"), "b"))
        assertEquals(20, withRecentChannel((1..20).map { "$it" }, "new").size)
    }
}
