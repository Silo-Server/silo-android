package org.siloserver.silo.common.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanSummaryWritesTest {
    @Test
    fun aWaitWithNothingInFlightReturnsAtOnce() = runTest {
        PlanSummaryWrites().awaitWrites()
        assertEquals(0, currentTime)
    }

    @Test
    fun aWaitEndsWhenEveryWriteQueuedSoFarHasFinished() = runTest {
        val writes = PlanSummaryWrites()
        val order = mutableListOf<String>()
        writes.queue(backgroundScope) { delay(200); order += "saved" }
        writes.queue(backgroundScope) { delay(100); order += "sent" }
        writes.awaitWrites()
        assertEquals(300, currentTime, "the second write waits for the first")
        assertEquals(listOf("saved", "sent"), order)
    }

    @Test
    fun aWaitGoesAheadAfterItsBound() = runTest {
        val writes = PlanSummaryWrites()
        writes.queue(backgroundScope) { CompletableDeferred<Unit>().await() }
        writes.awaitWrites()
        assertEquals(PLAN_SUMMARY_WAIT_MS, currentTime)
    }
}
