package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AdaptiveSubtitleLevelControllerTest {

    private static final long SEC = 1_000_000_000L;
    private static final long BUDGET_24FPS = 41_667_000L;

    @Test
    public void degradesUnderHeavyLoadAndRecoversWithExponentialBackoff() {
        AdaptiveSubtitleLevelController ctrl = new AdaptiveSubtitleLevelController();
        assertEquals(0, ctrl.level());
        assertEquals(1.0f, ctrl.qualityScale(), 0.001f);
        assertFalse(ctrl.isHalfRate());

        long now = 10L * SEC;
        // Feed 8 heavy frames (>85% of 41.67ms budget) -> degrades to Level 1.
        boolean degraded = false;
        for (int i = 0; i < 8; i++) {
            now += BUDGET_24FPS;
            if (ctrl.recordRenderSample(39_000_000L, BUDGET_24FPS, now)) {
                degraded = true;
            }
        }
        assertTrue(degraded);
        assertEquals(1, ctrl.level());
        assertEquals(0.75f, ctrl.qualityScale(), 0.001f);
        assertEquals(10L * SEC, ctrl.currentRecoveryHoldNs());

        // Cool down 1s then 3 missed frames -> degrades to Level 2.
        now += 2L * SEC;
        assertFalse(ctrl.recordMissedFrame(now));
        assertFalse(ctrl.recordMissedFrame(now + 100_000_000L));
        assertTrue(ctrl.recordMissedFrame(now + 200_000_000L));
        assertEquals(2, ctrl.level());
        assertEquals(0.50f, ctrl.qualityScale(), 0.001f);
        assertFalse(ctrl.isHalfRate());
        assertEquals(20L * SEC, ctrl.currentRecoveryHoldNs());

        // Cool down 1s then 3 more missed frames -> degrades to Level 3 (half-rate).
        now += 2L * SEC;
        ctrl.recordMissedFrame(now);
        ctrl.recordMissedFrame(now + 50_000_000L);
        assertTrue(ctrl.recordMissedFrame(now + 100_000_000L));
        assertEquals(3, ctrl.level());
        assertTrue(ctrl.isHalfRate());
        assertEquals(40L * SEC, ctrl.currentRecoveryHoldNs());

        // Light load (<45%) must hold for full 40s recovery backoff before stepping up to Level 2.
        now += 2L * SEC;
        for (int i = 0; i < 12; i++) {
            now += BUDGET_24FPS;
            assertFalse(ctrl.recordRenderSample(5_000_000L, BUDGET_24FPS, now));
        }
        // 39s later: still holding.
        now += 39L * SEC;
        assertFalse(ctrl.recordRenderSample(5_000_000L, BUDGET_24FPS, now));
        // Past 40s hold: recovers to Level 2.
        now += 2L * SEC;
        assertTrue(ctrl.recordRenderSample(5_000_000L, BUDGET_24FPS, now));
        assertEquals(2, ctrl.level());
        assertFalse(ctrl.isHalfRate());

        // Reset restores Level 0 and initial backoff.
        ctrl.reset();
        assertEquals(0, ctrl.level());
        assertEquals(5L * SEC, ctrl.currentRecoveryHoldNs());
    }
}
