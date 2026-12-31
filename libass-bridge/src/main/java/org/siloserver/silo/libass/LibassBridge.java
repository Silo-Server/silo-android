package org.siloserver.silo.libass;

import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.NoSampleRenderer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.source.MediaSource;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import io.github.peerless2012.ass.Ass;
import io.github.peerless2012.ass.AssRender;
import io.github.peerless2012.ass.AssTrack;
import io.github.peerless2012.ass.media.AssHandler;
import io.github.peerless2012.ass.media.AssHandlerConfig;
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor;
import io.github.peerless2012.ass.media.parser.AssNoOpSubtitleParser;
import io.github.peerless2012.ass.media.parser.AssSubtitleParser;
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
    /**
     * Recycled per player so native libass state and embedded Matroska font
     * attachments are explicitly released when their player is gone.
     */
    private final HandlerSlot<ManagedHandler> handlerSlot;
    private volatile WeakReference<AssSubtitleView> overlayRef = new WeakReference<>(null);
    private ExoPlayer initializedPlayer;
    private Player.Listener activePlayerListener;
    /** The initialized player's selected ASS/SSA track, which may not have loaded yet, or null. */
    private Format selectedAssFormat;
    /** Colour scale for the overlay, 0.1..1; kept so a later overlay starts dimmed. */
    private float brightness = 1f;
    /** The colour filter for {@link #brightness}; null at full brightness. */
    private Paint brightnessPaint;
    private WeakReference<View> dimmedChild = new WeakReference<>(null);
    private Paint dimmedChildPaint;
    private boolean overlayHidden;

    public LibassBridge(boolean preferOpenGl) {
        renderingSupported = probeNativeRuntime();
        embeddedFontsSupported = renderingSupported && probeMatroskaIntegration();
        if (renderingSupported) {
            AssRenderType renderType = preferOpenGl
                    ? AssRenderType.OVERLAY_OPEN_GL
                    : AssRenderType.OVERLAY_CANVAS;
            handlerSlot = new HandlerSlot<>(
                    () -> new ManagedHandler(renderType),
                    ManagedHandler::retire
            );
        } else {
            handlerSlot = null;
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
        return selectedAssFormat != null && !isUnsupportedEmbeddedAss(selectedAssFormat);
    }

    /** Embedded MKV ASS that Media3 draws as plain text; see {@link #isStyled}. */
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
     * Takes fonts attached to {@code film}, for a script that arrives without
     * its container. For a loader's thread: it waits like {@code isShown}. A
     * font is dropped once that film has been replaced or its player is gone,
     * when it is over the size budget, or when the film's own extractor has
     * already added it.
     */
    public FontReceiver fontReceiver(Film film) {
        ManagedHandler managed = film.managed;
        if (managed == null) return (name, data) -> false;
        return (name, data) -> {
            if (!managed.isShown(film)) return false;
            managed.fontSession.addBundleFontIfCurrent(film.generation, name, data);
            return managed.isShown(film);
        };
    }

    private ManagedHandler currentHandler() {
        return handlerSlot != null ? handlerSlot.current() : null;
    }

    private void detachInitializedPlayer() {
        ExoPlayer player = initializedPlayer;
        initializedPlayer = null;
        if (player != null) {
            player.removeListener(activePlayerListener);
        }
        activePlayerListener = null;
        selectedAssFormat = null;
        retireOverlay();
    }

    /**
     * One mount of a film: the media source made for one {@code setMediaItem}.
     *
     * Track ids repeat from film to film, and a loader goes on for a moment
     * after its film was replaced. So a loader's tracks and fonts belong to the
     * film its media source was made for, whichever film is shown when it asks.
     */
    public static final class Film {
        /** Null without libass: Media3 shows the subtitles as plain text. */
        private final ManagedHandler managed;
        /** Counts up, so the newest mount of one media item has the highest. */
        private final long generation;
        /** The call that mounts the film is running, and the player will announce the film in it. */
        private boolean mounting = true;
        /** Loaded without being shown, as the next film of a playlist is. Stays with Media3's plain text. */
        private boolean preloaded;

        private Film(ManagedHandler managed, long generation) {
            this.managed = managed;
            this.generation = generation;
        }
    }

    /**
     * Makes the media source of a film. Call it from the player's
     * {@code MediaSource.Factory}, once for each source: everything the
     * source's loaders use has to be made for the {@link Film} handed in.
     */
    public MediaSource mount(Function<Film, MediaSource> makeSource) {
        ManagedHandler current = currentHandler();
        if (current == null) return makeSource.apply(new Film(null, 0L));
        Film film = current.newFilm();
        MediaSource source = makeSource.apply(film);
        current.mount(film, source);
        return source;
    }

    /**
     * The parsers for one file of the film: its main file, or one sidecar.
     * Files don't share a factory. A file that is loaded again, as after an
     * error, goes on with the tracks it has.
     */
    public SubtitleParser.Factory newParserFactory(Film film) {
        DefaultSubtitleParserFactory media3Factory = new DefaultSubtitleParserFactory();
        if (film.managed == null) return media3Factory;
        Map<String, AssTrack> fileTracks = new HashMap<>();
        return new SubtitleParser.Factory() {
            @Override
            public boolean supportsFormat(Format format) {
                return media3Factory.supportsFormat(format);
            }

            @Override
            public int getCueReplacementBehavior(Format format) {
                return media3Factory.getCueReplacementBehavior(format);
            }

            @Override
            public SubtitleParser create(Format format) {
                SubtitleParser styled = isStyled(format)
                        ? film.managed.createAssParser(film, fileTracks, format)
                        : null;
                return styled != null ? styled : media3Factory.create(format);
            }
        };
    }

    private boolean isStyled(Format format) {
        // ass-media keeps its tracks by id.
        if (!MimeTypes.TEXT_SSA.equals(format.sampleMimeType) || format.id == null) return false;
        // The ass-media Matroska extractor supplies both timed dialogue packets
        // and font attachments. If its Media3 reflection probe fails, do not
        // hand embedded MKV ASS to its no-op overlay parser or subtitles would
        // disappear. Preserve Media3's plain-text fallback while retaining
        // native libass rendering for independent sidecar ASS files.
        return !isUnsupportedEmbeddedAss(format);
    }

    /**
     * Replaces Media3's Matroska extractor while retaining its position in the
     * extractor list. The replacement captures MKV font attachments and routes
     * ASS packets to the same libass handler as sidecar subtitles.
     */
    public ExtractorsFactory wrapExtractors(
            Film film,
            ExtractorsFactory delegate,
            SubtitleParser.Factory combinedParserFactory
    ) {
        if (!embeddedFontsSupported || film.managed == null) return delegate;
        return new ExtractorsFactory() {
            @Override
            public Extractor[] createExtractors() {
                return replaceMatroska(film, delegate.createExtractors(), combinedParserFactory);
            }

            @Override
            public Extractor[] createExtractors(
                    Uri uri,
                    Map<String, List<String>> responseHeaders
            ) {
                return replaceMatroska(
                        film,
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
                        subtitleOffsetUs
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
        // AssHandler gets the player's events from here instead of listening
        // itself, so that none reaches it while a loader creates a track.
        Player.Listener playerListener = new Player.Listener() {
            @Override
            public void onMediaItemTransition(MediaItem mediaItem, int reason) {
                current.changeFilm(mediaItem, reason);
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                Format selected = findSelectedAssFormat(tracks);
                boolean otherTrack = !Objects.equals(formatId(selected), formatId(selectedAssFormat));
                selectedAssFormat = selected;
                current.nativeObjects.handleEvent(() -> {
                    // AssHandler ignores a newly selected track until its script
                    // has loaded and keeps drawing the previous one, for as long
                    // as the server takes to extract a sidecar. Reporting no
                    // tracks first makes it drop the previous one; it then draws
                    // the new one now, or when the script arrives.
                    if (otherTrack && current.handler.getTrack() != null) {
                        current.handler.onTracksChanged(Tracks.EMPTY);
                    }
                    current.handler.onTracksChanged(tracks);
                    // AssHandler sizes the frame to the surface. Correct it to
                    // Silo's visible-video subtitle box.
                    syncOverlayFrameSizeLater();
                });
            }

            @Override
            public void onSurfaceSizeChanged(int width, int height) {
                current.nativeObjects.handleEvent(
                        () -> current.handler.onSurfaceSizeChanged(width, height)
                );
            }

            @Override
            public void onVideoSizeChanged(VideoSize videoSize) {
                current.nativeObjects.handleEvent(
                        () -> current.handler.onVideoSizeChanged(videoSize)
                );
            }
        };
        activePlayerListener = playerListener;
        current.handler.init(player);
        player.removeListener(current.handler);
        player.addListener(playerListener);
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
        AssSubtitleView overlay = overlayRef.get();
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
        AssSubtitleView overlay = overlayRef.get();
        if (overlay != null) overlay.setVisibility(hidden ? View.INVISIBLE : View.VISIBLE);
    }

    /** Adds one libass overlay beneath Media3's normal text cue layer. */
    public void attachTo(SubtitleView host) {
        ManagedHandler current = currentHandler();
        if (!renderingSupported || current == null || current.isRetired()) return;
        AssSubtitleView overlay = findOverlay(host);
        if (overlay == null) {
            overlay = new AssSubtitleView(host.getContext(), current.handler);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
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
        overlayRef = new WeakReference<>(overlay);
        overlay.setVisibility(overlayHidden ? View.INVISIBLE : View.VISIBLE);
        applyBrightness(overlay);
        fitOverlayAboveHostPadding(host, overlay);
        syncOverlayFrameSizeLater();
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
    public void fitOverlayAboveHostPadding(SubtitleView host) {
        if (!renderingSupported) return;
        AssSubtitleView overlay = findOverlay(host);
        if (overlay != null) fitOverlayAboveHostPadding(host, overlay);
    }

    private static void fitOverlayAboveHostPadding(SubtitleView host, AssSubtitleView overlay) {
        int padding = Math.max(0, host.getPaddingBottom());
        if (overlay.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams params =
                    (ViewGroup.MarginLayoutParams) overlay.getLayoutParams();
            if (params.bottomMargin != -padding) {
                params.bottomMargin = -padding;
                overlay.setLayoutParams(params);
            }
        }
        // The margin keeps the overlay's laid-out height independent of the
        // padding, so its current bounds are the ones being scaled. Before
        // the first layout they are empty; the overlay's layout listener
        // fits it again once they exist.
        float scale = 1f;
        int height = overlay.getHeight();
        if (padding > 0 && height > 0) {
            int available = host.getHeight() - padding - overlay.getTop();
            scale = Math.max(0f, Math.min(1f, available / (float) height));
        }
        overlay.setPivotX(overlay.getWidth() / 2f);
        overlay.setPivotY(0f);
        if (overlay.getScaleX() != scale) overlay.setScaleX(scale);
        if (overlay.getScaleY() != scale) overlay.setScaleY(scale);
    }

    private static AssSubtitleView findOverlay(SubtitleView host) {
        for (int index = 0; index < host.getChildCount(); index++) {
            View child = host.getChildAt(index);
            if (child instanceof AssSubtitleView) return (AssSubtitleView) child;
        }
        return null;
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
        AssSubtitleView overlay = overlayRef.get();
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
            return false;
        }
        params.width = targetWidth;
        params.height = targetHeight;
        params.leftMargin = targetLeft;
        params.topMargin = targetTop;
        // LEFT, not START: the margins are physical offsets from the video.
        params.gravity = targetGravity;
        overlay.setLayoutParams(params);
        return true;
    }

    /** Restores the overlay to the size of its host. */
    public boolean fillHost() {
        return placeOverlay(0, 0, 0, 0);
    }

    /** Removes the view that still points at the retiring handler. */
    private void retireOverlay() {
        AssSubtitleView overlay = overlayRef.get();
        overlayRef = new WeakReference<>(null);
        if (overlay == null) return;
        ViewGroup parent = overlay.getParent() instanceof ViewGroup
                ? (ViewGroup) overlay.getParent()
                : null;
        if (parent != null) parent.removeView(overlay);
    }

    private static Extractor[] replaceMatroska(
            Film film,
            Extractor[] extractors,
            SubtitleParser.Factory combinedParserFactory
    ) {
        if (!film.managed.isShown(film)) return extractors;
        for (int index = 0; index < extractors.length; index++) {
            Extractor extractor = extractors[index];
            if (extractor instanceof MatroskaExtractor
                    && !(extractor instanceof AssMatroskaExtractor)) {
                // Flags 0 is what the two-argument constructor passed before
                // ass-media 0.5 made them a Kotlin default Java cannot omit.
                extractors[index] = new SafeAssMatroskaExtractor(
                        combinedParserFactory,
                        film.managed.handler,
                        film.managed.fontSession,
                        film.generation,
                        0
                );
            }
        }
        return extractors;
    }

    private void syncOverlayFrameSizeLater() {
        AssSubtitleView overlay = overlayRef.get();
        if (overlay != null) overlay.post(this::syncOverlayFrameSize);
    }

    private void syncOverlayFrameSize() {
        AssSubtitleView overlay = overlayRef.get();
        ManagedHandler current = currentHandler();
        AssRender render = (current == null || current.isRetired())
                ? null
                : current.handler.getRender();
        if (overlay != null && render != null && overlay.getWidth() > 0 && overlay.getHeight() > 0) {
            render.setFrameSize(overlay.getWidth(), overlay.getHeight());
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
        final AssHandler handler;
        final AssNativeObjects nativeObjects = new AssNativeObjects();
        final AssFontSession fontSession;
        /** By media source, for as long as the player keeps it. This and the films are guarded by nativeObjects. */
        private final Map<MediaSource, Film> films = new WeakHashMap<>();
        private long filmsMade;
        private Film shownFilm;
        /** Set by the first track. Films without ASS must not start libass. */
        private boolean libassStarted;

        private ManagedHandler(AssRenderType renderType) {
            this.handler = new AssHandler(renderType, new AssHandlerConfig());
            this.fontSession = new AssFontSession(new AssFontSession.NativeSink() {
                @Override
                public boolean addAfterClearing(BooleanSupplier add) {
                    return nativeObjects.afterFreeing(add);
                }

                @Override
                public void addFont(String name, byte[] data) {
                    handler.addFont(name, data);
                }

                @Override
                public void release() {
                    nativeObjects.handleEvent(() -> nativeObjects.endFilm(handler::release));
                }
            });
        }

        Film newFilm() {
            synchronized (nativeObjects) {
                return new Film(this, ++filmsMade);
            }
        }

        /** Runs inside the player's {@code setMediaItem}, which announces the film before it returns. */
        void mount(Film film, MediaSource source) {
            synchronized (nativeObjects) {
                films.put(source, film);
            }
            new Handler(Looper.myLooper()).post(() -> {
                synchronized (nativeObjects) {
                    film.preloaded = film.mounting;
                    film.mounting = false;
                    nativeObjects.notifyAll();
                }
            });
        }

        /**
         * Whether the film is the one the player shows. A loader can be faster
         * than the player's announcement, so this waits for it.
         */
        boolean isShown(Film film) {
            synchronized (nativeObjects) {
                try {
                    while (film.mounting && !isRetired()) nativeObjects.wait();
                } catch (InterruptedException loadCanceled) {
                    Thread.currentThread().interrupt();
                }
                return film == shownFilm && !film.preloaded && !isRetired();
            }
        }

        /**
         * Does for ASS what ass-media's AssSubtitleParserFactory does, which
         * keeps the track it creates to itself. Returns null if the film is not
         * the one shown.
         */
        SubtitleParser createAssParser(Film film, Map<String, AssTrack> fileTracks, Format format) {
            if (!isShown(film)) return null;
            AssTrack track = nativeObjects.create(() -> isShown(film), () -> {
                AssTrack loadedBefore = fileTracks.get(format.id);
                if (loadedBefore != null && !loadedBefore.getReleased()) return loadedBefore;
                libassStarted = true;
                try {
                    AssTrack created = handler.createTrack(format);
                    nativeObjects.own(format.id, created, created::release);
                    fileTracks.put(format.id, created);
                    return created;
                } finally {
                    // Created with a film's first track and shared by the others.
                    AssRender render = handler.getRender();
                    if (render != null) nativeObjects.own(AssRender.class, render, render::release);
                }
            });
            if (track == null) return null;
            return MimeTypes.VIDEO_MATROSKA.equals(format.containerMimeType)
                    ? new AssNoOpSubtitleParser()
                    : new SidecarParser(handler, track);
        }

        /**
         * Ends the film shown, unless the player only repeats it. Its late
         * fonts and tracks are refused from here on. The rest waits for a track
         * that is being created.
         */
        void changeFilm(MediaItem mediaItem, int reason) {
            // One step: a loader that finds its film shown must also find the
            // old fonts waiting to be cleared, or its own go with them.
            synchronized (nativeObjects) {
                Film next = newestFilmOf(mediaItem);
                if (next != null && next == shownFilm) return;
                shownFilm = next;
                if (next != null) next.mounting = false;
                nativeObjects.notifyAll();
                boolean clearFonts = fontSession.onFilmChanged(next != null ? next.generation : 0L);
                handler.setVideoSize(0, 0);
                nativeObjects.handleEvent(() -> {
                    nativeObjects.endFilm(() -> {
                        if (clearFonts && libassStarted) handler.getAss().clearFont();
                    });
                    // AssHandler forgets the video size here. If this had to
                    // wait, the next film's extractor may have set its own.
                    Size nextVideoSize = handler.getVideoSize();
                    handler.onMediaItemTransition(mediaItem, reason);
                    handler.setVideoSize(nextVideoSize.getWidth(), nextVideoSize.getHeight());
                });
            }
        }

        /** Silo mounts the same item again to apply a subtitle offset. */
        private Film newestFilmOf(MediaItem mediaItem) {
            Film newest = null;
            for (Map.Entry<MediaSource, Film> mounted : films.entrySet()) {
                Film film = mounted.getValue();
                if (mounted.getKey().getMediaItem().equals(mediaItem)
                        && (newest == null || film.generation > newest.generation)) {
                    newest = film;
                }
            }
            return newest;
        }

        boolean isRetired() {
            return fontSession.isRetired();
        }

        void retire() {
            // In changeFilm's lock order.
            synchronized (nativeObjects) {
                fontSession.retire();
                nativeObjects.notifyAll();
            }
        }
    }

    /** Takes a whole file. One that is loaded again replaces its lines instead of doubling them. */
    private static final class SidecarParser extends AssSubtitleParser {
        SidecarParser(AssHandler handler, AssTrack track) {
            super(handler, track, false);
        }

        @Override
        public void onParse(byte[] data, int offset, int length) {
            // One step for a drawing, and for two loaders of the file.
            Lock library = getAssHandler().getAss().getLock();
            library.lock();
            try {
                getTrack().clearEvent();
                getTrack().readBuffer(data, offset, length);
            } finally {
                library.unlock();
            }
        }
    }

    private static final class SiloLibassRenderer extends NoSampleRenderer {
        private final ManagedHandler managed;
        private final LongSupplier subtitleOffsetUs;

        private SiloLibassRenderer(ManagedHandler managed, LongSupplier subtitleOffsetUs) {
            this.managed = managed;
            this.subtitleOffsetUs = subtitleOffsetUs;
        }

        @Override
        public String getName() {
            return "SiloLibassRenderer";
        }

        @Override
        public void render(long positionUs, long elapsedRealtimeUs) {
            if (managed == null || managed.isRetired()) return;
            // Positive Silo offset means "show later", so render libass at an
            // earlier media time. Ordinary Media3 cues receive the same offset
            // by shifting their start timestamps in OffsetSubtitleParserFactory.
            try {
                managed.handler.setVideoTime(
                        adjustedPositionUs(positionUs, subtitleOffsetUs.getAsLong())
                );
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
