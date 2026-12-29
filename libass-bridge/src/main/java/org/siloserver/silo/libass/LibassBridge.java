package org.siloserver.silo.libass;

import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.NoSampleRenderer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.ui.SubtitleView;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import io.github.peerless2012.ass.Ass;
import io.github.peerless2012.ass.AssRender;
import io.github.peerless2012.ass.AssTrack;
import io.github.peerless2012.ass.media.AssHandler;
import io.github.peerless2012.ass.media.AssHandlerConfig;
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor;
import io.github.peerless2012.ass.media.parser.AssFullSubtitleParser;
import io.github.peerless2012.ass.media.parser.AssNoOpSubtitleParser;
import io.github.peerless2012.ass.media.parser.AssSegmentSubtitleParser;
import io.github.peerless2012.ass.media.type.AssRenderType;
import io.github.peerless2012.ass.media.widget.AssSubtitleView;

/**
 * Java boundary around ass-media/libass.
 *
 * ass-media is Kotlin 2.2 bytecode while Silo currently compiles Kotlin 2.1.
 * Keeping all ass-media symbols private to this Java module avoids forcing a
 * repo-wide compiler and KSP upgrade. Callers see only Media3 and Java types.
 */
@UnstableApi
public final class LibassBridge {
    // Media3 offsets renderer positions by 10^12us. ass-media's own renderer
    // subtracts the same value before asking libass for the active frame.
    private static final long MEDIA3_RENDERER_POSITION_OFFSET_US = 1_000_000_000_000L;
    private static final List<String> PACKAGED_ABIS = Arrays.asList(
            "arm64-v8a", "armeabi-v7a", "x86", "x86_64"
    );

    private final boolean renderingSupported;
    private final boolean embeddedFontsSupported;
    private final AssOverlayRenderConfig renderConfig;
    /**
     * Recycled per player so native libass state and embedded Matroska font
     * attachments are explicitly released when their player is gone.
     */
    private final HandlerSlot<ManagedHandler> handlerSlot;
    private final SubtitleParser.Factory parserFactory;
    /**
     * When true, ASS overlays use {@link FrameSyncedAssOverlayView} (translucent
     * media-overlay {@code SurfaceView} driven by {@code VideoFrameMetadataListener}
     * and {@code eglPresentationTimeANDROID}). Flipped to false if EGL setup
     * fails fatally, seamlessly resuming the legacy {@link AssSubtitleView} path.
     */
    private volatile boolean frameSyncedOverlayEnabled;
    /**
     * True while the initialized ExoPlayer is outputting through a tunneled
     * video pipeline, where Media3 does not deliver
     * {@code VideoFrameMetadataListener} callbacks and {@link SiloLibassRenderer}
     * must drive the overlay clock instead.
     */
    private volatile boolean tunnelingActive;
    private volatile boolean hasSelectedVideoTrack = true;
    private volatile LongSupplier subtitleOffsetSupplier = () -> 0L;
    private volatile WeakReference<SubtitleView> hostRef = new WeakReference<>(null);
    private volatile WeakReference<AssSubtitleView> legacyOverlayRef = new WeakReference<>(null);
    private volatile WeakReference<FrameSyncedAssOverlayView> frameOverlayRef = new WeakReference<>(null);
    private ExoPlayer initializedPlayer;
    private Player.Listener activeMediaLifecycleListener;
    private Player.Listener activePostAssLifecycleListener;
    private AssHandler activeAssListener;
    /** The initialized player's selected ASS/SSA track, which may not have loaded yet, or null. */
    private volatile Format selectedAssFormat;
    private volatile Consumer<String> subtitleRendererListener;
    /** Colour scale for the overlay, 0.1..1; kept so a later overlay starts dimmed. */
    private float brightness = 1f;
    /** The colour filter for {@link #brightness}; null at full brightness. */
    private Paint brightnessPaint;
    private WeakReference<View> dimmedChild = new WeakReference<>(null);
    private Paint dimmedChildPaint;
    private boolean overlayHidden;
    private boolean hudHidden;
    private boolean awaitingVideoSizeHidden;
    private boolean pictureInPictureActive;

    private final Player.Listener frameSizeSyncListener = new Player.Listener() {
        @Override
        public void onTracksChanged(Tracks tracks) {
            syncOverlayFrameSizeLater();
        }
    };

    public LibassBridge(boolean preferOpenGl) {
        this(preferOpenGl, AssOverlayRenderConfig.standard());
    }

    public LibassBridge(boolean preferOpenGl, AssOverlayRenderConfig renderConfig) {
        this.renderConfig = Objects.requireNonNull(renderConfig, "renderConfig");
        renderingSupported = probeNativeRuntime();
        embeddedFontsSupported = renderingSupported && probeMatroskaIntegration();
        frameSyncedOverlayEnabled = renderingSupported && preferOpenGl;
        if (renderingSupported) {
            // When the frame-synced SurfaceView GL overlay is active, configure
            // AssHandler with OVERLAY_CANVAS so a fatal EGL failure falls back
            // cleanly to CPU Canvas rendering instead of retrying a broken GL
            // driver. AssHandler computes identical render sizes for both types.
            AssRenderType renderType = AssRenderType.OVERLAY_CANVAS;
            handlerSlot = new HandlerSlot<>(
                    () -> new ManagedHandler(renderType, this.renderConfig),
                    ManagedHandler::retire
            );
            parserFactory = buildParserFactory();
        } else {
            handlerSlot = null;
            parserFactory = new DefaultSubtitleParserFactory();
        }
    }

    public AssOverlayRenderConfig getRenderConfig() {
        return renderConfig;
    }

    public boolean isFrameSyncedOverlayActive() {
        return frameSyncedOverlayEnabled;
    }

    /**
     * Returns whether {@code view} is a libass overlay child managed directly by
     * this bridge (either {@link FrameSyncedAssOverlayView} or legacy
     * {@link AssSubtitleView}), so host HUD toggles do not clobber covering-track
     * or awaiting-video-size visibility state.
     */
    public boolean isLibassOverlayView(View view) {
        return view instanceof FrameSyncedAssOverlayView || view instanceof AssSubtitleView;
    }

    /**
     * Compact diagnostic snapshot of the frame-synced overlay pipeline
     * (resolution, adaptive level, cache hit rate, queue size, late/missed
     * counts), or {@code null} when the frame-synced overlay is inactive.
     */
    public String getOverlayStatsSummary() {
        if (!frameSyncedOverlayEnabled) return null;
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        return frameOverlay != null ? frameOverlay.getStatsSummary() : null;
    }

    /**
     * Human-readable subtitle renderer label for the playback stats HUD.
     * Reflects the currently selected track and active overlay mode rather than
     * a static capability.
     */
    public String getActiveSubtitleRendererLabel() {
        if (!isRenderingSelectedTrack()) {
            return "Media3Text";
        }
        if (!frameSyncedOverlayEnabled) {
            return "libass (legacy)";
        }
        if (tunnelingActive) {
            return "libass (tunneled-clock)";
        }
        return hasSelectedVideoTrack ? "libass (frame-synced)" : "libass (clock-driven)";
    }

