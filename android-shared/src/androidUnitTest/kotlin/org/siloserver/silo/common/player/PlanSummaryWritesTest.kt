package org.siloserver.silo.common.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanSummaryWritesTest {
    @Test
    fun aWaitGoesAheadAfterItsBound() = runTest {
        val writes = PlanSummaryWrites()
        writes.queue(backgroundScope) { CompletableDeferred<Unit>().await() }
        writes.awaitWrites()
        assertEquals(PLAN_SUMMARY_WAIT_MS, currentTime)
    }
}
