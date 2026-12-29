package org.siloserver.silo.libass;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Process;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

import io.github.peerless2012.ass.AssFrame;
import io.github.peerless2012.ass.AssRender;
import io.github.peerless2012.ass.AssTexType;
import io.github.peerless2012.ass.AssTrack;
import io.github.peerless2012.ass.media.AssHandler;

/**
 * Background lookahead prerenderer for {@link AssGlDisplayThread}.
 *
 * <p>Owns all calls to {@link AssRender#setFrameSize} and
 * {@link AssRender#renderFrame} on a dedicated thread so libass's internal
 * {@code changed} state stays strictly sequential and free of cross-thread
 * contention. When the GPU driver supports shared EGL ES 2.0 contexts and
 * {@code GL_EXT_unpack_subimage}, textures are uploaded asynchronously on a
 * shared context followed by {@code glFinish()} before enqueuing; otherwise it
 * falls back cleanly to {@code ALPHA_8} bitmaps uploaded on the display thread.
 */
@UnstableApi
final class AssPrerenderThread implements AssGlDisplayThread.FrameSource {

    private static final String TAG = "SiloAssPrerender";

    private static final int MSG_INIT_GL = 1;
    private static final int MSG_URGENT = 2;
    private static final int MSG_LOOKAHEAD = 3;
    private static final int MSG_INVALIDATE = 4;
    private static final int MSG_STOP = 5;

    private static final long URGENT_WAIT_MS = 250L;
    private static final long STOP_WAIT_MS = 350L;
    private static final int MISPREDICTION_PAUSE_THRESHOLD = 4;
    private static final long SPECULATION_PAUSE_NS = 5_000_000_000L;
    private static final int MAX_LOOKAHEAD_STEPS_PER_BURST = 6;
    private static final long BUFFERED_LOOKAHEAD_SLACK_US = 200_000L;

    private static final class UrgentRequest {
        final long generation;
        final long sequence;
        final long videoPtsUs;
        final long assTimeMs;
        final int surfaceWidth;
        final int surfaceHeight;
        final boolean forceFresh;
        final boolean wakeOnLateResult;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        final AtomicReference<SubtitleFrame> result = new AtomicReference<>(null);

        UrgentRequest(
                long generation,
                long sequence,
                long videoPtsUs,
                long assTimeMs,
                int surfaceWidth,
                int surfaceHeight,
                boolean forceFresh,
                boolean wakeOnLateResult
        ) {
            this.generation = generation;
            this.sequence = sequence;
            this.videoPtsUs = videoPtsUs;
            this.assTimeMs = assTimeMs;
            this.surfaceWidth = surfaceWidth;
            this.surfaceHeight = surfaceHeight;
            this.forceFresh = forceFresh;
            this.wakeOnLateResult = wakeOnLateResult;
        }
    }

    private static final class LateUrgentResult {
        final long generation;
        final long sequence;
        final long videoPtsUs;
        final long assTimeMs;
        final SubtitleFrame frame;

        LateUrgentResult(
                long generation,
                long sequence,
                long videoPtsUs,
                long assTimeMs,
                SubtitleFrame frame
        ) {
            this.generation = generation;
            this.sequence = sequence;
            this.videoPtsUs = videoPtsUs;
            this.assTimeMs = assTimeMs;
            this.frame = frame;
        }
    }

    private final AssHandler assHandler;
    private final Object nativeHandlesLock;
    private final AssOverlayRenderConfig renderConfig;
    private final LongSupplier subtitleOffsetUs;
    private final LongSupplier bufferedPositionUs;
    private final BooleanSupplier isPlaying;
    private final DoubleSupplier playbackSpeed;
    private final BooleanSupplier reducedPowerMode;
    private final Consumer<int[]> deferredTextureDeleter;
    private final java.util.function.LongConsumer onLateUrgentReady;
    private final OverlayFrameStats stats;

