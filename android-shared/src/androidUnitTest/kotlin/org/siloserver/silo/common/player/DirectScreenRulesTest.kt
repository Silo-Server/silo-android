package org.siloserver.silo.common.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.player.seek.forcedSeekMountPosition
import org.siloserver.silo.model.playback.PlaybackTimelineV3

/** The rules the phone and TV screens share for Silo Direct's fallback, outside their view models. */
class DirectScreenRulesTest {
    @Test
    fun `a replan action's recovery starts only on the screen's own session with nothing in its way`() {
        fun decide(
            showsSession: Boolean = true,
            showsError: Boolean = false,
            recoveryRunning: Boolean = false,
            seekInFlight: Boolean = false,
            loadInFlight: Boolean = false,
        ) = directRecoveryDecision(showsSession, showsError, recoveryRunning, seekInFlight, loadInFlight)
        assertEquals(DirectRecoveryDecision.START, decide())
        // Each of these waits: the manager asks again when the work ends, or the session's end answers it.
        assertEquals(DirectRecoveryDecision.WAIT, decide(recoveryRunning = true))
        assertEquals(DirectRecoveryDecision.WAIT, decide(seekInFlight = true))
        assertEquals(DirectRecoveryDecision.WAIT, decide(showsError = true))
        assertEquals(DirectRecoveryDecision.WAIT, decide(showsSession = false))
        // A load owns the session's source until it commits: no recovery starts beside it, even one
        // whose session the screen already shows, and the load's end asks again.
        assertEquals(DirectRecoveryDecision.WAIT, decide(loadInFlight = true))
    }

    @Test
    fun `a restart for a lost Local route is taken only for the screen's own session, with no error and a load to repeat`() {
        assertTrue(directRestartAccepted(showsSession = true, showsError = false, hasLoad = true))
        // The manager then stops the session as before.
        assertFalse(directRestartAccepted(showsSession = false, showsError = false, hasLoad = true))
        assertFalse(directRestartAccepted(showsSession = true, showsError = true, hasLoad = true))
        assertFalse(directRestartAccepted(showsSession = true, showsError = false, hasLoad = false))
    }

    @Test
    fun `a forced mount of a superseded seek lands where the viewer asked last, when the plan reaches it`() {
        val timeline = PlaybackTimelineV3(sourceStartSeconds = 100.0, playerStartSeconds = 0.0, timelineOffsetSeconds = 100.0)
        // The viewer asked for 250 last: the plan's timeline reaches it.
        val latest = timeline.forcedSeekMountPosition(plannedSourceSeconds = 100.0, latestAskedSourceSeconds = 250.0)
        assertEquals(150.0, latest.playerPositionSeconds)
        assertEquals(250.0, latest.sourcePositionSeconds)
        // Before the plan's origin, or nothing asked since: where the plan starts.
        val before = timeline.forcedSeekMountPosition(plannedSourceSeconds = 100.0, latestAskedSourceSeconds = 40.0)
        assertEquals(0.0, before.playerPositionSeconds)
        assertEquals(100.0, before.sourcePositionSeconds)
        val none = timeline.forcedSeekMountPosition(plannedSourceSeconds = 100.0, latestAskedSourceSeconds = null)
        assertEquals(0.0, none.playerPositionSeconds)
        assertEquals(100.0, none.sourcePositionSeconds)
    }

    @Test
    fun `replacement_required restarts once per failure, and again after the restarted attempt played`() {
        val gate = ReplacementRestartGate()
        assertTrue(gate.take("movie-1"))
        // The restarted attempt failed the same way before it played: the error shows.
        assertFalse(gate.take("movie-1"))
        // It played; a later failure on the same title gets its own restart.
        gate.played()
        assertTrue(gate.take("movie-1"))
        assertFalse(gate.take("movie-1"))
        // Another title is another failure.
        assertTrue(gate.take("movie-2"))
    }
}
