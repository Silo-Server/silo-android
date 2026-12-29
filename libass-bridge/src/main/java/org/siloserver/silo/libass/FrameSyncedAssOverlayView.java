package org.siloserver.silo.libass;

import android.content.Context;
import android.graphics.PixelFormat;
import android.media.MediaFormat;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import io.github.peerless2012.ass.media.AssHandler;

/**
 * Translucent media-overlay {@link SurfaceView} that drives libass directly
 * from ExoPlayer's {@link VideoFrameMetadataListener} so every subtitle frame
 * is rasterized for the exact decoded video frame PTS and presented on the
 * exact same vsync via {@code EGLExt.eglPresentationTimeANDROID}.
 */
@UnstableApi
final class FrameSyncedAssOverlayView extends SurfaceView implements SurfaceHolder.Callback {

    private static final long TEARDOWN_TIMEOUT_MS = 500L;
    private static final long BUFFERED_POSITION_POLL_MS = 250L;
    private static final long PIP_FRAME_THROTTLE_NS = 100_000_000L; // ~10fps in small PiP window
    private static final long TUNNELED_CLOCK_MIN_INTERVAL_NS = 16_000_000L; // ~60Hz max in tunneled mode
    private static final long STREAM_CLOCK_OFFSET_THRESHOLD_US = 500_000L;

    private final AssHandler assHandler;
    private final Object nativeHandlesLock;
    private final AssOverlayRenderConfig renderConfig;
    private final LongSupplier subtitleOffsetUs;
    private final Runnable onFatalGlFailure;
    private final OverlayFrameStats stats = new OverlayFrameStats();
    private final AtomicLong lastVideoPtsUs = new AtomicLong(C.TIME_UNSET);
    private final AtomicLong bufferedPositionUs = new AtomicLong(0L);
    private final AtomicLong streamToWindowOffsetUs = new AtomicLong(0L);
    private final AtomicBoolean playing = new AtomicBoolean(false);
    private final AtomicBoolean reducedPowerMode = new AtomicBoolean(false);
    private final AtomicBoolean assTrackActive = new AtomicBoolean(false);

    private ExoPlayer attachedPlayer;
    private boolean listenersRegistered = false;
    private volatile AssGlDisplayThread displayThread;
    private int fixedSurfaceWidth = 0;
    private int fixedSurfaceHeight = 0;
    private float brightness = 1f;
    private float liftScale = 1f;
    private volatile boolean overlayHidden = false;
    private volatile boolean detached = false;
    private volatile float playbackSpeed = 1f;
    private boolean pollingBufferedPosition = false;
    private volatile long lastPipDispatchNs = 0L;
    private volatile long lastTunneledDispatchNs = 0L;
    private volatile long lastTunneledClockMs = Long.MIN_VALUE;
    private volatile boolean seekPendingFrame = false;
    private final AtomicBoolean scriptLoadedPending = new AtomicBoolean(false);
    private final Runnable scriptLoadedRunnable = () -> {
        scriptLoadedPending.set(false);
        if (!detached) {
            invalidateAndRedrawCurrentPosition();
        }
    };

    private final Runnable bufferedPositionPoller = new Runnable() {
        @Override
        public void run() {
            ExoPlayer player = attachedPlayer;
            if (detached || !listenersRegistered || player == null || !playing.get()) {
                pollingBufferedPosition = false;
                return;
            }
            updateStreamClockAndBuffer(player);
            postDelayed(this, BUFFERED_POSITION_POLL_MS);
        }
    };

    private final VideoFrameMetadataListener frameMetadataListener = new VideoFrameMetadataListener() {
        @Override
        public void onVideoFrameAboutToBeRendered(
                long presentationTimeUs,
                long releaseTimeNs,
                Format format,
                MediaFormat mediaFormat
        ) {
            lastVideoPtsUs.set(presentationTimeUs);
            seekPendingFrame = false;
            if (!assTrackActive.get() || overlayHidden) {
                return;
            }
            if (reducedPowerMode.get()) {
                long nowNs = System.nanoTime();
                if (nowNs - lastPipDispatchNs < PIP_FRAME_THROTTLE_NS) {
                    return;
                }
                lastPipDispatchNs = nowNs;
            }
            AssGlDisplayThread thread = displayThread;
            if (thread != null) {
                thread.requestFrame(
                        presentationTimeUs,
                        releaseTimeNs,
                        false,
                        AssGlDisplayThread.RequestMode.LIVE_FRAME_SYNCED
                );
            }
        }
    };