    /**
     * Notifies the active overlay that the user subtitle sync or server
     * timeline offset changed so paused frames redraw immediately. Safe on any
     * thread.
     */
    public void notifySubtitleOffsetChanged() {
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) {
            frameOverlay.notifySubtitleOffsetChanged();
            return;
        }
        AssSubtitleView legacyOverlay = legacyOverlayRef.get();
        if (legacyOverlay != null) {
            legacyOverlay.post(this::redrawLegacyOverlayIfPaused);
        }
    }

    private void redrawLegacyOverlayIfPaused() {
        ExoPlayer player = initializedPlayer;
        ManagedHandler current = currentHandler();
        if (player == null || current == null || current.isRetired() || player.isPlaying()) {
            return;
        }
        if (!isRenderingSelectedTrack()) return;
        long posMs = player.getCurrentPosition();
        if (posMs < 0L) return;
        long adjustedUs = posMs * 1000L - subtitleOffsetSupplier.getAsLong();
        // AssHandler drops 2 out of every 3 videoTime updates (videoFramePeriod = 3);
        // nudge with slightly varying timestamps so at least one reaches the callback.
        try {
            for (int i = 0; i < 3; i++) {
                current.handler.setVideoTime(adjustedUs + i);
            }
        } catch (RuntimeException error) {
            if (!current.isRetired()
                    && !"UninitializedPropertyAccessException"
                            .equals(error.getClass().getSimpleName())) {
                throw error;
            }
        }
    }

    /**
     * Registers a listener notified whenever {@link #getActiveSubtitleRendererLabel()}
     * may have changed (track selection, media transition, or player teardown).
     */
    public void setSubtitleRendererListener(Consumer<String> listener) {
        subtitleRendererListener = listener;
        if (listener != null) {
            listener.accept(getActiveSubtitleRendererLabel());
        }
    }

    private void notifySubtitleRendererChanged() {
        Consumer<String> listener = subtitleRendererListener;
        if (listener != null) {
            listener.accept(getActiveSubtitleRendererLabel());
        }
    }

    public boolean isRenderingSupported() {
        return renderingSupported;
    }

    public boolean isEmbeddedFontsSupported() {
        return embeddedFontsSupported;
    }

    /**
     * Whether libass renders the currently selected ASS/SSA track, or will once
     * its script has loaded. When true, subtitle sync adjustments take effect on
     * the next rendered frame without repreparing the MediaItem.
     */
    public boolean isRenderingSelectedTrack() {
        Format format = selectedAssFormat;
        return format != null && !isUnsupportedEmbeddedAss(format);
    }

    /** Embedded MKV ASS that Media3 draws as plain text; see {@link #buildParserFactory()}. */
    private boolean isUnsupportedEmbeddedAss(Format format) {
        return !embeddedFontsSupported
                && MimeTypes.VIDEO_MATROSKA.equals(format.containerMimeType);
    }

    /** Takes the fonts attached to one video; see {@link #fontReceiver}. */
    public interface FontReceiver {
        /** Returns false once the video is gone, when no more of its fonts are needed. */
        boolean addFont(String name, byte[] data);
    }

    /**
     * Takes fonts attached to the video that is playing now, for a script that
     * arrives without its container. Safe on any thread. A font is dropped once
     * that video has been replaced or its player is gone, when it is over the
     * size budget, or when the video's own extractor has already added it.
     */
    public FontReceiver fontReceiver() {
        ManagedHandler current = currentHandler();
        if (current == null) return (name, data) -> false;
        AssFontSession session = current.fontSession;
        long generation = session.currentMediaGeneration();
        return (name, data) -> {
            session.addBundleFontIfCurrent(generation, name, data);
            return session.currentMediaGeneration() == generation;
        };
    }

    public SubtitleParser.Factory getParserFactory() {
        return parserFactory;
    }

    private ManagedHandler currentHandler() {
        return handlerSlot != null ? handlerSlot.current() : null;
    }

    private void detachInitializedPlayer() {
        ExoPlayer player = initializedPlayer;
        initializedPlayer = null;
        if (player != null) {
            if (activeMediaLifecycleListener != null) {
                player.removeListener(activeMediaLifecycleListener);
            }
            if (activeAssListener != null) {
                player.removeListener(activeAssListener);
            }
            if (activePostAssLifecycleListener != null) {
                player.removeListener(activePostAssLifecycleListener);
            }
            player.removeListener(frameSizeSyncListener);
        }
        activeMediaLifecycleListener = null;
        activePostAssLifecycleListener = null;
        activeAssListener = null;
        selectedAssFormat = null;
        tunnelingActive = false;
        hasSelectedVideoTrack = true;
        retireOverlay();
        notifySubtitleRendererChanged();
    }

    /**
     * The factory wrappers outlive individual players, so each call delegates
     * to the factory belonging to the current handler rather than pinning the
     * retired handler and its embedded fonts.
     */
    private SubtitleParser.Factory buildParserFactory() {
        DefaultSubtitleParserFactory media3Factory = new DefaultSubtitleParserFactory();
        SubtitleParser.Factory currentAssFactory = new SubtitleParser.Factory() {
            @Override
            public boolean supportsFormat(Format format) {
                ManagedHandler current = currentHandler();
                return current != null && !current.isRetired()
                        ? current.assFactory.supportsFormat(format)
                        : media3Factory.supportsFormat(format);
            }

            @Override
            public int getCueReplacementBehavior(Format format) {
                ManagedHandler current = currentHandler();
                return current != null && !current.isRetired()
                        ? current.assFactory.getCueReplacementBehavior(format)
                        : media3Factory.getCueReplacementBehavior(format);
            }

            @Override
            public SubtitleParser create(Format format) {
                ManagedHandler current = currentHandler();
                if (current == null || current.isRetired()) {
                    return media3Factory.create(format);
                }
                try {
                    SubtitleParser parser = current.assFactory.create(format);
                    if (!MimeTypes.TEXT_SSA.equals(format.sampleMimeType)
                            || MimeTypes.VIDEO_MATROSKA.equals(format.containerMimeType)) {
                        return parser;
                    }
                    long generation = current.fontSession.currentMediaGeneration();
                    return new SidecarNotifyingSubtitleParser(
                            parser,
                            current,
                            generation,
                            LibassBridge.this::notifySidecarScriptLoaded
                    );
                } catch (IllegalStateException retiredRace) {
                    if (current.isRetired()) {
                        return media3Factory.create(format);
                    }
                    throw retiredRace;
                }
            }
        };
        if (embeddedFontsSupported) return currentAssFactory;

        // The ass-media Matroska extractor supplies both timed dialogue packets
        // and font attachments. If its Media3 reflection probe fails, do not
        // hand embedded MKV ASS to its no-op overlay parser or subtitles would
        // disappear. Preserve Media3's plain-text fallback while retaining
        // native libass rendering for independent sidecar ASS files.
        return new SubtitleParser.Factory() {
            @Override
            public boolean supportsFormat(Format format) {
                return currentAssFactory.supportsFormat(format);
            }

            @Override
            public int getCueReplacementBehavior(Format format) {
                return currentAssFactory.getCueReplacementBehavior(format);
            }

            @Override
            public SubtitleParser create(Format format) {
                return MimeTypes.TEXT_SSA.equals(format.sampleMimeType)
                        && isUnsupportedEmbeddedAss(format)
                        ? media3Factory.create(format)
                        : currentAssFactory.create(format);
            }
        };
    }

    /**
     * Replaces Media3's Matroska extractor while retaining its position in the
     * extractor list. The replacement captures MKV font attachments and routes
     * ASS packets to the same libass handler as sidecar subtitles.
     */
    public ExtractorsFactory wrapExtractors(
            ExtractorsFactory delegate,
            SubtitleParser.Factory combinedParserFactory
    ) {
        if (!embeddedFontsSupported) return delegate;
        return new ExtractorsFactory() {
            @Override
            public Extractor[] createExtractors() {
                return replaceMatroska(delegate.createExtractors(), combinedParserFactory);
            }

            @Override
            public Extractor[] createExtractors(
                    Uri uri,
                    Map<String, List<String>> responseHeaders
            ) {
                return replaceMatroska(
                        delegate.createExtractors(uri, responseHeaders),
                        combinedParserFactory
                );
            }
        };
    }

    /** Adds a clock-only renderer that drives libass without consuming samples. */
    public RenderersFactory wrapRenderers(
            RenderersFactory delegate,
            LongSupplier subtitleOffsetUs
    ) {
        if (!renderingSupported) return delegate;
        LongSupplier safeOffset = subtitleOffsetUs != null ? subtitleOffsetUs : () -> 0L;
        this.subtitleOffsetSupplier = safeOffset;
        return new RenderersFactory() {
            @Override
            public Renderer[] createRenderers(
                    Handler eventHandler,
                    VideoRendererEventListener videoListener,
                    AudioRendererEventListener audioListener,
                    TextOutput textOutput,
                    MetadataOutput metadataOutput
            ) {
                Renderer[] base = delegate.createRenderers(
                        eventHandler,
                        videoListener,
                        audioListener,
                        textOutput,
                        metadataOutput
                );
                Renderer[] result = Arrays.copyOf(base, base.length + 1);
                result[base.length] = new SiloLibassRenderer(
                        handlerSlot.acquireForRenderer(),
                        safeOffset,
                        () -> frameSyncedOverlayEnabled,
                        () -> tunnelingActive || !hasSelectedVideoTrack,
                        mediaPositionUs -> {
                            FrameSyncedAssOverlayView overlay = frameOverlayRef.get();
                            if (overlay != null) {
                                overlay.onTunneledClockTick(mediaPositionUs);
                            }
                        }
                );
                return result;
            }

            @Override
            public Renderer createSecondaryRenderer(
                    Renderer renderer,
                    Handler eventHandler,
                    VideoRendererEventListener videoListener,
                    AudioRendererEventListener audioListener,
                    TextOutput textOutput,
                    MetadataOutput metadataOutput
            ) {
                return delegate.createSecondaryRenderer(
                        renderer,
                        eventHandler,
                        videoListener,
                        audioListener,
                        textOutput,
                        metadataOutput
                );
            }
        };
    }

    public void initialize(ExoPlayer player) {
        if (!renderingSupported || initializedPlayer == player) return;
        if (initializedPlayer != null) {
            detachInitializedPlayer();
        }
        ManagedHandler current = handlerSlot.adoptForPlayer();
        initializedPlayer = player;
        tunnelingActive = player.isTunnelingEnabled();
        // Registered BEFORE AssHandler.init(player) so we snapshot any live
        // AssRender/AssTrack references before AssHandler.onMediaItemTransition
        // drops them without calling release().
        Player.Listener lifecycleListener = new Player.Listener() {
            @Override
            public void onMediaItemTransition(MediaItem mediaItem, int reason) {
                current.recordActiveNativeHandles();
                tunnelingActive = player.isTunnelingEnabled();
                hasSelectedVideoTrack = true;
                selectedAssFormat = null;
                syncFrameOverlayTrackActive();
                notifySubtitleRendererChanged();
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                current.recordActiveNativeHandles();
                tunnelingActive = player.isTunnelingEnabled();
                hasSelectedVideoTrack = hasSelectedVideoTrack(tracks);
                Format selected = findSelectedAssFormat(tracks);
                // AssHandler ignores a newly selected track until its script
                // has loaded and keeps drawing the previous one, for as long as
                // the server takes to extract a sidecar. Reporting no tracks
                // first makes it drop the previous one; it then draws the new
                // one from its own callback, or when the script arrives.
                if (current.handler.getTrack() != null
                        && !Objects.equals(formatId(selected), formatId(selectedAssFormat))) {
                    current.handler.onTracksChanged(Tracks.EMPTY);
                }
                selectedAssFormat = selected;
                syncFrameOverlayTrackActive();
                notifySubtitleRendererChanged();
            }

            @Override
            public void onPlaybackParametersChanged(
                    androidx.media3.common.PlaybackParameters playbackParameters
            ) {
                boolean nowTunneled = player.isTunnelingEnabled();
                if (nowTunneled != tunnelingActive) {
                    tunnelingActive = nowTunneled;
                    notifySubtitleRendererChanged();
                }
            }
        };
        // Registered AFTER AssHandler.init(player) so AssHandler has already
        // cleared its render/track/availableTracks fields before we release
        // detached native AssRender and AssTrack handles or call ass_clear_fonts().
        Player.Listener postAssLifecycleListener = new Player.Listener() {
            @Override
            public void onMediaItemTransition(MediaItem mediaItem, int reason) {
                // Upstream AssHandler.onMediaItemTransition() unconditionally clears
                // render, track, availableTracks, and pendingFonts on every transition
                // without calling release(). Releasing every tracked handle and resetting
                // the font session here keeps native memory and font budgets aligned.
                current.fontSession.onPlaylistReplaced();
                current.releaseAllTrackedHandles();
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                current.recordActiveNativeHandles();
            }
        };
        activeMediaLifecycleListener = lifecycleListener;
        activePostAssLifecycleListener = postAssLifecycleListener;
        activeAssListener = current.handler;
        player.addListener(lifecycleListener);
        current.handler.init(player);
        player.addListener(postAssLifecycleListener);
        // Registered after AssHandler so its track update creates the render
        // before we correct the frame size to Silo's visible-video subtitle box.
        player.addListener(frameSizeSyncListener);
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null && frameSyncedOverlayEnabled) {
            frameOverlay.bindPlayer(player);
        }
        notifySubtitleRendererChanged();
    }

    private static boolean hasSelectedVideoTrack(Tracks tracks) {
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() == C.TRACK_TYPE_VIDEO && group.isSelected()) {
                return true;
            }
        }
        return false;
    }

    private static Format findSelectedAssFormat(Tracks tracks) {
        for (Tracks.Group group : tracks.getGroups()) {
            for (int index = 0; index < group.length; index++) {
                Format format = group.getTrackFormat(index);
                if (group.isTrackSelected(index) && isAss(format)) return format;
            }
        }
        return null;
    }

    /** A parsed track keeps its original type in {@code codecs}. */
    private static boolean isAss(Format format) {
        return MimeTypes.TEXT_SSA.equals(format.sampleMimeType)
                || MimeTypes.TEXT_SSA.equals(format.codecs);
    }

    private static String formatId(Format format) {
        return format == null ? null : format.id;
    }

    /**
     * Releases bridge-owned state and native libass resources for the adopted
     * player. Call after {@code player.release()} so render and loader threads
     * have stopped. Safe for an unknown player or repeated calls.
     */
    public void releasePlayer(ExoPlayer player) {
        if (!renderingSupported || initializedPlayer == null || initializedPlayer != player) return;
        detachInitializedPlayer();
        handlerSlot.releaseActivePlayer();
    }

    /**
     * Dims the libass overlay to {@code scale} (clamped to 0.1..1) of its
     * normal brightness without changing its opacity. Kept on the bridge, so an
     * overlay attached later starts at the same brightness.
     */
    public void setBrightness(float scale) {
        float clamped = Float.isNaN(scale) ? 1f : Math.max(0.1f, Math.min(1f, scale));
        if (clamped == brightness) return;
        brightness = clamped;
        if (clamped < 1f) {
            ColorMatrix matrix = new ColorMatrix();
            matrix.setScale(clamped, clamped, clamped, 1f);
            brightnessPaint = new Paint();
            brightnessPaint.setColorFilter(new ColorMatrixColorFilter(matrix));
        } else {
            brightnessPaint = null;
        }
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) {
            frameOverlay.setBrightness(clamped);
        }
        AssSubtitleView overlay = legacyOverlayRef.get();
        if (overlay != null) applyBrightness(overlay);
    }

    /**
     * ass-media adds its render view to the overlay once the overlay is
     * attached: a {@link TextureView} for {@code OVERLAY_OPEN_GL}, a plain
     * canvas view for {@code OVERLAY_CANVAS}. The TextureView takes the colour
     * filter on the paint it composites its texture with, which costs no extra
     * buffer; the canvas view is drawn through a hardware layer with the same
     * filter. At full brightness both go back to drawing directly. A child
     * already carrying the current paint is left alone, since re-applying it
     * redraws the overlay.
     */
    private void applyBrightness(AssSubtitleView overlay) {
        Paint paint = brightnessPaint;
        for (int index = 0; index < overlay.getChildCount(); index++) {
            View child = overlay.getChildAt(index);
            if (child == dimmedChild.get() && paint == dimmedChildPaint) continue;
            if (child instanceof TextureView) {
                ((TextureView) child).setLayerPaint(paint);
            } else if (paint != null) {
                child.setLayerType(View.LAYER_TYPE_HARDWARE, paint);
            } else if (child.getLayerType() == View.LAYER_TYPE_HARDWARE) {
                child.setLayerType(View.LAYER_TYPE_NONE, null);
            }
            dimmedChild = new WeakReference<>(child);
            dimmedChildPaint = paint;
        }
    }

    /**
     * Hides the libass overlay while something else is drawn in place of the
     * selected subtitle. Kept on the bridge, so an overlay attached later
     * starts hidden too.
     */
    public void setOverlayHidden(boolean hidden) {
        overlayHidden = hidden;
        applyEffectiveOverlayHidden();
    }

    /**
     * Hides the ASS overlay while a full-screen player HUD/menu is open
     * without destroying the underlying {@code SurfaceView}, tracked
     * independently of {@link #setOverlayHidden(boolean)}.
     */
    public void setHudHidden(boolean hidden) {
        if (hudHidden == hidden) return;
        hudHidden = hidden;
        applyEffectiveOverlayHidden();
    }

    /**
     * Hides the ASS overlay while the selected video has not yet reported its
     * dimensions. {@code SurfaceView} does not respect parent view alpha, so
     * this clears the GL surface directly until video bounds are known.
     */
    public void setAwaitingVideoSizeHidden(boolean hidden) {
        if (awaitingVideoSizeHidden == hidden) return;
        awaitingVideoSizeHidden = hidden;
        applyEffectiveOverlayHidden();
    }

    private boolean isEffectivelyHidden() {
        return overlayHidden || hudHidden || awaitingVideoSizeHidden;
    }

    private void applyEffectiveOverlayHidden() {
        boolean hidden = isEffectivelyHidden();
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) {
            frameOverlay.setOverlayHidden(hidden);
        }
        AssSubtitleView overlay = legacyOverlayRef.get();
        if (overlay != null) overlay.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
    }

    private void syncFrameOverlayTrackActive() {
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) {
            frameOverlay.setAssTrackActive(isRenderingSelectedTrack());
        }
    }

    /**
     * Tells the frame-synced overlay whether the player is currently in
     * Picture-in-Picture so speculative lookahead pauses in the small window
     * and resumes cleanly upon expanding back to full screen.
     */
    public void setPictureInPictureActive(boolean active) {
        if (pictureInPictureActive == active) return;
        pictureInPictureActive = active;
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) {
            frameOverlay.setReducedPowerMode(active);
        }
    }

    /** Adds one libass overlay beneath Media3's normal text cue layer. */
    public void attachTo(SubtitleView host) {
        ManagedHandler current = currentHandler();
        if (!renderingSupported || current == null || current.isRetired()) return;
        hostRef = new WeakReference<>(host);
        if (frameSyncedOverlayEnabled) {
            attachFrameSyncedOverlay(host, current);
            return;
        }
        attachLegacyOverlay(host, current);
    }

    private void attachFrameSyncedOverlay(SubtitleView host, ManagedHandler current) {
        AssSubtitleView staleLegacy = findLegacyOverlay(host);
        if (staleLegacy != null) {
            host.removeView(staleLegacy);
        }
        legacyOverlayRef = new WeakReference<>(null);

        FrameSyncedAssOverlayView previous = frameOverlayRef.get();
        FrameSyncedAssOverlayView overlay = findFrameOverlay(host);
        if (overlay != null && overlay.isReleased()) {
            host.removeView(overlay);
            overlay = null;
        }
        if (previous != null && previous != overlay) {
            previous.releaseOverlay();
            ViewGroup oldParent = previous.getParent() instanceof ViewGroup
                    ? (ViewGroup) previous.getParent()
                    : null;
            if (oldParent != null) oldParent.removeView(previous);
        }
        if (overlay == null) {
            overlay = new FrameSyncedAssOverlayView(
                    host.getContext(),
                    current.handler,
                    current.nativeHandlesLock,
                    renderConfig,
                    () -> subtitleOffsetSupplier.getAsLong(),
                    this::handleFatalFrameOverlayGlFailure
            );
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
            params.bottomMargin = -Math.max(0, host.getPaddingBottom());
            // Index zero keeps Media3 text cues above libass if a malformed
            // stream exposes both representations at once.
            host.addView(overlay, 0, params);
            FrameSyncedAssOverlayView added = overlay;
            overlay.addOnLayoutChangeListener((view, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom) ->
                    fitOverlayAboveHostPadding(host, added));
        }
        frameOverlayRef = new WeakReference<>(overlay);
        overlay.setBrightness(brightness);
        overlay.setOverlayHidden(isEffectivelyHidden());
        overlay.setReducedPowerMode(pictureInPictureActive);
        overlay.setAssTrackActive(isRenderingSelectedTrack());
        if (initializedPlayer != null) {
            overlay.bindPlayer(initializedPlayer);
        }
        fitOverlayAboveHostPadding(host, overlay);
    }

    private void attachLegacyOverlay(SubtitleView host, ManagedHandler current) {
        FrameSyncedAssOverlayView staleFrame = findFrameOverlay(host);
        if (staleFrame != null) {
            staleFrame.releaseOverlay();
            host.removeView(staleFrame);
        }
        frameOverlayRef = new WeakReference<>(null);

        AssSubtitleView overlay = findLegacyOverlay(host);
        if (overlay == null) {
            overlay = new AssSubtitleView(host.getContext(), current.handler);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
            params.bottomMargin = -Math.max(0, host.getPaddingBottom());
            // Index zero keeps Media3 text cues above libass if a malformed
            // stream exposes both representations at once.
            host.addView(overlay, 0, params);
            AssSubtitleView added = overlay;
            // The render view arrives when the overlay attaches; dim it then.
            overlay.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                @Override
                public void onChildViewAdded(View parent, View child) {
                    applyBrightness(added);
                }

                @Override
                public void onChildViewRemoved(View parent, View child) {
                }
            });
            overlay.addOnLayoutChangeListener((view, left, top, right, bottom,
                    oldLeft, oldTop, oldRight, oldBottom) -> {
                syncOverlayFrameSize();
                fitOverlayAboveHostPadding(host, added);
            });
        }
        legacyOverlayRef = new WeakReference<>(overlay);
        overlay.setVisibility(isEffectivelyHidden() ? View.INVISIBLE : View.VISIBLE);
        applyBrightness(overlay);
        fitOverlayAboveHostPadding(host, overlay);
        syncOverlayFrameSizeLater();
    }

    private void handleFatalFrameOverlayGlFailure() {
        if (!frameSyncedOverlayEnabled) return;
        frameSyncedOverlayEnabled = false;
        notifySubtitleRendererChanged();
        SubtitleView host = hostRef.get();
        ManagedHandler current = currentHandler();
        if (host != null) {
            // Reconcile child visibilities that setCuesHiddenForHud() may have
            // hidden individually while the frame-synced SurfaceView was active.
            for (int index = 0; index < host.getChildCount(); index++) {
                View child = host.getChildAt(index);
                if (!(child instanceof FrameSyncedAssOverlayView)) {
                    child.setVisibility(View.VISIBLE);
                }
            }
            host.setVisibility(hudHidden ? View.INVISIBLE : View.VISIBLE);
            if (current != null && !current.isRetired()) {
                attachLegacyOverlay(host, current);
            }
        }
    }

    private void notifySidecarScriptLoaded() {
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) {
            frameOverlay.setAssTrackActive(isRenderingSelectedTrack());
            frameOverlay.notifyScriptLoaded();
        }
    }

    /**
     * Fits the libass overlay into the part of {@code host} above its bottom
     * padding by scaling it evenly, instead of letting the padding resize or
     * clip it.
     *
     * The TV pads the caption canvas's bottom while its playback controls are
     * up, so Media3's text cues rise above them. The overlay is a child of
     * the same canvas. Left alone, the padding clipped a fixed-height overlay
     * ({@link #placeOverlay}), cutting the script's bottom dialogue
     * away while signs higher up stayed, and shrank a MATCH_PARENT overlay so
     * libass squashed the whole script into the shorter frame. Instead a
     * negative bottom margin cancels the padding, so the overlay and the
     * libass frame keep their size, and the overlay is scaled down about its
     * top centre until it ends where the padding starts: the script keeps its
     * proportions and every line stays readable above the controls.
     *
     * Reads the padding from {@code host} itself, so call it after changing
     * that padding. Writes only what changed, so calling it from the host's
     * layout listener settles.
     */
    public boolean fitOverlayAboveHostPadding(SubtitleView host) {
        if (!renderingSupported) return false;
        FrameSyncedAssOverlayView frameOverlay = findFrameOverlay(host);
        if (frameOverlay != null) {
            return fitOverlayAboveHostPadding(host, frameOverlay);
        }
        AssSubtitleView overlay = findLegacyOverlay(host);
        return overlay != null && fitOverlayAboveHostPadding(host, overlay);
    }

    /**
     * Returns whether the attached libass overlay's laid-out bounds match its
     * current {@link FrameLayout.LayoutParams} inside {@code host}.
     *
     * Compose's {@code AndroidView} can drop {@code requestLayout()} calls from
     * {@code SubtitleView.setPadding} or child param updates when the host's
     * own bounds already match; checking the overlay child directly lets
     * {@code SubtitleVideoRectSync} detect and correct a stuck overlay after
     * OSD lift or Fit/Fill transitions.
     */
    public boolean overlayLayoutMatches(SubtitleView host) {
        if (!renderingSupported || host == null) return true;
        int hostWidth = host.getWidth();
        int hostHeight = host.getHeight();
        if (hostWidth <= 0 || hostHeight <= 0) return true;
        View overlay = findFrameOverlay(host);
        if (overlay == null) {
            overlay = findLegacyOverlay(host);
        }
        if (overlay == null || overlay.getVisibility() == View.GONE) return true;
        if (!(overlay.getLayoutParams() instanceof FrameLayout.LayoutParams)) return true;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) overlay.getLayoutParams();
        int expectedWidth;
        if (params.width == ViewGroup.LayoutParams.MATCH_PARENT) {
            expectedWidth = Math.max(
                    0,
                    hostWidth - host.getPaddingLeft() - host.getPaddingRight()
                            - params.leftMargin - params.rightMargin
            );
        } else if (params.width >= 0) {
            expectedWidth = params.width;
        } else {
            return true;
        }
        int expectedHeight;
        if (params.height == ViewGroup.LayoutParams.MATCH_PARENT) {
            expectedHeight = Math.max(
                    0,
                    hostHeight - host.getPaddingTop() - host.getPaddingBottom()
                            - params.topMargin - params.bottomMargin
            );
        } else if (params.height >= 0) {
            expectedHeight = params.height;
        } else {
            return true;
        }
        int expectedLeft = host.getPaddingLeft() + params.leftMargin;
        int expectedTop = host.getPaddingTop() + params.topMargin;
        return overlay.getWidth() == expectedWidth
                && overlay.getHeight() == expectedHeight
                && overlay.getLeft() == expectedLeft
                && overlay.getTop() == expectedTop;
    }

    private static boolean fitOverlayAboveHostPadding(SubtitleView host, View overlay) {
        int padding = Math.max(0, host.getPaddingBottom());
        boolean marginChanged = false;
        ViewGroup.MarginLayoutParams marginParams = null;
        if (overlay.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            marginParams = (ViewGroup.MarginLayoutParams) overlay.getLayoutParams();
            if (marginParams.bottomMargin != -padding) {
                marginParams.bottomMargin = -padding;
                marginChanged = true;
                if (overlay.isInLayout()) {
                    overlay.post(() -> {
                        if (overlay.isAttachedToWindow()) {
                            overlay.requestLayout();
                        }
                    });
                } else {
                    overlay.setLayoutParams(marginParams);
                }
            }
        }
        // Derive the unpadded overlay height from its target LayoutParams and
        // host height rather than overlay.getHeight(), which may temporarily
        // lag behind padding/margin updates before the next layout pass.
        int hostHeight = host.getHeight();
        int unpaddedHeight;
        int overlayTop;
        if (marginParams != null && marginParams.height > 0) {
            unpaddedHeight = marginParams.height;
            overlayTop = host.getPaddingTop() + marginParams.topMargin;
        } else {
            unpaddedHeight = hostHeight;
            overlayTop = 0;
        }
        float scale = 1f;
        if (padding > 0 && hostHeight > 0 && unpaddedHeight > 0) {
            int available = hostHeight - padding - overlayTop;
            scale = Math.max(0f, Math.min(1f, available / (float) unpaddedHeight));
        }
        if (overlay instanceof FrameSyncedAssOverlayView) {
            // SurfaceView ignores or glitches under View.setScaleX/Y on some TV
            // compositors; apply the exact top-center scale in our GL shader.
            ((FrameSyncedAssOverlayView) overlay).setLiftScale(scale);
            return marginChanged;
        }
        overlay.setPivotX(overlay.getWidth() / 2f);
        overlay.setPivotY(0f);
        if (overlay.getScaleX() != scale) overlay.setScaleX(scale);
        if (overlay.getScaleY() != scale) overlay.setScaleY(scale);
        return marginChanged;
    }

    private static AssSubtitleView findLegacyOverlay(SubtitleView host) {
        for (int index = 0; index < host.getChildCount(); index++) {
            View child = host.getChildAt(index);
            if (child instanceof AssSubtitleView) return (AssSubtitleView) child;
        }
        return null;
    }

    private static FrameSyncedAssOverlayView findFrameOverlay(SubtitleView host) {
        for (int index = 0; index < host.getChildCount(); index++) {
            View child = host.getChildAt(index);
            if (child instanceof FrameSyncedAssOverlayView) {
                return (FrameSyncedAssOverlayView) child;
            }
        }
        return null;
    }

    private View activeOverlayView() {
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        if (frameOverlay != null) return frameOverlay;
        return legacyOverlayRef.get();
    }

    /**
     * Places the libass overlay over the whole video, in its host's space.
     *
     * The overlay is normally MATCH_PARENT of the SubtitleView, and libass
     * scales the script to the frame it is handed
     * ({@link #syncOverlayFrameSize()}). That canvas is laid out for Media3's
     * text cues, so it can differ from the video: a TV insets it to the title
     * safe area, a detected letterbox narrows it to the picture, and the
     * screen-anchored "Bottom" preset extends it into the bar below. An overlay
     * that followed it would cut off signs authored near the frame edges and
     * squeeze or stretch the author's typesetting. ASS positions its events in
     * the script's own PlayRes space and keeps its own margins, so the overlay
     * takes the video's rectangle instead, which may start above and left of
     * the host and reach past it. The host must then not clip its children.
     *
     * @param left   the video's left edge relative to the host's
     * @param top    the video's top edge relative to the host's
     * @param width  the video's width, or any non-positive value to fill the
     *               host again
     * @param height the video's height
     * @return whether the overlay's layout params changed, so its host has to
     *         lay it out again
     */
    public boolean placeOverlay(int left, int top, int width, int height) {
        View overlay = activeOverlayView();
        if (overlay == null) return false;
        if (!(overlay.getLayoutParams() instanceof FrameLayout.LayoutParams)) return false;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) overlay.getLayoutParams();
        boolean fill = width <= 0 || height <= 0;
        int targetWidth = fill ? ViewGroup.LayoutParams.MATCH_PARENT : width;
        int targetHeight = fill ? ViewGroup.LayoutParams.MATCH_PARENT : height;
        // FrameLayout places a child at its padding plus the margin.
        ViewGroup host = overlay.getParent() instanceof ViewGroup ? (ViewGroup) overlay.getParent() : null;
        int targetLeft = fill || host == null ? 0 : left - host.getPaddingLeft();
        int targetTop = fill || host == null ? 0 : top - host.getPaddingTop();
        int targetGravity = Gravity.TOP | Gravity.LEFT;
        if (params.width == targetWidth && params.height == targetHeight
                && params.leftMargin == targetLeft && params.topMargin == targetTop
                && params.gravity == targetGravity) {
            if (host instanceof SubtitleView) {
                return fitOverlayAboveHostPadding((SubtitleView) host, overlay);
            }
            return false;
        }
        params.width = targetWidth;
        params.height = targetHeight;
        params.leftMargin = targetLeft;
        params.topMargin = targetTop;
        // LEFT, not START: the margins are physical offsets from the video.
        params.gravity = targetGravity;
        if (overlay.isInLayout()) {
            overlay.post(() -> {
                if (overlay.isAttachedToWindow()) {
                    overlay.requestLayout();
                }
            });
        } else {
            overlay.setLayoutParams(params);
        }
        if (host instanceof SubtitleView) {
            fitOverlayAboveHostPadding((SubtitleView) host, overlay);
        }
        return true;
    }

    /** Restores the overlay to the size of its host. */
    public boolean fillHost() {
        return placeOverlay(0, 0, 0, 0);
    }

    /** Removes the view that still points at the retiring handler. */
    private void retireOverlay() {
        FrameSyncedAssOverlayView frameOverlay = frameOverlayRef.get();
        frameOverlayRef = new WeakReference<>(null);
        if (frameOverlay != null) {
            frameOverlay.releaseOverlay();
            ViewGroup parent = frameOverlay.getParent() instanceof ViewGroup
                    ? (ViewGroup) frameOverlay.getParent()
                    : null;
            if (parent != null) parent.removeView(frameOverlay);
        }
        AssSubtitleView overlay = legacyOverlayRef.get();
        legacyOverlayRef = new WeakReference<>(null);
        if (overlay != null) {
            ViewGroup parent = overlay.getParent() instanceof ViewGroup
                    ? (ViewGroup) overlay.getParent()
                    : null;
            if (parent != null) parent.removeView(overlay);
        }
    }

    private Extractor[] replaceMatroska(
            Extractor[] extractors,
            SubtitleParser.Factory combinedParserFactory
    ) {
        ManagedHandler current = currentHandler();
        if (current == null || current.isRetired()) return extractors;
        long generation = current.fontSession.currentMediaGeneration();
        for (int index = 0; index < extractors.length; index++) {
            Extractor extractor = extractors[index];
            if (extractor instanceof MatroskaExtractor
                    && !(extractor instanceof AssMatroskaExtractor)) {
                // Flags 0 is what the two-argument constructor passed before
                // ass-media 0.5 made them a Kotlin default Java cannot omit.
                extractors[index] = new SafeAssMatroskaExtractor(
                        combinedParserFactory,
                        current.handler,
                        current.fontSession,
                        generation,
                        0
                );
            }
        }
        return extractors;
    }

    private void syncOverlayFrameSizeLater() {
        if (frameSyncedOverlayEnabled) return;
        AssSubtitleView overlay = legacyOverlayRef.get();
        if (overlay != null) overlay.post(this::syncOverlayFrameSize);
    }

    private void syncOverlayFrameSize() {
        if (frameSyncedOverlayEnabled) return;
        AssSubtitleView overlay = legacyOverlayRef.get();
        ManagedHandler current = currentHandler();
        if (overlay == null || current == null || current.isRetired()) return;
        int width = overlay.getWidth();
        int height = overlay.getHeight();
        if (width <= 0 || height <= 0) return;
        synchronized (current.nativeHandlesLock) {
            AssRender render = current.handler.getRender();
            if (render != null && !render.getReleased()) {
                render.setFrameSize(width, height);
            }
        }
    }

    private static boolean probeNativeRuntime() {
        boolean packagedAbi = false;
        for (String abi : Build.SUPPORTED_ABIS) {
            if (PACKAGED_ABIS.contains(abi)) {
                packagedAbi = true;
                break;
            }
        }
        if (!packagedAbi) return false;
        try {
            // Initializing Ass loads libasskt.so, proving the ABI can load
            // before Silo advertises authored ASS styling to the server.
            Class.forName(Ass.class.getName(), true, LibassBridge.class.getClassLoader());
            return true;
        } catch (LinkageError | ReflectiveOperationException error) {
            return false;
        }
    }

    private static boolean probeMatroskaIntegration() {
        try {
            // AssMatroskaExtractor verifies the private Media3 field names it
            // needs in its static initializer. Probe that compatibility before
            // claiming embedded-font support to the V3 server.
            Class.forName(
                    AssMatroskaExtractor.class.getName(),
                    true,
                    LibassBridge.class.getClassLoader()
            );
            return true;
        } catch (LinkageError | ReflectiveOperationException error) {
            return false;
        }
    }

    /**
     * Tracks the live handler and any pending handler pre-allocated when a
     * replacement player builds its renderers before the previous player is
     * released.
     */
    static final class HandlerSlot<T> {
        private final Supplier<T> factory;
        private final Consumer<T> retire;
        private volatile T active;
        private T pending;
        private boolean activeInitialized;

        HandlerSlot(Supplier<T> factory, Consumer<T> retire) {
            this.factory = factory;
            this.retire = retire;
            this.active = factory.get();
        }

        T current() {
            return active;
        }

        T acquireForRenderer() {
            T discarded = null;
            T selected;
            synchronized (this) {
                if (!activeInitialized) {
                    return active;
                }
                discarded = pending;
                selected = factory.get();
                pending = selected;
            }
            if (discarded != null) {
                retire.accept(discarded);
            }
            return selected;
        }

        T adoptForPlayer() {
            T previous = null;
            T adopted;
            synchronized (this) {
                if (activeInitialized) {
                    previous = active;
                    active = pending != null ? pending : factory.get();
                    pending = null;
                }
                activeInitialized = true;
                adopted = active;
            }
            if (previous != null) {
                retire.accept(previous);
            }
            return adopted;
        }

        void releaseActivePlayer() {
            T previous;
            synchronized (this) {
                activeInitialized = false;
                previous = active;
                active = pending != null ? pending : factory.get();
                pending = null;
            }
            if (previous != null) {
                retire.accept(previous);
            }
        }
    }

    private static final class ManagedHandler {
        private static final java.lang.reflect.Field AVAILABLE_TRACKS_FIELD =
                resolveAvailableTracksField();

        final AssHandler handler;
        final SubtitleParser.Factory assFactory;
        final AssFontSession fontSession;
        private final Object nativeHandlesLock = new Object();
        private final java.util.List<AssTrack> trackedTracks = new java.util.ArrayList<>();
        private final java.util.List<AssRender> trackedRenders = new java.util.ArrayList<>();

        private static java.lang.reflect.Field resolveAvailableTracksField() {
            try {
                java.lang.reflect.Field field = AssHandler.class.getDeclaredField("availableTracks");
                field.setAccessible(true);
                return field;
            } catch (ReflectiveOperationException | SecurityException ignored) {
                return null;
            }
        }

        private ManagedHandler(AssRenderType renderType, AssOverlayRenderConfig renderConfig) {
            AssHandlerConfig config = new AssHandlerConfig(
                    renderConfig.glyphCacheLimit(),
                    renderConfig.cacheSizeMb(),
                    renderConfig.maxRenderPixels()
            );
            this.handler = new AssHandler(renderType, config);
            DefaultSubtitleParserFactory fallbackFactory = new DefaultSubtitleParserFactory();
            this.assFactory = new SubtitleParser.Factory() {
                @Override
                public boolean supportsFormat(Format format) {
                    return fallbackFactory.supportsFormat(format);
                }

                @Override
                public int getCueReplacementBehavior(Format format) {
                    return fallbackFactory.getCueReplacementBehavior(format);
                }

                @Override
                public SubtitleParser create(Format format) {
                    if (MimeTypes.TEXT_SSA.equals(format.sampleMimeType)) {
                        boolean isMatroska = MimeTypes.VIDEO_MATROSKA.equals(format.containerMimeType);
                        AssTrack created;
                        synchronized (nativeHandlesLock) {
                            created = handler.createTrack(format);
                            trackedTracks.add(created);
                            recordActiveNativeHandlesLocked();
                        }
                        if (isMatroska) {
                            return handler.getRenderType() != AssRenderType.CUES
                                    ? new AssNoOpSubtitleParser()
                                    : new AssSegmentSubtitleParser(handler, created);
                        }
                        return new AssFullSubtitleParser(handler, created);
                    }
                    return fallbackFactory.create(format);
                }
            };
            this.fontSession = new AssFontSession(new AssFontSession.NativeSink() {
                @Override
                public void addFont(String name, byte[] data) {
                    synchronized (nativeHandlesLock) {
                        handler.addFont(name, data);
                    }
                }

                @Override
                public boolean isNativeAssInitialized() {
                    synchronized (nativeHandlesLock) {
                        return !trackedTracks.isEmpty()
                                || !trackedRenders.isEmpty()
                                || handler.hasTracks()
                                || handler.getRender() != null;
                    }
                }

                @Override
                public void clearNativeFonts() {
                    // Serialize track creation, render access, handle release,
                    // and ass_clear_fonts() under one lock so no loader or
                    // prerender thread can hold a live ASS_Renderer/ASS_Track
                    // while libass frees fontdata.
                    synchronized (nativeHandlesLock) {
                        releaseAllTrackedHandlesLocked();
                        handler.getAss().clearFont();
                    }
                }

                @Override
                public void release() {
                    synchronized (nativeHandlesLock) {
                        releaseAllTrackedHandlesLocked();
                        handler.release();
                    }
                }
            });
        }

        void recordActiveNativeHandles() {
            synchronized (nativeHandlesLock) {
                recordActiveNativeHandlesLocked();
            }
        }

        private java.util.Set<AssTrack> snapshotAvailableTracksLocked() {
            java.util.Set<AssTrack> active = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<>()
            );
            if (AVAILABLE_TRACKS_FIELD == null) {
                return active;
            }
            try {
                synchronized (handler) {
                    Object raw = AVAILABLE_TRACKS_FIELD.get(handler);
                    if (raw instanceof java.util.Map<?, ?>) {
                        for (Object value : ((java.util.Map<?, ?>) raw).values()) {
                            if (value instanceof AssTrack) {
                                active.add((AssTrack) value);
                            }
                        }
                    }
                }
            } catch (IllegalAccessException | RuntimeException ignored) {
                // Best-effort snapshot of unselected MKV tracks.
            }
            return active;
        }

        private void recordActiveNativeHandlesLocked() {
            AssRender render = handler.getRender();
            AssTrack track = handler.getTrack();
            if (render != null && !trackedRenders.contains(render)) {
                trackedRenders.add(render);
            }
            if (track != null && !trackedTracks.contains(track)) {
                trackedTracks.add(track);
            }
            for (AssTrack available : snapshotAvailableTracksLocked()) {
                if (!trackedTracks.contains(available)) {
                    trackedTracks.add(available);
                }
            }
        }

        private void releaseAllTrackedHandles() {
            synchronized (nativeHandlesLock) {
                releaseAllTrackedHandlesLocked();
            }
        }

        private void releaseAllTrackedHandlesLocked() {
            recordActiveNativeHandlesLocked();
            for (AssRender render : trackedRenders) {
                if (!render.getReleased()) {
                    render.release();
                }
            }
            for (AssTrack track : trackedTracks) {
                if (!track.getReleased()) {
                    track.release();
                }
            }
            trackedRenders.clear();
            trackedTracks.clear();
        }

        boolean isRetired() {
            return fontSession.isRetired();
        }

        void retire() {
            fontSession.retire();
        }
    }

    /**
     * Wraps a sidecar ASS/SSA {@link SubtitleParser} to serialize native track
     * parsing under {@link ManagedHandler#nativeHandlesLock} and notify the
     * active overlay once the script has been parsed.
     */
    private static final class SidecarNotifyingSubtitleParser implements SubtitleParser {
        private final SubtitleParser delegate;
        private final ManagedHandler managed;
        private final long mediaGeneration;
        private final Runnable onScriptParsed;

        private SidecarNotifyingSubtitleParser(
                SubtitleParser delegate,
                ManagedHandler managed,
                long mediaGeneration,
                Runnable onScriptParsed
        ) {
            this.delegate = delegate;
            this.managed = managed;
            this.mediaGeneration = mediaGeneration;
            this.onScriptParsed = onScriptParsed;
        }

        @Override
        public int getCueReplacementBehavior() {
            return delegate.getCueReplacementBehavior();
        }

        @Override
        public void parse(
                byte[] data,
                int offset,
                int length,
                OutputOptions outputOptions,
                androidx.media3.common.util.Consumer<CuesWithTiming> output
        ) {
            synchronized (managed.nativeHandlesLock) {
                if (managed.isRetired()
                        || managed.fontSession.currentMediaGeneration() != mediaGeneration) {
                    return;
                }
                delegate.parse(data, offset, length, outputOptions, output);
            }
            if (onScriptParsed != null
                    && !managed.isRetired()
                    && managed.fontSession.currentMediaGeneration() == mediaGeneration) {
                onScriptParsed.run();
            }
        }

        @Override
        public void reset() {
            delegate.reset();
        }
    }

    private static final class SiloLibassRenderer extends NoSampleRenderer {
        private final ManagedHandler managed;
        private final LongSupplier subtitleOffsetUs;
        private final java.util.function.BooleanSupplier suppressedByFrameOverlay;
        private final java.util.function.BooleanSupplier tunnelingActive;
        private final java.util.function.LongConsumer tunneledClockSink;
        private long rendererOffsetUs = MEDIA3_RENDERER_POSITION_OFFSET_US;

        private SiloLibassRenderer(
                ManagedHandler managed,
                LongSupplier subtitleOffsetUs,
                java.util.function.BooleanSupplier suppressedByFrameOverlay,
                java.util.function.BooleanSupplier tunnelingActive,
                java.util.function.LongConsumer tunneledClockSink
        ) {
            this.managed = managed;
            this.subtitleOffsetUs = subtitleOffsetUs;
            this.suppressedByFrameOverlay = suppressedByFrameOverlay;
            this.tunnelingActive = tunnelingActive;
            this.tunneledClockSink = tunneledClockSink;
        }

        @Override
        public String getName() {
            return "SiloLibassRenderer";
        }

        @Override
        protected void onRendererOffsetChanged(long offsetUs) {
            rendererOffsetUs = offsetUs;
        }

        @Override
        public void render(long positionUs, long elapsedRealtimeUs) {
            if (managed == null || managed.isRetired()) return;
            long mediaPositionUs = positionUs - rendererOffsetUs;
            if (suppressedByFrameOverlay.getAsBoolean()) {
                if (tunnelingActive.getAsBoolean()) {
                    tunneledClockSink.accept(mediaPositionUs);
                }
                return;
            }
            // Positive Silo offset means "show later", so render libass at an
            // earlier media time. Ordinary Media3 cues receive the same offset
            // by shifting their start timestamps in OffsetSubtitleParserFactory.
            try {
                managed.handler.setVideoTime(mediaPositionUs - subtitleOffsetUs.getAsLong());
            } catch (RuntimeException error) {
                // AssHandler initializes its internal render handler
                // asynchronously when the subtitle surface attaches; Media3's
                // render loop can land here a few frames earlier, and the
                // resulting lateinit UninitializedPropertyAccessException used
                // to surface as a fatal ExoPlaybackException that killed
                // playback outright. Dropping the frame during that startup
                // race is harmless — subtitles begin one frame later. Checked
                // by name because this Java module has no compile-time Kotlin
                // stdlib dependency; anything else still propagates unless the
                // handler was concurrently retired.
                if (managed.isRetired()
                        || "UninitializedPropertyAccessException"
                                .equals(error.getClass().getSimpleName())) {
                    return;
                }
                throw error;
            }
        }
    }

    static long adjustedPositionUs(long rendererPositionUs, long subtitleOffsetUs) {
        return rendererPositionUs
                - MEDIA3_RENDERER_POSITION_OFFSET_US
                - subtitleOffsetUs;
    }
}
