package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public final class SubtitleFrameQueueTest {

    @Test
    public void deduplicatesSharedPayloadBytesAndTransfersOwnershipOnMatch() {
        List<Object> released = new ArrayList<>();
        SubtitleFrameQueue<Object> queue = new SubtitleFrameQueue<>(released::add);

        Object sharedFrame = new Object();
        Object nextFrame = new Object();

        // Three timestamps sharing one unchanged frame count bytes only once.
        queue.offer(100_000L, sharedFrame, 4_096L);
        queue.offer(142_000L, sharedFrame, 4_096L);
        queue.offer(183_000L, sharedFrame, 4_096L);
        queue.offer(225_000L, nextFrame, 8_192L);

        assertEquals(4, queue.size());
        assertEquals(4_096L + 8_192L, queue.totalBytes());

        // Match second timestamp within tolerance: first entry is dropped and released,
        // second is returned to caller without releasing.
        Object matched = queue.takeMatching(141_500L, 5_000L);
        assertSame(sharedFrame, matched);
        assertEquals(1, released.size());
        assertSame(sharedFrame, released.get(0));
        // sharedFrame still has 1 entry left at 183_000L -> bytes remain counted.
        assertEquals(4_096L + 8_192L, queue.totalBytes());
        assertEquals(2, queue.size());

        // Match third entry -> last reference to sharedFrame leaves queue -> its bytes drop.
        Object matched2 = queue.takeMatching(183_000L, 5_000L);
        assertSame(sharedFrame, matched2);
        assertEquals(8_192L, queue.totalBytes());
        assertEquals(1, queue.size());

        // Miss far before nextFrame does NOT drop future frame.
        assertNull(queue.takeMatching(200_000L, 5_000L));
        assertEquals(1, queue.size());

        // Clear releases remaining entries and zeroes byte accounting.
        queue.clear();
        assertEquals(0, queue.size());
        assertEquals(0L, queue.totalBytes());
        assertEquals(2, released.size());
        assertSame(nextFrame, released.get(1));
    }

    @Test
    public void dropBeforeRemovesOnlyStaleFrames() {
        List<Object> released = new ArrayList<>();
        SubtitleFrameQueue<Object> queue = new SubtitleFrameQueue<>(released::add);
        Object a = new Object();
        Object b = new Object();
        Object c = new Object();

        queue.offer(10_000L, a, 100L);
        queue.offer(20_000L, b, 200L);
        queue.offer(30_000L, c, 300L);

        int dropped = queue.dropBefore(20_000L);
        assertEquals(1, dropped);
        assertEquals(2, queue.size());
        assertEquals(500L, queue.totalBytes());
        assertEquals(20_000L, queue.headPtsUs());
        assertEquals(30_000L, queue.tailPtsUs());
    }

    @Test
    public void refusesCrossMillisecondMatchOnCueBoundary() {
        List<Object> released = new ArrayList<>();
        SubtitleFrameQueue<Object> queue = new SubtitleFrameQueue<>(released::add);
        Object frameAt999 = new Object();
        Object frameAt1000 = new Object();

        // Predicted PTS at 999.8ms (assTimeMs=999) must NOT match video PTS 1000.0ms (assTimeMs=1000).
        queue.offer(999_800L, 999L, frameAt999, 1024L);
        assertNull(queue.takeMatching(1_000_000L, 12_000L, 1000L));

        // Exact assTimeMs match succeeds even with sub-millisecond PTS quantization drift.
        queue.offer(1_000_200L, 1000L, frameAt1000, 1024L);
        assertSame(frameAt1000, queue.takeMatching(1_000_000L, 12_000L, 1000L));
    }

    @Test
    public void atomicInvalidateRejectsAndReleasesStaleGenerationOffers() {
        List<Object> released = new ArrayList<>();
        SubtitleFrameQueue<Object> queue = new SubtitleFrameQueue<>(released::add);
        Object oldFrame = new Object();
        Object staleInFlight = new Object();
        Object freshFrame = new Object();

        long gen0 = queue.generation();
        assertTrue(queue.offerIfGeneration(gen0, 100_000L, 100L, oldFrame, 512L));

        long gen1 = queue.invalidate();
        assertEquals(gen0 + 1, gen1);
        assertEquals(0, queue.size());
        assertEquals(1, released.size());
        assertSame(oldFrame, released.get(0));

        // Stale worker offer from gen0 is rejected atomically and released immediately.
        assertFalse(queue.offerIfGeneration(gen0, 142_000L, 142L, staleInFlight, 512L));
        assertEquals(0, queue.size());
        assertEquals(2, released.size());
        assertSame(staleInFlight, released.get(1));

        // Fresh gen1 offer succeeds.
        assertTrue(queue.offerIfGeneration(gen1, 142_000L, 142L, freshFrame, 512L));
        assertSame(freshFrame, queue.takeMatching(142_000L, 5_000L, 142L));
    }
}
