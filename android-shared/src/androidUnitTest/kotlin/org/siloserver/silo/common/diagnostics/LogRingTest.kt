package org.siloserver.silo.common.diagnostics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogRingTest {
    @Test
    fun snapshotIsNewestLastAndGenerationIsolated() {
        val ring = LogRing(capacity = 3, maxBytes = 256)
        val old = ring.currentGeneration
        ring.offer("old")

        val next = ring.rotateGeneration()
        ring.offer("one")
        ring.offer("two")

        assertEquals(listOf("one", "two"), ring.snapshot(next).lines)
        assertTrue(ring.snapshot(old).lines.isEmpty())
        assertEquals(next, ring.snapshot().generation)
    }

    @Test
    fun concurrentOffersPublishUniqueOrderedBoundedEntries() {
        val ring = LogRing(capacity = 4_000, maxBytes = 1_500_000)
        repeat(1_000) { ring.offer("warm-$it") }
        ring.clear()

        val workers = 4
        val offersPerWorker = 25_000
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workers)
        repeat(workers) { worker ->
            executor.execute {
                ready.countDown()
                start.await()
                repeat(offersPerWorker) { index -> ring.offer("$worker-$index") }
            }
        }
        ready.await()
        start.countDown()
        executor.shutdown()
        assertTrue(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS))

        val snapshot = ring.snapshot()
        assertEquals(4_000, snapshot.lines.size)
        assertEquals(snapshot.lines.size, snapshot.lines.toSet().size)
        assertTrue(snapshot.lines.sumOf { it.encodeToByteArray().size } <= 1_500_000)
        assertEquals((workers * offersPerWorker - 4_000).toLong(), snapshot.droppedCount)
    }
}
