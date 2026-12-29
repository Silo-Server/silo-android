package org.siloserver.silo.libass;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLExt;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Dedicated high-priority OpenGL ES 2.0 display thread for frame-accurate ASS
 * subtitle presentation onto a translucent {@link Surface}.
 *
 * <p>Coalesces video frame metadata callbacks through an atomic latest-request
 * slot so ExoPlayer's playback thread never blocks, composites premultiplied
 * alpha subtitle images in one shader pass (supporting brightness dimming and
 * top-center controls-lift scaling without re-rasterizing libass), and stamps
 * each buffer swap with {@link EGLExt#eglPresentationTimeANDROID} using the
 * video frame's exact release timestamp.
 */
@UnstableApi
final class AssGlDisplayThread extends HandlerThread implements Handler.Callback {

    private static final String TAG = "SiloAssDisplay";

    private static final int MSG_INIT = 1;
    private static final int MSG_RENDER = 2;
    private static final int MSG_SURFACE_RESIZED = 3;
    private static final int MSG_REDRAW_CURRENT = 4;
    private static final int MSG_INVALIDATE = 5;
    private static final int MSG_RELEASE = 6;

    private static final int MAX_GL_RESTARTS = 3;

    private static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n"
                    + "uniform vec4 uRect;\n"
                    + "uniform float uLiftScale;\n"
                    + "varying vec2 vTexCoord;\n"
                    + "void main() {\n"
                    + "  vTexCoord = aPosition;\n"
                    + "  vec2 norm = uRect.xy + aPosition * uRect.zw;\n"
                    + "  float ndcX = (norm.x * 2.0 - 1.0) * uLiftScale;\n"
                    + "  float ndcY = 1.0 - norm.y * 2.0 * uLiftScale;\n"
                    + "  gl_Position = vec4(ndcX, ndcY, 0.0, 1.0);\n"
                    + "}\n";

    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n"
                    + "uniform sampler2D uTexture;\n"
                    + "uniform vec4 uColor;\n"
                    + "uniform float uBrightness;\n"
                    + "varying vec2 vTexCoord;\n"
                    + "void main() {\n"
                    + "  float a = texture2D(uTexture, vTexCoord).a * uColor.a;\n"
                    + "  gl_FragColor = vec4(uColor.rgb * uBrightness * a, a);\n"
                    + "}\n";

    private static final float[] UNIT_QUAD_VERTICES = new float[] {
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
    };

    /** Distinguishes live video callbacks, TV tunneled clock ticks, and paused/seek redraws. */
    enum RequestMode {
        LIVE_FRAME_SYNCED,
        LIVE_CLOCK_DRIVEN,
        PAUSED_OR_SEEK
    }

    /** Result of asking a {@link FrameSource} for the frame at a timestamp. */
    static final class FrameLookup {
        static final FrameLookup UNCHANGED = new FrameLookup(Kind.UNCHANGED, null);
        static final FrameLookup EMPTY = new FrameLookup(Kind.FRAME, SubtitleFrame.EMPTY);

        enum Kind {
            UNCHANGED,
            FRAME
        }

        final Kind kind;
        /** Owned reference when {@code kind == FRAME}; caller must release. */
        final SubtitleFrame frame;

        private FrameLookup(Kind kind, SubtitleFrame frame) {
            this.kind = kind;
            this.frame = frame;
        }

        static FrameLookup of(SubtitleFrame frame) {
            return (frame == null || frame.isEmpty()) ? EMPTY : new FrameLookup(Kind.FRAME, frame);
        }
    }

    /**
     * Pluggable frame provider for {@link AssGlDisplayThread}.
     */
    interface FrameSource {
        void onGlReady(
                EGLDisplay display,
                EGLConfig config,
                EGLContext displayContext,
                boolean supportsUnpackSubimage
        );

        void onSurfaceSizeChanged(int surfaceWidth, int surfaceHeight);

        void onInvalidated();

        /** Called on submission of a new frame request to supersede stale timed-out callbacks. */
        default void onRequestSubmitted() {}

        FrameLookup acquireFrame(
                long videoPtsUs,
                long assTimeMs,
                long releaseTimeNs,
                int surfaceWidth,
                int surfaceHeight,
                boolean forceFresh,
                RequestMode mode
        );

        /**
         * Immediately cancels any in-flight urgent waits so teardown does not
         * stall behind {@link #acquireFrame}. Safe to invoke from any thread.
         */
        void cancelPendingWork();

        /**
         * Stops the background worker and releases its shared EGL context.
         * Returns {@code true} if the worker confirmed teardown completed;
         * {@code false} if waiting timed out so the display thread avoids
         * terminating a live shared {@link EGLDisplay}.
         */
        boolean onGlTearingDown();

        /**
         * Transfers ownership of the parent display {@link EGLContext} to the
         * worker when teardown timed out so it is destroyed once the worker
         * exits instead of leaking.
         */
        default void handOffParentContext(EGLDisplay display, EGLContext context) {}
    }

    private static final class FrameRequest {
        final long videoPtsUs;
        final long releaseTimeNs;
        final boolean forceFresh;
        final RequestMode mode;

        FrameRequest(long videoPtsUs, long releaseTimeNs, boolean forceFresh, RequestMode mode) {
            this.videoPtsUs = videoPtsUs;
            this.releaseTimeNs = releaseTimeNs;
            this.forceFresh = forceFresh;
            this.mode = mode;
        }
    }

    private final Surface surface;
    private final java.util.function.Function<java.util.function.Consumer<int[]>, FrameSource> frameSourceFactory;
    private final java.util.function.LongSupplier subtitleOffsetUs;
    private final Runnable onFatalGlFailure;
    private final AtomicReference<FrameRequest> pendingRequest = new AtomicReference<>(null);
    private volatile ConcurrentLinkedQueue<int[]> deferredDeleteTextures = new ConcurrentLinkedQueue<>();
    private volatile long eglGeneration = 0L;
    private final CountDownLatch surfaceDetachedLatch = new CountDownLatch(1);
    private final int[] queryScratch = new int[1];
    private final int[] uploadTexScratch = new int[1];

    private volatile Handler handler;
    private volatile FrameSource activeFrameSource;
    private volatile boolean released = false;
    private volatile int requestedSurfaceWidth;
    private volatile int requestedSurfaceHeight;
    private volatile float brightness;
    private volatile float liftScale;
    private volatile boolean hidden;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private boolean eglInitialized = false;
    private EGLConfig eglConfig = null;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private boolean glReady = false;
    private boolean supportsUnpackSubimage = false;
    private int glRestartCount = 0;

    private int programId = 0;
    private int aPositionLoc = -1;
    private int uRectLoc = -1;
    private int uLiftScaleLoc = -1;
    private int uTextureLoc = -1;
    private int uColorLoc = -1;
    private int uBrightnessLoc = -1;
    private FloatBuffer quadBuffer;

    private int currentSurfaceWidth = 0;
    private int currentSurfaceHeight = 0;
    private SubtitleFrame lastPresentedFrame = SubtitleFrame.EMPTY;
    private boolean surfaceHasContent = false;
    private float lastDrawnBrightness = 1f;
    private float lastDrawnLiftScale = 1f;
    private boolean forceNextFresh = true;

    AssGlDisplayThread(
            Surface surface,
            int initialWidth,
            int initialHeight,
            float initialBrightness,
            float initialLiftScale,
            boolean initialHidden,
            java.util.function.Function<java.util.function.Consumer<int[]>, FrameSource> frameSourceFactory,
            java.util.function.LongSupplier subtitleOffsetUs,
            Runnable onFatalGlFailure
    ) {
        super(TAG, Process.THREAD_PRIORITY_DISPLAY);
        this.surface = surface;
        this.requestedSurfaceWidth = initialWidth;
        this.requestedSurfaceHeight = initialHeight;
        this.brightness = initialBrightness;
        this.liftScale = initialLiftScale;
        this.hidden = initialHidden;
        this.frameSourceFactory = frameSourceFactory;
        this.subtitleOffsetUs = subtitleOffsetUs;
        this.onFatalGlFailure = onFatalGlFailure;
    }

    void startAndInit() {
        start();
        handler = new Handler(getLooper(), this);
        handler.sendEmptyMessage(MSG_INIT);
    }

    /**
     * Lock-free entry point called from ExoPlayer's
     * {@code VideoFrameMetadataListener} thread or UI thread. Coalesces rapid
     * requests so the GL thread always processes the newest frame.
     */
    void requestFrame(long videoPtsUs, long releaseTimeNs, boolean forceFresh, RequestMode mode) {
        if (released) return;
        Handler h = handler;
        if (h == null) return;
        FrameSource source = activeFrameSource;
        if (source != null) {
            source.onRequestSubmitted();
        }
        RequestMode resolvedMode = mode != null ? mode : RequestMode.PAUSED_OR_SEEK;
        FrameRequest next = new FrameRequest(videoPtsUs, releaseTimeNs, forceFresh, resolvedMode);
        FrameRequest prev = pendingRequest.getAndUpdate(existing -> {
            if (existing != null && existing.forceFresh && !forceFresh) {
                return new FrameRequest(videoPtsUs, releaseTimeNs, true, resolvedMode);
            }
            return next;
        });
        if (prev == null) {
            h.sendEmptyMessage(MSG_RENDER);
        }
    }

    void onSurfaceResized(int width, int height) {
        if (released) return;
        requestedSurfaceWidth = width;
        requestedSurfaceHeight = height;
        Handler h = handler;
        if (h != null) {
            h.removeMessages(MSG_SURFACE_RESIZED);
            h.sendEmptyMessage(MSG_SURFACE_RESIZED);
        }
    }

    void setBrightness(float scale) {
        brightness = scale;
        requestRedrawCurrent();
    }

    void setLiftScale(float scale) {
        liftScale = scale;
        requestRedrawCurrent();
    }

    void setHidden(boolean isHidden) {
        hidden = isHidden;
        requestRedrawCurrent();
    }

    void invalidateContent() {
        if (released) return;
        Handler h = handler;
        if (h != null) {
            h.removeMessages(MSG_INVALIDATE);
            h.sendEmptyMessage(MSG_INVALIDATE);
        }
    }

    private void requestRedrawCurrent() {
        if (released) return;
        Handler h = handler;
        if (h != null) {
            h.removeMessages(MSG_REDRAW_CURRENT);
            h.sendEmptyMessage(MSG_REDRAW_CURRENT);
        }
    }

    /**
     * Releases EGL/GL resources synchronously with a bounded wait so
     * {@code SurfaceHolder.Callback.surfaceDestroyed} never returns while the
     * GL thread still holds the native window surface.
     */
    void releaseBlocking(long timeoutMs) {
        if (released) return;
        released = true;
        pendingRequest.set(null);
        FrameSource source = activeFrameSource;
        if (source != null) {
            source.cancelPendingWork();
        }
        Handler h = handler;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.sendEmptyMessage(MSG_RELEASE);
            try {
                if (!surfaceDetachedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "Timed out waiting for ASS GL window surface detach");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        quitSafely();
    }

    @Override
    public boolean handleMessage(Message msg) {
        if (msg.what == MSG_RELEASE) {
            teardownGl(/* signalSurfaceDetached= */ true);
            surfaceDetachedLatch.countDown();
            return true;
        }
        if (released) {
            return true;
        }
        try {
            switch (msg.what) {
                case MSG_INIT:
                    initGl();
                    break;
                case MSG_SURFACE_RESIZED:
                    handleResize();
                    break;
                case MSG_INVALIDATE:
                    forceNextFresh = true;
                    FrameSource source = activeFrameSource;
                    if (source != null) {
                        source.onInvalidated();
                    }
                    break;
                case MSG_REDRAW_CURRENT:
                    handleRedrawCurrent();
                    break;
                case MSG_RENDER:
                    handleRender();
                    break;
                default:
                    break;
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "EGL/GL error on ASS display thread", error);
            handleGlFailure();
        }
        return true;
    }

    private void initGl() {
        if (glReady) return;
        if (!surface.isValid()) {
            return;
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IllegalStateException("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            throw new IllegalStateException("eglInitialize failed: " + eglErrorHex());
        }
        eglInitialized = true;

        eglConfig = chooseRgba8888Config(eglDisplay);
        if (eglConfig == null) {
            throw new IllegalStateException("No suitable RGBA8888 EGLConfig");
        }

        int[] contextAttribs = new int[] {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(
                eglDisplay,
                eglConfig,
                EGL14.EGL_NO_CONTEXT,
                contextAttribs,
                0
        );
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("eglCreateContext failed: " + eglErrorHex());
        }

        createWindowSurface();
        initShadersAndQuad();

        String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        supportsUnpackSubimage = extensions != null && extensions.contains("GL_EXT_unpack_subimage");

        currentSurfaceWidth = Math.max(0, requestedSurfaceWidth);
        currentSurfaceHeight = Math.max(0, requestedSurfaceHeight);
        long activeGen = ++eglGeneration;
        ConcurrentLinkedQueue<int[]> genDeleteQueue = new ConcurrentLinkedQueue<>();
        deferredDeleteTextures = genDeleteQueue;
        glReady = true;
        forceNextFresh = true;

        java.util.function.Consumer<int[]> generationScopedDeleter = textureIds -> {
            if (textureIds != null && textureIds.length > 0 && eglGeneration == activeGen) {
                genDeleteQueue.offer(textureIds);
            }
        };
        FrameSource source = frameSourceFactory.apply(generationScopedDeleter);
        activeFrameSource = source;
        if (released) {
            source.cancelPendingWork();
            teardownGl(/* signalSurfaceDetached= */ true);
            return;
        }
        source.onGlReady(
                eglDisplay,
                eglConfig,
                eglContext,
                supportsUnpackSubimage
        );
        if (currentSurfaceWidth > 0 && currentSurfaceHeight > 0) {
            source.onSurfaceSizeChanged(currentSurfaceWidth, currentSurfaceHeight);
        }

        // Clear initial surface cleanly to transparent so no garbage buffer is shown.
        clearAndSwap(C.TIME_UNSET);

        if (pendingRequest.get() != null) {
            handleRender();
        }
    }

    private static EGLConfig chooseRgba8888Config(EGLDisplay display) {
        int[] withPbuffer = new int[] {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_NONE
        };
        EGLConfig config = queryFirstConfig(display, withPbuffer);
        if (config != null) return config;

        int[] windowOnly = new int[] {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_NONE
        };
        return queryFirstConfig(display, windowOnly);
    }

    private static EGLConfig queryFirstConfig(EGLDisplay display, int[] attribs) {
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)) {
            return null;
        }
        return numConfigs[0] > 0 ? configs[0] : null;
    }

    private void createWindowSurface() {
        int[] surfaceAttribs = new int[] {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfaceAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("eglCreateWindowSurface failed: " + eglErrorHex());
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IllegalStateException("eglMakeCurrent failed: " + eglErrorHex());
        }
    }

    private void initShadersAndQuad() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        programId = GLES20.glCreateProgram();
        GLES20.glAttachShader(programId, vs);
        GLES20.glAttachShader(programId, fs);
        GLES20.glLinkProgram(programId);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(programId, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] != GLES20.GL_TRUE) {
            String info = GLES20.glGetProgramInfoLog(programId);
            GLES20.glDeleteProgram(programId);
            programId = 0;
            throw new IllegalStateException("Shader program link failed: " + info);
        }

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition");
        uRectLoc = GLES20.glGetUniformLocation(programId, "uRect");
        uLiftScaleLoc = GLES20.glGetUniformLocation(programId, "uLiftScale");
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture");
        uColorLoc = GLES20.glGetUniformLocation(programId, "uColor");
        uBrightnessLoc = GLES20.glGetUniformLocation(programId, "uBrightness");

        ByteBuffer bb = ByteBuffer.allocateDirect(UNIT_QUAD_VERTICES.length * 4);
        bb.order(ByteOrder.nativeOrder());
        quadBuffer = bb.asFloatBuffer();
        quadBuffer.put(UNIT_QUAD_VERTICES);
        quadBuffer.position(0);

        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glClearColor(0f, 0f, 0f, 0f);
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] != GLES20.GL_TRUE) {
            String info = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("Shader compile failed (" + type + "): " + info);
        }
        return shader;
    }

    private void handleResize() {
        if (!glReady) return;
        int w = Math.max(0, requestedSurfaceWidth);
        int h = Math.max(0, requestedSurfaceHeight);
        if (w <= 0 || h <= 0) return;
        if (w == currentSurfaceWidth && h == currentSurfaceHeight) return;
        currentSurfaceWidth = w;
        currentSurfaceHeight = h;
        matchBufferSize(w, h);
        FrameSource source = activeFrameSource;
        if (source != null) {
            source.onSurfaceSizeChanged(w, h);
        }
        forceNextFresh = true;
        handleRedrawCurrent();
    }

    /**
     * Recreates the EGL window surface when the driver reports a stale buffer
     * size after {@code SurfaceHolder.setFixedSize} or layout resize.
     */
    private void matchBufferSize(int expectedWidth, int expectedHeight) {
        if (eglSurface == EGL14.EGL_NO_SURFACE || !surface.isValid()) return;
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, queryScratch, 0);
        int actualW = queryScratch[0];
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, queryScratch, 0);
        int actualH = queryScratch[0];
        if (actualW == expectedWidth && actualH == expectedHeight) {
            return;
        }
        EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
        );
        EGL14.eglDestroySurface(eglDisplay, eglSurface);
        eglSurface = EGL14.EGL_NO_SURFACE;
        createWindowSurface();
    }

    private void handleRedrawCurrent() {
        if (!glReady || currentSurfaceWidth <= 0 || currentSurfaceHeight <= 0) return;
        drainDeferredDeletes();
        if (hidden) {
            if (surfaceHasContent) {
                clearAndSwap(C.TIME_UNSET);
            }
            return;
        }
        if (lastPresentedFrame.isEmpty()) {
            if (surfaceHasContent) {
                clearAndSwap(C.TIME_UNSET);
            }
            return;
        }
        drawFrameAndSwap(lastPresentedFrame, C.TIME_UNSET);
    }

    private void handleRender() {
        if (!glReady) return;
        drainDeferredDeletes();
        FrameRequest request = pendingRequest.getAndSet(null);
        if (request == null) return;
        if (currentSurfaceWidth <= 0 || currentSurfaceHeight <= 0) return;

        if (hidden) {
            if (surfaceHasContent) {
                clearAndSwap(request.releaseTimeNs);
            }
            return;
        }

        boolean forceFresh = request.forceFresh || forceNextFresh;
        forceNextFresh = false;

        long adjustedUs = request.videoPtsUs - subtitleOffsetUs.getAsLong();
        long assTimeMs = Math.floorDiv(adjustedUs, 1000L);
        if (assTimeMs < 0L) {
            replaceLastPresented(SubtitleFrame.EMPTY);
            if (surfaceHasContent) {
                clearAndSwap(request.releaseTimeNs);
            }
            return;
        }

        FrameSource source = activeFrameSource;
        if (source == null) return;
        FrameLookup lookup = source.acquireFrame(
                request.videoPtsUs,
                assTimeMs,
                request.releaseTimeNs,
                currentSurfaceWidth,
                currentSurfaceHeight,
                forceFresh,
                request.mode
        );

        if (released) {
            if (lookup != null && lookup.frame != null) {
                lookup.frame.releaseOnGlThread();
            }
            return;
        }

        float curBrightness = brightness;
        float curLift = liftScale;
        boolean styleChanged = curBrightness != lastDrawnBrightness || curLift != lastDrawnLiftScale;

        if (lookup == null || lookup.kind == FrameLookup.Kind.UNCHANGED) {
            if (styleChanged && !lastPresentedFrame.isEmpty()) {
                drawFrameAndSwap(lastPresentedFrame, request.releaseTimeNs);
            }
            return;
        }

        SubtitleFrame nextFrame = lookup.frame != null ? lookup.frame : SubtitleFrame.EMPTY;
        if (nextFrame.isEmpty()) {
            replaceLastPresented(SubtitleFrame.EMPTY);
            if (surfaceHasContent) {
                clearAndSwap(request.releaseTimeNs);
            }
            return;
        }

        // Same reference returned by prerenderer cache: skip swap unless style changed.
        if (nextFrame == lastPresentedFrame && !styleChanged && surfaceHasContent) {
            nextFrame.releaseOnGlThread();
            return;
        }

        boolean transferred = false;
        try {
            if (drawFrameAndSwap(nextFrame, request.releaseTimeNs)) {
                replaceLastPresented(nextFrame);
                transferred = true;
            }
        } finally {
            if (!transferred) {
                nextFrame.releaseOnGlThread();
            }
        }
    }

    private void replaceLastPresented(SubtitleFrame newFrame) {
        if (lastPresentedFrame == newFrame) {
            if (!newFrame.isEmpty()) {
                // Caller transferred one refcount; keep only the single retained ref.
                newFrame.releaseOnGlThread();
            }
            return;
        }
        lastPresentedFrame.releaseOnGlThread();
        lastPresentedFrame = newFrame;
    }

    private boolean drawFrameAndSwap(SubtitleFrame frame, long releaseTimeNs) {
        matchBufferSize(currentSurfaceWidth, currentSurfaceHeight);
        GLES20.glViewport(0, 0, currentSurfaceWidth, currentSurfaceHeight);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        float curBrightness = brightness;
        float curLift = liftScale;
        float invRenderW = frame.renderWidth > 0 ? 1f / frame.renderWidth : 1f / currentSurfaceWidth;
        float invRenderH = frame.renderHeight > 0 ? 1f / frame.renderHeight : 1f / currentSurfaceHeight;

        GLES20.glUseProgram(programId);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniform1i(uTextureLoc, 0);
        GLES20.glUniform1f(uBrightnessLoc, curBrightness);
        GLES20.glUniform1f(uLiftScaleLoc, curLift);

        GLES20.glEnableVertexAttribArray(aPositionLoc);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer);

        for (int i = 0; i < frame.count; i++) {
            int texId = 0;
            boolean transientTex = false;
            if (frame.textureIds != null) {
                texId = frame.textureIds[i];
            } else if (frame.bitmaps != null) {
                Bitmap bm = frame.bitmaps[i];
                if (bm != null && !bm.isRecycled()) {
                    texId = uploadAlphaBitmap(bm);
                    transientTex = texId > 0;
                }
            }
            if (texId <= 0) continue;

            int color = frame.color[i];
            float r = ((color >>> 24) & 0xFF) / 255f;
            float g = ((color >>> 16) & 0xFF) / 255f;
            float b = ((color >>> 8) & 0xFF) / 255f;
            float a = (0xFF - (color & 0xFF)) / 255f;

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES20.glUniform4f(
                    uRectLoc,
                    frame.x[i] * invRenderW,
                    frame.y[i] * invRenderH,
                    frame.w[i] * invRenderW,
                    frame.h[i] * invRenderH
            );
            GLES20.glUniform4f(uColorLoc, r, g, b, a);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);

            if (transientTex) {
                uploadTexScratch[0] = texId;
                GLES20.glDeleteTextures(1, uploadTexScratch, 0);
            }
        }

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        if (swapBuffers(releaseTimeNs)) {
            surfaceHasContent = true;
            lastDrawnBrightness = curBrightness;
            lastDrawnLiftScale = curLift;
            return true;
        }
        // Leave surfaceHasContent untouched when swapBuffers fails so a subsequent
        // empty frame still clears any previously presented subtitle from the surface.
        return false;
    }

    private int uploadAlphaBitmap(Bitmap bitmap) {
        GLES20.glGenTextures(1, uploadTexScratch, 0);
        int texId = uploadTexScratch[0];
        if (texId <= 0) return 0;
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        return texId;
    }

    private void clearAndSwap(long releaseTimeNs) {
        if (currentSurfaceWidth > 0 && currentSurfaceHeight > 0) {
            GLES20.glViewport(0, 0, currentSurfaceWidth, currentSurfaceHeight);
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (swapBuffers(releaseTimeNs)) {
            surfaceHasContent = false;
        }
    }

    private boolean swapBuffers(long releaseTimeNs) {
        if (released || eglSurface == EGL14.EGL_NO_SURFACE || !surface.isValid()) return false;
        if (releaseTimeNs != C.TIME_UNSET && releaseTimeNs > 0L) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, releaseTimeNs);
        }
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            int err = EGL14.eglGetError();
            if (err == EGL14.EGL_CONTEXT_LOST) {
                throw new IllegalStateException("EGL_CONTEXT_LOST during swap");
            }
            Log.w(TAG, "eglSwapBuffers failed: 0x" + Integer.toHexString(err));
            return false;
        }
        return true;
    }

    private void drainDeferredDeletes() {
        if (!glReady) return;
        ConcurrentLinkedQueue<int[]> queue = deferredDeleteTextures;
        int[] ids;
        while ((ids = queue.poll()) != null) {
            if (ids.length > 0) {
                GLES20.glDeleteTextures(ids.length, ids, 0);
            }
        }
    }

    private void handleGlFailure() {
        teardownGl(/* signalSurfaceDetached= */ false);
        glRestartCount++;
        if (glRestartCount <= MAX_GL_RESTARTS && !released && surface.isValid()) {
            Log.w(TAG, "Restarting ASS GL context (attempt " + glRestartCount + "/" + MAX_GL_RESTARTS + ")");
            Handler h = handler;
            if (h != null) {
                h.sendEmptyMessageDelayed(MSG_INIT, 50L);
            }
            return;
        }
        if (onFatalGlFailure != null) {
            onFatalGlFailure.run();
        }
    }

    private void teardownGl(boolean signalSurfaceDetached) {
        FrameSource source = activeFrameSource;
        activeFrameSource = null;
        if (source != null) {
            source.cancelPendingWork();
        }
        if (glReady) {
            drainDeferredDeletes();
            lastPresentedFrame.releaseOnGlThread();
            lastPresentedFrame = SubtitleFrame.EMPTY;
            if (programId != 0) {
                GLES20.glDeleteProgram(programId);
                programId = 0;
            }
        } else {
            lastPresentedFrame.release(null);
            lastPresentedFrame = SubtitleFrame.EMPTY;
        }
        // Fence off late deferred texture deletes from this EGL generation before
        // tearing down the context so recycled texture IDs in a future restart
        // cannot be deleted by an old worker.
        eglGeneration++;
        deferredDeleteTextures = new ConcurrentLinkedQueue<>();
        glReady = false;
        surfaceHasContent = false;

        // Detach and destroy the window EGLSurface BEFORE waiting on the
        // prerender worker so SurfaceHolder.Callback.surfaceDestroyed() never
        // stalls behind a heavy libass rasterization frame.
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglInitialized) {
            EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
            );
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
        }
        if (signalSurfaceDetached) {
            surfaceDetachedLatch.countDown();
        }

        boolean workerStoppedCleanly = source == null || source.onGlTearingDown();

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglInitialized) {
                if (workerStoppedCleanly) {
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext);
                        eglContext = EGL14.EGL_NO_CONTEXT;
                    }
                    EGL14.eglTerminate(eglDisplay);
                } else {
                    // Worker timed out while still potentially using the shared context.
                    // Hand ownership of the parent EGLContext to the worker so it is
                    // destroyed once the worker exits instead of leaking or causing UAF.
                    Log.w(TAG, "Handing off parent EGLContext teardown after worker timeout");
                    if (source != null && eglContext != EGL14.EGL_NO_CONTEXT) {
                        source.handOffParentContext(eglDisplay, eglContext);
                    }
                    eglContext = EGL14.EGL_NO_CONTEXT;
                }
                eglInitialized = false;
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
        eglConfig = null;
    }

    private static String eglErrorHex() {
        return "0x" + Integer.toHexString(EGL14.eglGetError());
    }
}
