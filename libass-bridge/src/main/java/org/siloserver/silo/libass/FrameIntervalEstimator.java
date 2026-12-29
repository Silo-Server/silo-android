package org.siloserver.silo.libass;

import java.util.Arrays;

/**
 * Estimates the true video frame interval in microseconds from observed
 * presentation timestamps, filtering out seeks, pauses, and dropped-frame
 * outliers.
 *
 * <p>Matroska containers typically quantize 23.976fps timestamps to whole
 * milliseconds ({@code 42ms, 42ms, 41ms}). Averaging the inliers around the
 * rolling median recovers the true {@code 41_708us} cadence so lookahead
 * predictions stay aligned over multi-second windows.
 */
final class FrameIntervalEstimator {

    static final long DEFAULT_INTERVAL_US = 41_667L; // ~24 fps fallback
    static final long MIN_VALID_DELTA_US = 4_000L;   // 250 fps ceiling
    static final long MAX_VALID_DELTA_US = 200_000L; // 5 fps floor
    static final int WINDOW_SIZE = 24;
    static final int MIN_SAMPLES_FOR_ESTIMATE = 3;

    private static final double INLIER_BAND = 0.35;
    private static final double STANDARD_RATE_SNAP_TOLERANCE_US = 150.0;
    private static final double[] STANDARD_INTERVALS_US = new double[] {
            1_000_000.0 * 1001.0 / 24_000.0, // 23.976 fps (41708.333...)
            1_000_000.0 / 24.0,              // 24.000 fps (41666.666...)
            1_000_000.0 / 25.0,              // 25.000 fps (40000.0)
            1_000_000.0 * 1001.0 / 30_000.0, // 29.970 fps (33366.666...)
            1_000_000.0 / 30.0,              // 30.000 fps (33333.333...)
            1_000_000.0 / 50.0,              // 50.000 fps (20000.0)
            1_000_000.0 * 1001.0 / 60_000.0, // 59.940 fps (16683.333...)
            1_000_000.0 / 60.0               // 60.000 fps (16666.666...)
    };

    private final long[] deltas = new long[WINDOW_SIZE];
    private final long[] recentPts = new long[WINDOW_SIZE];
    private final long[] sortScratch = new long[WINDOW_SIZE];
    private int count = 0;
    private int writeIndex = 0;
    private int ptsCount = 0;
    private int ptsWriteIndex = 0;
    private long lastPtsUs = Long.MIN_VALUE;
    private long estimatedIntervalUs = DEFAULT_INTERVAL_US;
    private double exactIntervalUs = DEFAULT_INTERVAL_US;
    private double phaseOriginUs = Double.NaN;
    private boolean millisecondQuantized = true;

    /** Resets all accumulated samples (e.g. on seek, track change, or media transition). */
    synchronized void reset() {
        count = 0;
        writeIndex = 0;
        ptsCount = 0;
        ptsWriteIndex = 0;
        lastPtsUs = Long.MIN_VALUE;
        estimatedIntervalUs = DEFAULT_INTERVAL_US;
        exactIntervalUs = DEFAULT_INTERVAL_US;
        phaseOriginUs = Double.NaN;
        millisecondQuantized = true;
    }

    /**
     * Records a newly observed video frame PTS in microseconds and updates the
     * rolling interval estimate.
     */
    synchronized void observe(long ptsUs) {
        if (ptsUs % 1000L != 0L) {
            millisecondQuantized = false;
        }
        if (lastPtsUs == Long.MIN_VALUE) {
            lastPtsUs = ptsUs;
            recordRecentPts(ptsUs);
            return;
        }
        long delta = ptsUs - lastPtsUs;
        lastPtsUs = ptsUs;

        if (delta <= 0L) {
            // Backward jump (seek or loop): drop stale samples but keep lastPtsUs.
            count = 0;
            writeIndex = 0;
            ptsCount = 0;
            ptsWriteIndex = 0;
            estimatedIntervalUs = DEFAULT_INTERVAL_US;
            exactIntervalUs = DEFAULT_INTERVAL_US;
            phaseOriginUs = Double.NaN;
            recordRecentPts(ptsUs);
            return;
        }
        if (delta < MIN_VALID_DELTA_US || delta > MAX_VALID_DELTA_US) {
            // Ignore pause/rebuffer gaps or duplicate sub-4ms timestamps without discarding history.
            return;
        }

        deltas[writeIndex] = delta;
        writeIndex = (writeIndex + 1) % WINDOW_SIZE;
        if (count < WINDOW_SIZE) {
            count++;
        }
        recordRecentPts(ptsUs);
        recomputeEstimate();
    }

    private void recordRecentPts(long ptsUs) {
        recentPts[ptsWriteIndex] = ptsUs;
        ptsWriteIndex = (ptsWriteIndex + 1) % WINDOW_SIZE;
        if (ptsCount < WINDOW_SIZE) {
            ptsCount++;
        }
    }

    synchronized boolean hasEstimate() {
        return count >= MIN_SAMPLES_FOR_ESTIMATE;
    }