    /**
     * Clock-driven fallback tick invoked by {@code SiloLibassRenderer} when
     * Android TV tunneled playback is active (Media3 does not invoke
     * {@link VideoFrameMetadataListener} for tunneled output surfaces).
     */
    void onTunneledClockTick(long mediaPositionUs) {
        if (mediaPositionUs < 0L) {
            return;
        }
        lastVideoPtsUs.set(mediaPositionUs);
        seekPendingFrame = false;
        if (!assTrackActive.get() || overlayHidden) {
            return;
        }
        long nowNs = System.nanoTime();
        long minIntervalNs = reducedPowerMode.get()
                ? PIP_FRAME_THROTTLE_NS
                : TUNNELED_CLOCK_MIN_INTERVAL_NS;
        long mediaMs = mediaPositionUs / 1000L;
        if (mediaMs == lastTunneledClockMs && nowNs - lastTunneledDispatchNs < 250_000_000L) {
            return;
        }
        if (nowNs - lastTunneledDispatchNs < minIntervalNs) {
            return;
        }
        lastTunneledClockMs = mediaMs;
        lastTunneledDispatchNs = nowNs;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.requestFrame(
                    mediaPositionUs,
                    C.TIME_UNSET,
                    false,
                    AssGlDisplayThread.RequestMode.LIVE_CLOCK_DRIVEN
            );
        }
    }

    private final Player.Listener playerStateListener = new Player.Listener() {
        @Override
        public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            lastVideoPtsUs.set(C.TIME_UNSET);
            streamToWindowOffsetUs.set(0L);
            seekPendingFrame = true;
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onTracksChanged(Tracks tracks) {
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onSurfaceSizeChanged(int width, int height) {
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onVideoSizeChanged(VideoSize videoSize) {
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onPositionDiscontinuity(
                Player.PositionInfo oldPosition,
                Player.PositionInfo newPosition,
                int reason
        ) {
            seekPendingFrame = true;
            long windowPosUs = Math.max(0L, newPosition.positionMs) * 1000L;
            lastVideoPtsUs.set(windowPosUs + streamToWindowOffsetUs.get());
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onPlaybackParametersChanged(
                androidx.media3.common.PlaybackParameters playbackParameters
        ) {
            playbackSpeed = Math.max(0.25f, playbackParameters.speed);
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            playing.set(isPlaying);
            if (isPlaying) {
                startBufferedPositionPolling();
            } else {
                stopBufferedPositionPolling();
                redrawCurrentPosition(false);
            }
        }
    };

    FrameSyncedAssOverlayView(
            Context context,
            AssHandler assHandler,
            Object nativeHandlesLock,
            AssOverlayRenderConfig renderConfig,
            LongSupplier subtitleOffsetUs,
            Runnable onFatalGlFailure
    ) {
        super(context);
        this.assHandler = Objects.requireNonNull(assHandler, "assHandler");
        this.nativeHandlesLock = Objects.requireNonNull(nativeHandlesLock, "nativeHandlesLock");
        this.renderConfig = Objects.requireNonNull(renderConfig, "renderConfig");
        this.subtitleOffsetUs = Objects.requireNonNull(subtitleOffsetUs, "subtitleOffsetUs");
        this.onFatalGlFailure = onFatalGlFailure;

        setZOrderMediaOverlay(true);
        SurfaceHolder holder = getHolder();
        holder.setFormat(PixelFormat.TRANSLUCENT);
        holder.addCallback(this);
        setWillNotDraw(true);
    }

    boolean isReleased() {
        return detached;
    }

    void setAssTrackActive(boolean active) {
        boolean prev = assTrackActive.getAndSet(active);
        if (prev != active) {
            post(this::invalidateAndRedrawCurrentPosition);
        }
    }

    void bindPlayer(ExoPlayer player) {
        if (attachedPlayer == player) {
            if (player != null && !detached && !listenersRegistered && isAttachedToWindow()) {
                registerPlayerListeners(player);
            }
            return;
        }
        unbindPlayer();
        if (player == null || detached) return;
        attachedPlayer = player;
        if (isAttachedToWindow()) {
            registerPlayerListeners(player);
        }
        redrawCurrentPosition(true);
    }

    void unbindPlayer() {
        unregisterPlayerListeners();
        attachedPlayer = null;
    }

    private void registerPlayerListeners(ExoPlayer player) {
        if (listenersRegistered || detached) return;
        listenersRegistered = true;
        playing.set(player.isPlaying());
        playbackSpeed = Math.max(0.25f, player.getPlaybackParameters().speed);
        updateStreamClockAndBuffer(player);
        player.setVideoFrameMetadataListener(frameMetadataListener);
        player.addListener(playerStateListener);
        if (playing.get()) {
            startBufferedPositionPolling();
        }
    }

    private void unregisterPlayerListeners() {
        stopBufferedPositionPolling();
        playing.set(false);
        bufferedPositionUs.set(0L);
        if (!listenersRegistered) return;
        listenersRegistered = false;
        ExoPlayer player = attachedPlayer;
        if (player != null) {
            player.clearVideoFrameMetadataListener(frameMetadataListener);
            player.removeListener(playerStateListener);
        }
    }

    String getStatsSummary() {
        return stats.formatSummary();
    }

    void setBrightness(float scale) {
        brightness = scale;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.setBrightness(scale);
        }
    }

    /**
     * Scales the rendered ASS canvas around its top-center pivot inside the GL
     * vertex shader so TV controls-lift works cleanly on {@link SurfaceView}
     * without re-rasterizing libass or clipping bottom lines.
     */
    void setLiftScale(float scale) {
        float clamped = Float.isNaN(scale) ? 1f : Math.max(0f, Math.min(1f, scale));
        if (clamped == liftScale) return;
        liftScale = clamped;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.setLiftScale(clamped);
        }
    }

    /**
     * Hides or reveals the ASS overlay by clearing its GL surface to
     * transparent rather than toggling {@link #setVisibility(int)}, avoiding
     * SurfaceFlinger surface destruction and GL thread restarts when TV menus
     * or AI covering tracks open and close.
     */
    void setOverlayHidden(boolean hidden) {
        boolean wasHidden = overlayHidden;
        overlayHidden = hidden;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.setHidden(hidden);
        }
        if (wasHidden && !hidden) {
            invalidateAndRedrawCurrentPosition();
        }
    }

    /**
     * Pauses speculative lookahead prerendering while in Picture-in-Picture so
     * a small floating window does not burn background CPU/VRAM, then resumes
     * and redraws immediately upon returning to full screen.
     */
    void setReducedPowerMode(boolean reduced) {
        if (reducedPowerMode.getAndSet(reduced) == reduced) return;
        if (reduced) {
            AssGlDisplayThread thread = displayThread;
            if (thread != null) {
                thread.invalidateContent();
            }
        } else {
            invalidateAndRedrawCurrentPosition();
        }
    }

    void notifySubtitleOffsetChanged() {
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.invalidateContent();
        }
        post(this::invalidateAndRedrawCurrentPosition);
    }

    void notifyScriptLoaded() {
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.invalidateContent();
        }
        if (!detached && scriptLoadedPending.compareAndSet(false, true)) {
            post(scriptLoadedRunnable);
        }
    }

    void releaseOverlay() {
        detached = true;
        scriptLoadedPending.set(false);
        removeCallbacks(scriptLoadedRunnable);
        unbindPlayer();
        stopDisplayThread();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        AssOverlayRenderConfig.RenderSize capped = renderConfig.computeRenderSize(w, h);
        boolean needsDownscale = capped.width > 0 && capped.height > 0
                && (capped.width < w || capped.height < h);
        int targetW = needsDownscale ? capped.width : 0;
        int targetH = needsDownscale ? capped.height : 0;
        if (targetW != fixedSurfaceWidth || targetH != fixedSurfaceHeight) {
            fixedSurfaceWidth = targetW;
            fixedSurfaceHeight = targetH;
            Runnable apply = () -> {
                if (detached || fixedSurfaceWidth != targetW || fixedSurfaceHeight != targetH) {
                    return;
                }
                if (targetW > 0 && targetH > 0) {
                    getHolder().setFixedSize(targetW, targetH);
                } else {
                    getHolder().setSizeFromLayout();
                }
            };
            if (isInLayout()) {
                post(apply);
            } else {
                apply.run();
            }
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (detached) return;
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) return;
        AssOverlayRenderConfig.RenderSize initial = resolveInitialSurfaceSize();
        startDisplayThread(surface, initial.width, initial.height);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (detached || width <= 0 || height <= 0) return;
        AssGlDisplayThread thread = displayThread;
        if (thread == null) {
            Surface surface = holder.getSurface();
            if (surface != null && surface.isValid()) {
                startDisplayThread(surface, width, height);
            }
            return;
        }
        thread.onSurfaceResized(width, height);
        redrawCurrentPosition(true);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stopDisplayThread();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!detached && attachedPlayer != null && !listenersRegistered) {
            registerPlayerListeners(attachedPlayer);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        unregisterPlayerListeners();
        stopDisplayThread();
    }

    private AssOverlayRenderConfig.RenderSize resolveInitialSurfaceSize() {
        if (fixedSurfaceWidth > 0 && fixedSurfaceHeight > 0) {
            return new AssOverlayRenderConfig.RenderSize(fixedSurfaceWidth, fixedSurfaceHeight);
        }
        return renderConfig.computeRenderSize(getWidth(), getHeight());
    }

    private void startDisplayThread(Surface surface, int width, int height) {
        stopDisplayThread();
        stats.reset();
        Runnable fatalCallback = () -> post(() -> {
            if (!detached && onFatalGlFailure != null) {
                onFatalGlFailure.run();
            }
        });
        AssGlDisplayThread[] threadHolder = new AssGlDisplayThread[1];
        java.util.function.Function<java.util.function.Consumer<int[]>, AssGlDisplayThread.FrameSource>
                frameSourceFactory = textureDeleter -> new AssPrerenderThread(
                        assHandler,
                        nativeHandlesLock,
                        renderConfig,
                        subtitleOffsetUs,
                        bufferedPositionUs::get,
                        playing::get,
                        () -> playbackSpeed,
                        reducedPowerMode::get,
                        textureDeleter,
                        videoPtsUs -> {
                            AssGlDisplayThread active = threadHolder[0];
                            if (active != null) {
                                active.requestFrame(
                                        videoPtsUs,
                                        C.TIME_UNSET,
                                        false,
                                        AssGlDisplayThread.RequestMode.PAUSED_OR_SEEK
                                );
                            }
                        },
                        stats
                );
        AssGlDisplayThread thread = new AssGlDisplayThread(
                surface,
                width,
                height,
                brightness,
                liftScale,
                overlayHidden,
                frameSourceFactory,
                subtitleOffsetUs,
                fatalCallback
        );
        threadHolder[0] = thread;
        thread.startAndInit();
        displayThread = thread;
        redrawCurrentPosition(true);
    }

    private void startBufferedPositionPolling() {
        if (pollingBufferedPosition || detached) return;
        pollingBufferedPosition = true;
        post(bufferedPositionPoller);
    }

    private void stopBufferedPositionPolling() {
        pollingBufferedPosition = false;
        removeCallbacks(bufferedPositionPoller);
    }

    private void stopDisplayThread() {
        AssGlDisplayThread thread = displayThread;
        displayThread = null;
        if (thread != null) {
            thread.releaseBlocking(TEARDOWN_TIMEOUT_MS);
        }
    }

    private void invalidateAndRedrawCurrentPosition() {
        lastTunneledClockMs = Long.MIN_VALUE;
        lastTunneledDispatchNs = 0L;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.invalidateContent();
        }
        redrawCurrentPosition(true);
    }

    private void redrawCurrentPosition(boolean forceFresh) {
        AssGlDisplayThread thread = displayThread;
        if (thread == null) return;
        long ptsUs = resolveCurrentPtsUs();
        if (ptsUs != C.TIME_UNSET) {
            thread.requestFrame(
                    ptsUs,
                    C.TIME_UNSET,
                    forceFresh,
                    AssGlDisplayThread.RequestMode.PAUSED_OR_SEEK
            );
        }
    }

    private void updateStreamClockAndBuffer(ExoPlayer player) {
        long windowPosMs = player.getCurrentPosition();
        long videoPts = lastVideoPtsUs.get();
        if (windowPosMs >= 0L && videoPts != C.TIME_UNSET && player.isPlaying() && !seekPendingFrame) {
            long deltaUs = videoPts - windowPosMs * 1000L;
            streamToWindowOffsetUs.set(
                    Math.abs(deltaUs) > STREAM_CLOCK_OFFSET_THRESHOLD_US ? deltaUs : 0L
            );
        }
        long bufferedMs = player.getBufferedPosition();
        if (bufferedMs >= 0L) {
            bufferedPositionUs.set(bufferedMs * 1000L + streamToWindowOffsetUs.get());
        }
    }

    private long resolveCurrentPtsUs() {
        ExoPlayer player = attachedPlayer;
        long lastVideo = lastVideoPtsUs.get();
        if (player != null) {
            // While paused without a pending seek, prefer the exact video frame PTS
            // last rendered by MediaCodecVideoRenderer over millisecond window position.
            if (!player.isPlaying() && !seekPendingFrame && lastVideo != C.TIME_UNSET) {
                return lastVideo;
            }
            long posMs = player.getCurrentPosition();
            if (posMs >= 0L) {
                return posMs * 1000L + streamToWindowOffsetUs.get();
            }
        }
        return lastVideo;
    }
}
