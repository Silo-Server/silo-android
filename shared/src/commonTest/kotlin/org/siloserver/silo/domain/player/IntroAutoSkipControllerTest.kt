package org.siloserver.silo.domain.player

import org.siloserver.silo.model.catalog.TimeRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The conformance suite for the intro-skip prompt.
 *
 * The oracle is the `never` / `ask` / `always` tables in the server repo's
 * `docs/design/2026-08-16-intro-skip-mode.md` ("Prompt behaviour"), with its
 * "When the controls are up" and "Recap and credits pills" sections. The same
 * tables drive web, iOS, tvOS and Roku, so a divergence is meant to fail here
 * rather than arrive as a bug report. The recap and credits pill runs the same
 * `ask` machine, so only what it adds has a case of its own.
 *
 * Rebuffer filtering is deliberately absent: `playbackActive` reaches the
 * controller already settled (see `SettlingFalseEdges`), so a stall shorter than
 * the grace window never becomes a pause here at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IntroAutoSkipControllerTest {

    private val introRange = TimeRange(start = 30.0, end = 90.0)
    private val key = "session-1:file-1:30:90"

    private lateinit var position: MutableStateFlow<Double>
    private lateinit var range: MutableStateFlow<TimeRange?>
    private lateinit var mode: MutableStateFlow<IntroSkipMode>
    private lateinit var introKey: MutableStateFlow<String?>
    private lateinit var playing: MutableStateFlow<Boolean>
    private lateinit var controls: MutableStateFlow<Boolean>

    /** Positions the controller seeked to on its own (the `always` skip). */
    private lateinit var seeks: MutableList<Double>

    private fun setup(startMode: IntroSkipMode) {
        position = MutableStateFlow(0.0)
        range = MutableStateFlow<TimeRange?>(introRange)
        mode = MutableStateFlow(startMode)
        introKey = MutableStateFlow<String?>(key)
        playing = MutableStateFlow(true)
        controls = MutableStateFlow(false)
        seeks = mutableListOf()
    }

    private fun TestScope.newController(
        startMode: IntroSkipMode,
        countdown: Int = 5,
        allowAutoSkip: () -> Boolean = { true },
    ): IntroAutoSkipController {
        setup(startMode)
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        return IntroAutoSkipController(scope = scope, countdownSeconds = countdown).also {
            it.observe(
                position = position,
                introRange = range,
                mode = mode,
                introKey = introKey,
                allowAutoSkip = allowAutoSkip,
                // The real players move the position as a result of the seek,
                // which is exactly what the `Skipped` pill has to survive.
                onSeek = { to -> seeks += to; position.value = to },
                playbackActive = playing,
                controlsVisible = controls,
            )
        }
    }

    private val recapRange = TimeRange(start = 10.0, end = 40.0)
    private val creditsRange = TimeRange(start = 1300.0, end = 1400.0)

    /**
     * The recap and credits pill, through the entry point both players use.
     * It takes no mode: the pill follows the `ask` table whatever the intro
     * mode is.
     */
    private fun TestScope.newSegmentController(countdown: Int): IntroAutoSkipController {
        setup(IntroSkipMode.ASK)
        val markers = MutableStateFlow(
            MarkerTimeline.resolve(
                segments = null,
                intro = null,
                credits = creditsRange,
                recap = recapRange,
                preview = null,
            ),
        )
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        return IntroAutoSkipController(scope = scope, countdownSeconds = countdown).also {
            it.observeSegmentPill(
                position = position,
                markers = markers,
                playbackKey = MutableStateFlow<String?>("session-1:file-1"),
                playbackActive = playing,
                controlsVisible = controls,
            )
        }
    }

    @Test
    fun `joining a group keeps automatic intros and recaps available for manual skip`() = runTest {
        var grouped = false
        val intro = newController(IntroSkipMode.ALWAYS) { !grouped }
        val recap = IntroAutoSkipController(backgroundScope)
        recap.observeSegmentPill(
            position, MutableStateFlow(MarkerTimeline.resolve(null, null, null, recapRange, null)), introKey,
            autoSkipRecap = MutableStateFlow(true),
            allowAutoSkip = { !grouped },
            onSeek = { seeks += it },
        )
        runCurrent()
        grouped = true
        position.value = 15.0
        runCurrent()
        assertEquals(recapRange.end, recap.select())
        position.value = 45.0
        runCurrent()
        assertEquals(introRange.end, intro.select())
        assertTrue(seeks.isEmpty())
    }

    // ---- never ---------------------------------------------------------

    @Test
    fun `never - entering an intro does nothing at all`() = runTest {
        val controller = newController(IntroSkipMode.NEVER, countdown = 3)
        runCurrent()

        position.value = 35.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        assertTrue(seeks.isEmpty())
    }

    // ---- ask -----------------------------------------------------------

    @Test
    fun `ask - the timer running out hides the pill without resolving the intro`() = runTest {
        val controller = newController(IntroSkipMode.ASK, countdown = 3)
        position.value = 35.0
        runCurrent()

        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        assertTrue(seeks.isEmpty(), "the intro keeps playing")

        // Still inside the same intro with the controls hidden: the offer has
        // withdrawn itself and must not come back on its own.
        position.value = 40.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

        // Scrubbing out and back in re-offers, with a full timer.
        position.value = 95.0
        runCurrent()
        position.value = 32.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(3), controller.state.value)
    }

    @Test
    fun `ask - controls showing after the timer ran out bring the pill back without a timer`() = runTest {
        val controller = newController(IntroSkipMode.ASK, countdown = 3)
        position.value = 35.0
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

        controls.value = true
        runCurrent()
        assertEquals(IntroAutoSkipState.Returned, controller.state.value)
        assertFalse(controller.timerRunning.value)

        // Untimed: it stays for as long as the controls do.
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Returned, controller.state.value)

        controls.value = false
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value, "it hides with the controls")
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun `ask - the returned pill does not claim Back and leaves the intro unresolved`() = runTest {
        val controller = newController(IntroSkipMode.ASK, countdown = 3)
        controls.value = true
        position.value = 35.0
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()

        assertFalse(controller.dismiss(), "Back does what it does without the pill")
        runCurrent()
        assertEquals(IntroAutoSkipState.Returned, controller.state.value)

        // Leaving the range takes it down; coming back offers a full timer.
        position.value = 95.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        position.value = 35.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(3), controller.state.value)
    }

    @Test
    fun `ask - Select seeks to the end, resolves, and does not re-offer on scrub back`() = runTest {
        val controller = newController(IntroSkipMode.ASK, countdown = 5)
        position.value = 35.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(5), controller.state.value)

        assertEquals(introRange.end, controller.select())
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

        // The caller performs the seek it was handed.
        position.value = introRange.end
        runCurrent()
        position.value = 40.0
        runCurrent()
        assertEquals(
            IntroAutoSkipState.Hidden,
            controller.state.value,
            "a resolved intro never offers again",
        )

        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(seeks.isEmpty(), "the viewer's own skip is returned, never performed here")
    }

    @Test
    fun `ask - Back dismisses the pill, resolves the intro, and reports the press consumed`() =
        runTest {
            val controller = newController(IntroSkipMode.ASK, countdown = 5)
            position.value = 35.0
            runCurrent()
            assertEquals(IntroAutoSkipState.Asking(5), controller.state.value)

            assertTrue(controller.dismiss(), "the first Back is consumed by the pill")
            runCurrent()
            assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
            assertFalse(controller.dismiss(), "a second Back belongs to the player")

            // Resolved: playback stays where it was and the pill never returns.
            position.value = 40.0
            runCurrent()
            assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
            advanceTimeBy(10_000)
            runCurrent()
            assertTrue(seeks.isEmpty())
        }

    @Test
    fun `ask - pause freezes the timer and play resumes it from the same value`() = runTest {
        val controller = newController(IntroSkipMode.ASK, countdown = 5)
        position.value = 35.0
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(3), controller.state.value)

        playing.value = false
        runCurrent()
        assertEquals(
            IntroAutoSkipState.Asking(3),
            controller.state.value,
            "the pill stays visible and holds its number",
        )
        assertFalse(controller.timerRunning.value)

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(
            IntroAutoSkipState.Asking(3),
            controller.state.value,
            "a frozen timer does not run down while paused",
        )

        playing.value = true
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(3), controller.state.value)
        assertTrue(controller.timerRunning.value)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(2), controller.state.value)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
    }

    // ---- always --------------------------------------------------------

    @Test
    fun `always - the undo for a later intro survives its own skip`() = runTest {
        val controller = newController(IntroSkipMode.ALWAYS, countdown = 3)
        range.value = TimeRange(start = 600.0, end = 660.0)
        position.value = 605.0
        runCurrent()
        assertEquals(listOf(660.0), seeks)
        assertEquals(IntroAutoSkipState.Skipped(3), controller.state.value)
        assertEquals(600.0, controller.select())
    }

    @Test
    fun `always - the undo pill is anchored to the intro, not to the position`() = runTest {
        val controller = newController(IntroSkipMode.ALWAYS, countdown = 5)
        position.value = 35.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Skipped(5), controller.state.value)

        // The seek already put the position past `end`; playback keeps moving.
        position.value = 95.0
        runCurrent()
        position.value = 140.0
        runCurrent()
        assertEquals(
            IntroAutoSkipState.Skipped(5),
            controller.state.value,
            "position changes must not take the undo down",
        )

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Skipped(4), controller.state.value)
    }

    @Test
    fun `always - the timer running out resolves the intro`() = runTest {
        val controller = newController(IntroSkipMode.ALWAYS, countdown = 3)
        position.value = 35.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Skipped(3), controller.state.value)

        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        assertEquals(listOf(introRange.end), seeks)

        // Resolved — scrubbing back into it does not skip again.
        position.value = 35.0
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        assertEquals(listOf(introRange.end), seeks)
    }

    @Test
    fun `always - Select seeks back to the start, resolves, and does not skip again`() = runTest {
        val controller = newController(IntroSkipMode.ALWAYS, countdown = 5)
        position.value = 35.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Skipped(5), controller.state.value)

        assertEquals(introRange.start, controller.select(), "the undo plays the intro")
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

        // The caller performs the seek it was handed; the intro plays through.
        position.value = introRange.start
        runCurrent()
        position.value = 45.0
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        assertEquals(
            listOf(introRange.end),
            seeks,
            "the intro is resolved, so re-entering it does not skip again",
        )
    }

    // ---- recap and credits ---------------------------------------------

    @Test
    fun `recap and credits - a returned pill does not follow a paused seek into another range`() = runTest {
        val controller = newSegmentController(countdown = 3)
        controls.value = true
        position.value = 15.0
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(IntroAutoSkipState.Returned, controller.state.value, "the recap, untimed")

        // Paused, straight from the recap into the credits: no emission lands
        // outside both ranges, and the credits cannot be offered until play.
        playing.value = false
        runCurrent()
        position.value = 1310.0
        runCurrent()
        assertEquals(IntroAutoSkipState.Hidden, controller.state.value)
        assertNull(controller.select(), "the recap's end is not a target any more")

        playing.value = true
        runCurrent()
        assertEquals(IntroAutoSkipState.Asking(3), controller.state.value, "the credits get their own full timer")
        assertEquals(creditsRange.end, controller.select())
    }

    @Test
    fun `recap and credits - a pill held behind the intro pill or Next Up starts its full timer when it shows`() =
        runTest {
            // The players hold playbackActive false while a higher-priority
            // pill or the Next Up screen covers this one.
            val controller = newSegmentController(countdown = 5)
            playing.value = false
            position.value = 15.0
            runCurrent()
            advanceTimeBy(8_000)
            runCurrent()
            assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

            playing.value = true
            runCurrent()
            assertEquals(IntroAutoSkipState.Asking(5), controller.state.value)
        }

    @Test
    fun `autoSkipRecap true seeks past recap automatically and resolves it without showing an intro undo pill`() =
        runTest {
            setup(IntroSkipMode.ASK)
            val markers = MutableStateFlow(
                MarkerTimeline.resolve(
                    segments = null,
                    intro = null,
                    credits = creditsRange,
                    recap = recapRange,
                    preview = null,
                ),
            )
            val autoSkipRecap = MutableStateFlow(true)
            val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
            val controller = IntroAutoSkipController(scope = scope, countdownSeconds = 5).also {
                it.observeSegmentPill(
                    position = position,
                    markers = markers,
                    playbackKey = MutableStateFlow<String?>("session-1:file-1"),
                    playbackActive = playing,
                    controlsVisible = controls,
                    autoSkipRecap = autoSkipRecap,
                    onSeek = { to -> seeks += to; position.value = to },
                )
            }

            position.value = 15.0
            runCurrent()

            assertEquals(listOf(recapRange.end), seeks)
            assertEquals(recapRange.end, position.value)
            assertEquals(IntroAutoSkipState.Hidden, controller.state.value)

            // Scrubbing back into the already-resolved recap must not re-skip it.
            position.value = 15.0
            runCurrent()
            assertEquals(listOf(recapRange.end), seeks)

            // Credits are unaffected by autoSkipRecap and still offer the manual pill.
            position.value = 1310.0
            runCurrent()
            assertEquals(listOf(recapRange.end), seeks)
            assertEquals(IntroAutoSkipState.Asking(5), controller.state.value)
        }
}
