package org.siloserver.silo.libass;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;

/**
 * Per-player font and native lifecycle coordinator that fences Media3
 * background extractor callbacks against player teardown and film changes.
 *
 * Keeps native font loading deduplicated across retries/reprepares, enforces
 * single-font and cumulative byte budgets, says when a replaced film leaves
 * native fonts to clear, and guarantees native release runs at most once after
 * retirement.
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
        /** Runs {@code add} once the last film's fonts are cleared. */
        boolean addAfterClearing(BooleanSupplier add);

        void addFont(String name, byte[] data);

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
    /** The film whose fonts are welcome; 0 is none. */
    private long mediaGeneration = 0L;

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
        return sink.addAfterClearing(() -> {
            synchronized (lock) {
                if (loadedFontBytes + data.length > maxTotalFontBytes
                        || !addIfNew(expectedGeneration, fingerprint, data)) {
                    return false;
                }
                loadedFontBytes += data.length;
                return true;
            }
        });
    }

    /**
     * {@link #addFontIfCurrent} for a font from the server's bundle, which has
     * a budget of its own.
     */
    boolean addBundleFontIfCurrent(long expectedGeneration, String name, byte[] data) {
        if (!isLoadable(name, data)) return false;
        FontFingerprint fingerprint = FontFingerprint.of(name, data);
        return sink.addAfterClearing(() -> {
            synchronized (lock) {
                if (loadedBundleBytes + data.length > MAX_BUNDLE_FONT_BYTES
                        || !addIfNew(expectedGeneration, fingerprint, data)) {
                    return false;
                }
                loadedBundleBytes += data.length;
                return true;
            }
        });
    }

    private boolean isLoadable(String name, byte[] data) {
        return name != null && !name.isEmpty()
                && data != null && data.length > 0 && data.length <= maxSingleFontBytes;
    }

    /** Call with {@link #lock} held. */
    private boolean addIfNew(long expectedGeneration, FontFingerprint fingerprint, byte[] data) {
        if (retired.get() || expectedGeneration != mediaGeneration || loadedFonts.contains(fingerprint)) {
            return false;
        }
        sink.addFont(fingerprint.name, data);
        loadedFonts.add(fingerprint);
        return true;
    }

    /**
     * Clears font tracking and accepts only the fonts of the film numbered
     * {@code generation} from now on.
     *
     * @return whether the last film added fonts, which the caller then clears
     */
    boolean onFilmChanged(long generation) {
        synchronized (lock) {
            if (retired.get()) return false;
            mediaGeneration = generation;
            boolean hadFonts = !loadedFonts.isEmpty();
            loadedFonts.clear();
            loadedFontBytes = 0L;
            loadedBundleBytes = 0L;
            return hadFonts;
        }
    }

    /**
     * Marks this session retired and releases underlying native resources once.
     */
    void retire() {
        if (!retired.compareAndSet(false, true)) return;
        synchronized (lock) {
            loadedFonts.clear();
            loadedFontBytes = 0L;
            loadedBundleBytes = 0L;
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
