package org.siloserver.silo.common.player.seek

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuickSkipAccumulatorTest {
    @Test
    fun staleDeadlineCannotCommitNewerGeneration() {
        val accumulator = QuickSkipAccumulator()
        val bounds = SeekBoundsMs(endPositionMs = 600_000L)
        val first = accumulator.addSkip(30_000L, 100_000L, bounds, 1_000L)
        val second = accumulator.addSkip(30_000L, 100_000L, bounds, 1_100L)

        assertNull(accumulator.commitIfDue(first.generation, 1_200L))
        assertEquals(second, accumulator.pending)
        assertNull(accumulator.commitIfDue(second.generation, 1_299L))

        assertEquals(
            QuickSkipCommit(second.generation, 160_000L),
            accumulator.commitIfDue(second.generation, 1_300L),
        )
        assertNull(accumulator.pending)
    }
}
