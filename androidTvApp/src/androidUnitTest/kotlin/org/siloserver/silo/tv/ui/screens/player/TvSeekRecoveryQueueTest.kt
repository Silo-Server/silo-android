package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.player.seek.forcedSeekMountPosition
import org.siloserver.silo.model.playback.PlaybackTimelineV3

class TvSeekRecoveryQueueTest {
    @Test
    fun directMountRechecksTheLatestTargetWhileWaitingForAdoption() = runTest {
        val queue = TvSeekRecoveryQueue()
        val first = assertIs<TvSeekRecoverySubmission.Start>(queue.submit(1L, reanchor(100.0))).request
        val timeline = PlaybackTimelineV3(timelineOffsetSeconds = 100.0)
        val accepted = mutableListOf<Double>()
        val mounted = queue.adoptMount(
            request = first,
            resolve = { timeline.forcedSeekMountPosition(100.0, queue.queuedTargetSourceSeconds) },
        ) { mount, isCurrent ->
            // First the normal adoption is superseded, then the forced one.
            when (mount.sourcePositionSeconds) {
                100.0 -> queue.submit(2L, reanchor(120.0))
                120.0 -> queue.submit(3L, reanchor(140.0))
            }
            isCurrent().also { if (it) accepted += mount.sourcePositionSeconds }
        }

        assertEquals(listOf(140.0), accepted)
        assertEquals(40.0, mounted?.playerPositionSeconds)
        assertEquals(3L, queue.complete(first)?.seekId)
    }

    @Test
    fun rapidServerSeeksKeepOnlyLatestPendingTarget() {
        val queue = TvSeekRecoveryQueue()
        val first = assertIs<TvSeekRecoverySubmission.Start>(
            queue.submit(1L, reanchor(10.0)),
        ).request

        assertIs<TvSeekRecoverySubmission.Queued>(queue.submit(2L, reanchor(20.0)))
        assertIs<TvSeekRecoverySubmission.Queued>(queue.submit(3L, reanchor(30.0)))

        assertFalse(queue.isCurrent(first, activeSeekId = 3L))
        val promoted = queue.complete(first)
        assertEquals(3L, promoted?.seekId)
        assertEquals(30.0, promoted?.operation?.targetSourceSeconds)
        assertTrue(queue.isCurrent(requireNotNull(promoted), activeSeekId = 3L))
        assertNull(queue.complete(promoted))
        assertFalse(queue.hasInFlight)
    }

    @Test
    fun contentResetInvalidatesInFlightResponseWithoutCompletingNewWork() {
        val queue = TvSeekRecoveryQueue()
        val old = assertIs<TvSeekRecoverySubmission.Start>(
            queue.submit(1L, reanchor(10.0)),
        ).request

        queue.reset()
        val fresh = assertIs<TvSeekRecoverySubmission.Start>(
            queue.submit(2L, reanchor(20.0)),
        ).request

        assertFalse(queue.isCurrent(old, activeSeekId = 2L))
        assertNull(queue.complete(old))
        assertTrue(queue.isCurrent(fresh, activeSeekId = 2L))
    }

    @Test
    fun mountGateRejectsStaleAcknowledgementsAndBlocksLoadReports() {
        val gate = TvTransportMountGate()

        gate.beginLoad()
        assertTrue(gate.suppressPositionReports)
        gate.expect(4L)
        assertFalse(gate.applied(3L))
        assertTrue(gate.suppressPositionReports)
        assertTrue(gate.applied(4L))
        assertFalse(gate.suppressPositionReports)

        gate.expect(5L)
        gate.expect(6L)
        assertFalse(gate.applied(5L))
        assertTrue(gate.suppressPositionReports)
        assertTrue(gate.applied(6L))
        assertFalse(gate.suppressPositionReports)
    }

    private fun reanchor(target: Double) = TvSeekRecoveryOperation.Reanchor(
        targetSourceSeconds = target,
        reason = "test",
    )
}
