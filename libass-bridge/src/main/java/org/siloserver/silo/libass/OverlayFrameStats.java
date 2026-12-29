package org.siloserver.silo.libass;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free diagnostic counters for the frame-synced ASS overlay pipeline.
 */
final class OverlayFrameStats {

    final AtomicLong presented = new AtomicLong();
    final AtomicLong cacheHits = new AtomicLong();
    final AtomicLong unchanged = new AtomicLong();
    final AtomicLong late = new AtomicLong();
    final AtomicLong missed = new AtomicLong();
    final AtomicLong prerendered = new AtomicLong();
    final AtomicLong urgent = new AtomicLong();
    final AtomicLong mispredicted = new AtomicLong();

    volatile int level = 0;
    volatile int renderWidth = 0;
    volatile int renderHeight = 0;
    volatile int queueDepth = 0;
    volatile long queueBytes = 0L;
    volatile boolean sharedGlContext = false;

    void reset() {
        presented.set(0L);
        cacheHits.set(0L);
        unchanged.set(0L);
        late.set(0L);
        missed.set(0L);
        prerendered.set(0L);
        urgent.set(0L);
        mispredicted.set(0L);
        level = 0;
        renderWidth = 0;
        renderHeight = 0;
        queueDepth = 0;
        queueBytes = 0L;
        sharedGlContext = false;
    }

    String formatSummary() {
        long hits = cacheHits.get();
        long misses = missed.get();
        long totalLookups = hits + misses;
        String hitDisplay = totalLookups > 0L
                ? String.format(
                        Locale.US,
                        "%d%%",
                        (int) Math.max(0L, Math.min(100L, (hits * 100L) / totalLookups))
                )
                : "n/a";
        double queueMiB = queueBytes / (1024.0 * 1024.0);
        return String.format(
                Locale.US,
                "%dx%d L%d · hit %s · q=%d (%.1f MiB) · late=%d miss=%d",
                renderWidth,
                renderHeight,
                level,
                hitDisplay,
                queueDepth,
                queueMiB,
                late.get(),
                misses
        );
    }
}