    private final FrameIntervalEstimator intervalEstimator = new FrameIntervalEstimator();
    private final AdaptiveSubtitleLevelController levelController = new AdaptiveSubtitleLevelController();
    private final SubtitleFrameQueue<SubtitleFrame> frameQueue;
    private final AtomicReference<UrgentRequest> pendingUrgent = new AtomicReference<>(null);
    private final AtomicReference<UrgentRequest> inFlightUrgent = new AtomicReference<>(null);
    private final AtomicReference<LateUrgentResult> lateUrgentResult = new AtomicReference<>(null);
    private final AtomicLong urgentSequence = new AtomicLong(0L);

    private HandlerThread workerThread;
    private volatile Handler workerHandler;
    private volatile boolean stopping = false;
    private final AtomicBoolean workerStopped = new AtomicBoolean(false);
    private volatile EGLDisplay handedOffParentDisplay = EGL14.EGL_NO_DISPLAY;
    private final AtomicReference<EGLContext> handedOffParentContext =
            new AtomicReference<>(EGL14.EGL_NO_CONTEXT);
    private volatile int surfaceWidth = 0;
    private volatile int surfaceHeight = 0;
    private volatile long anchorVideoPtsUs = C.TIME_UNSET;
    private volatile AssGlDisplayThread.RequestMode lastRequestMode =
            AssGlDisplayThread.RequestMode.PAUSED_OR_SEEK;
    private volatile long speculationPausedUntilNs = 0L;
    private int mispredictionStreak = 0;

    // Accessed exclusively on workerThread.
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig = null;
    private EGLContext displayContext = EGL14.EGL_NO_CONTEXT;
    private EGLContext sharedContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbufferSurface = EGL14.EGL_NO_SURFACE;
    private boolean supportsUnpackSubimage = false;
    private boolean useNativeTextures = false;
    private int lastAppliedRenderW = 0;
    private int lastAppliedRenderH = 0;
    private boolean forceNextRenderFresh = true;
    private long appliedWorkerGeneration = -1L;
    private AssTrack lastTrackIdentity = null;
    private SubtitleFrame lastWorkerFrame = SubtitleFrame.EMPTY;
    private volatile CountDownLatch stopLatch = new CountDownLatch(0);

    AssPrerenderThread(
            AssHandler assHandler,
            Object nativeHandlesLock,
            AssOverlayRenderConfig renderConfig,
            LongSupplier subtitleOffsetUs,
            LongSupplier bufferedPositionUs,
            BooleanSupplier isPlaying,
            DoubleSupplier playbackSpeed,
            BooleanSupplier reducedPowerMode,
            Consumer<int[]> deferredTextureDeleter,
            java.util.function.LongConsumer onLateUrgentReady,
            OverlayFrameStats stats
    ) {
        this.assHandler = assHandler;
        this.nativeHandlesLock = nativeHandlesLock;
        this.renderConfig = renderConfig;
        this.subtitleOffsetUs = subtitleOffsetUs;
        this.bufferedPositionUs = bufferedPositionUs;
        this.isPlaying = isPlaying;
        this.playbackSpeed = playbackSpeed;
        this.reducedPowerMode = reducedPowerMode;
        this.deferredTextureDeleter = deferredTextureDeleter;
        this.onLateUrgentReady = onLateUrgentReady;
        this.stats = stats;
        this.frameQueue = new SubtitleFrameQueue<>(frame -> frame.release(deferredTextureDeleter));
    }

