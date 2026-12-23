package org.siloserver.silo.domain.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import org.siloserver.silo.model.playback.BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Behaviour of [BufferingQualityController] that the vendored conformance
 * vectors do not pin: the start deadline and its failure path, the evidence a
 * step-down claims, a replacement's load, Watch Party suspension and the clean
 * window. `BufferingQualityVectorsTest` covers the rest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BufferingQualityControllerTest {

    private val menu = listOf(
        BufferingQualityRung("original", 63_000),
        BufferingQualityRung("1080p-high", 10_000),
        BufferingQualityRung("1080p-medium", 6_000),
        BufferingQualityRung("720p-high", 4_000),
    )

    private fun plan(id: String, deliveredKbps: Int = 63_000) =
        BufferingQualityPlan(
            planId = id,
            deliveredKbps = deliveredKbps,
            quality = "auto",
            availableQualities = menu,
        )

    private val replans = mutableListOf<BufferingQualityReplan>()
    private val notices = mutableListOf<BufferingQualityNotice>()
    private val summaries = mutableListOf<BufferingPlanSummary>()

    /** The playing plan's measured throughput: below every delivered bitrate here unless a test says otherwise. */
    private var planThroughputKbps: Int? = 2_000

    /**
     * The controller's timers run under [TestScope.backgroundScope], which
     * `runTest` cancels before draining the scheduler. A stall still in
     * progress when a test ends keeps re-arming in virtual time, so a scope
     * outside it would never drain.
     */
    private fun TestScope.newController(mode: BufferingQualityMode): BufferingQualityController =
        BufferingQualityController(
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
            clock = { testScheduler.currentTime },
            onReplan = { replans += it },
            onNotice = { notices += it },
            onPlanSummary = { summaries += it },
            planThroughputKbps = { planThroughputKbps },
        ).also { it.setMode(mode) }

    /** Runs every timer due at or before [t], leaving the clock at [t]. */
    private fun TestScope.at(t: Long) {
        advanceTimeBy(t - testScheduler.currentTime)
        runCurrent()
    }

    @Test
    fun `a missed start deadline lowers only on unanswered Auto in always mode after a fair start on a slow link`() = runTest {
        // Each setup leaves a plan waiting before it first played, from t0 on the shared clock.
        data class Case(
            val name: String,
            val lowersTo: Int?,
            val mode: BufferingQualityMode = BufferingQualityMode.ALWAYS,
            /** The plan's measured throughput: below every delivered bitrate here unless a row says otherwise. */
            val observedKbps: Int? = 2_000,
            val setup: TestScope.(BufferingQualityController, Long) -> Unit,
        )
        fun TestScope.longStallOnP1(controller: BufferingQualityController, t0: Long) {
            controller.onPlanAdopted(plan("p1"))
            controller.onPlaying()
            at(t0 + 125_000)
            controller.onWaiting()
            at(t0 + 131_000)
        }
        val start: TestScope.(BufferingQualityController, Long) -> Unit = { controller, _ ->
            controller.onPlanAdopted(plan("p2"))
            controller.onWaiting()
        }
        val cases = listOf(
            Case("the attempt's first plan", lowersTo = 44_100, setup = start),
            Case("no throughput measured", lowersTo = null, observedKbps = null, setup = start),
            Case("media arriving at the delivered bitrate", lowersTo = null, observedKbps = 63_000, setup = start),
            Case("ask on Auto", lowersTo = null, mode = BufferingQualityMode.ASK, setup = start),
            Case("never on Auto", lowersTo = null, mode = BufferingQualityMode.NEVER, setup = start),
            Case("a picked quality", lowersTo = null) { controller, _ ->
                controller.onPlanAdopted(plan("p2").copy(quality = "1080p-high"))
                controller.onWaiting()
            },
            Case("after Keep", lowersTo = null, mode = BufferingQualityMode.ASK) { controller, t0 ->
                longStallOnP1(controller, t0)
                assertTrue(controller.selectKeep())
                controller.setMode(BufferingQualityMode.ALWAYS)
                controller.onPlanAdopted(plan("p2"), controllerInitiated = false)
                controller.onWaiting()
            },
            Case("after Restore", lowersTo = null) { controller, t0 ->
                longStallOnP1(controller, t0)
                controller.onPlanAdopted(plan("p-low", deliveredKbps = 10_000))
                assertTrue(controller.selectRestore())
                controller.onPlanAdopted(plan("p2"))
                controller.onWaiting()
            },
            Case("a lowering's replacement that never starts lowers again", lowersTo = 7_000) { controller, t0 ->
                longStallOnP1(controller, t0)
                controller.onPlanAdopted(plan("p-low", deliveredKbps = 10_000))
                controller.onWaiting()
            },
            Case("an outage in progress", lowersTo = null) { controller, t0 ->
                start(controller, t0)
                controller.onTransportErrorStart()
            },
            Case("an outage that ended 3 s before the deadline", lowersTo = null) { controller, t0 ->
                start(controller, t0)
                controller.onTransportErrorStart()
                at(t0 + 5_000)
                controller.onTransportErrorEnd()
                at(t0 + 8_000)
            },
            Case("an outage that ended 6 s before the deadline", lowersTo = 44_100) { controller, t0 ->
                start(controller, t0)
                controller.onTransportErrorStart()
                at(t0 + 5_000)
                controller.onTransportErrorEnd()
                at(t0 + 11_000)
            },
            Case("a renderer wait", lowersTo = null) { controller, _ ->
                controller.onPlanAdopted(plan("p2"))
                controller.onWaiting(BufferingWaitCause.RENDERER)
            },
            Case("a plan that already played", lowersTo = null) { controller, _ ->
                controller.onPlanAdopted(plan("p2"))
                controller.onPlaying()
                controller.onWaiting()
            },
            Case("the no-lower cooldown", lowersTo = null) { controller, t0 ->
                longStallOnP1(controller, t0)
                controller.onPlanAdopted(plan("p1-again"))
                controller.onWaiting()
            },
            Case("a lowering that was never adopted", lowersTo = null) { controller, t0 ->
                start(controller, t0)
                // The start's own long stall lowers once.
                at(t0 + 16_000)
                assertEquals(1, replans.size)
                controller.onReplanFailed()
                at(t0 + 20_000)
            },
            Case("a pick pending", lowersTo = null) { controller, t0 ->
                start(controller, t0)
                controller.onQualityPickSent()
            },
            Case("a Watch Party room", lowersTo = null) { controller, t0 ->
                start(controller, t0)
                controller.setSuspended(true)
            },
        )
        for (case in cases) {
            replans.clear()
            planThroughputKbps = case.observedKbps
            val controller = newController(case.mode)
            case.setup(this, controller, testScheduler.currentTime)
            replans.clear()

            assertEquals(case.lowersTo != null, controller.onStartDeadlineMissed {}, case.name)
            val expected = case.lowersTo
                ?.let { listOf(BufferingQualityReplan("auto", it, BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER)) }
                .orEmpty()
            assertEquals(expected, replans, case.name)
            controller.reset()
        }
    }

    @Test
    fun `after the first play a stall lowers, but claims a slow link only with measured slow transfer`() = runTest {
        data class Case(val name: String, val kbps: Int?, val mode: BufferingQualityMode, val source: String?)
        val cases = listOf(
            Case("slow transfer measured", kbps = 2_000, mode = BufferingQualityMode.ALWAYS, source = BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER),
            // Media waited on at the server (a slow encoder) and then arrived fast, or in bursts too short to time.
            Case("no transfer timed", kbps = null, mode = BufferingQualityMode.ALWAYS, source = null),
            Case("media arriving above the delivered bitrate", kbps = 80_000, mode = BufferingQualityMode.ALWAYS, source = null),
            Case("an accepted prompt without evidence", kbps = null, mode = BufferingQualityMode.ASK, source = null),
            Case("an accepted prompt on a slow link", kbps = 2_000, mode = BufferingQualityMode.ASK, source = BANDWIDTH_ESTIMATE_SOURCE_OBSERVED_REBUFFER),
        )
        for (case in cases) {
            replans.clear()
            planThroughputKbps = case.kbps
            val controller = newController(case.mode)
            val t0 = testScheduler.currentTime
            controller.onPlanAdopted(plan("p1"))
            controller.onPlaying()
            at(t0 + 125_000)
            controller.onWaiting()
            at(t0 + 131_000)
            if (case.mode == BufferingQualityMode.ASK) assertTrue(controller.selectLower(), case.name)
            // The step-down still goes out: a smaller output helps a slow encoder too.
            assertEquals(listOf(BufferingQualityReplan("auto", 44_100, case.source)), replans, case.name)
            controller.reset()
        }
    }

    @Test
    fun `a deadline lowering that comes to nothing runs the start's failure path once`() = runTest {
        data class Case(
            val name: String,
            val failurePaths: Int,
            val after: TestScope.(BufferingQualityController) -> Unit,
        )
        val cases = listOf(
            Case("the replan fails", failurePaths = 1) { it.onReplanFailed() },
            Case("its plan is never adopted", failurePaths = 1) { },
            Case("its plan is adopted", failurePaths = 0) { it.onPlanAdopted(plan("p-low", deliveredKbps = 10_000)) },
            Case("the plan plays meanwhile", failurePaths = 0) { it.onPlaying() },
            Case("playback stops", failurePaths = 0) { it.onPlaybackStopped() },
        )
        for (case in cases) {
            val controller = newController(BufferingQualityMode.ALWAYS)
            controller.onPlanAdopted(plan("p1"))
            controller.onWaiting()
            var failurePaths = 0
            assertTrue(controller.onStartDeadlineMissed { failurePaths++ }, case.name)
            case.after(this, controller)
            // The rearm passes too.
            at(testScheduler.currentTime + BufferingQualityController.REARM_AFTER_UNADOPTED_MS)
            controller.onReplanFailed()
            assertEquals(case.failurePaths, failurePaths, case.name)
            controller.reset()
        }
    }

    @Test
    fun `a replacement's load never counts as a stall, however long`() = runTest {
        val controller = newController(BufferingQualityMode.ALWAYS)
        controller.onPlanAdopted(plan("p1"))
        controller.onPlaying()
        // An audio track change: its plan loads for 30 s.
        at(60_000)
        controller.onPlanAdopted(plan("p2"), controllerInitiated = false)
        controller.onWaiting()
        assertTrue(controller.loadingReplacement)
        at(90_000)
        assertEquals(emptyList(), replans)

        // Once it plays, its stalls count after its own grace.
        controller.onPlaying()
        assertFalse(controller.loadingReplacement)
        at(110_000)
        controller.onWaiting()
        at(116_000)
        assertEquals(1, replans.size)
    }

    @Test
    fun `in a Watch Party room the controller tracks and summarizes but never acts`() = runTest {
        val controller = newController(BufferingQualityMode.ALWAYS)
        controller.setSuspended(true)
        controller.onPlanAdopted(plan("p1"))
        controller.onPlaying()
        at(125_000)
        controller.onWaiting()
        at(140_000)
        controller.onPlaying()
        assertTrue(replans.isEmpty())
        assertTrue(notices.isEmpty())
        assertEquals(BufferingQualityPill.Hidden, controller.pill.value)

        // Leaving is not a plan boundary: the same plan plays on, with fresh
        // history and no grace, so the stall from the room does not trigger.
        controller.setSuspended(false)
        controller.onWaiting()
        at(145_000)
        controller.onPlaying()
        assertTrue(replans.isEmpty())
        controller.onWaiting()
        at(151_000)
        assertEquals(44_100, replans.single().bandwidthEstimateKbps)

        controller.onPlaybackStopped()
        val summary = summaries.single()
        assertEquals("p1", summary.planId)
        assertEquals(3, summary.stallCount, "the room's stall, the 5 s one, and the one the plan ended in")
    }

    private fun TestScope.cleanWindowController(onReset: () -> Unit) = BufferingQualityController(
        scope = backgroundScope,
        clock = { testScheduler.currentTime },
        onReplan = replans::add,
        onNotice = notices::add,
        onPlanSummary = summaries::add,
        planThroughputKbps = { planThroughputKbps },
        onCleanWindowReset = onReset,
    ).also { it.setMode(BufferingQualityMode.NEVER) }

    @Test
    fun `the clean window starts over at a pause and a counted stall, not a short wait`() = runTest {
        var resets = 0
        val controller = cleanWindowController { resets += 1 }
        controller.onPlanAdopted(plan("p1"))
        controller.onPlaying()
        at(30_000)
        controller.onPause()
        assertEquals(1, resets)
        at(50_000)
        controller.onPlaying()
        at(60_000)
        // A wait under 1,000 ms is no stall.
        controller.onWaiting()
        at(60_500)
        controller.onPlaying()
        at(70_500)
        assertEquals(1, resets)
        controller.onWaiting()
        at(72_000)
        controller.onPlaying()
        assertEquals(2, resets)
        at(197_000)
        controller.onPlaybackStopped()

        val summary = summaries.single()
        assertEquals(1, summary.stallCount)
        assertEquals(175_000L, summary.playedMs)
        assertEquals(125_000L, summary.cleanPlayedMs)
    }
}
