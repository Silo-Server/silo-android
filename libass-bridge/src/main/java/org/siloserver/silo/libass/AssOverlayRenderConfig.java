package org.siloserver.silo.libass;

/**
 * Device-tier configuration for libass native cache limits, frame render
 * resolution cap, and lookahead prerenderer memory budgets.
 *
 * Pure Java with no Android framework dependencies so tier selection and
 * even-aligned render size math stay directly unit-testable on the JVM.
 */
public final class AssOverlayRenderConfig {

    public enum Tier {
        LOW_RAM,
        MID,
        HIGH
    }

    /** Even-aligned render target dimensions passed to libass. */
    public static final class RenderSize {
        public final int width;
        public final int height;

        public RenderSize(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof RenderSize)) return false;
            RenderSize that = (RenderSize) other;
            return width == that.width && height == that.height;
        }

        @Override
        public int hashCode() {
            return 31 * width + height;
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    public static final int MAX_PIXELS_720P = 1280 * 720;
    public static final int MAX_PIXELS_1080P = 1920 * 1080;

    private static final long LOW_RAM_TOTAL_BYTES_CEILING = 2_500_000_000L;
    private static final long MID_RAM_TOTAL_BYTES_CEILING = 4_800_000_000L;
    private static final int LOW_RAM_HEAP_MB_CEILING = 192;
    private static final int MID_RAM_HEAP_MB_CEILING = 384;

    private static final AssOverlayRenderConfig LOW_RAM_CONFIG = new AssOverlayRenderConfig(
            Tier.LOW_RAM,
            /* glyphCacheLimit= */ 5_000,
            /* cacheSizeMb= */ 32,
            /* maxRenderPixels= */ MAX_PIXELS_720P,
            /* prerenderLookaheadUs= */ 350_000L,
            /* maxQueueBytes= */ 8L * 1024L * 1024L
    );

    private static final AssOverlayRenderConfig MID_CONFIG = new AssOverlayRenderConfig(
            Tier.MID,
            /* glyphCacheLimit= */ 10_000,
            /* cacheSizeMb= */ 64,
            /* maxRenderPixels= */ MAX_PIXELS_1080P,
            /* prerenderLookaheadUs= */ 450_000L,
            /* maxQueueBytes= */ 16L * 1024L * 1024L
    );

    private static final AssOverlayRenderConfig HIGH_CONFIG = new AssOverlayRenderConfig(
            Tier.HIGH,
            /* glyphCacheLimit= */ 10_000,
            /* cacheSizeMb= */ 128,
            /* maxRenderPixels= */ MAX_PIXELS_1080P,
            /* prerenderLookaheadUs= */ 500_000L,
            /* maxQueueBytes= */ 24L * 1024L * 1024L
    );

    private final Tier tier;
    private final int glyphCacheLimit;
    private final int cacheSizeMb;
    private final int maxRenderPixels;
    private final long prerenderLookaheadUs;
    private final long maxQueueBytes;

    public AssOverlayRenderConfig(
            Tier tier,
            int glyphCacheLimit,
            int cacheSizeMb,
            int maxRenderPixels,
            long prerenderLookaheadUs,
            long maxQueueBytes
    ) {
        this.tier = tier;
        this.glyphCacheLimit = Math.max(1_000, glyphCacheLimit);
        this.cacheSizeMb = Math.max(16, cacheSizeMb);
        this.maxRenderPixels = Math.max(0, maxRenderPixels);
        this.prerenderLookaheadUs = Math.max(0L, prerenderLookaheadUs);
        this.maxQueueBytes = Math.max(4L * 1024L * 1024L, maxQueueBytes);
    }

    /** Conservative default for callers without device memory metadata. */
    public static AssOverlayRenderConfig standard() {
        return MID_CONFIG;
    }

    /**
     * Selects a memory- and GPU-appropriate configuration from the device's
     * RAM and ART heap profile. Low-RAM Android TV sticks (1–2 GiB) land in
     * {@link Tier#LOW_RAM} so libass bitmap caches never trigger LMK kills.
     */
    public static AssOverlayRenderConfig forDevice(
            boolean isLowRamDevice,
            long totalRamBytes,
            int heapLimitMb
    ) {
        if (isLowRamDevice
                || (totalRamBytes > 0L && totalRamBytes <= LOW_RAM_TOTAL_BYTES_CEILING)
                || (heapLimitMb > 0 && heapLimitMb <= LOW_RAM_HEAP_MB_CEILING)) {
            return LOW_RAM_CONFIG;
        }
        // Native libass bitmap caches live in native C++ memory rather than the
        // Java ART heap. Modern 6-16 GiB Android phones still report a standard
        // 256 MiB ART heap class without largeHeap, so prefer total physical
        // RAM when known to distinguish MID vs HIGH.
        if (totalRamBytes > 0L) {
            return totalRamBytes < MID_RAM_TOTAL_BYTES_CEILING ? MID_CONFIG : HIGH_CONFIG;
        }
        if (heapLimitMb <= 0 || heapLimitMb <= MID_RAM_HEAP_MB_CEILING) {
            return MID_CONFIG;
        }
        return HIGH_CONFIG;
    }

    public Tier tier() {
        return tier;
    }

    public int glyphCacheLimit() {
        return glyphCacheLimit;
    }

    public int cacheSizeMb() {
        return cacheSizeMb;
    }

    public int maxRenderPixels() {
        return maxRenderPixels;
    }

    public long prerenderLookaheadUs() {
        return prerenderLookaheadUs;
    }

    public long maxQueueBytes() {
        return maxQueueBytes;
    }

    /**
     * Computes the even-aligned surface/render dimensions capped at
     * {@link #maxRenderPixels} and scaled by {@code qualityScale} (clamped to
     * {@code (0, 1]}). Returns {@code (0, 0)} if either input dimension is
     * non-positive.
     */
    public RenderSize computeRenderSize(int surfaceWidth, int surfaceHeight, float qualityScale) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            return new RenderSize(0, 0);
        }
        double clampedScale = Float.isNaN(qualityScale)
                ? 1.0
                : Math.max(0.1, Math.min(1.0, (double) qualityScale));
        double targetW = surfaceWidth * clampedScale;
        double targetH = surfaceHeight * clampedScale;
        if (maxRenderPixels > 0) {
            double pixels = targetW * targetH;
            if (pixels > maxRenderPixels) {
                double capScale = Math.sqrt(maxRenderPixels / pixels);
                targetW *= capScale;
                targetH *= capScale;
            }
        }
        int alignedW = Math.max(2, ((int) Math.round(targetW)) & ~1);
        int alignedH = Math.max(2, ((int) Math.round(targetH)) & ~1);
        if (maxRenderPixels > 0 && (long) alignedW * alignedH > maxRenderPixels) {
            if (alignedW >= alignedH && alignedW > 2) {
                alignedW -= 2;
            } else if (alignedH > 2) {
                alignedH -= 2;
            }
        }
        return new RenderSize(alignedW, alignedH);
    }

    public RenderSize computeRenderSize(int surfaceWidth, int surfaceHeight) {
        return computeRenderSize(surfaceWidth, surfaceHeight, 1f);
    }
}
