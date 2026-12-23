package org.siloserver.silo.common.player.seek

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PendingSeekPresentationGuardTest {
    @Test
    fun forwardSeekSuppressesPreSeekReportsUntilMidpointIsCrossed() {
        val guard = PendingSeekPresentationGuard()
        val pending = guard.begin(
            originPositionMs = 10_000L,
            targetPositionMs = 110_000L,
            nowElapsedRealtimeMs = 1_000L,
        )

        assertEquals(
            SeekPositionDecision.Suppress(pending.generation, 110_000L),
            guard.onPositionReport(positionMs = 20_000L, nowElapsedRealtimeMs = 1_100L),
        )
        assertEquals(
            SeekPositionDecision.Publish(
                positionMs = 60_000L,
                completedGeneration = pending.generation,
                completion = SeekPresentationCompletion.MidpointCrossed,
            ),
            guard.onPositionReport(positionMs = 60_000L, nowElapsedRealtimeMs = 1_200L),
        )
        assertNull(guard.pending)
    }

    @Test
    fun positionReportReleasesGuardAtConfiguredTimeout() {
        val guard = PendingSeekPresentationGuard(timeoutMs = 50L)
        val pending = guard.begin(0L, 100_000L, nowElapsedRealtimeMs = 10L)

        assertEquals(
            SeekPositionDecision.Suppress(pending.generation, 100_000L),
            guard.onPositionReport(positionMs = 0L, nowElapsedRealtimeMs = 59L),
        )
        assertEquals(
            SeekPositionDecision.Publish(
                positionMs = 0L,
                completedGeneration = pending.generation,
                completion = SeekPresentationCompletion.TimedOut,
            ),
            guard.onPositionReport(positionMs = 0L, nowElapsedRealtimeMs = 60L),
        )
        assertNull(guard.pending)
    }
}
