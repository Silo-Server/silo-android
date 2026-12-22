package org.siloserver.silo.libass;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;

/**
 * Per-player font and native lifecycle coordinator that fences Media3
 * background extractor callbacks against player teardown and playlist
 * replacement.
 *
 * Keeps native font loading deduplicated across retries/reprepares, enforces
 * single-font and cumulative byte budgets, clears native fonts only when the
 * playlist is replaced after libass was initialized, and guarantees native
 * release runs at most once after retirement.
 */
final class AssFontSession {
    static final int MAX_SINGLE_FONT_BYTES = 16 * 1024 * 1024; // 16 MiB
    static final long MAX_TOTAL_FONT_BYTES = 64L * 1024L * 1024L; // 64 MiB

    /**
     * What a server font bundle may add, the most the server sends. It is
     * separate from the container's budget: a file with hundreds of fonts uses
     * that up, and the bundle holds the ones its script names.
     */
    static final long MAX_BUNDLE_FONT_BYTES = 32L * 1024L * 1024L; // 32 MiB

    interface NativeSink {
        void addFont(String name, byte[] data);

        boolean isNativeAssInitialized();

        void clearNativeFonts();

        void release();
    }

    private final NativeSink sink;
    private final int maxSingleFontBytes;
    private final long maxTotalFontBytes;
    private final AtomicBoolean retired = new AtomicBoolean(false);
    private final Object lock = new Object();
    private final Set<FontFingerprint> loadedFonts = new HashSet<>();
    private long loadedFontBytes = 0L;
    private long loadedBundleBytes = 0L;
    private long mediaGeneration = 0L;
    private boolean hasFonts = false;

    AssFontSession(NativeSink sink) {
        this(sink, MAX_SINGLE_FONT_BYTES, MAX_TOTAL_FONT_BYTES);
    }

    AssFontSession(NativeSink sink, int maxSingleFontBytes, long maxTotalFontBytes) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.maxSingleFontBytes = maxSingleFontBytes;
        this.maxTotalFontBytes = maxTotalFontBytes;
    }

    boolean isRetired() {
        return retired.get();
    }

    long currentMediaGeneration() {
        synchronized (lock) {
            return mediaGeneration;
        }
    }

    int maxSingleFontBytes() {
        return maxSingleFontBytes;
    }

    long remainingFontBudgetBytes() {
        synchronized (lock) {
            if (retired.get()) return 0L;
            return Math.max(0L, maxTotalFontBytes - loadedFontBytes);
        }
    }

    /**
     * Records and forwards a font attachment if this session is still active,
     * the caller's media generation matches, the font fits the single-font and
     * cumulative budgets, and the exact font payload has not already been
     * loaded in this generation.
     *
     * Retries or reprepares that see an already-loaded font return {@code false}
     * without re-uploading to libass or double-charging the cumulative budget.
     */
    boolean addFontIfCurrent(long expectedGeneration, String name, byte[] data) {
        if (!isLoadable(name, data)) return false;
        FontFingerprint fingerprint = FontFingerprint.of(name, data);
        synchronized (lock) {
            if (expectedGeneration != mediaGeneration
                    || loadedFontBytes + data.length > maxTotalFontBytes
                    || !addIfNew(fingerprint, name, data)) {
                return false;
            }
            loadedFontBytes += data.length;
            return true;
        }
    }

    /**
     * {@link #addFontIfCurrent} for a font from the server's bundle, which has
     * a budget of its own.
     */
    boolean addBundleFontIfCurrent(long expectedGeneration, String name, byte[] data) {
        if (!isLoadable(name, data)) return false;
        FontFingerprint fingerprint = FontFingerprint.of(name, data);
        synchronized (lock) {
            if (expectedGeneration != mediaGeneration
                    || loadedBundleBytes + data.length > MAX_BUNDLE_FONT_BYTES
                    || !addIfNew(fingerprint, name, data)) {
                return false;
            }
            loadedBundleBytes += data.length;
            return true;
        }
    }

    private boolean isLoadable(String name, byte[] data) {
        return name != null && !name.isEmpty()
                && data != null && data.length > 0 && data.length <= maxSingleFontBytes;
    }

    /** Call with {@link #lock} held. */
    private boolean addIfNew(FontFingerprint fingerprint, String name, byte[] data) {
        if (retired.get() || loadedFonts.contains(fingerprint)) return false;
        sink.addFont(name, data);
        loadedFonts.add(fingerprint);
        hasFonts = true;
        return true;
    }

    /**
     * Advances the media generation and clears font tracking when the playlist
     * is replaced or cleared. Native {@code clearFont()} runs only if fonts
     * were added and libass was already initialized, preserving lazy native
     * startup for non-ASS media.
     */
    void onPlaylistReplaced() {
        synchronized (lock) {
            if (retired.get()) return;
            mediaGeneration += 1L;
            boolean shouldClearNative = hasFonts && sink.isNativeAssInitialized();
            loadedFonts.clear();
            loadedFontBytes = 0L;
            loadedBundleBytes = 0L;
            hasFonts = false;
            if (shouldClearNative) {
                sink.clearNativeFonts();
            }
        }
    }

    /**
     * Marks this session retired and releases underlying native resources once.
     */
    void retire() {
        if (!retired.compareAndSet(false, true)) return;
        synchronized (lock) {
            mediaGeneration += 1L;
            loadedFonts.clear();
            loadedFontBytes = 0L;
            loadedBundleBytes = 0L;
            hasFonts = false;
            sink.release();
        }
    }

    private static final class FontFingerprint {
        private final String name;
        private final int length;
        private final long crc32;

        private FontFingerprint(String name, int length, long crc32) {
            this.name = name;
            this.length = length;
            this.crc32 = crc32;
        }

        static FontFingerprint of(String name, byte[] data) {
            CRC32 crc = new CRC32();
            crc.update(data, 0, data.length);
            return new FontFingerprint(name, data.length, crc.getValue());
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FontFingerprint)) return false;
            FontFingerprint that = (FontFingerprint) other;
            return length == that.length
                    && crc32 == that.crc32
                    && name.equals(that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, length, crc32);
        }
    }
}
