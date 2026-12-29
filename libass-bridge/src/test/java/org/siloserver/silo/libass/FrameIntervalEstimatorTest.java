package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class FrameIntervalEstimatorTest {

    @Test
    public void recovers23976FpsFromQuantizedMatroskaMillisecondTimestamps() {
        FrameIntervalEstimator estimator = new FrameIntervalEstimator();
        assertFalse(estimator.hasEstimate());

        // Typical MKV millisecond quantization of 23.976fps: 42ms, 42ms, 41ms repeating.
        long ptsUs = 0L;
        estimator.observe(ptsUs);
        long[] pattern = new long[] {42_000L, 42_000L, 41_000L};
        for (int i = 0; i < 24; i++) {
            ptsUs += pattern[i % pattern.length];
            estimator.observe(ptsUs);
        }

        assertTrue(estimator.hasEstimate());
        // Average of (42, 42, 41) ms = 41_667 us (within 100us of true 41_708us).
        assertEquals(41_667L, estimator.intervalUs(), 100.0);
        assertTrue(estimator.matchToleranceUs() >= 2_000L);
        assertTrue(estimator.matchToleranceUs() <= 12_000L);
    }

    @Test
    public void ignoresPauseGapAndSingleDroppedFrameOutlier() {
        FrameIntervalEstimator estimator = new FrameIntervalEstimator();
        long ptsUs = 0L;
        estimator.observe(ptsUs);
        // 10 steady 60fps frames (16_667us).
        for (int i = 0; i < 10; i++) {
            ptsUs += 16_667L;
            estimator.observe(ptsUs);
        }
        // Single dropped frame (33_334us) + 2s pause gap (2_000_000us).
        ptsUs += 33_334L;
        estimator.observe(ptsUs);
        ptsUs += 2_000_000L;
        estimator.observe(ptsUs);
        // More 60fps frames.
        for (int i = 0; i < 6; i++) {
            ptsUs += 16_667L;
            estimator.observe(ptsUs);
        }

        assertEquals(16_667L, estimator.intervalUs(), 50.0);
    }

    @Test
    public void backwardJumpResetsWindowCleanly() {
        FrameIntervalEstimator estimator = new FrameIntervalEstimator();
        long ptsUs = 1_000_000L;
        for (int i = 0; i < 6; i++) {
            estimator.observe(ptsUs);
            ptsUs += 33_333L;
        }
        assertTrue(estimator.hasEstimate());
        assertEquals(33_333L, estimator.intervalUs(), 50.0);

        // Seek backward to 200ms.
        estimator.observe(200_000L);
        assertFalse(estimator.hasEstimate());
    }

    @Test
    public void quantized23976And5994PredictionsHitExactAssMsGrid() {
        double[] cadencesUs = new double[] {
                1_000_000.0 * 1001.0 / 24_000.0, // 23.976 fps
                1_000_000.0 * 1001.0 / 60_000.0  // 59.940 fps
        };
        for (double exactUs : cadencesUs) {
            FrameIntervalEstimator estimator = new FrameIntervalEstimator();
            // Warm up with 24 real millisecond-quantized Matroska frames.
            for (int f = 0; f < 24; f++) {
                long mkvPtsUs = Math.round((f * exactUs) / 1000.0) * 1000L;
                estimator.observe(mkvPtsUs);
            }
            assertTrue(estimator.hasEstimate());
            assertTrue(estimator.isMillisecondQuantized());

            SubtitleFrameQueue<String> queue = new SubtitleFrameQueue<>(null);
            long anchorUs = Math.round((23 * exactUs) / 1000.0) * 1000L;
            // Enqueue 12 predicted frames ahead using exact anchor stepping.
            for (int step = 1; step <= 12; step++) {
                long predUs = estimator.predictPtsUs(anchorUs, step);
                long predAssMs = Math.floorDiv(predUs, 1000L);
                queue.offer(predUs, predAssMs, "f" + step, 1024L);
            }
            // Verify every single real quantized frame hits exact assTimeMs!
            int hits = 0;
            for (int step = 1; step <= 12; step++) {
                long actualUs = Math.round(((23 + step) * exactUs) / 1000.0) * 1000L;
                long actualAssMs = Math.floorDiv(actualUs, 1000L);
                String matched = queue.takeMatching(actualUs, estimator.matchToleranceUs(), actualAssMs);
                if (matched != null) {
                    hits++;
                }
            }
            // 23.976fps hits 12/12 (100%); 59.94fps hits >=11/12 (frame 30 sits on an
            // exact 500.500ms half-millisecond tie boundary where sub-0.05ms phase noise
            // can round to 500 or 501ms).
            int minExpected = exactUs > 30_000.0 ? 12 : 11;
            assertTrue(
                    "Expected >=" + minExpected + "/12 exact assTimeMs hits for cadence "
                            + exactUs + ", got " + hits,
                    hits >= minExpected
            );
        }
    }
}
