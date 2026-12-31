package org.siloserver.silo.livetv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelTunerTest {
    /** A tuner whose answers come from [answers], in order; the last one repeats. */
    private class Rig(scope: TestScope, private val answers: List<suspend () -> ApiResult<TvTune>>) {
        val states = mutableListOf<TunerState>()
        var tunes = 0
        /** Time the device slept: the wall clock moved and no timer counted it. */
        var sleptMs = 0L
        val clock = { T0 + scope.testScheduler.currentTime + sleptMs }
        val tuner = ChannelTuner(
            scope = scope.backgroundScope,
            tune = { answers[minOf(tunes++, answers.size - 1)]() },
            onState = { states += it },
            now = clock,
        )
        val last get() = states.last()
        val lastKey get() = assertIs<TunerState.OnAir>(last).playKey
        /** How many different plays the player was handed. */
        val plays get() = states.filterIsInstance<TunerState.OnAir>().map { it.playKey }.toSet().size
    }

    private fun TestScope.nowMs() = T0 + testScheduler.currentTime
    private fun TestScope.rig(vararg answers: suspend () -> ApiResult<TvTune>) = Rig(this, answers.toList())
    private fun ok(tune: TvTune): ApiResult<TvTune> = ApiResult.Success(tune)

    // The slot is as long as its file, so the slot's end and the file's end
    // arrive within moments of each other, in any order.
    private val slotEnd = T0 + MINUTE
    private fun TestScope.first(): suspend () -> ApiResult<TvTune> = { ok(onAir("first", "4217", slotEnd, nowMs())) }
    private fun TestScope.second(): suspend () -> ApiResult<TvTune> =
        { ok(onAir("second", "4218", slotEnd + 30 * MINUTE, nowMs(), position = 0.0)) }

    private fun TestScope.tunedToFirst(vararg later: suspend () -> ApiResult<TvTune>): Pair<Rig, String> {
        val rig = rig(first(), *later)
        rig.tuner.start("ch")
        runCurrent()
        return rig to rig.lastKey
    }

    @Test
    fun slotEndThenAnswerThenTheOldFilesEndChangesNothing() = runTest {
        val (rig, firstKey) = tunedToFirst(second())

        advanceTimeBy(MINUTE + 1_000)
        val secondKey = rig.lastKey
        assertNotEquals(firstKey, secondKey)
        // The outgoing player reports its end after the next program is set.
        rig.tuner.programEnded(firstKey)
        advanceTimeBy(5_000)

        assertEquals(secondKey, rig.lastKey)
        assertEquals(4218, assertIs<TunerState.OnAir>(rig.last).tune.fileId)
        assertEquals(2, rig.tunes)
        assertEquals(2, rig.plays)
    }

    @Test
    fun slotEndThenTheOldFilesEndThenTheAnswerIsStillOneTuneAndOnePlay() = runTest {
        val held = CompletableDeferred<ApiResult<TvTune>>()
        val (rig, firstKey) = tunedToFirst({ held.await() })

        advanceTimeBy(MINUTE + 1_000)
        assertEquals(2, rig.tunes)
        // The file ends while the slot-end tune is still on its way.
        rig.tuner.programEnded(firstKey)
        advanceTimeBy(2_000)
        assertEquals(2, rig.tunes)
        held.complete(ok(onAir("second", "4218", slotEnd + 30 * MINUTE, nowMs(), 0.0)))
        runCurrent()

        assertNotEquals(firstKey, rig.lastKey)
        assertEquals(2, rig.tunes)
        assertEquals(2, rig.plays)
        assertTrue(rig.states.none { it is TunerState.Unavailable })
    }

    @Test
    fun aFileEndJustBeforeTheSlotEndHoldsThePictureThenTunesOnce() = runTest {
        val (rig, firstKey) = tunedToFirst(second())

        advanceTimeBy(MINUTE - 2_000)
        rig.tuner.programEnded(firstKey)
        runCurrent()
        // No "nothing playing" card for the last moments of the slot.
        assertEquals(firstKey, rig.lastKey)
        advanceTimeBy(4_000)

        assertNotEquals(firstKey, rig.lastKey)
        assertEquals(2, rig.tunes)
        assertTrue(rig.states.none { it is TunerState.Unavailable })
    }

    @Test
    fun anAnswerThatStillNamesTheEndedProgramWaitsAndDoesNotLoop() = runTest {
        // The server's clock is behind: at this device's slot end it still names the first program.
        val (rig, firstKey) = tunedToFirst(first(), first(), second())

        advanceTimeBy(MINUTE + 500)
        rig.tuner.programEnded(firstKey)
        runCurrent()
        val before = rig.tunes
        advanceTimeBy(900)
        // Asked again no sooner than a second later, not in a tight loop.
        assertTrue(rig.tunes - before <= 1)
        advanceTimeBy(5_000)

        assertNotEquals(firstKey, rig.lastKey)
        assertEquals(2, rig.plays)
    }

    @Test
    fun aFileShorterThanItsSlotShowsNothingPlayingUntilTheSlotEnds() = runTest {
        val (rig, firstKey) = tunedToFirst(second())

        advanceTimeBy(20_000)
        rig.tuner.programEnded(firstKey)
        runCurrent()
        val between = assertIs<TunerState.Unavailable>(rig.last)
        assertEquals(TunerState.Unavailable.Reason.Between, between.reason)
        // The file is not replayed and nothing is asked before the slot ends.
        advanceTimeBy(30_000)
        assertEquals(1, rig.tunes)
        advanceTimeBy(15_000)

        assertNotEquals(firstKey, rig.lastKey)
        assertEquals(2, rig.tunes)
    }

    @Test
    fun thirtyBoundariesGiveOneTuneAndOneNewPlayEachWhateverTheOrder() = runTest {
        val slot = 20_000L
        var index = 0
        val rig = rig({
            // The program on air is decided by the server's clock at the answer.
            val n = ((nowMs() - T0) / slot).toInt()
            index = n
            ok(onAir("p$n", "${5000 + n}", T0 + (n + 1) * slot, nowMs(), position = 0.0))
        })
        rig.tuner.start("ch")
        runCurrent()

        repeat(30) { boundary ->
            val key = rig.lastKey
            when (boundary % 3) {
                // The file ends a moment before the slot does.
                0 -> { advanceTimeBy(slot - 1_500); rig.tuner.programEnded(key); advanceTimeBy(1_500 + 1_000) }
                // The slot ends first; the old player's end arrives after the next play is set.
                1 -> { advanceTimeBy(slot - 1_000 + 1_000); rig.tuner.programEnded(key); advanceTimeBy(0) }
                // The file's end and the slot-end tune cross.
                else -> { advanceTimeBy(slot - 1_000 + 400); rig.tuner.programEnded(key); advanceTimeBy(600) }
            }
            runCurrent()
            assertNotEquals(key, rig.lastKey, "boundary $boundary")
        }

        assertEquals(31, rig.plays)
        assertEquals(31, rig.tunes)
        assertEquals(30, index)
        assertTrue(rig.states.none { it is TunerState.Unavailable })
    }

    @Test
    fun asksNothingBeforeTheSlotIsOver() = runTest {
        val (rig, _) = tunedToFirst(second())
        advanceTimeBy(MINUTE - 1_000)
        assertEquals(1, rig.tunes)
    }

    @Test
    fun dropsTheAnswerForTheChannelBefore() = runTest {
        val held = CompletableDeferred<ApiResult<TvTune>>()
        val asked = mutableListOf<String>()
        val states = mutableListOf<TunerState>()
        val tuner = ChannelTuner(
            scope = backgroundScope,
            tune = { id -> asked += id; if (id == "a") held.await() else ok(onAir("b-show", "9", slotEnd, nowMs())) },
            onState = { states += it },
            now = { nowMs() },
        )
        tuner.start("a")
        runCurrent()
        tuner.start("b")
        runCurrent()
        // The answer for the channel before arrives late.
        held.complete(ok(onAir("a-show", "8", slotEnd, nowMs())))
        runCurrent()

        assertEquals(listOf("a", "b"), asked)
        val last = assertIs<TunerState.OnAir>(states.last())
        assertEquals("b", last.channelId)
        assertEquals(9, last.tune.fileId)
        assertTrue(states.filterIsInstance<TunerState.OnAir>().none { it.channelId == "a" })
    }

    @Test
    fun saysNothingAfterItWasStopped() = runTest {
        val held = CompletableDeferred<ApiResult<TvTune>>()
        val rig = rig({ held.await() })
        rig.tuner.start("ch")
        runCurrent()
        rig.tuner.stop()
        held.complete(ok(onAir("first", "4217", slotEnd, nowMs())))
        advanceTimeBy(5 * MINUTE)

        assertEquals(listOf<TunerState>(TunerState.Tuning("ch")), rig.states)
    }

    @Test
    fun waitsOutAnUnavailableChannelForAsLongAsTheServerSaid() = runTest {
        val rig = rig({ ok(unavailable(45, nowMs())) }, second())
        rig.tuner.start("ch")
        runCurrent()

        assertEquals(TunerState.Unavailable("ch", TunerState.Unavailable.Reason.NoProgram), rig.last)
        advanceTimeBy(44_000)
        assertEquals(1, rig.tunes)
        advanceTimeBy(2_000)

        assertIs<TunerState.OnAir>(rig.last)
        assertEquals(2, rig.tunes)
    }

    @Test
    fun reportsAChannelOutsideTheLineupAndAsksAgainOnlyWhenTheLineupChanges() = runTest {
        val rig = rig({ notFound() })
        rig.tuner.start("ch")
        runCurrent()
        rig.tuner.verify()
        rig.tuner.scheduleMayHaveChanged(lineupChanged = false)
        advanceTimeBy(10 * MINUTE)

        assertEquals(TunerState.NotFound("ch"), rig.last)
        assertEquals(1, rig.tunes)

        // A lineup change can bring the channel back: one tune asks.
        rig.tuner.scheduleMayHaveChanged(lineupChanged = true)
        advanceTimeBy(10 * MINUTE)

        assertEquals(2, rig.tunes)
    }

    @Test
    fun reportsTvTurnedOff() = runTest {
        val rig = rig({ disabled() })
        rig.tuner.start("ch")
        runCurrent()
        assertEquals(TunerState.Disabled("ch"), rig.last)
    }

    @Test
    fun leavesTheStreamAloneWhenACheckFailsAndAsksAgain() = runTest {
        val (rig, firstKey) = tunedToFirst({ ApiResult.NetworkError(IllegalStateException("offline")) }, first())

        rig.tuner.verify()
        runCurrent()
        // The program keeps playing; no error card replaces it.
        assertEquals(firstKey, rig.lastKey)
        advanceTimeBy(2_500)

        assertEquals(3, rig.tunes)
        assertEquals(firstKey, rig.lastKey)
        assertEquals(1, rig.plays)
    }

    @Test
    fun saysTheChannelIsUnreachableWhenTheFirstTuneFailsAndKeepsTrying() = runTest {
        val rig = rig(
            { ApiResult.Error(500, "internal", "") },
            { ApiResult.NetworkError(IllegalStateException("offline")) },
            first(),
        )
        rig.tuner.start("ch")
        runCurrent()
        assertEquals(TunerState.Failed("ch"), rig.last)
        advanceTimeBy(1_000)
        runCurrent()
        // Each failure in a row waits longer.
        assertEquals(2, rig.tunes)
        advanceTimeBy(1_999)
        assertEquals(TunerState.Failed("ch"), rig.last)
        assertEquals(2, rig.tunes)
        advanceTimeBy(1)
        runCurrent()

        assertIs<TunerState.OnAir>(rig.last)
        assertEquals(3, rig.tunes)
    }

    @Test
    fun keepsAPausedViewersPlayAcrossTheBackgroundWhileTheProgramIsStillOn() = runTest {
        val (rig, firstKey) = tunedToFirst(first())

        advanceTimeBy(30_000)
        rig.tuner.verify()
        runCurrent()

        assertEquals(2, rig.tunes)
        assertEquals(firstKey, rig.lastKey)
        assertEquals(1, rig.plays)
    }

    @Test
    fun movesOnAfterTheBackgroundOnlyWhenTheProgramHasEnded() = runTest {
        val (rig, firstKey) = tunedToFirst(second())

        // Two minutes away with timers stopped, as in sleep.
        rig.sleptMs = 2 * MINUTE
        rig.tuner.verify()
        runCurrent()

        assertNotEquals(firstKey, rig.lastKey)
        assertEquals(2, rig.tunes)
    }

    @Test
    fun noticesASlotThatEndedWhileTheDeviceSleptByTheWallClock() = runTest {
        val (rig, firstKey) = tunedToFirst(second())

        // The device sleeps past the slot end; the timer counted none of it.
        rig.sleptMs = 5 * MINUTE
        // The next tick of the timer checks the wall clock.
        advanceTimeBy(30_000)
        runCurrent()

        assertNotEquals(firstKey, rig.lastKey)
        assertEquals(2, rig.tunes)
    }

    @Test
    fun asksNothingForAScheduleChangeWhileAProgramPlays() = runTest {
        val (rig, firstKey) = tunedToFirst(second())

        rig.tuner.scheduleMayHaveChanged(lineupChanged = false)
        advanceTimeBy(10_000)

        assertEquals(1, rig.tunes)
        assertEquals(firstKey, rig.lastKey)
    }

    @Test
    fun answersABurstOfLineupChangesWithOneTuneAndKeepsThePlayItNames() = runTest {
        val (rig, firstKey) = tunedToFirst(first())

        repeat(5) { rig.tuner.scheduleMayHaveChanged(lineupChanged = true) }
        advanceTimeBy(3_000)

        assertEquals(2, rig.tunes)
        assertEquals(firstKey, rig.lastKey)
    }

    @Test
    fun asksAfterAScheduleChangeWhenNothingIsPlaying() = runTest {
        val rig = rig({ ok(unavailable(300, nowMs())) }, second())
        rig.tuner.start("ch")
        runCurrent()

        rig.tuner.scheduleMayHaveChanged(lineupChanged = false)
        advanceTimeBy(2_000)

        assertIs<TunerState.OnAir>(rig.last)
        assertEquals(2, rig.tunes)
    }

    @Test
    fun neverCutsATuneInFlightShortAndAsksOnceMoreAfterIt() = runTest {
        val held = CompletableDeferred<ApiResult<TvTune>>()
        val rig = rig({ ok(unavailable(300, nowMs())) }, { held.await() }, second())
        rig.tuner.start("ch")
        runCurrent()
        rig.tuner.verify()
        runCurrent()
        assertEquals(2, rig.tunes)

        // Events arrive while that tune is on its way.
        rig.tuner.scheduleMayHaveChanged(lineupChanged = true)
        advanceTimeBy(2_000)
        assertEquals(2, rig.tunes)
        held.complete(ok(unavailable(300, nowMs())))
        runCurrent()

        assertEquals(3, rig.tunes)
        assertIs<TunerState.OnAir>(rig.last)
    }

    @Test
    fun theLivePositionIsTheTunedPositionPlusTheTimeSinceTheAnswer() = runTest {
        // The server's clock is 90 s ahead of this device's.
        val tune = ChannelTuner.onAirFrom(onAir("p", "7", T0 + 10 * MINUTE, T0 + 90_000, position = 100.0), T0)!!

        assertEquals(90_000, tune.clockOffsetMs)
        assertEquals(100.0, tune.livePositionSeconds(T0))
        assertEquals(112.5, tune.livePositionSeconds(T0 + 12_500))
        // A clock that stepped back never moves the channel backwards.
        assertEquals(100.0, tune.livePositionSeconds(T0 - 5_000))
        // The slot ends on this device's clock 90 s before the server's stamp says.
        assertEquals(T0 + 10 * MINUTE - 90_000 + ChannelTuner.SLOT_END_SLACK_MS, tune.slotEndsAtMs)
    }

    @Test
    fun aSlotEndIsTimedByTheServersClockNotTheDevices() = runTest {
        // This device's clock runs 40 s ahead of the server's.
        val rig = rig(
            { ok(onAir("first", "4217", slotEnd, nowMs() - 40_000)) },
            { ok(onAir("second", "4218", slotEnd + 30 * MINUTE, nowMs() - 40_000, 0.0)) },
        )
        rig.tuner.start("ch")
        runCurrent()

        // The device's clock reads the slot end, but the server's has 40 s to go.
        advanceTimeBy(MINUTE + 1_000)
        assertEquals(1, rig.tunes)
        advanceTimeBy(40_000)

        assertEquals(2, rig.tunes)
        assertEquals(4218, assertIs<TunerState.OnAir>(rig.last).tune.fileId)
    }

    @Test
    fun noSeekPathPassesTheLivePoint() {
        // Scrub, skip keys, a media session seek, a chapter jump: one clamp.
        assertEquals(1200.0, clampSeekToLive(5000.0, liveSeconds = 1200.0))
        assertEquals(1200.0, clampSeekToLive(1200.5, liveSeconds = 1200.0))
        // Rewinding is allowed.
        assertEquals(30.0, clampSeekToLive(30.0, liveSeconds = 1200.0))
        assertEquals(0.0, clampSeekToLive(-12.0, liveSeconds = 1200.0))
        assertEquals(null, clampSeekToLive(Double.NaN, liveSeconds = 1200.0))
        assertEquals(null, clampSeekToLive(Double.POSITIVE_INFINITY, liveSeconds = 1200.0))
        // An unknown live point lets nothing forward.
        assertEquals(0.0, clampSeekToLive(40.0, liveSeconds = Double.NaN))
    }
}
