package org.siloserver.silo.libass;

import android.graphics.Bitmap;
import android.opengl.GLES20;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import io.github.peerless2012.ass.AssFrame;
import io.github.peerless2012.ass.AssTex;

/**
 * Immutable, reference-counted snapshot of one rasterized libass frame.
 *
 * <p>Each entry in the parallel primitive arrays describes one glyph/image
 * bitmap produced by {@code ass_render_frame}: coordinates in libass render
 * space ({@code renderWidth} x {@code renderHeight}), packed ASS RGBA color,
 * and either a pre-uploaded OpenGL ES 2.0 {@code GL_ALPHA} texture ID or an
 * {@code ALPHA_8} {@link Bitmap} awaiting upload on the display thread.
 *
 * <p>Instances may be shared across multiple display timestamps (unchanged
 * frames) or queued by a background prerenderer. Callers must balance every
 * {@link #retain()} with {@link #releaseOnGlThread()} or
 * {@link #release(Consumer)}.
 */
final class SubtitleFrame {

    private static final int[] EMPTY_INTS = new int[0];

    /** Singleton representing a frame with no active subtitle images. */
    static final SubtitleFrame EMPTY = new SubtitleFrame(
            0,
            0,
            0,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS,
            EMPTY_INTS,
            null,
            null,
            0L,
            true
    );

    final int renderWidth;
    final int renderHeight;
    final int count;
    final int[] x;
    final int[] y;
    final int[] w;
    final int[] h;
    final int[] color;
    /** Non-null when textures were already created on a GL context; entries > 0 are valid texture IDs. */
    final int[] textureIds;
    /** Non-null when ALPHA_8 bitmaps are carried for display-thread upload. */
    final Bitmap[] bitmaps;
    /** Estimated texture/bitmap byte footprint for prerender queue budgeting. */
    final long estimatedBytes;

    private final boolean singleton;
    private final AtomicInteger refCount;

    SubtitleFrame(
            int renderWidth,
            int renderHeight,
            int count,
            int[] x,
            int[] y,
            int[] w,
            int[] h,
            int[] color,
            int[] textureIds,
            Bitmap[] bitmaps,
            long estimatedBytes,
            boolean singleton
    ) {
        this.renderWidth = renderWidth;
        this.renderHeight = renderHeight;
        this.count = count;
        this.x = x;
        this.y = y;
        this.w = w;
        this.h = h;
        this.color = color;
        this.textureIds = textureIds;
        this.bitmaps = bitmaps;
        this.estimatedBytes = estimatedBytes;
        this.singleton = singleton;
        this.refCount = new AtomicInteger(1);
    }

    boolean isEmpty() {
        return count == 0;
    }

    /**
     * Converts a non-null {@link AssFrame} with {@code changed != 0} into a
     * packed {@link SubtitleFrame}. Returns {@link #EMPTY} if the frame has no
     * drawable images.
     */
    static SubtitleFrame fromAssFrame(
            AssFrame assFrame,
            int renderWidth,
            int renderHeight,
            boolean nativeTextures
    ) {
        if (assFrame == null) return EMPTY;
        AssTex[] images = assFrame.getImages();
        if (images == null || images.length == 0) return EMPTY;

        int drawableCount = 0;
        for (AssTex img : images) {
            if (isDrawable(img, nativeTextures)) {
                drawableCount++;
            }
        }
        if (drawableCount == 0) return EMPTY;

        int[] xs = new int[drawableCount];
        int[] ys = new int[drawableCount];
        int[] ws = new int[drawableCount];
        int[] hs = new int[drawableCount];
        int[] colors = new int[drawableCount];
        int[] texIds = nativeTextures ? new int[drawableCount] : null;
        Bitmap[] bms = nativeTextures ? null : new Bitmap[drawableCount];

        long bytes = 0L;
        int outIdx = 0;
        for (AssTex img : images) {
            if (!isDrawable(img, nativeTextures)) continue;
            xs[outIdx] = img.getX();
            ys[outIdx] = img.getY();
            ws[outIdx] = img.getW();
            hs[outIdx] = img.getH();
            colors[outIdx] = img.getColor();
            if (nativeTextures) {
                texIds[outIdx] = img.getTex();
            } else {
                bms[outIdx] = img.getBitmap();
            }
            bytes += (long) img.getW() * img.getH();
            outIdx++;
        }

        // Include small fixed overhead for metadata arrays so tiny glyphs still register.
        bytes += (long) drawableCount * 32L;
        return new SubtitleFrame(
                renderWidth,
                renderHeight,
                drawableCount,
                xs,
                ys,
                ws,
                hs,
                colors,
                texIds,
                bms,
                bytes,
                false
        );
    }

    private static boolean isDrawable(AssTex img, boolean nativeTextures) {
        if (img == null || img.getW() <= 0 || img.getH() <= 0) return false;
        return nativeTextures ? img.getTex() > 0 : img.getBitmap() != null;
    }

    /** Increments the reference count; returns {@code this} for convenience. */
    SubtitleFrame retain() {
        if (!singleton) {
            refCount.incrementAndGet();
        }
        return this;
    }

    /**
     * Releases one reference directly on the owning GL thread, immediately
     * deleting GL textures and recycling bitmaps if the count reaches zero.
     */
    void releaseOnGlThread() {
        if (singleton) return;
        if (refCount.decrementAndGet() != 0) return;
        recycleBitmaps();
        if (textureIds != null && textureIds.length > 0) {
            GLES20.glDeleteTextures(textureIds.length, textureIds, 0);
        }
    }

    /**
     * Releases one reference from any thread. If the count reaches zero and
     * this frame owns GL textures, {@code deferredTextureDeleter} is invoked
     * so the GL thread can delete them safely.
     */
    void release(Consumer<int[]> deferredTextureDeleter) {
        if (singleton) return;
        if (refCount.decrementAndGet() != 0) return;
        recycleBitmaps();
        if (textureIds != null && textureIds.length > 0 && deferredTextureDeleter != null) {
            deferredTextureDeleter.accept(textureIds);
        }
    }

    private void recycleBitmaps() {
        if (bitmaps == null) return;
        for (int i = 0; i < bitmaps.length; i++) {
            Bitmap bm = bitmaps[i];
            if (bm != null && !bm.isRecycled()) {
                bm.recycle();
            }
            bitmaps[i] = null;
        }
    }
}