    @Override
    public void onGlReady(
            EGLDisplay display,
            EGLConfig config,
            EGLContext displayCtx,
            boolean unpackSubimage
    ) {
        this.eglDisplay = display;
        this.eglConfig = config;
        this.displayContext = displayCtx;
        this.supportsUnpackSubimage = unpackSubimage;
        this.stopping = false;
        this.mispredictionStreak = 0;
        this.speculationPausedUntilNs = 0L;
        this.lastAppliedRenderW = 0;
        this.lastAppliedRenderH = 0;
        this.forceNextRenderFresh = true;
        this.appliedWorkerGeneration = frameQueue.generation();
        this.lastTrackIdentity = null;
        this.lastWorkerFrame = SubtitleFrame.EMPTY;
        this.stopLatch = new CountDownLatch(1);

        workerThread = new HandlerThread(TAG, Process.THREAD_PRIORITY_MORE_FAVORABLE);
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper(), this::handleWorkerMessage);
        workerHandler.sendEmptyMessage(MSG_INIT_GL);
    }

    @Override
    public void onSurfaceSizeChanged(int width, int height) {
        surfaceWidth = width;
        surfaceHeight = height;
        invalidateQueue();
    }

    @Override
    public void onInvalidated() {
        intervalEstimator.reset();
        levelController.reset();
        mispredictionStreak = 0;
        speculationPausedUntilNs = 0L;
        invalidateQueue();
    }

    @Override
    public void onRequestSubmitted() {
        urgentSequence.incrementAndGet();
    }

    @Override
    public AssGlDisplayThread.FrameLookup acquireFrame(
            long videoPtsUs,
            long assTimeMs,
            long releaseTimeNs,
            int width,
            int height,
            boolean forceFresh,
            AssGlDisplayThread.RequestMode mode
    ) {
        if (stopping || workerHandler == null) {
            return AssGlDisplayThread.FrameLookup.EMPTY;
        }
        // Short-circuit immediately when no ASS track is active so non-ASS playback
        // never records misses, degrades adaptive quality, or blocks on urgent renders.
        AssRender activeRender = assHandler.getRender();
        if (activeRender == null || activeRender.getReleased() || assHandler.getTrack() == null) {
            if (!frameQueue.isEmpty()) {
                frameQueue.clear();
                publishQueueMetrics();
            }
            clearLateUrgentResult();
            return AssGlDisplayThread.FrameLookup.EMPTY;
        }
        surfaceWidth = width;
        surfaceHeight = height;
        anchorVideoPtsUs = videoPtsUs;
        AssGlDisplayThread.RequestMode resolvedMode =
                mode != null ? mode : AssGlDisplayThread.RequestMode.PAUSED_OR_SEEK;
        lastRequestMode = resolvedMode;

        boolean reducedPower = reducedPowerMode.getAsBoolean();
        boolean liveFrameSynced = resolvedMode == AssGlDisplayThread.RequestMode.LIVE_FRAME_SYNCED
                && !forceFresh;
        boolean liveClockDriven = resolvedMode == AssGlDisplayThread.RequestMode.LIVE_CLOCK_DRIVEN;
        boolean pausedOrSeek = resolvedMode == AssGlDisplayThread.RequestMode.PAUSED_OR_SEEK;

        if (liveFrameSynced && !reducedPower) {
            intervalEstimator.observe(videoPtsUs);
        }

        // Consume a completed late paused/seek urgent result even in reduced-power (PiP) mode
        // so slow renders (>250ms) never loop infinitely.
        if (pausedOrSeek && !forceFresh) {
            LateUrgentResult late = lateUrgentResult.getAndSet(null);
            if (late != null) {
                if (late.generation == frameQueue.generation()
                        && late.videoPtsUs == videoPtsUs
                        && late.assTimeMs == assTimeMs) {
                    stats.presented.incrementAndGet();
                    publishQueueMetrics();
                    return AssGlDisplayThread.FrameLookup.of(late.frame);
                }
                late.frame.release(deferredTextureDeleter);
            }
        } else {
            clearLateUrgentResult();
        }

        if (liveFrameSynced && !reducedPower) {
            SubtitleFrame queued = frameQueue.takeMatching(
                    videoPtsUs,
                    intervalEstimator.matchToleranceUs(),
                    assTimeMs
            );
            if (queued != null) {
                mispredictionStreak = 0;
                if (releaseTimeNs != C.TIME_UNSET && releaseTimeNs > 0L
                        && System.nanoTime() > releaseTimeNs) {
                    stats.late.incrementAndGet();
                }
                stats.cacheHits.incrementAndGet();
                stats.presented.incrementAndGet();
                publishQueueMetrics();
                scheduleLookahead();
                return AssGlDisplayThread.FrameLookup.of(queued);
            }

            long nowNs = System.nanoTime();
            boolean speculationPaused = nowNs < speculationPausedUntilNs;
            boolean queueWasEmpty = frameQueue.isEmpty();
            if (!queueWasEmpty) {
                stats.mispredicted.incrementAndGet();
                mispredictionStreak++;
                if (mispredictionStreak >= MISPREDICTION_PAUSE_THRESHOLD) {
                    speculationPausedUntilNs = nowNs + SPECULATION_PAUSE_NS;
                    mispredictionStreak = 0;
                    frameQueue.clear();
                }
            }
            stats.missed.incrementAndGet();
            // Only charge real rendering starvation (empty queue while lookahead was active)
            // to adaptive quality; cadence/VFR mispredictions pause speculation without
            // degrading resolution to half-rate.
            if (queueWasEmpty && !speculationPaused && levelController.recordMissedFrame(nowNs)) {
                stats.level = levelController.level();
                frameQueue.clear();
            }
        } else if (!frameQueue.isEmpty()) {
            frameQueue.clear();
            publishQueueMetrics();
        }

        // Queue miss, tunneled clock tick, or forced fresh render: preempt lookahead with an urgent render.
        boolean wakeOnLate = pausedOrSeek && !isPlaying.getAsBoolean();
        long requestGen = frameQueue.generation();
        long requestSeq = urgentSequence.incrementAndGet();
        UrgentRequest urgent = new UrgentRequest(
                requestGen,
                requestSeq,
                videoPtsUs,
                assTimeMs,
                width,
                height,
                forceFresh,
                wakeOnLate
        );
        UrgentRequest displaced = pendingUrgent.getAndSet(urgent);
        if (displaced != null) {
            displaced.timedOut.set(true);
            displaced.latch.countDown();
        }
        inFlightUrgent.set(urgent);
        Handler h = workerHandler;
        if (h == null || stopping) {
            inFlightUrgent.compareAndSet(urgent, null);
            return AssGlDisplayThread.FrameLookup.EMPTY;
        }
        h.removeMessages(MSG_URGENT);
        h.sendMessageAtFrontOfQueue(h.obtainMessage(MSG_URGENT));

        try {
            if (!urgent.latch.await(URGENT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                urgent.timedOut.set(true);
                SubtitleFrame boundaryResult = urgent.result.getAndSet(null);
                if (boundaryResult != null) {
                    if (!stopping && frameQueue.generation() == requestGen) {
                        stats.presented.incrementAndGet();
                        stats.urgent.incrementAndGet();
                        publishQueueMetrics();
                        return AssGlDisplayThread.FrameLookup.of(boundaryResult);
                    }
                    boundaryResult.release(deferredTextureDeleter);
                }
                return AssGlDisplayThread.FrameLookup.UNCHANGED;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            urgent.timedOut.set(true);
            SubtitleFrame lateResult = urgent.result.getAndSet(null);
            if (lateResult != null) {
                lateResult.release(deferredTextureDeleter);
            }
            return AssGlDisplayThread.FrameLookup.UNCHANGED;
        } finally {
            inFlightUrgent.compareAndSet(urgent, null);
        }

        if (stopping || frameQueue.generation() != requestGen) {
            SubtitleFrame lateResult = urgent.result.getAndSet(null);
            if (lateResult != null) {
                lateResult.release(deferredTextureDeleter);
            }
            return stopping
                    ? AssGlDisplayThread.FrameLookup.EMPTY
                    : AssGlDisplayThread.FrameLookup.UNCHANGED;
        }

        if (liveFrameSynced && releaseTimeNs != C.TIME_UNSET && releaseTimeNs > 0L
                && System.nanoTime() > releaseTimeNs) {
            stats.late.incrementAndGet();
        }
        stats.presented.incrementAndGet();
        stats.urgent.incrementAndGet();
        publishQueueMetrics();
        if (!liveClockDriven) {
            scheduleLookahead();
        }
        SubtitleFrame resolved = urgent.result.getAndSet(null);
        return AssGlDisplayThread.FrameLookup.of(resolved != null ? resolved : SubtitleFrame.EMPTY);
    }

    @Override
    public void cancelPendingWork() {
        stopping = true;
        UrgentRequest stray = pendingUrgent.getAndSet(null);
        if (stray != null) {
            stray.timedOut.set(true);
            stray.latch.countDown();
        }
        UrgentRequest inFlight = inFlightUrgent.getAndSet(null);
        if (inFlight != null) {
            inFlight.timedOut.set(true);
            inFlight.latch.countDown();
        }
    }

    @Override
    public boolean onGlTearingDown() {
        cancelPendingWork();
        boolean stoppedCleanly = true;
        Handler h = workerHandler;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.sendEmptyMessage(MSG_STOP);
            try {
                stoppedCleanly = stopLatch.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS);
                if (!stoppedCleanly) {
                    Log.w(TAG, "Timed out waiting for ASS prerender thread teardown");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                stoppedCleanly = false;
            }
        }
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
        }
        workerHandler = null;
        frameQueue.clear();
        return stoppedCleanly;
    }

    @Override
    public void handOffParentContext(EGLDisplay display, EGLContext context) {
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) {
            return;
        }
        handedOffParentDisplay = display;
        handedOffParentContext.set(context);
        if (workerStopped.get()) {
            destroyHandedOffParentContext();
        }
    }

    private void destroyHandedOffParentContext() {
        EGLContext parent = handedOffParentContext.getAndSet(EGL14.EGL_NO_CONTEXT);
        EGLDisplay display = handedOffParentDisplay;
        if (parent != EGL14.EGL_NO_CONTEXT && display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroyContext(display, parent);
        }
    }

    private void clearLateUrgentResult() {
        LateUrgentResult old = lateUrgentResult.getAndSet(null);
        if (old != null) {
            old.frame.release(deferredTextureDeleter);
        }
    }

    private void invalidateQueue() {
        frameQueue.invalidate();
        clearLateUrgentResult();
        publishQueueMetrics();
        Handler h = workerHandler;
        if (h != null && !stopping) {
            h.removeMessages(MSG_INVALIDATE);
            h.sendMessageAtFrontOfQueue(h.obtainMessage(MSG_INVALIDATE));
        }
    }

    private void scheduleLookahead() {
        Handler h = workerHandler;
        if (h == null || stopping) return;
        if (lastRequestMode != AssGlDisplayThread.RequestMode.LIVE_FRAME_SYNCED) return;
        if (!isPlaying.getAsBoolean() || reducedPowerMode.getAsBoolean()) return;
        if (System.nanoTime() < speculationPausedUntilNs) return;
        if (!h.hasMessages(MSG_LOOKAHEAD)) {
            h.sendEmptyMessage(MSG_LOOKAHEAD);
        }
    }

    private boolean handleWorkerMessage(Message msg) {
        switch (msg.what) {
            case MSG_INIT_GL:
                initSharedGl();
                return true;
            case MSG_STOP:
                teardownWorker();
                stopLatch.countDown();
                return true;
            case MSG_INVALIDATE:
                syncWorkerGeneration();
                return true;
            case MSG_URGENT:
                processUrgent();
                return true;
            case MSG_LOOKAHEAD:
                processLookaheadBurst();
                return true;
            default:
                return true;
        }
    }

    private void initSharedGl() {
        useNativeTextures = false;
        if (!supportsUnpackSubimage
                || eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglConfig == null
                || displayContext == EGL14.EGL_NO_CONTEXT) {
            stats.sharedGlContext = false;
            return;
        }
        try {
            int[] ctxAttribs = new int[] {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE
            };
            sharedContext = EGL14.eglCreateContext(
                    eglDisplay,
                    eglConfig,
                    displayContext,
                    ctxAttribs,
                    0
            );
            if (sharedContext == EGL14.EGL_NO_CONTEXT) {
                Log.w(TAG, "Shared EGL context unavailable; using bitmap upload path");
                stats.sharedGlContext = false;
                return;
            }
            int[] pbufferAttribs = new int[] {
                    EGL14.EGL_WIDTH, 1,
                    EGL14.EGL_HEIGHT, 1,
                    EGL14.EGL_NONE
            };
            pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0);
            if (pbufferSurface == EGL14.EGL_NO_SURFACE) {
                releaseSharedGl();
                stats.sharedGlContext = false;
                return;
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, sharedContext)) {
                releaseSharedGl();
                stats.sharedGlContext = false;
                return;
            }
            useNativeTextures = true;
            stats.sharedGlContext = true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Shared GL setup failed; using bitmap upload path", error);
            releaseSharedGl();
            stats.sharedGlContext = false;
        }
    }

    private long syncWorkerGeneration() {
        long currentGen = frameQueue.generation();
        if (appliedWorkerGeneration != currentGen) {
            resetWorkerRenderState();
            appliedWorkerGeneration = currentGen;
        }
        return appliedWorkerGeneration;
    }

    private void processUrgent() {
        UrgentRequest request = pendingUrgent.getAndSet(null);
        if (request == null) return;
        try {
            syncWorkerGeneration();
            if (stopping
                    || request.generation != frameQueue.generation()
                    || (request.timedOut.get() && !request.wakeOnLateResult)) {
                return;
            }
            SubtitleFrame rendered = renderSingleFrame(
                    request.videoPtsUs,
                    request.assTimeMs,
                    request.surfaceWidth,
                    request.surfaceHeight,
                    request.forceFresh
            );
            if (stopping || request.generation != frameQueue.generation()) {
                return;
            }
            // Transfer one owned reference to the caller, unless it timed out concurrently.
            SubtitleFrame retained = rendered.retain();
            request.result.set(retained);
            if (request.timedOut.get()) {
                SubtitleFrame unclaimed = request.result.getAndSet(null);
                if (unclaimed != null) {
                    if (request.wakeOnLateResult
                            && !stopping
                            && !isPlaying.getAsBoolean()
                            && request.generation == frameQueue.generation()
                            && request.sequence == urgentSequence.get()
                            && onLateUrgentReady != null) {
                        LateUrgentResult previous = lateUrgentResult.getAndSet(new LateUrgentResult(
                                request.generation,
                                request.sequence,
                                request.videoPtsUs,
                                request.assTimeMs,
                                unclaimed
                        ));
                        if (previous != null) {
                            releaseFrameOnWorker(previous.frame);
                        }
                        onLateUrgentReady.accept(request.videoPtsUs);
                    } else {
                        releaseFrameOnWorker(unclaimed);
                    }
                }
            }
        } finally {
            request.latch.countDown();
        }
    }

    private void processLookaheadBurst() {
        if (stopping || pendingUrgent.get() != null) return;
        if (lastRequestMode != AssGlDisplayThread.RequestMode.LIVE_FRAME_SYNCED) return;
        if (!isPlaying.getAsBoolean() || reducedPowerMode.getAsBoolean()) return;
        if (System.nanoTime() < speculationPausedUntilNs) return;

        final long burstGen = syncWorkerGeneration();
        long anchor = anchorVideoPtsUs;
        int w = surfaceWidth;
        int h = surfaceHeight;
        if (anchor == C.TIME_UNSET || w <= 0 || h <= 0) return;

        AssRender render = assHandler.getRender();
        if (render == null || render.getReleased() || assHandler.getTrack() == null) return;

        long lookaheadHorizonUs = anchor + renderConfig.prerenderLookaheadUs();
        long bufferedUs = bufferedPositionUs.getAsLong();
        if (bufferedUs > 0L) {
            lookaheadHorizonUs = Math.min(lookaheadHorizonUs, bufferedUs + BUFFERED_LOOKAHEAD_SLACK_US);
        }

        frameQueue.dropBefore(anchor - intervalEstimator.matchToleranceUs());

        boolean halfRate = levelController.isHalfRate();
        int stepIncrement = halfRate ? 2 : 1;
        int stepIndex = intervalEstimator.nextStepIndex(anchor, frameQueue.tailPtsUs());
        long nextPtsUs = intervalEstimator.predictPtsUs(anchor, stepIndex);

        int produced = 0;
        while (produced < MAX_LOOKAHEAD_STEPS_PER_BURST
                && !stopping
                && frameQueue.generation() == burstGen
                && pendingUrgent.get() == null
                && nextPtsUs <= lookaheadHorizonUs
                && frameQueue.totalBytes() < renderConfig.maxQueueBytes()) {
            long assTimeMs = Math.floorDiv(nextPtsUs - subtitleOffsetUs.getAsLong(), 1000L);
            SubtitleFrame frame = assTimeMs < 0L
                    ? SubtitleFrame.EMPTY
                    : renderSingleFrame(nextPtsUs, assTimeMs, w, h, false);
            if (stopping || !frameQueue.offerIfGeneration(
                    burstGen, nextPtsUs, assTimeMs, frame.retain(), frame.estimatedBytes)) {
                break;
            }

            stats.prerendered.incrementAndGet();
            if (halfRate) {
                long pairedPtsUs = intervalEstimator.predictPtsUs(anchor, stepIndex + 1);
                if (pairedPtsUs <= lookaheadHorizonUs) {
                    // Half-rate intentionally reuses one rasterized frame across two video frames.
                    if (!frameQueue.offerIfGeneration(
                            burstGen, pairedPtsUs, Long.MIN_VALUE, frame.retain(), frame.estimatedBytes)) {
                        break;
                    }
                }
            }
            stepIndex += stepIncrement;
            nextPtsUs = intervalEstimator.predictPtsUs(anchor, stepIndex);
            produced++;
        }

        publishQueueMetrics();

        // If horizon still has room and we hit our per-burst cap, yield to urgent/control messages and continue.
        if (!stopping
                && frameQueue.generation() == burstGen
                && pendingUrgent.get() == null
                && lastRequestMode == AssGlDisplayThread.RequestMode.LIVE_FRAME_SYNCED
                && isPlaying.getAsBoolean()
                && nextPtsUs <= lookaheadHorizonUs
                && frameQueue.totalBytes() < renderConfig.maxQueueBytes()) {
            Handler handler = workerHandler;
            if (handler != null && !handler.hasMessages(MSG_LOOKAHEAD)) {
                handler.sendEmptyMessage(MSG_LOOKAHEAD);
            }
        }
    }

    /**
     * Renders one frame on {@code workerThread} and keeps {@link #lastWorkerFrame}
     * owning a retained reference so subsequent {@code changed == 0} calls reuse
     * the exact same {@link SubtitleFrame} without re-uploading textures.
     */
    private SubtitleFrame renderSingleFrame(
            long videoPtsUs,
            long assTimeMs,
            int targetSurfaceWidth,
            int targetSurfaceHeight,
            boolean forceFresh
    ) {
        if (assTimeMs < 0L || targetSurfaceWidth <= 0 || targetSurfaceHeight <= 0) {
            replaceLastWorkerFrame(SubtitleFrame.EMPTY);
            return SubtitleFrame.EMPTY;
        }

        float scale = levelController.qualityScale();
        AssOverlayRenderConfig.RenderSize renderSize =
                renderConfig.computeRenderSize(targetSurfaceWidth, targetSurfaceHeight, scale);
        int renderW = renderSize.width;
        int renderH = renderSize.height;
        if (renderW <= 0 || renderH <= 0) {
            return SubtitleFrame.EMPTY;
        }

        long startNs = System.nanoTime();
        AssTexType texType = useNativeTextures ? AssTexType.TEXTURE : AssTexType.BITMAP_ALPHA;
        AssFrame assFrame;
        synchronized (nativeHandlesLock) {
            AssRender lockedRender = assHandler.getRender();
            AssTrack lockedTrack = assHandler.getTrack();
            if (lockedRender == null
                    || lockedRender.getReleased()
                    || lockedTrack == null
                    || lockedTrack.getReleased()) {
                lastTrackIdentity = null;
                replaceLastWorkerFrame(SubtitleFrame.EMPTY);
                return SubtitleFrame.EMPTY;
            }
            if (lockedTrack != lastTrackIdentity) {
                lastTrackIdentity = lockedTrack;
                replaceLastWorkerFrame(SubtitleFrame.EMPTY);
                forceNextRenderFresh = true;
            }
            // Always assert our desired render size: libass's ass_set_frame_size is a
            // no-op when dimensions already match, and immediately restores our
            // adaptive size if AssHandler.onSurfaceSizeChanged mutated it on the main thread.
            if (forceFresh || forceNextRenderFresh) {
                lockedRender.setFrameSize(Math.max(2, renderW - 2), renderH);
                lockedRender.setFrameSize(renderW, renderH);
                forceNextRenderFresh = false;
            } else {
                lockedRender.setFrameSize(renderW, renderH);
            }
            assFrame = lockedRender.renderFrame(assTimeMs, texType);
        }
        lastAppliedRenderW = renderW;
        lastAppliedRenderH = renderH;
        stats.renderWidth = renderW;
        stats.renderHeight = renderH;
        stats.level = levelController.level();
        if (useNativeTextures && assFrame != null && assFrame.getChanged() != 0) {
            // Ensure texture uploads on the shared context are complete before display thread binds them.
            GLES20.glFinish();
        }
        long endNs = System.nanoTime();
        double speed = Math.max(0.25, playbackSpeed.getAsDouble());
        long budgetNs = Math.max(4_000_000L, (long) ((intervalEstimator.intervalUs() * 1_000.0) / speed));
        if (levelController.recordRenderSample(endNs - startNs, budgetNs, endNs)) {
            stats.level = levelController.level();
            frameQueue.clear();
            forceNextRenderFresh = true;
        }

        if (assFrame == null) {
            replaceLastWorkerFrame(SubtitleFrame.EMPTY);
            return SubtitleFrame.EMPTY;
        }
        if (assFrame.getChanged() == 0) {
            stats.unchanged.incrementAndGet();
            return lastWorkerFrame;
        }

        SubtitleFrame built = SubtitleFrame.fromAssFrame(assFrame, renderW, renderH, useNativeTextures);
        replaceLastWorkerFrame(built);
        return lastWorkerFrame;
    }

    private void replaceLastWorkerFrame(SubtitleFrame next) {
        if (lastWorkerFrame == next) return;
        releaseFrameOnWorker(lastWorkerFrame);
        lastWorkerFrame = next;
    }

    private void resetWorkerRenderState() {
        lastTrackIdentity = null;
        replaceLastWorkerFrame(SubtitleFrame.EMPTY);
        lastAppliedRenderW = 0;
        lastAppliedRenderH = 0;
        forceNextRenderFresh = true;
    }

    private void releaseFrameOnWorker(SubtitleFrame frame) {
        if (useNativeTextures) {
            frame.releaseOnGlThread();
        } else {
            frame.release(deferredTextureDeleter);
        }
    }

    private void publishQueueMetrics() {
        stats.queueDepth = frameQueue.size();
        stats.queueBytes = frameQueue.totalBytes();
    }

    private void teardownWorker() {
        clearLateUrgentResult();
        frameQueue.clear();
        releaseFrameOnWorker(lastWorkerFrame);
        lastWorkerFrame = SubtitleFrame.EMPTY;
        releaseSharedGl();
        workerStopped.set(true);
        destroyHandedOffParentContext();
    }

    private void releaseSharedGl() {
        useNativeTextures = false;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (sharedContext != EGL14.EGL_NO_CONTEXT || pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                );
            }
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
            if (sharedContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, sharedContext);
                sharedContext = EGL14.EGL_NO_CONTEXT;
            }
        }
    }
}