    synchronized long intervalUs() {
        return estimatedIntervalUs;
    }

    synchronized double exactIntervalUs() {
        return exactIntervalUs;
    }

    synchronized boolean isMillisecondQuantized() {
        return millisecondQuantized;
    }

    /**
     * Predicts the PTS {@code steps} video frames ahead of {@code anchorPtsUs}
     * using double-precision cadence accumulation with a phase-aligned grid
     * anchor. For millisecond-quantized containers (Matroska / WebM), rounds
     * to the nearest millisecond grid point so 23.976fps and 59.94fps
     * predictions match exact container timestamps.
     */
    synchronized long predictPtsUs(long anchorPtsUs, int steps) {
        double baseUs = alignedAnchorUs(anchorPtsUs);
        double rawUs = baseUs + steps * exactIntervalUs;
        if (millisecondQuantized) {
            return Math.round(rawUs / 1000.0) * 1000L;
        }
        return Math.round(rawUs);
    }

    /**
     * Computes the starting step index relative to {@code anchorPtsUs} for the
     * next unqueued lookahead frame after {@code tailPtsUs}.
     */
    synchronized int nextStepIndex(long anchorPtsUs, long tailPtsUs) {
        if (tailPtsUs == Long.MIN_VALUE || tailPtsUs < anchorPtsUs || exactIntervalUs <= 0.0) {
            return 1;
        }
        double baseUs = alignedAnchorUs(anchorPtsUs);
        int tailStep = (int) Math.round((tailPtsUs - baseUs) / exactIntervalUs);
        return Math.max(1, tailStep + 1);
    }

    private double alignedAnchorUs(long anchorPtsUs) {
        if (Double.isNaN(phaseOriginUs) || exactIntervalUs <= 0.0) {
            return anchorPtsUs;
        }
        double stepFromOrigin = Math.round((anchorPtsUs - phaseOriginUs) / exactIntervalUs);
        double snapped = phaseOriginUs + stepFromOrigin * exactIntervalUs;
        // Fall back to raw anchor if cadence drifted far from the fitted phase grid (e.g. VFR).
        if (Math.abs(snapped - anchorPtsUs) > exactIntervalUs * 0.35) {
            return anchorPtsUs;
        }
        return snapped;
    }

    /**
     * Matching tolerance around a predicted PTS so quantized container
     * timestamps (e.g. 1ms Matroska rounding) still hit the prerender queue.
     */
    synchronized long matchToleranceUs() {
        long halfStep = estimatedIntervalUs / 3L;
        return Math.max(2_000L, Math.min(12_000L, halfStep));
    }

    private void recomputeEstimate() {
        if (count < MIN_SAMPLES_FOR_ESTIMATE) {
            estimatedIntervalUs = DEFAULT_INTERVAL_US;
            exactIntervalUs = DEFAULT_INTERVAL_US;
            phaseOriginUs = Double.NaN;
            return;
        }
        System.arraycopy(deltas, 0, sortScratch, 0, count);
        Arrays.sort(sortScratch, 0, count);
        long median = sortScratch[count / 2];

        long low = (long) Math.floor(median * (1.0 - INLIER_BAND));
        long high = (long) Math.ceil(median * (1.0 + INLIER_BAND));
        long sum = 0L;
        int inliers = 0;
        for (int i = 0; i < count; i++) {
            long d = deltas[i];
            if (d >= low && d <= high) {
                sum += d;
                inliers++;
            }
        }
        double mean = inliers > 0 ? (double) sum / inliers : (double) median;
        double snapped = snapToStandardRate(mean);
        exactIntervalUs = snapped;
        estimatedIntervalUs = Math.round(snapped);
        recomputePhaseOrigin(snapped);
    }

    private void recomputePhaseOrigin(double intervalUs) {
        if (ptsCount < MIN_SAMPLES_FOR_ESTIMATE || intervalUs <= 0.0) {
            phaseOriginUs = Double.NaN;
            return;
        }
        long ref = recentPts[(ptsWriteIndex - 1 + WINDOW_SIZE) % WINDOW_SIZE];
        double residualSum = 0.0;
        int matched = 0;
        double maxResidual = intervalUs * 0.25;
        for (int i = 0; i < ptsCount; i++) {
            long p = recentPts[i];
            double k = Math.round((p - ref) / intervalUs);
            double residual = (p - ref) - k * intervalUs;
            if (Math.abs(residual) <= maxResidual) {
                residualSum += residual;
                matched++;
            }
        }
        phaseOriginUs = matched >= MIN_SAMPLES_FOR_ESTIMATE
                ? ref + (residualSum / matched)
                : Double.NaN;
    }

    private static double snapToStandardRate(double meanUs) {
        double best = meanUs;
        double bestDiff = STANDARD_RATE_SNAP_TOLERANCE_US;
        for (double candidate : STANDARD_INTERVALS_US) {
            double diff = Math.abs(meanUs - candidate);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = candidate;
            }
        }
        return best;
    }
}
