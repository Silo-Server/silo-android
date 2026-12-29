package org.siloserver.silo.libass;

import java.util.Arrays;

/**
 * Adaptive subtitle quality controller that steps render resolution down (and
 * finally enables half-rate animation updates) when libass rasterization
 * approaches the video frame budget, then recovers with exponential backoff
 * once load subsides.
 *
 * <p>Quality ladder:
 * <ul>
 *   <li>Level 0: 1.00x scale, full frame rate</li>
 *   <li>Level 1: 0.75x scale, full frame rate</li>
 *   <li>Level 2: 0.50x scale, full frame rate</li>
 *   <li>Level 3: 0.50x scale, half-rate animation cadence</li>
 * </ul>
 */
final class AdaptiveSubtitleLevelController {

    static final int MAX_LEVEL = 3;

    private static final float[] LEVEL_SCALES = new float[] {1.0f, 0.75f, 0.50f, 0.50f};
    private static final boolean[] LEVEL_HALF_RATE = new boolean[] {false, false, false, true};

    private static final int SAMPLE_WINDOW = 20;
    private static final int MIN_SAMPLES_DEGRADE = 8;
    private static final int MIN_SAMPLES_RECOVER = 12;

    private static final float DEGRADE_P90_THRESHOLD = 0.85f;
    private static final float RECOVER_P90_THRESHOLD = 0.45f;

    private static final long DEGRADE_COOLDOWN_NS = 1_000_000_000L; // 1s
    private static final long MISS_WINDOW_NS = 1_000_000_000L;      // 1s
    private static final int MISS_DEGRADE_THRESHOLD = 3;

    private static final long INITIAL_UP_HOLD_NS = 5_000_000_000L;  // 5s
    private static final long MAX_UP_HOLD_NS = 60_000_000_000L;     // 60s

    private final float[] utilizations = new float[SAMPLE_WINDOW];
    private final float[] sortScratch = new float[SAMPLE_WINDOW];
    private final long[] missTimestampsNs = new long[MISS_DEGRADE_THRESHOLD];

    private int level = 0;
    private int sampleCount = 0;
    private int sampleWriteIdx = 0;
    private int missCount = 0;
    private int missWriteIdx = 0;
    private long lastLevelChangeNs = Long.MIN_VALUE;
    private long lowLoadSinceNs = Long.MIN_VALUE;
    private long upHoldNs = INITIAL_UP_HOLD_NS;

    synchronized int level() {
        return level;
    }

    synchronized float qualityScale() {
        return LEVEL_SCALES[level];
    }

    synchronized boolean isHalfRate() {
        return LEVEL_HALF_RATE[level];
    }

    synchronized long currentRecoveryHoldNs() {
        return upHoldNs;
    }

    /** Resets back to Level 0 (e.g. on track change or new media item). */
    synchronized void reset() {
        level = 0;
        clearWindow();
        lastLevelChangeNs = Long.MIN_VALUE;
        lowLoadSinceNs = Long.MIN_VALUE;
        upHoldNs = INITIAL_UP_HOLD_NS;
    }

    /**
     * Records a completed render measurement and returns {@code true} if the
     * quality level changed.
     */
    synchronized boolean recordRenderSample(long renderDurationNs, long frameBudgetNs, long nowNs) {
        if (frameBudgetNs <= 0L || renderDurationNs < 0L) {
            return false;
        }
        float ratio = (float) renderDurationNs / (float) frameBudgetNs;
        utilizations[sampleWriteIdx] = ratio;
        sampleWriteIdx = (sampleWriteIdx + 1) % SAMPLE_WINDOW;
        if (sampleCount < SAMPLE_WINDOW) {
            sampleCount++;
        }

        if (sampleCount < MIN_SAMPLES_DEGRADE) {
            return false;
        }

        float p90 = computeP90();
        if (p90 >= DEGRADE_P90_THRESHOLD) {
            lowLoadSinceNs = Long.MIN_VALUE;
            return tryDegrade(nowNs);
        }

        if (level > 0 && sampleCount >= MIN_SAMPLES_RECOVER
                && p90 <= RECOVER_P90_THRESHOLD
                && countRecentMisses(nowNs) == 0) {
            if (lowLoadSinceNs == Long.MIN_VALUE) {
                lowLoadSinceNs = nowNs;
                return false;
            }
            if (nowNs - lowLoadSinceNs >= upHoldNs) {
                level--;
                lastLevelChangeNs = nowNs;
                lowLoadSinceNs = Long.MIN_VALUE;
                clearWindow();
                return true;
            }
        } else {
            lowLoadSinceNs = Long.MIN_VALUE;
        }
        return false;
    }

    /**
     * Records a missed/late subtitle frame and returns {@code true} if the
     * quality level stepped down.
     */
    synchronized boolean recordMissedFrame(long nowNs) {
        lowLoadSinceNs = Long.MIN_VALUE;
        missTimestampsNs[missWriteIdx] = nowNs;
        missWriteIdx = (missWriteIdx + 1) % MISS_DEGRADE_THRESHOLD;
        if (missCount < MISS_DEGRADE_THRESHOLD) {
            missCount++;
        }
        if (countRecentMisses(nowNs) >= MISS_DEGRADE_THRESHOLD) {
            return tryDegrade(nowNs);
        }
        return false;
    }

    private boolean tryDegrade(long nowNs) {
        if (level >= MAX_LEVEL) return false;
        if (lastLevelChangeNs != Long.MIN_VALUE && nowNs - lastLevelChangeNs < DEGRADE_COOLDOWN_NS) {
            return false;
        }
        level++;
        lastLevelChangeNs = nowNs;
        lowLoadSinceNs = Long.MIN_VALUE;
        upHoldNs = Math.min(MAX_UP_HOLD_NS, upHoldNs * 2L);
        clearWindow();
        return true;
    }

    private int countRecentMisses(long nowNs) {
        int recent = 0;
        for (int i = 0; i < missCount; i++) {
            long ts = missTimestampsNs[i];
            if (nowNs - ts >= 0L && nowNs - ts <= MISS_WINDOW_NS) {
                recent++;
            }
        }
        return recent;
    }

    private float computeP90() {
        System.arraycopy(utilizations, 0, sortScratch, 0, sampleCount);
        Arrays.sort(sortScratch, 0, sampleCount);
        int idx = (int) Math.ceil(0.90 * sampleCount) - 1;
        idx = Math.max(0, Math.min(sampleCount - 1, idx));
        return sortScratch[idx];
    }

    private void clearWindow() {
        sampleCount = 0;
        sampleWriteIdx = 0;
        missCount = 0;
        missWriteIdx = 0;
    }
}
