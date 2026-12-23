package org.siloserver.silo.watchtogether

import org.siloserver.silo.model.watchtogether.TransportAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomCatchupTest {
    private fun decide(
        action: TransportAction,
        drift: Double,
        memberPlaying: Boolean = true,
        reachable: Boolean = false,
        intendsToPlay: Boolean = memberPlaying,
        rateCapable: Boolean = true,
        host: Boolean = false,
    ) = RoomCatchup.decideCommand(
        action, drift, memberPlaying, action == TransportAction.Play, reachable, intendsToPlay, rateCapable, host,
    )

    // ---- command application -------------------------------------------------------------

    @Test
    fun `a play for a playing member nudges up to the hard seek limit, even when the target is buffered`() {
        assertEquals(RoomCatchup.Decision.None, decide(TransportAction.Play, 0.4, reachable = true))
        assertEquals(RoomCatchup.Decision.Nudge(1.02), decide(TransportAction.Play, 0.5, reachable = true))
        assertEquals(RoomCatchup.Decision.Nudge(0.96), decide(TransportAction.Play, -5.0, reachable = true))
        assertEquals(RoomCatchup.Decision.SeekOrReload, decide(TransportAction.Play, 5.01))
        assertEquals(RoomCatchup.Decision.SeekOrReload, decide(TransportAction.Play, -8.0, reachable = true))
    }

    @Test
    fun `a play for a member at rest seeks only for a large gap or a cheap one`() {
        val play = { drift: Double, reachable: Boolean ->
            decide(TransportAction.Play, drift, memberPlaying = false, reachable = reachable)
        }
        assertEquals(RoomCatchup.Decision.None, play(1.0, true))
        assertEquals(RoomCatchup.Decision.Seek, play(1.1, true))
        assertEquals(RoomCatchup.Decision.None, play(4.9, false))
        assertEquals(RoomCatchup.Decision.Seek, play(-5.1, false))
    }

    @Test
    fun `without rate support a nudge becomes a seek beyond one second`() {
        val play = { drift: Double, reachable: Boolean ->
            decide(TransportAction.Play, drift, reachable = reachable, rateCapable = false)
        }
        assertEquals(RoomCatchup.Decision.None, play(0.8, true))
        assertEquals(RoomCatchup.Decision.None, play(0.8, false))
        assertEquals(RoomCatchup.Decision.Seek, play(1.5, true))
        // Out of reach in place: nothing else would ever converge it, so
        // the reload budget paces a rebuild.
        assertEquals(RoomCatchup.Decision.SeekOrReload, play(3.0, false))
        assertEquals(RoomCatchup.Decision.SeekOrReload, play(-3.0, false))
        assertEquals(RoomCatchup.Decision.SeekOrReload, play(6.0, false))
    }

    @Test
    fun `the host seeks above two seconds where a guest nudges`() {
        // A released server re-anchors the room to a host report more than 2 s off.
        assertEquals(RoomCatchup.Decision.Nudge(1.04), decide(TransportAction.Play, 2.5))
        assertEquals(RoomCatchup.Decision.SeekOrReload, decide(TransportAction.Play, 2.5, host = true))
        assertEquals(RoomCatchup.Decision.SeekOrReload, decide(TransportAction.Play, -2.5, reachable = true, host = true))
        assertEquals(RoomCatchup.Decision.Nudge(1.04), decide(TransportAction.Play, 1.9, host = true))
        // Buffering toward play, at rest, and pausing use the same threshold.
        assertEquals(
            RoomCatchup.Decision.SeekOrReload,
            decide(TransportAction.Play, 2.5, memberPlaying = false, intendsToPlay = true, host = true),
        )
        assertEquals(RoomCatchup.Decision.Seek, decide(TransportAction.Play, 2.5, memberPlaying = false, host = true))
        assertEquals(RoomCatchup.Decision.Seek, decide(TransportAction.Pause, 2.5, host = true))
        assertEquals(RoomCatchup.Decision.None, decide(TransportAction.Pause, 2.5))
    }

    // ---- rate --------------------------------------------------------------------------

    @Test
    fun `the loop starts a nudge beyond the deadband and keeps it until within the settle band`() {
        val loop = { drift: Double, nudging: Boolean -> RoomCatchup.loopDecision(drift, nudging) }
        assertEquals(RoomCatchup.Decision.None, loop(0.3, false))
        assertEquals(RoomCatchup.Decision.Nudge(1.02), loop(0.5, false))
        // Hysteresis: the same drift continues a running nudge.
        assertEquals(RoomCatchup.Decision.Nudge(1.01), loop(0.3, true))
        assertEquals(RoomCatchup.Decision.Nudge(0.99), loop(-0.11, true))
        assertEquals(RoomCatchup.Decision.None, loop(0.1, true))
        assertEquals(RoomCatchup.Decision.None, loop(-0.05, true))
    }

    @Test
    fun `fallback seeks aim ahead by the measured shortfall and back off until they converge`() {
        // A seek that took 1.5 s left the member 1.5 s behind.
        var step = RoomCatchup.fallbackAfterSeek(leadSeconds = 0.0, intervalMs = 1_000, driftSeconds = 1.5)
        assertEquals(RoomCatchup.FallbackStep(1.5, 2_000), step)
        // Still 1.2 s short: the lead grows by it, but no further than the host
        // band, so a host never lands far enough ahead to move the room; the
        // interval doubles again.
        step = RoomCatchup.fallbackAfterSeek(step.leadSeconds, step.intervalMs, driftSeconds = 1.2)
        assertEquals(RoomCatchup.FallbackStep(RoomCatchup.HOST_COMMAND_SEEK_SECONDS, 4_000), step)
        // The lead stays capped and the interval tops out at 16 s.
        step = RoomCatchup.fallbackAfterSeek(step.leadSeconds, 16_000, driftSeconds = 2.0)
        assertEquals(RoomCatchup.FallbackStep(2.0, 16_000), step)
        // Overshooting shrinks the lead, never below zero; converging resets the interval.
        step = RoomCatchup.fallbackAfterSeek(leadSeconds = 0.5, intervalMs = 8_000, driftSeconds = -0.8)
        assertEquals(RoomCatchup.FallbackStep(0.0, 1_000), step)
    }

    // ---- reload budget -------------------------------------------------------------------

    @Test
    fun `one reload at a time with doubling backoff and a capped lead`() {
        val budget = RoomReloadBudget()
        assertTrue(budget.allowed(0))
        assertEquals(100.0, budget.begin(100.0, nowMs = 0, durationSeconds = 5_000.0))
        assertFalse(budget.allowed(1_000))
        budget.noteLoading()
        assertTrue(budget.landed(100.5))
        budget.land(nowMs = 4_000)
        assertFalse(budget.allowed(13_999))
        assertTrue(budget.allowed(14_000))

        // The next reload aims ahead by the last load time, capped at the duration.
        assertEquals(204.0, budget.begin(200.0, nowMs = 14_000, durationSeconds = 5_000.0))
        budget.abandon(nowMs = 15_000)
        assertFalse(budget.allowed(34_999))
        assertTrue(budget.allowed(35_000))
        assertEquals(203.0, budget.begin(203.0 - 4.0 + 4.0, nowMs = 35_000, durationSeconds = 203.0))
    }
}
