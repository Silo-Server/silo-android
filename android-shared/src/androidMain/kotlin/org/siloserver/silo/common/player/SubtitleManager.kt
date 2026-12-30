package org.siloserver.silo.common.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.text.LanguageFeatureSpan
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.siloserver.silo.common.R
import org.siloserver.silo.common.player.subtitle.ClockedCueTrack
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset
import org.siloserver.silo.model.settings.SubtitleBrightness
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import org.siloserver.silo.playback.downloadedSubtitleArtifactTrackId
import org.siloserver.silo.playback.subtitleLabelIndicatesHearingImpaired
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Manages subtitle track configuration for the ExoPlayer instance.
 *
 * External subtitles come from the server as URLs that need authentication.
 * This manager builds subtitle configurations and applies track selection.
 */
enum class AndroidSubtitlePresentation {
    Phone,
    Television,
}

@UnstableApi
class SubtitleManager(
    private val libassBridge: LibassBridge? = null,
    private val presentation: AndroidSubtitlePresentation =
        AndroidSubtitlePresentation.Television,
    private val subtitleOffsetHolder: SubtitleOffsetHolder = SubtitleOffsetHolder(),
) {

    private val videoRectSyncs = WeakHashMap<PlayerView, SubtitleVideoRectSync>()
    /** Test-only execution observer; null in production. */
    internal var postLayoutReconciliationObserver: (() -> Unit)? = null

    var letterbox: LetterboxInsets = LetterboxInsets.NONE
        set(value) {
            if (field == value) return
            field = value
            videoRectSyncs.values.forEach { it.letterbox = value }
        }

    var titleSafeFraction: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            videoRectSyncs.values.forEach { it.titleSafeFraction = value }
        }

    /**
     * The appearance last handed to [applyAppearance], kept so the cue
     * forwarding can remap BITMAP cues — Media3's `SubtitlePainter` positions
     * and sizes those from the cue's own fields alone, so `setStyle` /
     * `setFixedTextSize` / `setBottomPaddingFraction` never reach them.
     */
    private var appearance: SubtitleAppearance = SubtitleAppearance.DEFAULT
        set(value) {
            if (field == value) return
            field = value
            videoRectSyncs.values.forEach { it.appearance = value }
        }

    /**
     * Subtitle brightness in percent ([SubtitleBrightness.MIN]..100) last
     * handed to [applyAppearance]. Text cues take it through the caption
     * style; the sync adjusts bitmap cues separately.
     */
    private var brightness = CueBrightness()
        set(value) {
            if (field == value) return
            field = value
            videoRectSyncs.values.forEach { it.brightness = value }
        }

    /** The text styles [applyAppearance] built; the cue forwarding picks one per cue group. */
    private var captionStyles: SubtitleCaptionStyles? = null
        set(value) {
            field = value
            videoRectSyncs.values.forEach { it.captionStyles = value }
        }

    /**
     * Drawn from the player's clock in place of the subtitle the player has
     * selected, whatever kind that is. The player's own choice is untouched
     * and is back on screen once this is null. A burned-in subtitle is part of
     * the picture and stays.
     */
    var coveringTrack: ClockedCueTrack? = null
        set(value) {
            if (field === value) return
            field = value
            libassBridge?.setOverlayHidden(value != null)
            videoRectSyncs.values.forEach { it.coveringTrack = value }
        }

    /** Where the viewer has text. Its preset is drawn from the appearance; this adds the move. */
    var placement: SubtitlePlacement = SubtitlePlacement()
        set(value) {
            if (field == value) return
            field = value
            videoRectSyncs.values.forEach { it.placement = value }
        }

    /**
     * What moved text is drawn in and measured by, for a player view smaller
     * than the screen: it stops at the picture while the black bars in a film
     * are cropped. Null: the player view.
     */
    var movedTextHost: FrameLayout? = null
        set(value) {
            if (field === value) return
            field = value
            videoRectSyncs.values.forEach { it.movedTextHost = value }
        }

    /**
     * Whether text follows the viewer's free position. Off in picture in
     * picture, where it stays at its usual place.
     */
    var freePositionEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            videoRectSyncs.values.forEach { it.freePositionEnabled = value }
        }

    /**
     * Set while the viewer moves the subtitles: shown in their place whenever
     * no line is on screen. [moveLayout] follows the text for as long.
     */
    var moveSample: String? = null
        set(value) {
            if (field == value) return
            field = value
            if (value == null) _moveLayout.value = null
            videoRectSyncs.values.forEach { it.moveSample = value }
        }

    private val _moveLayout = MutableStateFlow<SubtitleMoveLayout?>(null)

    /** Where the text being moved is drawn; null while [moveSample] is. */
    val moveLayout: StateFlow<SubtitleMoveLayout?> = _moveLayout.asStateFlow()

    private val _fixedPlace = MutableStateFlow<FixedSubtitlePlace?>(null)

    /** Why the subtitle on screen can't be moved freely, or null when it can. */
    val fixedPlace: StateFlow<FixedSubtitlePlace?> = _fixedPlace.asStateFlow()

    /** How high [placement] has the text in [playerView], controls aside. */
    fun heightOf(placement: SubtitlePlacement, playerView: PlayerView?): SubtitleHeight =
        playerView?.let(videoRectSyncs::get)?.heightOf(placement) ?: SubtitleHeight(placement.shownHeight(titleSafeFraction))

    /** Shows or hides every cue in [playerView]'s subtitle layers. */
    fun setCuesVisible(playerView: PlayerView, visible: Boolean) {
        val visibility = if (visible) View.VISIBLE else View.INVISIBLE
        playerView.subtitleView?.visibility = visibility
        videoRectSyncs[playerView]?.freeLayer?.visibility = visibility
    }

    /** Drawn from the player's clock beside whatever the first subtitle is; see [placeSecondaryCue]. */
    var secondaryTrack: ClockedCueTrack? = null
        set(value) {
            if (field === value) return
            field = value
            videoRectSyncs.values.forEach { it.secondaryTrack = value }
        }

    /**
     * Builds MediaItem.SubtitleConfiguration entries for external subtitle tracks.
     *
     * @param subtitles The subtitle info list from the playback session
     * @param serverUrl The base server URL for resolving relative subtitle URLs
     * @return List of subtitle configurations to add to the MediaItem
     */
    fun buildSubtitleConfigurations(
        subtitles: List<PlayerSubtitleInfo>,
        serverUrl: String,
    ): List<MediaItem.SubtitleConfiguration> {
        return subtitles.mapNotNull { subtitle ->
            // V3 embedded-bitmap rows intentionally carry a blank URL: they
            // are selection metadata for a track already in the primary
            // media, not a merging sidecar source. Do not key only on
            // `source=embedded`, because legacy/remux routes can still expose
            // a real extracted text artifact from an embedded source.
            if (subtitle.url.isBlank()) {
                return@mapNotNull null
            }
            val absoluteUrl = resolveSubtitleUrl(serverUrl, subtitle.url)
            val mimeType = subtitleMimeType(subtitle.codec, absoluteUrl)
            if (!isMountableSidecarMimeType(mimeType)) {
                return@mapNotNull null
            }

            val builder = MediaItem.SubtitleConfiguration.Builder(Uri.parse(absoluteUrl))
            val stableTrackId = if (subtitle.isDownloadedSubtitleArtifact()) {
                subtitle.downloadId?.let(::downloadedSubtitleArtifactTrackId)
            } else {
                subtitleArtifactTrackId(subtitle.index)
            }
            if (stableTrackId != null) {
                builder.setId(stableTrackId)
            }
            builder
                .setMimeType(mimeType)
                .setLanguage(subtitle.language)
                // Preserve the catalog label when a server-side artifact has a
                // generic runtime label. The mounted label also carries SDH/CC
                // semantics used by exact identity reconciliation.
                .setLabel(
                    subtitle.catalogLabel
                        ?: subtitle.label
                        ?: subtitle.language
                        ?: "Track ${subtitle.index}",
                )
                .setSelectionFlags(
                    if (subtitle.forced == true) C.SELECTION_FLAG_FORCED else 0
                )
                .build()
        }
    }

    /**
     * Selects or disables subtitles on the player.
     *
     * Widened from `ExoPlayer` to `Player` so callers holding a `MediaController`
     * can invoke it — `currentTracks` and `trackSelectionParameters` are both
     * on `Player` and that's all this method touches.
     *
     * @param player The player instance (ExoPlayer or MediaController)
     * @param subtitleIndex The subtitle track index to select, or -1 to disable subtitles
     */
    fun selectSubtitle(player: Player, subtitleIndex: Int): Boolean {
        if (subtitleIndex < 0) {
            disableSubtitles(player)
            return true
        } else {
            val selection = resolveSubtitleSelection(player.currentTracks, subtitleIndex)
            if (selection == null) {
                Log.w(
                    TAG,
                    "selectSubtitle failed: index=$subtitleIndex not found " +
                        "tracks=${player.currentTracks.describeTextTracks()}",
                )
                return false
            }
            applySubtitleSelection(player, selection)
            return true
        }
    }

    /**
     * Selects a subtitle from the app/server subtitle list. Mobile renders
     * [PlayerSubtitleInfo] rows, while Media3 can expose embedded text tracks
     * before sidecar tracks; selecting by raw ordinal would then choose the
     * wrong language. Prefer metadata matching and fall back to the old flat
     * ordinal for callers whose tracks do not expose labels yet.
     */
    fun selectSubtitle(
        player: Player,
        subtitles: List<PlayerSubtitleInfo>,
        subtitleIndex: Int,
    ): Boolean {
        if (subtitleIndex < 0) {
            disableSubtitles(player)
            return true
        }

        val subtitle = subtitles.getOrNull(subtitleIndex)
        if (subtitle == null) {
            Log.w(TAG, "selectSubtitle failed: app index=$subtitleIndex outside subtitles=${subtitles.size}")
            return false
        }

        val selection = resolveSubtitleSelection(player.currentTracks, subtitle)
        if (selection == null) {
            Log.w(
                TAG,
                "selectSubtitle failed: app index=$subtitleIndex metadata=${subtitle.label ?: subtitle.language} " +
                    "tracks=${player.currentTracks.describeTextTracks()}",
            )
            return false
        }

        applySubtitleSelection(player, selection)
        return true
    }

    /**
     * Selects a track already present in the Media3 snapshot by its complete
     * domain identity. This path never converts the identity back to an app
     * list ordinal, so exact artifact and Format ids survive list reordering.
     */
    fun selectSubtitle(player: Player, identity: SubtitleIdentity): Boolean {
        if (identity == SubtitleIdentity.Off || identity is SubtitleIdentity.ServerBurnIn) {
            disableSubtitles(player)
            return true
        }

        val selection = resolveSubtitleSelection(player.currentTracks, identity)
        if (selection == null) {
            Log.w(
                TAG,
                "selectSubtitle failed: identity=$identity " +
                    "tracks=${player.currentTracks.describeTextTracks()}",
            )
            return false
        }

        applySubtitleSelection(player, selection)
        return true
    }

    /**
     * Resolves the backend track id (Format.id) for the [subtitleIndex]-th
     * subtitle track (`secondary-sid`) without going through Media3's
     * single-text-override selection parameters.
     */
    fun resolveSubtitleTrackId(
        player: Player,
        subtitles: List<PlayerSubtitleInfo>,
        subtitleIndex: Int,
    ): String? {
        val subtitle = subtitles.getOrNull(subtitleIndex) ?: return null
        val selection = resolveSubtitleSelection(player.currentTracks, subtitle) ?: return null
        return selection.mediaTrackGroup.getFormat(selection.trackIndex).id
    }

    /**
     * Applies the user's [SubtitleAppearance] to the [PlayerView]'s subtitle layer.
     *
     * Maps onto Media3 via [CaptionStyleCompat] (colors + edge style + typeface),
     * [androidx.media3.ui.SubtitleView.setFixedTextSize] (the size from
     * [androidSubtitleTextSize]) and
     * [androidx.media3.ui.SubtitleView.setBottomPaddingFraction] (vertical position
     * within the surface).
     *
     * Media3-rendered text uses the user's appearance, and keeps the italics,
     * bold, underline and colours its author gave it ([keepAuthoredTextStyle]).
     * ASS/SSA is rendered by libass and deliberately preserves the script's
     * authored typesetting, animation, positioning, and embedded fonts,
     * matching the Apple player.
     *
     * Bitmap cues (PGS/DVB) take Position and Size only, and not through this
     * view-level API at all — see [remapBitmapCue].
     *
     * [brightness] (percent, 10..100) dims every kind of cue without changing
     * its opacity: the text style's colours, bitmap cues' pixels, and the
     * libass overlay. The caller picks it for the dynamic range on screen.
     */
    fun applyAppearance(
        playerView: PlayerView,
        appearance: SubtitleAppearance,
        brightness: Int = SubtitleBrightness.MAX,
        normalizeHdrPgs: Boolean = false,
    ) {
        val subtitleView = playerView.subtitleView ?: return
        val safeBrightness = brightness.coerceIn(SubtitleBrightness.MIN, SubtitleBrightness.MAX)
        libassBridge?.setBrightness(safeBrightness / 100f)
        libassBridge?.attachTo(subtitleView)
        val safe = appearance.sanitized()
        this.appearance = safe
        // Before the caption styles below: each sync re-forwards the cue on
        // screen when either changes, so a paused PGS cue dims at once.
        this.brightness = CueBrightness(safeBrightness, normalizeHdrPgs)

        val captionStyle = try {
            buildCaptionStyle(safe, safeBrightness)
        } catch (_: NumberFormatException) {
            // Defense-in-depth: fall back to default white-on-transparent.
            CaptionStyleCompat(
                Color.WHITE,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_NONE,
                Color.BLACK,
                Typeface.SANS_SERIF,
            )
        }

        // Off, SubtitleView strips every span. The cue forwarding keeps only
        // the ones [keepAuthoredTextStyle] allows, so the rest never get here.
        subtitleView.setApplyEmbeddedStyles(true)
        subtitleView.setApplyEmbeddedFontSizes(false)
        subtitleView.setStyle(captionStyle)
        // After setStyle: assigning re-forwards the cue on screen, which picks
        // the Arabic style when that cue needs it.
        captionStyles = SubtitleCaptionStyles(
            text = captionStyle,
            arabic = ArabicSubtitleTypeface.forFamily(subtitleView.context, safe.fontFamily)
                ?.let { captionStyle.withTypeface(it) },
        )
        applySubtitleTextSize(playerView, presentation, safe.fontSize)
        // The picture-relative fraction, which is the answer whenever the canvas
        // is the picture and the starting point before there is any geometry to
        // measure. The sync overwrites it from the placed canvas — the
        // screen-anchored Bottom preset depends on how far that canvas extends
        // past the picture, which only the sync knows.
        subtitleView.setBottomPaddingFraction(bottomPaddingFor(safe.position))
        syncSubtitleVideoBounds(playerView)
    }

    /** See [liftTextCues]. */
    private var coveredTopPx = 0
        set(value) {
            field = value
            videoRectSyncs.values.forEach { it.coveredTopPx = value }
        }

    /** See [liftTextCues]. */
    private var controlsReach = ControlsReach()
        set(value) {
            field = value
            videoRectSyncs.values.forEach { it.controlsReach = value }
        }

    /**
     * Pads the cue canvas's bottom by [liftPx] so Media3's text cues sit above
     * on-screen controls; 0 removes the lift. The libass overlay is scaled
     * evenly to fit above the padding instead, so the whole ASS script stays
     * readable and in proportion rather than having its bottom dialogue
     * clipped away while the controls show. [rightPx] is what a menu docked on
     * the right covers. [topPx] is what controls at the top cover of the
     * canvas: the second subtitle keeps clear of it.
     *
     * Moved text can be beside the picture, so it keeps clear of what the
     * controls cover of the player: [windowTopPx] and [windowBottomPx] are how
     * far they reach into the window from its top and bottom.
     */
    fun liftTextCues(
        subtitleView: SubtitleView,
        liftPx: Int,
        rightPx: Int = subtitleView.paddingRight,
        topPx: Int = 0,
        windowTopPx: Int = 0,
        windowBottomPx: Int = 0,
    ) {
        val reach = ControlsReach(windowTopPx, windowBottomPx)
        if (subtitleView.paddingBottom != liftPx || subtitleView.paddingRight != rightPx || coveredTopPx != topPx || controlsReach != reach) {
            coveredTopPx = topPx
            controlsReach = reach
            subtitleView.setPadding(subtitleView.paddingLeft, subtitleView.paddingTop, rightPx, liftPx)
            videoRectSyncs.values.forEach { it.onCanvasPadded(subtitleView) }
        }
        libassBridge?.fitOverlayAboveHostPadding(subtitleView)
    }

    /**
     * Recomputes the subtitle layer's displayed-video bounds. Callers invoke
     * this after PlayerView/player/resize-mode changes; the installed sync also
     * reacts to later layout and video-size callbacks.
     */
    fun syncSubtitleVideoBounds(playerView: PlayerView) {
        playerView.subtitleView?.let { libassBridge?.attachTo(it) }
        val existing = videoRectSyncs[playerView]
        val sync = if (existing?.isDisposed == true || existing == null) {
            SubtitleVideoRectSync(
                playerView = playerView,
                presentation = presentation,
                libassBridge = libassBridge,
                subtitleOffset = subtitleOffsetHolder,
                onPostLayoutReconciled = { postLayoutReconciliationObserver?.invoke() },
                onMoveLayout = { _moveLayout.value = it },
                onFixedPlace = { _fixedPlace.value = it },
            ).also {
                it.letterbox = letterbox
                it.titleSafeFraction = titleSafeFraction
                it.appearance = appearance
                it.brightness = brightness
                it.captionStyles = captionStyles
                it.coveringTrack = coveringTrack
                it.secondaryTrack = secondaryTrack
                it.coveredTopPx = coveredTopPx
                it.controlsReach = controlsReach
                it.movedTextHost = movedTextHost
                it.placement = placement
                it.freePositionEnabled = freePositionEnabled
                it.moveSample = moveSample
                videoRectSyncs[playerView] = it
            }
        } else {
            existing
        }
        sync.updateAndReconcileAfterLayout()
    }

    private fun buildCaptionStyle(appearance: SubtitleAppearance): CaptionStyleCompat =
        buildCaptionStyle(appearance, SubtitleBrightness.MAX)

    /**
     * [brightness] scales the RGB of the text, box and edge colours and leaves
     * their alpha alone, so dimming never makes a subtitle more transparent.
     */
    private fun buildCaptionStyle(appearance: SubtitleAppearance, brightness: Int): CaptionStyleCompat {
        val foregroundAlpha = appearance.textOpacity.coerceIn(1, 100) * 255 / 100
        val foreground = scaleSubtitleColorBrightness(parseHexColor(appearance.fontColor, foregroundAlpha), brightness)
        val backgroundAlpha = if (appearance.backgroundStyle == SubtitleBackgroundStylePreset.Box) {
            (appearance.backgroundOpacity.coerceIn(0, 100) * 255 / 100)
        } else {
            0
        }
        val background = scaleSubtitleColorBrightness(parseHexColor(appearance.backgroundColor, backgroundAlpha), brightness)
        val edgeType = when {
            appearance.backgroundStyle == SubtitleBackgroundStylePreset.Shadow ->
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
            appearance.backgroundStyle == SubtitleBackgroundStylePreset.Outline ->
                CaptionStyleCompat.EDGE_TYPE_OUTLINE
            appearance.textOutline -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            else -> CaptionStyleCompat.EDGE_TYPE_NONE
        }
        val edgeColor = scaleSubtitleColorBrightness(parseHexColor(appearance.textOutlineColor), brightness)
        val typeface = typefaceFor(appearance.fontFamily)
        // Box renders through windowColor: Media3's SubtitlePainter draws the
        // window as one block behind the whole cue with INNER_PADDING_RATIO
        // (12.5% of the text size) of horizontal breathing room, whereas
        // backgroundColor is a per-line BackgroundColorSpan that hugs the
        // glyphs (QA 2026-07-08: "SRT subtitles with box should have more
        // floor instead.
        return CaptionStyleCompat(
            foreground,
            Color.TRANSPARENT,
            background,
            edgeType,
            edgeColor,
            typeface,
        )
    }

    private fun typefaceFor(family: String): Typeface {
        return when (family) {
            SubtitleAppearance.SANS_SERIF -> Typeface.SANS_SERIF
            SubtitleAppearance.SERIF -> Typeface.SERIF
            SubtitleAppearance.MONOSPACE -> Typeface.MONOSPACE
            else -> Typeface.create(family, Typeface.NORMAL)
        }
    }

    private fun CaptionStyleCompat.withTypeface(typeface: Typeface) =
        CaptionStyleCompat(foregroundColor, backgroundColor, windowColor, edgeType, edgeColor, typeface)

    private fun bottomPaddingFor(position: SubtitlePositionPreset): Float =
        subtitleBottomPaddingFraction(position, titleSafeFraction)

    private fun parseHexColor(hex: String, alpha: Int = 255): Int {
        val cleaned = if (hex.startsWith("#")) hex.drop(1) else hex
        val rgb = cleaned.toLong(16).toInt()
        return ((alpha and 0xFF) shl 24) or (rgb and 0x00FFFFFF)
    }

    internal fun subtitleMimeType(codec: String?, url: String): String =
        mimeTypeFromUrl(url) ?: codecToMimeType(codec)

    private fun mimeTypeFromUrl(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".vtt") || path.endsWith(".webvtt") -> MimeTypes.TEXT_VTT
            path.endsWith(".ass") || path.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            path.endsWith(".sup") -> MimeTypes.APPLICATION_PGS
            path.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            path.endsWith(".ttml") -> MimeTypes.APPLICATION_TTML
            else -> null
        }
    }

    private fun codecToMimeType(codec: String?): String {
        return when (codec?.lowercase()) {
            "srt", "subrip" -> MimeTypes.APPLICATION_SUBRIP
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "ttml" -> MimeTypes.APPLICATION_TTML
            "pgs", "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS
            "dvd_subtitle", "dvdsub", "vobsub" -> MimeTypes.APPLICATION_VOBSUB
            "dvb_subtitle", "dvbsub" -> MimeTypes.APPLICATION_DVBSUBS
            else -> MimeTypes.APPLICATION_SUBRIP // default to SRT
        }
    }

    /**
     * Sidecar formats Media3 can parse for us. Bitmap families are included:
     * the server raw-serves an embedded PGS track as `.sup`, and Media3's
     * DefaultSubtitleParserFactory decodes PGS, VobSub and DVB. Mounting those
     * is what lets a bitmap subtitle render client-side instead of forcing the
     * server to burn it into the picture, which costs a full transcode.
     */
    private fun isMountableSidecarMimeType(mimeType: String): Boolean =
        when (mimeType) {
            MimeTypes.TEXT_VTT,
            MimeTypes.TEXT_SSA,
            MimeTypes.APPLICATION_SUBRIP,
            MimeTypes.APPLICATION_TTML,
            MimeTypes.APPLICATION_PGS,
            MimeTypes.APPLICATION_VOBSUB,
            MimeTypes.APPLICATION_DVBSUBS,
            -> true
            else -> false
        }

    private fun disableSubtitles(player: Player) {
        // Disable all text tracks
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }

    private fun applySubtitleSelection(
        player: Player,
        selection: SubtitleSelection,
    ) {
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(
                TrackSelectionOverride(
                    selection.mediaTrackGroup,
                    selection.trackIndex,
                )
            )
            .build()
    }

}

internal data class SubtitleVideoRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

internal fun displayedSubtitleVideoRect(
    viewWidth: Int,
    viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    videoPixelWidthHeightRatio: Float = 1f,
    resizeMode: Int,
): SubtitleVideoRect {
    val full = SubtitleVideoRect(
        left = 0,
        top = 0,
        width = viewWidth.coerceAtLeast(0),
        height = viewHeight.coerceAtLeast(0),
    )
    if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) {
        return full
    }

    val pixelRatio = videoPixelWidthHeightRatio
        .takeIf { it.isFinite() && it > 0f }
        ?: 1f
    val aspect = (videoWidth.toFloat() * pixelRatio) / videoHeight.toFloat()
    val (targetWidth, targetHeight) = when (resizeMode) {
        AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH -> {
            val width = viewWidth
            width to (width / aspect).roundToInt()
        }
        AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT -> {
            val height = viewHeight
            (height * aspect).roundToInt() to height
        }
        AspectRatioFrameLayout.RESIZE_MODE_FIT -> {
            val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
            if (viewAspect > aspect) {
                val height = viewHeight
                (height * aspect).roundToInt() to height
            } else {
                val width = viewWidth
                width to (width / aspect).roundToInt()
            }
        }
        // Zoom intentionally crops outside the view, and Fill intentionally
        // distorts to the view. In both cases the visible video occupies the
        // full PlayerView bounds, so the subtitle layer should too.
        else -> return full
    }

    val safeWidth = targetWidth.coerceAtLeast(1).coerceAtMost(viewWidth)
    val safeHeight = targetHeight.coerceAtLeast(1).coerceAtMost(viewHeight)
    return SubtitleVideoRect(
        left = ((viewWidth - safeWidth) / 2f).roundToInt(),
        top = ((viewHeight - safeHeight) / 2f).roundToInt(),
        width = safeWidth,
        height = safeHeight,
    )
}

/**
 * Picks the rect the subtitle layer is laid out in.
 *
 * The one thing that governs this is a coordinate space. `SubtitleView` is a
 * child of `exo_content_frame` — NOT of the PlayerView — so whatever comes back
 * here is applied as margins inside the CONTENT FRAME.
 * [displayedSubtitleContentFrameRect] already speaks that space: it intersects
 * the frame with the view and returns the result relative to the frame's own
 * origin, which is both the visible-region clamp and the right anchor.
 *
 * [displayedVideoRect] does not speak it — it is measured from the PlayerView's
 * top-left. It survives only as the fallback for having no content frame at
 * all, where there is nothing better to say.
 *
 * This used to prefer [displayedVideoRect] for ZOOM and FILL whenever the
 * frame's visible size did not equal the view's, meaning to say "the zoomed
 * video covers the whole view, so the captions should too". The intent was
 * right and the arithmetic was in the wrong space: that mismatch happens
 * exactly when the frame is OFFSET inside the view (a resize mode changed and
 * the frame has not been laid out again yet), and applying a view-space rect at
 * frame-relative margins then shifts the captions by the offset — 127px off
 * centre on a 3120px display, for one layout pass, which is what "the
 * subtitles aren't centred" was. Anchoring to the frame is correct in that
 * moment too: the captions track whatever the video is actually rendered at
 * right now, mid-transition included.
 */
internal fun selectSubtitleCanvasRect(
    contentFrameRect: SubtitleVideoRect?,
    displayedVideoRect: SubtitleVideoRect,
): SubtitleVideoRect = contentFrameRect ?: displayedVideoRect

internal fun displayedSubtitleContentFrameRect(
    viewWidth: Int,
    viewHeight: Int,
    frameLeft: Int,
    frameTop: Int,
    frameWidth: Int,
    frameHeight: Int,
): SubtitleVideoRect? {
    if (viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) {
        return null
    }
    val visibleLeft = frameLeft.coerceAtLeast(0)
    val visibleTop = frameTop.coerceAtLeast(0)
    val visibleRight = (frameLeft + frameWidth).coerceAtMost(viewWidth)
    val visibleBottom = (frameTop + frameHeight).coerceAtMost(viewHeight)
    if (visibleRight <= visibleLeft || visibleBottom <= visibleTop) return null
    return SubtitleVideoRect(
        left = visibleLeft - frameLeft,
        top = visibleTop - frameTop,
        width = visibleRight - visibleLeft,
        height = visibleBottom - visibleTop,
    )
}

/**
 * Neutralizes the WebVTT default full-width cue size so the Box subtitle
 * background hugs the text (media3 SubtitlePainter expands the window rect to
 * the full cue-region width when size is set). NEEDS ON-DEVICE VERIFICATION
 * across SRT-as-VTT, native SRT, positioned WebVTT, and PGS.
 *
 * WebvttCueParser defaults every cue to `size == 1.0` (full width), and the
 * Silo server serves all sidecar text subs (including converted SRT) as .vtt —
 * so nearly every sidecar cue would otherwise trigger a full-width opaque band
 * behind the text under the Box style. Only the full-width default is stripped:
 *
 *  - Bitmap cues (PGS/DVBSUB) render their own pixels — never touched.
 *  - Text cues with an intentional narrower size (0 < size < 1, size != 1) use
 *    size for real positioning and are left alone.
 *  - Text cues already at `DIMEN_UNSET` (native in-container SubRip) are
 *    unchanged — they already produce the intended snug box.
 *
 * Stripping the full-width default is harmless for non-Box styles: the window
 * color is transparent there, and text still lays out across the full region.
 */
internal fun neutralizeFullWidthCueSize(cue: Cue): Cue {
    if (cue.bitmap != null || cue.text == null) return cue
    // 1.0 is WebvttCueParser's full-width default (the band trigger). Any other
    // value — including DIMEN_UNSET — is either an intentional narrower region
    // or an already-snug cue, so leave the layout untouched.
    if (cue.size == 1f) {
        return cue.buildUpon().setSize(Cue.DIMEN_UNSET).build()
    }
    return cue
}

/**
 * Where the TOP edge of a Top-preset caption sits, as a fraction of the caption
 * canvas.
 *
 * Top is anchored from the top rather than expressed as a bottom padding: a
 * bottom padding places the BOTTOM of the text block, so a two-line cue starts
 * lower than a one-line cue and neither lands where "top" means. The canvas is
 * already inset by the title-safe fraction on television, so 0.01 of it is
 * about 6% down the picture — the tvOS client's ~70px on 1080.
 */
internal const val SUBTITLE_TOP_LINE_FRACTION = 0.01f

/**
 * The smallest gap the bottom-anchored presets may leave below the caption, as
 * a fraction of the canvas. Mirrors [SUBTITLE_TOP_LINE_FRACTION] at the other
 * edge: enough that the text never touches the picture edge.
 */
internal const val MIN_SUBTITLE_BOTTOM_PADDING = 0.01f

/**
 * Where the Bottom preset puts the caption, as a fraction of the PLAYER VIEW's
 * height above the player view's bottom edge — the screen, not the picture.
 *
 * Bottom is the only screen-anchored preset, matching the Apple client: tvOS
 * enables libass `use_margins` for it so regular events render across the full
 * overlay frame at `primaryMarginV` 60 on a 1080 frame, and its own comment
 * says the preset "can sit in the letterbox bar below the picture when the
 * overlay extends past the video rect". Lower Third and Top stay anchored to
 * the picture, where the author's framing is what matters.
 *
 * 6% of 1080 is 65px, the tvOS ~60px reference, and on 16:9 content — where the
 * picture fills the screen — it is exactly where the old picture-anchored 6%
 * already landed. The two only diverge when the content letterboxes.
 */
internal const val SUBTITLE_BOTTOM_SCREEN_FRACTION = 0.06f

/**
 * Re-places a text cue that carries the parser's DEFAULT vertical placement, so
 * the user's Position preset decides where it lands.
 *
 * Bottom and Lower Third are applied as `SubtitleView.setBottomPaddingFraction`,
 * and Media3 1.11.0's `SubtitlePainter.setupTextLayout` only consults that
 * fraction when `cue.line == DIMEN_UNSET` — any explicit line wins outright.
 * Every cue from a streamed SRT/VTT sidecar carries WebVTT's default "auto"
 * placement, which the parser materializes as `line = -1` with
 * `LINE_TYPE_NUMBER` ("one line up from the bottom"), so all three presets were
 * drawn in the same place. Clearing the line hands those two back to the
 * padding; Top instead gets an explicit top-anchored line
 * ([SUBTITLE_TOP_LINE_FRACTION]).
 *
 * SubRip inside the video file has no line at all, so it follows the padding
 * by itself and only Top re-places it.
 *
 * Only those two defaults are re-placed. An authored placement — a fraction
 * line, any other line number — is the author positioning the caption around
 * the picture and is left alone, as are bitmap cues (see [remapBitmapCue]) and
 * ASS, which libass renders and never reaches this path.
 */
@UnstableApi
internal fun remapDefaultTextCuePlacement(
    cue: Cue,
    position: SubtitlePositionPreset,
): Cue {
    if (cue.bitmap != null || cue.text == null) return cue
    val hasNoLine = cue.line == Cue.DIMEN_UNSET
    if (!hasNoLine && (cue.lineType != Cue.LINE_TYPE_NUMBER || cue.line != -1f)) return cue
    // The parser emits the default with no meaningful line anchor; a cue that
    // anchors its line elsewhere is expressing a real placement.
    if (cue.lineAnchor != Cue.TYPE_UNSET && cue.lineAnchor != Cue.ANCHOR_TYPE_START) return cue
    if (position == SubtitlePositionPreset.Top) {
        return cue.buildUpon()
            .setLine(SUBTITLE_TOP_LINE_FRACTION, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .build()
    }
    return if (hasNoLine) cue else cue.buildUpon().setLine(Cue.DIMEN_UNSET, Cue.TYPE_UNSET).build()
}

@UnstableApi
internal fun remapDefaultTextCuePlacements(
    cueGroup: CueGroup,
    position: SubtitlePositionPreset,
): CueGroup {
    if (cueGroup.cues.isEmpty()) return cueGroup
    var changed = false
    val mapped = cueGroup.cues.map { original ->
        val next = remapDefaultTextCuePlacement(original, position)
        if (next !== original) changed = true
        next
    }
    return if (changed) CueGroup(mapped, cueGroup.presentationTimeUs) else cueGroup
}

/**
 * Draws text cues that are on screen at the same time one above the other
 * instead of on top of each other.
 *
 * Media3 1.11.0's `SubtitlePainter` places each cue on its own: every cue
 * without a line lands on the same bottom spot, and nothing moves one cue out
 * of another's way. Two captions shown at once (a name card and the dialogue
 * beside it, or two speakers) were drawn over each other. Media3's WebVTT
 * parser numbers the cues it parses together `-1, -2, …` to stack them, but
 * neither stream path gives it the chance: embedded SubRip arrives one cue per
 * sample with no line, and
 * [org.siloserver.silo.common.player.subtitle.StreamingWebvttExtractor] parses
 * each block alone, so every cue gets the default `line = -1`.
 *
 * Cues that carry default placement and otherwise lay out the same way are
 * joined into one cue, so the painter lays them out as one block. Default
 * placement means no line, or a line in Media3's own `-1, -2, …` run with the
 * default anchor. CEA-608 rows (the bottom row is -2) and an author's
 * `line:-3` next to a default cue are real placements and stay where they
 * are. The block keeps the default placement, so
 * [remapDefaultTextCuePlacement] still applies the Position preset to it.
 *
 * A caption that stays on screen keeps its line, the way a browser keeps a
 * WebVTT cue box it has already placed: a new caption takes the line a
 * finished one left, bottom first, and otherwise goes on top. A name card
 * shown across two back-to-back lines of dialogue therefore stays above them
 * instead of trading places with each new line. A caption left alone drops to
 * the bottom like any single caption and keeps that line when the next one
 * arrives, so a gap between two lines of dialogue moves the card once rather
 * than down and back up at every gap. Captions that appear together are
 * ordered as the WebVTT rules order them, earliest at the bottom.
 *
 * Authored placements, bitmap cues, vertical text and empty cues are left
 * alone. A repeat of a caption already in the block is dropped: drawn in the
 * same place it was invisible, and stacked it would show twice.
 *
 * Keep one stacker per player view: [stack] remembers the order it last drew.
 */
@UnstableApi
internal class SimultaneousTextCueStacker {
    /** The bottom-up order each block was last drawn in, by [stackLayoutKey]. */
    private var lastOrders: Map<Cue, List<Cue>> = emptyMap()

    fun stack(cueGroup: CueGroup): CueGroup {
        val blocks = cueGroup.cues.withIndex()
            .filter { (_, cue) -> hasDefaultStackPlacement(cue) }
            .groupBy { (_, cue) -> stackLayoutKey(cue) }
        val orders = HashMap<Cue, List<Cue>>(blocks.size)
        val stackedAt = HashMap<Int, Cue>()
        val joinedAway = HashSet<Int>()
        for ((key, block) in blocks) {
            val cues = block.map { it.value }
            if (!hasMedia3LineNumbering(cues)) continue
            val order = bottomUpOrder(cues, lastOrders[key].orEmpty())
            orders[key] = order
            if (cues.size < 2) continue
            val first = block.minOf { it.index }
            stackedAt[first] = joinBottomUp(order, cues)
            block.forEach { if (it.index != first) joinedAway += it.index }
        }
        lastOrders = orders
        if (stackedAt.isEmpty()) return cueGroup
        val stacked = cueGroup.cues.mapIndexedNotNull { i, cue ->
            if (i in joinedAway) null else stackedAt[i] ?: cue
        }
        return CueGroup(stacked, cueGroup.presentationTimeUs)
    }
}

/**
 * The bottom-up order for one block's [current] cues, one per caption text.
 * Captions already showing keep their places in [last]; new ones fill the
 * places of finished ones, bottom first, then go on top. A caption is matched
 * by its text: within a block only text and line differ, and Media3 renumbers
 * the lines of the cues it stacks as earlier ones end. New captions keep their
 * own order: Media3 numbers the cues it stacks -1 (earliest), -2, …; otherwise
 * the group's order is start time, as MergingCuesResolver builds it.
 */
@UnstableApi
private fun bottomUpOrder(current: List<Cue>, last: List<Cue>): List<Cue> {
    fun List<Cue>.withTextOf(cue: Cue) = firstOrNull { TextUtils.equals(it.text, cue.text) }
    val captions = current.distinctBy { it.text.toString() }
    val arriving = captions.filter { last.withTextOf(it) == null }.sortedBy(::stackRank).iterator()
    val order = ArrayList<Cue>(captions.size)
    for (shown in last) {
        val still = captions.withTextOf(shown)
        when {
            still != null -> order += still
            arriving.hasNext() -> order += arriving.next()
        }
    }
    arriving.forEach { order += it }
    return order
}

/**
 * One cue showing [bottomUp] as lines of a block, the first at the bottom. The
 * block sits where the lowest of [block]'s cues asked to.
 */
@UnstableApi
private fun joinBottomUp(bottomUp: List<Cue>, block: List<Cue>): Cue {
    val joined = SpannableStringBuilder()
    bottomUp.asReversed().forEachIndexed { i, cue ->
        if (i > 0) joined.append('\n')
        joined.append(cue.text)
    }
    val builder = bottomUp.first().buildUpon().setText(joined)
    if (block.none { it.line == Cue.DIMEN_UNSET }) {
        builder.setLine(block.maxOf { it.line }, Cue.LINE_TYPE_NUMBER)
    }
    return builder.build()
}

/**
 * Whether [cue] may join a block: text that draws something, with no line or a
 * negative whole line number and the default anchor. Empty text draws nothing
 * on its own, so joining it would only add a blank line.
 */
@UnstableApi
private fun hasDefaultStackPlacement(cue: Cue): Boolean {
    if (cue.bitmap != null || cue.text.isNullOrBlank()) return false
    if (cue.verticalType != Cue.TYPE_UNSET) return false
    if (cue.line == Cue.DIMEN_UNSET) return true
    return cue.lineType == Cue.LINE_TYPE_NUMBER &&
        cue.line < 0f &&
        cue.line == floor(cue.line) &&
        (cue.lineAnchor == Cue.TYPE_UNSET || cue.lineAnchor == Cue.ANCHOR_TYPE_START)
}

/**
 * Whether the numbered lines in [block] are exactly Media3's stacking run
 * `-1, -2, …, -n`, which `WebvttSubtitle` gives cues it parsed without a line.
 * Unplaced cues count as part of it. CEA-608 rows never use -1, and an
 * author's `line:-3` beside a default cue leaves a gap, so both are left alone.
 */
@UnstableApi
private fun hasMedia3LineNumbering(block: List<Cue>): Boolean {
    val lines = block.mapNotNullTo(HashSet()) { cue -> cue.line.takeIf { it != Cue.DIMEN_UNSET } }
    return (1..lines.size).all { -it.toFloat() in lines }
}

/** Everything about a cue's layout except its text and its line. */
@UnstableApi
private fun stackLayoutKey(cue: Cue): Cue = cue.buildUpon()
    .setText("")
    .setLine(Cue.DIMEN_UNSET, Cue.TYPE_UNSET)
    .setLineAnchor(Cue.TYPE_UNSET)
    .build()

/** 1 for the bottom line, 2 for the one above it, and so on. */
@UnstableApi
private fun stackRank(cue: Cue): Float = if (cue.line == Cue.DIMEN_UNSET) 1f else -cue.line

/**
 * Vertical placement of the caption block, expressed the way Media3 wants it:
 * the fraction of the subtitle surface left free BELOW the caption.
 *
 * Shared by the text path ([androidx.media3.ui.SubtitleView.setBottomPaddingFraction])
 * and the bitmap path ([remapBitmapCue]) so both presets land in the same place.
 *
 * The bases are the broadcast/Apple references measured from the frame edge:
 * Bottom sits just inside the picture (SMPTE ST 2046-1 title-safe is 90% of the
 * frame, and the tvOS client places captions ~60px above the bottom on 1080),
 * Lower Third about a fifth up. Bottom's frame-relative answer holds while the
 * canvas IS the picture; once the canvas extends into the letterbox bar,
 * [subtitleBottomPaddingFractionForCanvas] restates it against the screen.
 * Top does not belong here at all — it is
 * top-anchored per [SUBTITLE_TOP_LINE_FRACTION] — and its value is inert: the
 * only text cues that read this fraction are the ones the Top branch of
 * [remapDefaultTextCuePlacement] has given an explicit line instead.
 */
internal fun subtitleBottomPaddingFraction(
    position: SubtitlePositionPreset,
    titleSafeFraction: Float,
): Float {
    // PHYSICAL fractions of the frame height, measured from the frame edge —
    // the same on every presentation. Bottom ~6% (tvOS client: ~60px on
    // 1080; SMPTE ST 2046-1 title-safe is 5%), Lower Third ~18%.
    val base = when (position) {
        SubtitlePositionPreset.Bottom -> SUBTITLE_BOTTOM_SCREEN_FRACTION
        SubtitlePositionPreset.LowerThird -> 0.18f
        SubtitlePositionPreset.Top -> 0.74f
    }
    // The title-safe inset moves the subtitle surface in by f on both
    // edges, leaving a height of (1 - 2f). Preserve the physical preset by
    // solving f + p(1 - 2f) = base for the padding p inside the canvas. On
    // the phone f is 0 and the base applies raw; on television (f = 0.05)
    // Bottom becomes ~1% of the canvas, which lands the text ~6% up the frame.
    val remainingScale = 1f - 2f * titleSafeFraction
    if (remainingScale <= 0f) return base
    return ((base - titleSafeFraction) / remainingScale).coerceAtLeast(MIN_SUBTITLE_BOTTOM_PADDING)
}

/**
 * The caption canvas for [position], given the picture-anchored canvas the
 * letterbox and title-safe insets produce.
 *
 * Everything here is in the SubtitleView's parent space (the content frame),
 * which is the one space the rect sync works in — the canvas stays a single
 * rect written as margins on the same parent, and only its bottom edge moves.
 *
 * Bottom extends that bottom edge down to the PLAYER VIEW's bottom, so the
 * caption drops into the letterbox bar when the picture does not reach the
 * screen edge. This covers both ways a bar can appear: an
 * `AspectRatioFrameLayout` frame shorter than the view (2.39:1 in a 16:9
 * PlayerView) and encoded bars inside a 16:9 frame, because
 * [insetByLetterbox]'s bottom inset is simply discarded by the extension.
 * The rect is never taken PAST the player view, so the canvas still lives
 * inside the PlayerView's own bounds and only the content frame has to stop
 * clipping it.
 *
 * Lower Third and Top are returned untouched: they are anchored to the picture
 * by definition, and Top does not read this edge at all.
 */
internal fun subtitleCanvasRectFor(
    position: SubtitlePositionPreset,
    pictureRect: SubtitleVideoRect,
    playerBottomInParentSpace: Int,
): SubtitleVideoRect {
    if (position != SubtitlePositionPreset.Bottom) return pictureRect
    if (pictureRect.height <= 0) return pictureRect
    val extendedHeight = playerBottomInParentSpace - pictureRect.top
    if (extendedHeight <= pictureRect.height) return pictureRect
    return pictureRect.copy(height = extendedHeight)
}

/**
 * Where the libass overlay goes inside the caption canvas: over [videoRect],
 * the whole displayed video, in [canvasRect]'s own coordinates, or null when
 * the canvas already is the video and the overlay simply fills it.
 *
 * The canvas is laid out for Media3's cues and takes insets they need (TV
 * title safe area, a detected letterbox, the Bottom preset's reach into the
 * bar). libass renders ASS in the script's PlayRes space scaled to its frame,
 * with the script's own margins, so it needs the video's frame, not the
 * canvas: inheriting the title-safe inset cut off signs authored near the
 * frame edges. Both rects are in the content frame's space.
 *
 * A side the canvas pads (the phone's docked player menu pads the right)
 * bounds the overlay. Fit the script proportionally in the remaining width
 * and center it on the video, even when the canvas extends into a bar.
 */
internal fun libassOverlayRectInCanvas(
    videoRect: SubtitleVideoRect,
    canvasRect: SubtitleVideoRect,
    canvasPaddingLeft: Int = 0,
    canvasPaddingRight: Int = 0,
): SubtitleVideoRect? {
    if (videoRect == canvasRect || videoRect.width <= 0 || videoRect.height <= 0) return null
    var left = videoRect.left - canvasRect.left
    var right = left + videoRect.width
    if (canvasPaddingLeft > 0) left = maxOf(left, canvasPaddingLeft)
    if (canvasPaddingRight > 0) right = minOf(right, canvasRect.width - canvasPaddingRight)
    val width = (right - left).coerceAtLeast(1)
    val height = (videoRect.height * (width.toDouble() / videoRect.width)).roundToInt().coerceAtLeast(1)
    return SubtitleVideoRect(
        left = left,
        top = videoRect.top - canvasRect.top + (videoRect.height - height) / 2,
        width = width,
        height = height,
    )
}

/** True when this overlay rect, in the canvas's coordinates, reaches outside the canvas. */
private fun SubtitleVideoRect.overflows(canvasWidth: Int, canvasHeight: Int): Boolean =
    left < 0 || top < 0 || left + width > canvasWidth || top + height > canvasHeight

/**
 * The bottom padding fraction for a canvas that may extend past the picture.
 *
 * Media3 reads the fraction against the SubtitleView's own height, so the
 * screen-anchored Bottom preset has to be converted into the canvas' space:
 * put the caption's bottom edge [SUBTITLE_BOTTOM_SCREEN_FRACTION] of the player
 * height above the player's bottom, whatever the canvas happens to span. Stated
 * against the canvas bottom's real position rather than assuming the extension
 * succeeded, so a canvas that reaches past the player view (zoom overhang) or
 * falls short of it (degenerate geometry) still lands the text in the same
 * place on screen.
 *
 * Lower Third and Top keep the picture-relative
 * [subtitleBottomPaddingFraction], which is what "anchored to the picture"
 * means once the canvas is the picture.
 */
internal fun subtitleBottomPaddingFractionForCanvas(
    position: SubtitlePositionPreset,
    titleSafeFraction: Float,
    canvasHeight: Int,
    canvasBottomInPlayerSpace: Int,
    playerHeight: Int,
): Float {
    if (
        position != SubtitlePositionPreset.Bottom ||
        canvasHeight <= 0 ||
        playerHeight <= 0
    ) {
        return subtitleBottomPaddingFraction(position, titleSafeFraction)
    }
    val targetBottom = playerHeight * (1f - SUBTITLE_BOTTOM_SCREEN_FRACTION)
    return ((canvasBottomInPlayerSpace - targetBottom) / canvasHeight)
        .coerceIn(MIN_SUBTITLE_BOTTOM_PADDING, 1f)
}

/**
 * Size ladder for bitmap cues, as a multiplier on the AUTHORED cue size.
 *
 * Medium is 1.0 — the disc's own typesetting — and the rest follow the shape of
 * the television text ladder in `AndroidSubtitleTextSizePolicy` without its full
 * reach: a PGS cue is a fixed-resolution image, so every step above 1.0 is
 * upscaling real pixels and the text ladder's 1.8x top end would visibly smear.
 */
internal fun bitmapCueScaleFor(preset: SubtitleFontSizePreset): Float = when (preset) {
    SubtitleFontSizePreset.Small -> 0.85f
    SubtitleFontSizePreset.Medium -> 1f
    SubtitleFontSizePreset.Large -> 1.15f
    SubtitleFontSizePreset.XLarge -> 1.3f
    SubtitleFontSizePreset.XXLarge -> 1.5f
}

/**
 * Applies the user's Position and Size to a BITMAP cue by rewriting the cue's
 * own geometry.
 *
 * Media3 1.11.0's `SubtitlePainter.setupBitmapLayout()` derives the destination
 * rect purely from `position`/`positionAnchor`/`line`/`lineAnchor`/`size`/
 * `bitmapHeight` — the caption style, the fixed text size and the bottom-padding
 * fraction are all read only by the text branch. So for PGS/DVB the appearance
 * has to be baked into the cue before `SubtitleView.setCues`, or it has no
 * effect at all.
 *
 * `PgsParser` and `DvbParser` both emit `position` = left fraction with
 * `ANCHOR_TYPE_START`, `line` = top fraction (`LINE_TYPE_FRACTION`) with
 * `ANCHOR_TYPE_START`, `size` = width fraction and `bitmapHeight` = height
 * fraction (verified against the 1.11.0 sources). This preserves whatever
 * anchors the cue carries and re-expresses the same edges through them.
 *
 * Every bitmap cue is re-anchored to the preset, exactly as the text path
 * re-anchors every text cue: the user picked a position and disc subtitles are
 * authored at the bottom regardless.
 *
 * [bottomPaddingFraction] is the SAME fraction the text path writes to
 * `SubtitleView.setBottomPaddingFraction`, so both kinds of cue land on the
 * same line — including the screen-anchored Bottom preset, whose fraction only
 * the sync can work out because it depends on how far the canvas extends past
 * the picture. It defaults to the picture-relative value for callers with no
 * canvas in hand.
 *
 * A cue whose `size`/`bitmapHeight`/`position` are missing or out of range is
 * returned untouched — without a height fraction the painter falls back to the
 * bitmap's own aspect against the parent width, which is not knowable here.
 * Text cues are never touched, and neither is ASS (libass renders that itself).
 */
@UnstableApi
internal fun remapBitmapCue(
    cue: Cue,
    appearance: SubtitleAppearance,
    titleSafeFraction: Float,
    bottomPaddingFraction: Float =
        subtitleBottomPaddingFraction(appearance.position, titleSafeFraction),
    brightness: CueBrightness = CueBrightness(),
    dimBitmap: (Bitmap, CueBrightness) -> Bitmap = ::applyBitmapBrightness,
): Cue {
    val source = cue.bitmap ?: return cue
    // Geometry and brightness are independent: a cue whose fractions are
    // unusable still dims.
    val placed = remapBitmapCueGeometry(cue, appearance, bottomPaddingFraction)
    if (brightness.percent == SubtitleBrightness.MAX && !brightness.normalizeHdrPgs) return placed
    val bitmap = dimBitmap(source, brightness)
    return if (bitmap === source) placed else placed.buildUpon().setBitmap(bitmap).build()
}

@UnstableApi
private fun remapBitmapCueGeometry(
    cue: Cue,
    appearance: SubtitleAppearance,
    bottomPaddingFraction: Float,
): Cue {
    val width = cue.size.takeIf(::isUsableCueFraction) ?: return cue
    val height = cue.bitmapHeight.takeIf(::isUsableCueFraction) ?: return cue
    val position = cue.position.takeIf { it.isFinite() && it >= 0f && it <= 1f } ?: return cue

    val left = when (cue.positionAnchor) {
        Cue.ANCHOR_TYPE_END -> position - width
        Cue.ANCHOR_TYPE_MIDDLE -> position - width / 2f
        // START, and TYPE_UNSET which the painter treats as START.
        else -> position
    }

    // Never let a scaled-up cue outgrow the surface it is drawn on.
    val requested = bitmapCueScaleFor(appearance.fontSize)
    val scale = requested.coerceAtMost(minOf(1f / width, 1f / height))
    val scaledWidth = (width * scale).coerceIn(0f, 1f)
    val scaledHeight = (height * scale).coerceIn(0f, 1f)

    // Scale about the cue's own horizontal centre, then clamp on screen. The
    // authored horizontal placement is preserved; only the preset moves it
    // vertically.
    val centerX = left + width / 2f
    val scaledLeft = (centerX - scaledWidth / 2f)
        .coerceIn(0f, (1f - scaledWidth).coerceAtLeast(0f))
    // Top is anchored from the top for the same reason the text path is: a
    // bottom padding places the bottom of a block whose height varies.
    val unclampedTop = if (appearance.position == SubtitlePositionPreset.Top) {
        SUBTITLE_TOP_LINE_FRACTION
    } else {
        1f - bottomPaddingFraction - scaledHeight
    }
    val scaledTop = unclampedTop.coerceIn(0f, (1f - scaledHeight).coerceAtLeast(0f))

    val newPosition = when (cue.positionAnchor) {
        Cue.ANCHOR_TYPE_END -> scaledLeft + scaledWidth
        Cue.ANCHOR_TYPE_MIDDLE -> scaledLeft + scaledWidth / 2f
        else -> scaledLeft
    }
    val newLine = when (cue.lineAnchor) {
        Cue.ANCHOR_TYPE_END -> scaledTop + scaledHeight
        Cue.ANCHOR_TYPE_MIDDLE -> scaledTop + scaledHeight / 2f
        else -> scaledTop
    }

    if (
        newPosition == cue.position &&
        newLine == cue.line &&
        cue.lineType == Cue.LINE_TYPE_FRACTION &&
        scaledWidth == cue.size &&
        scaledHeight == cue.bitmapHeight
    ) {
        // Identical geometry — hand back the same instance so SubtitlePainter
        // keeps its cached layout.
        return cue
    }

    return cue.buildUpon()
        .setPosition(newPosition)
        .setLine(newLine, Cue.LINE_TYPE_FRACTION)
        .setSize(scaledWidth)
        .setBitmapHeight(scaledHeight)
        .build()
}

private fun isUsableCueFraction(value: Float): Boolean =
    value.isFinite() && value > 0f && value <= 1f

/**
 * Multiplies [color]'s red, green and blue by [brightness] percent and keeps
 * its alpha, so a dimmed colour is darker but exactly as opaque.
 */
internal fun scaleSubtitleColorBrightness(color: Int, brightness: Int): Int {
    if (brightness >= SubtitleBrightness.MAX) return color
    val scale = brightness.coerceIn(0, SubtitleBrightness.MAX) / 100f
    fun channel(shift: Int): Int = (((color ushr shift) and 0xFF) * scale).roundToInt().coerceIn(0, 255) shl shift
    return (color and 0xFF000000.toInt()) or channel(16) or channel(8) or channel(0)
}

internal data class CueBrightness(
    val percent: Int = SubtitleBrightness.MAX,
    val normalizeHdrPgs: Boolean = false,
)

/**
 * Some HDR discs encode white letters as mid-gray. Media3 draws their PGS
 * palette directly on the SDR overlay. Only raise neutral captions with an
 * opaque midtone peak. Leave dark art, highlights and colored signs alone.
 * Read in strips to bound temporary storage even for a full-frame cue.
 */
private fun Bitmap.pgsWhiteLevel(): Int {
    // A full-frame graphic can require another 32 MiB on a 4K TV.
    if (width.toLong() * height > 1_048_576) return 255
    val rows = (16_384 / width).coerceIn(1, height)
    val pixels = IntArray(width * rows)
    var peak = 0
    for (y in 0 until height step rows) {
        val count = minOf(rows, height - y)
        getPixels(pixels, 0, width, 0, y, width, count)
        for (i in 0 until width * count) {
            val pixel = pixels[i]
            // Premultiplied antialiasing can round a faint gray edge to white.
            val alpha = Color.alpha(pixel)
            if (alpha < 32) continue
            val r = Color.red(pixel)
            val g = Color.green(pixel)
            val b = Color.blue(pixel)
            val high = maxOf(r, g, b)
            if (high - minOf(r, g, b) > 8) return 255
            if (alpha == 255) {
                if (high >= 220) return 255
                peak = maxOf(peak, high)
            }
        }
    }
    // Bound the gain to 2x even for unusually dark scenes.
    return if (peak >= 128) peak else 255
}

internal fun applyBitmapBrightness(source: Bitmap, brightness: CueBrightness): Bitmap {
    val white = if (brightness.normalizeHdrPgs) source.pgsWhiteLevel() else 255
    val scale = brightness.percent / 100f * (255f / white)
    if (scale == 1f) return source
    val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(scale, scale, scale, 1f) })
    }
    Canvas(out).drawBitmap(source, 0f, 0f, paint)
    return out
}

/**
 * The brightness-adjusted bitmap cues on screen, keyed by the source bitmap's
 * identity and the brightness. Holding them means a re-forward (a layout pass,
 * a position change) reuses the copy instead of redrawing it; [retainOnly]
 * drops the copies of cues that have left the screen.
 */
internal class BitmapCueDimmer(
    private val dim: (Bitmap, CueBrightness) -> Bitmap = ::applyBitmapBrightness,
) {
    private class Entry(val source: Bitmap, val brightness: CueBrightness, val dimmed: Bitmap)

    private val entries = ArrayList<Entry>(2)

    fun dimmed(source: Bitmap, brightness: CueBrightness): Bitmap {
        entries.firstOrNull { it.source === source && it.brightness == brightness }?.let { return it.dimmed }
        entries.removeAll { it.source === source }
        return dim(source, brightness).also { entries += Entry(source, brightness, it) }
    }

    fun retainOnly(cues: List<Cue>) {
        entries.removeAll { entry -> cues.none { it.bitmap === entry.source } }
    }

    fun clear() = entries.clear()

    internal val size: Int get() = entries.size
}

@UnstableApi
internal fun remapBitmapCues(
    cueGroup: CueGroup,
    appearance: SubtitleAppearance,
    titleSafeFraction: Float,
    bottomPaddingFraction: Float =
        subtitleBottomPaddingFraction(appearance.position, titleSafeFraction),
    brightness: CueBrightness = CueBrightness(),
    dimBitmap: (Bitmap, CueBrightness) -> Bitmap = ::applyBitmapBrightness,
): CueGroup {
    if (cueGroup.cues.isEmpty()) return cueGroup
    var changed = false
    val mapped = cueGroup.cues.map { original ->
        val next = remapBitmapCue(original, appearance, titleSafeFraction, bottomPaddingFraction, brightness, dimBitmap)
        if (next !== original) changed = true
        next
    }
    return if (changed) CueGroup(mapped, cueGroup.presentationTimeUs) else cueGroup
}

/**
 * [cue] with the authored text styling Silo draws over the viewer's appearance:
 * bold, italic, underline, strikethrough and text colour, which mark off-screen
 * voices, lyrics and speakers. Language features (ruby, emphasis marks, upright
 * digits) are part of the text and stay too.
 *
 * Everything else the author set gives way to the viewer's settings: font, size,
 * and the background and window colours, which would otherwise replace the
 * chosen background style.
 *
 * An authored colour draws opaque, as on Apple, whatever the viewer's text
 * opacity, and is dimmed by [brightness] like the viewer's own colour. A fully
 * transparent one is how a file leaves the colour unset, so it is dropped. So is
 * one on a lighter authored background, which is not drawn: black text meant for
 * a white box would vanish on the viewer's black one. So is one too close to
 * [viewerBox], the box the viewer's own style draws, if any.
 */
@UnstableApi
internal fun keepAuthoredTextStyle(cue: Cue, brightness: Int, viewerBox: Int?): Cue {
    val text = cue.text ?: return cue
    if (text !is Spanned && !cue.windowColorSet) return cue
    val styled = SpannableString(text.toString())
    if (text is Spanned) {
        for (span in text.getSpans(0, text.length, Any::class.java)) {
            val kept = when (span) {
                is StyleSpan, is UnderlineSpan, is StrikethroughSpan, is LanguageFeatureSpan -> span
                is ForegroundColorSpan -> {
                    if (Color.alpha(span.foregroundColor) == 0) continue
                    val opaque = span.foregroundColor or Color.BLACK
                    if (viewerBox != null && !isReadableOn(opaque, viewerBox)) continue
                    val drawn = scaleSubtitleColorBrightness(opaque, brightness)
                    // The background can change part way through the colour.
                    val end = text.getSpanEnd(span)
                    var from = text.getSpanStart(span)
                    while (from < end) {
                        val to = text.nextSpanTransition(from, end, BackgroundColorSpan::class.java)
                        val background = authoredBackground(cue, text, from, to)
                        if (background == null || Color.luminance(background) <= Color.luminance(opaque)) {
                            styled.setSpan(ForegroundColorSpan(drawn), from, to, text.getSpanFlags(span))
                        }
                        from = to
                    }
                    continue
                }
                else -> continue
            }
            styled.setSpan(kept, text.getSpanStart(span), text.getSpanEnd(span), text.getSpanFlags(span))
        }
    }
    return cue.buildUpon().setText(styled).clearWindowColor().build()
}

/** The colour the author put behind [from] until [to]: the topmost span's, else the window's (CEA-708). */
@UnstableApi
private fun authoredBackground(cue: Cue, text: Spanned, from: Int, to: Int): Int? =
    text.getSpans(from, to, BackgroundColorSpan::class.java)
        .lastOrNull { Color.alpha(it.backgroundColor) != 0 }?.backgroundColor
        ?: cue.windowColor.takeIf { cue.windowColorSet && Color.alpha(it) != 0 }

/** The colour of the box this style draws behind text; null when it draws none. */
private fun SubtitleAppearance.boxColor(): Int? =
    if (backgroundStyle == SubtitleBackgroundStylePreset.Box && backgroundOpacity > 0) {
        Color.BLACK or backgroundColor.removePrefix("#").toInt(16)
    } else {
        null
    }

/** Whether [text] stands out from [box]. Pure blue on black, a common speaker colour, still does (2.4). */
private fun isReadableOn(text: Int, box: Int): Boolean {
    val a = Color.luminance(text) + 0.05f
    val b = Color.luminance(box) + 0.05f
    return maxOf(a, b) / minOf(a, b) >= 2f
}

@UnstableApi
internal fun keepAuthoredTextStyles(cueGroup: CueGroup, brightness: Int, viewerBox: Int?): CueGroup {
    if (cueGroup.cues.isEmpty()) return cueGroup
    var changed = false
    val mapped = cueGroup.cues.map { original ->
        val next = keepAuthoredTextStyle(original, brightness, viewerBox)
        if (next !== original) changed = true
        next
    }
    return if (changed) CueGroup(mapped, cueGroup.presentationTimeUs) else cueGroup
}

@UnstableApi
internal fun neutralizeFullWidthCueSizes(cueGroup: CueGroup): CueGroup {
    if (cueGroup.cues.isEmpty()) return cueGroup
    var changed = false
    val mapped = cueGroup.cues.map { original ->
        val next = neutralizeFullWidthCueSize(original)
        if (next !== original) changed = true
        next
    }
    return if (changed) CueGroup(mapped, cueGroup.presentationTimeUs) else cueGroup
}

/**
 * How many times the sync may re-ask for a layout it has already written to the
 * SubtitleView's params before accepting the answer. Three covers a dropped
 * in-pass `requestLayout()` and the traversal that follows it; beyond that the
 * parent is declining the geometry and retrying would only spin.
 */
private const val MAX_SUBTITLE_RELAYOUT_ATTEMPTS = 3

/** How often the tracks the player doesn't time are read. A cue is at most this late, which nobody sees. */
private const val CUE_CLOCK_MS = 50L

/**
 * The text cue styles for one appearance: [arabic] has the bundled Arabic face
 * ([ArabicSubtitleTypeface]) and draws any cue group with Arabic letters;
 * [text] draws the rest. [arabic] is null when the family has no Arabic face.
 */
@UnstableApi
private class SubtitleCaptionStyles(
    val text: CaptionStyleCompat,
    val arabic: CaptionStyleCompat?,
) {
    fun forCues(cues: List<Cue>): CaptionStyleCompat =
        if (arabic != null && cues.any { ArabicSubtitleTypeface.appliesTo(it.text) }) arabic else text
}

/** How far the controls reach into the window from its top and bottom, in pixels. */
private data class ControlsReach(val top: Int = 0, val bottom: Int = 0)

@UnstableApi
private class SubtitleVideoRectSync(
    playerView: PlayerView,
    private val presentation: AndroidSubtitlePresentation,
    private val libassBridge: LibassBridge?,
    private val subtitleOffset: SubtitleOffsetHolder,
    private val onPostLayoutReconciled: () -> Unit,
    private val onMoveLayout: (SubtitleMoveLayout?) -> Unit,
    private val onFixedPlace: (FixedSubtitlePlace?) -> Unit,
) :
    View.OnLayoutChangeListener,
    View.OnAttachStateChangeListener,
    Player.Listener {

    /** The canvas geometry last written to the SubtitleView's layout params. */
    private data class RequestedCanvas(
        val width: Int,
        val height: Int,
        val leftMargin: Int,
        val topMargin: Int,
        val gravity: Int,
    )

    private data class LayoutSnapshot(
        val resizeMode: Int,
        val playerWidth: Int,
        val playerHeight: Int,
        val frameLeft: Int,
        val frameTop: Int,
        val frameWidth: Int,
        val frameHeight: Int,
    )

    private val playerViewRef = WeakReference(playerView)
    private val contentFrameRef = WeakReference(
        playerView.findViewById<AspectRatioFrameLayout>(
            androidx.media3.ui.R.id.exo_content_frame
        )
    )
    private var observedPlayer: Player? = null
    private var reconciliationGeneration = 0L
    private var pendingVerification: Runnable? = null
    private var appliedPasses = 0
    private var requestedCanvas: RequestedCanvas? = null
    private var relayoutAttempts = 0
    private var pendingLayoutRequest = false
    private var pendingCanvasPlacement = false
    /** The pending placement must lay the canvas out even if its bounds match. */
    private var pendingCanvasPlacementForced = false
    /** Mirrors the content frame's `clipChildren`, which starts out enabled. */
    private var contentFrameClipped = true

    var letterbox: LetterboxInsets = LetterboxInsets.NONE
        set(value) {
            if (field == value) return
            field = value
            update()
        }

    var titleSafeFraction: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            update()
            reforwardLastCues()
        }

    /**
     * Drives [remapBitmapCue] and, through [SubtitlePositionPreset], the canvas
     * itself: Bottom is screen-anchored and spans past the picture, the other
     * two presets stop at it. Changing it re-places the canvas and re-forwards
     * the last cue group, so a Position change lands on the caption currently
     * on screen without waiting for the next cue or for a parent layout pass.
     */
    var appearance: SubtitleAppearance = SubtitleAppearance.DEFAULT
        set(value) {
            if (field == value) return
            val previous = field
            field = value
            if (previous.position != value.position) update()
            reforwardLastCues()
        }

    var brightness = CueBrightness()
        set(value) {
            if (field == value) return
            field = value
            reforwardLastCues()
        }

    private val bitmapDimmer = BitmapCueDimmer()

    /**
     * The bottom padding fraction [applyRect] resolved for the current canvas,
     * shared by the text path (`SubtitleView.setBottomPaddingFraction`) and the
     * bitmap path. Null until the canvas has been placed once; cues arriving
     * before then fall back to the picture-relative fraction.
     */
    private var canvasBottomPaddingFraction: Float? = null
        set(value) {
            if (field == value) return
            field = value
            reforwardLastCues()
        }

    /**
     * The style this sync last applied. [SubtitleManager.applyAppearance] also
     * sets the text style directly, but each call builds new style objects, so
     * the identity check below can't skip a style the view doesn't have.
     */
    private var appliedCaptionStyle: CaptionStyleCompat? = null

    /** Set by [SubtitleManager.applyAppearance]; re-forwards so the cue on screen takes the new face. */
    var captionStyles: SubtitleCaptionStyles? = null
        set(value) {
            if (field === value) return
            field = value
            reforwardLastCues()
        }

    /** The last group received from the player, BEFORE any transformation. */
    private var lastCueGroup: CueGroup? = null

    /** See [SubtitleManager.coveringTrack]. */
    var coveringTrack: ClockedCueTrack? = null
        set(value) {
            if (field === value) return
            field = value
            onCueTracksChanged()
            playerViewRef.get()?.let { onFixedPlace(fixedPlace(it)) }
        }

    /** See [SubtitleManager.secondaryTrack]. */
    var secondaryTrack: ClockedCueTrack? = null
        set(value) {
            if (field === value) return
            field = value
            onCueTracksChanged()
        }

    /** The cues of [coveringTrack] on screen, null while nothing covers the player's own. */
    private var coveringCues: CueGroup? = null

    /** See [SubtitleManager.liftTextCues]. */
    var coveredTopPx = 0

    /** See [SubtitleManager.liftTextCues]. */
    var controlsReach = ControlsReach()

    /** See [SubtitleManager.movedTextHost]. */
    var movedTextHost: FrameLayout? = null
        set(value) {
            if (field === value) return
            field?.removeOnLayoutChangeListener(onHostLayout)
            field = value
            value?.addOnLayoutChangeListener(onHostLayout)
            addFreeLayer()
            reforwardLastCues()
        }

    private val onHostLayout = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) reforwardLastCues()
    }

    private fun freeHost(playerView: PlayerView): FrameLayout = movedTextHost ?: playerView

    /**
     * The layer moved text is drawn in. In its host from the start: Android
     * leaves a view added while the host is being laid out without a size.
     */
    val freeLayer: SubtitleView = SubtitleView(playerView.context).apply {
        id = R.id.free_subtitle_view
        setApplyEmbeddedStyles(true)
        setApplyEmbeddedFontSizes(false)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        playerView.subtitleView?.let { visibility = it.visibility }
    }

    /** See [SubtitleManager.placement]. */
    var placement = SubtitlePlacement()
        set(value) {
            val moved = field.x != value.x || field.y != value.y
            field = value
            if (moved) reforwardLastCues()
        }

    /** See [SubtitleManager.freePositionEnabled]. */
    var freePositionEnabled = true
        set(value) {
            if (field == value) return
            field = value
            reforwardLastCues()
        }

    /** See [SubtitleManager.moveSample]. */
    var moveSample: String? = null
        set(value) {
            if (field == value) return
            field = value
            reforwardLastCues()
        }

    /** The first subtitle's lines on screen that have no place of their own. */
    private var plainCues: List<Cue> = emptyList()

    /** See [selectedSubtitleFormatLine]. */
    private var formatLine: Float? = null
    /** Moved text is drawn, or text about to be moved is measured. */
    private var measuresFreeCues = false
    private var appliedFreeCaptionStyle: CaptionStyleCompat? = null

    /** The cues of [secondaryTrack] on screen. */
    private var secondaryCues: List<Cue> = emptyList()

    private val hasCueTrack: Boolean get() = coveringTrack != null || secondaryTrack != null

    private fun onCueTracksChanged() {
        if (hasCueTrack) {
            subtitleOffset.addListener(onOffsetChanged)
        } else {
            subtitleOffset.removeListener(onOffsetChanged)
        }
        cueClock.run()
    }

    /** Runs by itself while the player plays. Whatever else moves the lines runs it once. */
    private val cueClock = object : Runnable {
        override fun run() {
            val playerView = playerViewRef.get() ?: return
            playerView.removeCallbacks(this)
            if (isDisposed) return
            val player = playerView.player
            val sourceTimeUs = (player?.currentPosition ?: 0L) * 1_000L - subtitleOffset.getOffsetUs()
            val covering = coveringTrack?.cuesAt(sourceTimeUs)
            val secondary = secondaryTrack?.cuesAt(sourceTimeUs).orEmpty()
            if (coveringCues?.cues != covering || secondaryCues != secondary) {
                coveringCues = covering?.let { CueGroup(it, sourceTimeUs) }
                secondaryCues = secondary
                reforwardLastCues()
            }
            if (hasCueTrack && player?.isPlaying == true) playerView.postDelayed(this, CUE_CLOCK_MS)
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) = cueClock.run()

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) = cueClock.run()

    /** The viewer can change the delay while the film is paused. Any thread. */
    private val onOffsetChanged: () -> Unit = { playerViewRef.get()?.post(cueClock) }

    private val onCanvasLayout = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop || (measuresFreeCues && top != oldTop)) {
            placeMeasuredCuesAgain()
        }
    }

    /** Keeps captions that stay on screen on their lines; see [SimultaneousTextCueStacker]. */
    private val cueStacker = SimultaneousTextCueStacker()
    private val secondaryCueStacker = SimultaneousTextCueStacker()

    var isDisposed: Boolean = false
        private set

    private var pendingPreDrawObserver: ViewTreeObserver? = null
    private var pendingPreDrawGeneration = 0L
    private val postLayoutUpdate = ViewTreeObserver.OnPreDrawListener {
        val generation = pendingPreDrawGeneration
        clearPendingPostLayoutUpdate()
        if (!isDisposed && generation == reconciliationGeneration) {
            update()
            val currentPlayerView = playerViewRef.get()
            val appliedSnapshot = currentPlayerView?.let(::currentSnapshot)
            appliedPasses++
            onPostLayoutReconciled()
            if (currentPlayerView != null && appliedSnapshot != null && appliedPasses < 2) {
                postSnapshotVerification(
                    playerView = currentPlayerView,
                    generation = generation,
                    appliedSnapshot = appliedSnapshot,
                )
            }
        }
        true
    }

    init {
        playerView.addOnLayoutChangeListener(this)
        playerView.addOnAttachStateChangeListener(this)
        // PlayerView itself remains full-screen when FIT changes the measured
        // content frame (for example, 4:3 video on a 16:9 TV). Observe that
        // child as well so an early full-screen subtitle measurement cannot
        // survive after the video frame narrows and shift authored ASS cues.
        contentFrameRef.get()?.addOnLayoutChangeListener(this)
        playerView.subtitleView?.addOnLayoutChangeListener(onCanvasLayout)
        addFreeLayer()
    }

    fun update() {
        val playerView = playerViewRef.get() ?: return dispose(null)
        if (playerView.width <= 0 || playerView.height <= 0) return
        val currentPlayer = playerView.player
        if (observedPlayer !== currentPlayer) {
            observedPlayer?.removeListener(this)
            observedPlayer = currentPlayer
            currentPlayer?.addListener(this)
            // PlayerView pulls the raw getCurrentCues() at setPlayer time (before
            // this listener exists), so re-push the neutralized cues once on bind
            // to override that initial full-width write for an already-playing
            // player (e.g. an engine swap mid-cue).
            currentPlayer?.let { forwardNeutralizedCues(playerView, it.currentCues) }
            cueClock.run()
        }
        applyRect(playerView)
        hideCuesUntilVideoIsSized(playerView)
        onFixedPlace(fixedPlace(playerView))
    }

    /**
     * Hides every kind of cue while a selected video has no size yet. Until it
     * has one the canvas fills the player, so a cue would sit alone on the
     * loading screen and move once the picture appears. Alpha, because the TV
     * player owns the canvas's visibility. Audio has no picture to wait for.
     */
    private fun hideCuesUntilVideoIsSized(playerView: PlayerView) {
        val subtitleView = playerView.subtitleView ?: return
        val player = playerView.player
        val awaitingSize = player != null &&
            player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
            (player.videoSize.width <= 0 || player.videoSize.height <= 0)
        subtitleView.alpha = if (awaitingSize) 0f else 1f
        freeLayer.alpha = subtitleView.alpha
    }

    fun updateAndReconcileAfterLayout() {
        update()
        val playerView = playerViewRef.get() ?: return
        if (isDisposed) return
        reconciliationGeneration++
        appliedPasses = 0
        clearPendingVerification(playerView)
        schedulePreDrawFor(reconciliationGeneration)
    }

    private fun schedulePreDrawFor(generation: Long) {
        val playerView = playerViewRef.get() ?: return dispose(null)
        if (isDisposed || generation != reconciliationGeneration) return
        pendingPreDrawObserver?.let { observer ->
            if (observer.isAlive) {
                pendingPreDrawGeneration = generation
                return
            }
            pendingPreDrawObserver = null
        }
        val observer = playerView.viewTreeObserver
        if (!observer.isAlive) return
        pendingPreDrawGeneration = generation
        pendingPreDrawObserver = observer
        observer.addOnPreDrawListener(postLayoutUpdate)
    }

    private fun postSnapshotVerification(
        playerView: PlayerView,
        generation: Long,
        appliedSnapshot: LayoutSnapshot,
    ) {
        lateinit var verification: Runnable
        verification = Runnable {
            if (pendingVerification === verification) {
                pendingVerification = null
            }
            val currentPlayerView = playerViewRef.get()
            if (
                !isDisposed &&
                generation == reconciliationGeneration &&
                appliedPasses < 2 &&
                currentPlayerView != null &&
                currentSnapshot(currentPlayerView) != appliedSnapshot
            ) {
                schedulePreDrawFor(generation)
            }
        }
        pendingVerification = verification
        playerView.post(verification)
    }

    private fun currentSnapshot(playerView: PlayerView): LayoutSnapshot {
        val contentFrame = contentFrameRef.get()
        return LayoutSnapshot(
            resizeMode = playerView.resizeMode,
            playerWidth = playerView.width,
            playerHeight = playerView.height,
            frameLeft = contentFrame?.left ?: 0,
            frameTop = contentFrame?.top ?: 0,
            frameWidth = contentFrame?.width ?: 0,
            frameHeight = contentFrame?.height ?: 0,
        )
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        update()
    }

    override fun onTracksChanged(tracks: Tracks) {
        playerViewRef.get()?.let {
            hideCuesUntilVideoIsSized(it)
            onFixedPlace(fixedPlace(it))
        }
        // Whether the text can be moved depends on the kind of track.
        if (placement.isMoved || moveSample != null) reforwardLastCues()
    }

    /**
     * Both screens re-install this sync via `syncSubtitleVideoBounds` right after
     * `view.player = …`, so this listener is registered after PlayerView's own
     * cue listener and its neutralized `setCues` runs last, winning the frame.
     * See [neutralizeFullWidthCueSize] for why the size is stripped.
     */
    override fun onCues(cueGroup: CueGroup) {
        val playerView = playerViewRef.get() ?: return
        forwardNeutralizedCues(playerView, cueGroup)
    }

    private fun forwardNeutralizedCues(playerView: PlayerView, cueGroup: CueGroup) {
        lastCueGroup = cueGroup
        drawCues(playerView, coveringCues ?: cueGroup)
    }

    private fun drawCues(playerView: PlayerView, cueGroup: CueGroup) {
        val subtitleView = playerView.subtitleView ?: return
        val stacked = cueStacker.stack(
            neutralizeFullWidthCueSizes(keepAuthoredTextStyles(cueGroup, brightness.percent, appearance.boxColor())),
        )
        formatLine = if (coveringCues == null) playerView.player?.currentTracks?.selectedSubtitleFormatLine() else null
        plainCues = stacked.cues.filter { followsFreePosition(it, formatLine) }
        val movable = freePositionEnabled && fixedPlace(playerView) == null
        // Until it is moved, text is drawn as ever, also while the viewer is about to move it.
        val moved = movable && placement.isMoved
        val freeCues = plainCues.takeIf { moved }.orEmpty()
        val primaryCues = remapBitmapCues(
            cueGroup = remapDefaultTextCuePlacements(
                cueGroup = if (freeCues.isEmpty()) {
                    stacked
                } else {
                    CueGroup(stacked.cues - freeCues.toSet(), stacked.presentationTimeUs)
                },
                position = appearance.position,
            ),
            appearance = appearance,
            titleSafeFraction = titleSafeFraction,
            bottomPaddingFraction = canvasBottomPaddingFraction
                ?: subtitleBottomPaddingFraction(appearance.position, titleSafeFraction),
            brightness = brightness,
            dimBitmap = bitmapDimmer::dimmed,
        ).cues
        bitmapDimmer.retainOnly(cueGroup.cues)
        // Beside a first subtitle that isn't drawn here, or whose lines on
        // screen all have a place of their own, the second one keeps its place
        // next to it.
        val primaryIsPlaced = stacked.cues.isNotEmpty() && plainCues.isEmpty()
        val secondaryIsMovable = movable && !primaryIsPlaced && !primaryIsUnseen(playerView)
        val secondaryIsFree = moved && secondaryIsMovable
        drawFreeCues(
            playerView,
            subtitleView,
            primary = plainCues.takeIf { movable && !primaryIsPlaced },
            secondary = if (secondaryIsMovable) stackedSecondaryCues() else emptyList(),
        )
        val cues = if (secondaryIsFree) {
            primaryCues
        } else {
            primaryCues + placedSecondaryCues(playerView, subtitleView, primaryCues)
        }
        logSubtitleCueGeometry(cues)
        // setStyle re-renders the cues on screen, so skip it when the style
        // the group needs is already applied.
        captionStyles?.forCues(cues)?.let { style ->
            if (style !== appliedCaptionStyle) {
                subtitleView.setStyle(style)
                appliedCaptionStyle = style
            }
        }
        subtitleView.setCues(cues)
    }

    /** Text standing in for a line of the first subtitle, where its format would put one. */
    private fun unplacedCue(text: String): Cue = Cue.Builder().setText(text)
        .apply { formatLine?.let { setLine(it, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START) } }
        .build()

    private fun stackedSecondaryCues(): List<Cue> = secondaryCueStacker.stack(CueGroup(secondaryCues, 0L)).cues

    /** Whether the first subtitle is ASS, burned in or off, and so not among the cues. */
    private fun primaryIsUnseen(playerView: PlayerView): Boolean = coveringCues == null &&
        (libassBridge?.isRenderingSelectedTrack == true ||
            playerView.player?.currentTracks?.isTypeSelected(C.TRACK_TYPE_TEXT) != true)

    private fun fixedPlace(playerView: PlayerView): FixedSubtitlePlace? = when {
        coveringTrack != null -> null
        libassBridge?.isRenderingSelectedTrack == true -> FixedSubtitlePlace.Authored
        else -> playerView.player?.currentTracks?.selectedSubtitleFixedPlace()
    }

    /**
     * Draws [primary] (null when nothing on screen can be moved) and [secondary] as one
     * block where the viewer put it. In a layer of its own that covers the
     * whole player: the caption canvas follows the picture and the preset, and
     * pictures, ASS and lines with an authored place still need it to. Text
     * that isn't moved is only measured, for move mode.
     */
    private fun drawFreeCues(playerView: PlayerView, subtitleView: SubtitleView, primary: List<Cue>?, secondary: List<Cue>) {
        val sample = moveSample
        val first = when {
            primary.isNullOrEmpty() && secondary.isEmpty() && sample != null && primary != null ->
                listOf(unplacedCue(sample))
            // As the caption canvas orders them: the earliest is lowest.
            else -> primary.orEmpty().asReversed()
        }
        val host = freeHost(playerView)
        val height = host.height
        val idle = !placement.isMoved && sample == null
        if (idle || (first.isEmpty() && secondary.isEmpty()) || host.width <= 0 || height <= 0) {
            if (measuresFreeCues) freeLayer.setCues(emptyList())
            measuresFreeCues = false
            if (sample != null) onMoveLayout(null)
            return
        }
        val textSizePx = subtitleTextSizePx(playerView, presentation, appearance.fontSize)
        val style = captionStyles?.forCues(first + secondary)
        if (style != null && style !== appliedFreeCaptionStyle) {
            freeLayer.setStyle(style)
            appliedFreeCaptionStyle = style
        }
        freeLayer.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)

        val x = if (placement.isMoved) placement.x ?: 0 else null
        val text = FreeText(playerView, subtitleView, first, secondary, appearance.position)
        val pane = text.pane
        var placedTop = 0f
        val stack = text.layOut(x) { blockHeight, primaryTop ->
            placedTop = placement.y?.let { pane.topAt(it, blockHeight) } ?: text.presetTop(blockHeight, primaryTop)
            pane.clearOfControls(placedTop, blockHeight)
        }
        // A block taller than the player is cut off at its end. The
        // painter would push its lines up instead if they left the canvas, so
        // the canvas reaches as far as they do.
        freeLayer.setPadding(0, 0, 0, height - stack.canvasHeight)
        freeLayer.clipBounds = Rect(pane.safeLeft.roundToInt(), 0, pane.safeRight.roundToInt(), height)
        val drawnByCanvas = !placement.isMoved && (!primary.isNullOrEmpty() || secondary.isNotEmpty())
        freeLayer.setCues(if (drawnByCanvas) emptyList() else stack.cues)
        measuresFreeCues = true
        if (sample != null) {
            val height = text.heightOf(placement)
            onMoveLayout(
                SubtitleMoveLayout(
                    text = stack.bounds,
                    usualPlace = text.layOut(null, text::presetTop).bounds,
                    height = height.value,
                    pane = pane,
                    placedTop = placedTop,
                    canMoveUpAndDown = height.canChange,
                ),
            )
        }
    }

    /**
     * The lines the viewer's position applies to, measured for the player as
     * it is now. Drawing them and naming their height in a menu both go
     * through here, so the two agree. [preset] places them while no height is
     * chosen.
     */
    private inner class FreeText(
        playerView: PlayerView,
        private val subtitleView: SubtitleView,
        private val primary: List<Cue>,
        private val secondary: List<Cue>,
        private val preset: SubtitlePositionPreset,
    ) {
        private val host = freeHost(playerView)
        private val playerHeight = playerView.height
        // Everything is placed in the host, which can reach past the player view.
        private val playerLeft = playerView.locationInWindow().x - host.locationInWindow().x
        private val playerTop = playerView.locationInWindow().y - host.locationInWindow().y
        private val canvasLeft =
            playerLeft + if (subtitleView.width > 0) (contentFrameRef.get()?.left ?: 0) + subtitleView.left else 0
        private val canvasRight = canvasLeft + (subtitleView.width.takeIf { it > 0 } ?: playerView.width)
        private val canvasTop =
            playerTop + if (subtitleView.height > 0) (contentFrameRef.get()?.top ?: 0) + subtitleView.top else 0
        val pane = freePane(host, menuEdge = (canvasRight - subtitleView.paddingRight).takeIf { subtitleView.paddingRight > 0 })
        private val layout = FreeSubtitleLayout(
            host.width,
            host.height,
            subtitleTextSizePx(playerView, presentation, appearance.fontSize),
            captionStyles?.forCues(primary + secondary)?.typeface,
            pane,
            canvasLeft = canvasLeft.toFloat(),
            canvasRight = canvasRight.toFloat(),
            captionHeight = subtitleView.height.takeIf { it > 0 } ?: playerHeight,
        )

        fun layOut(x: Int?, topFor: (stackHeight: Float, primaryTop: Float) -> Float): FreeSubtitleStack =
            layout.layOut(primary, secondary, secondaryBelow = preset == SubtitlePositionPreset.Top, x = x, topFor = topFor)

        /** Where [preset] puts the top of a block whose first subtitle starts at [primaryTop], controls aside. */
        fun presetTop(stackHeight: Float, primaryTop: Float): Float {
            val canvasHeight = subtitleView.height.takeIf { it > 0 } ?: playerHeight
            // MP4 text is drawn from its format's line, whatever the preset.
            primary.firstOrNull()?.takeIf { it.lineType == Cue.LINE_TYPE_FRACTION }?.let {
                return canvasTop + (canvasHeight * it.line - primaryTop).coerceAtMost(canvasHeight - stackHeight)
            }
            return playerTop + presetTop(
                preset, stackHeight, playerHeight.toFloat(), (canvasTop - playerTop).toFloat(), canvasHeight.toFloat(), titleSafeFraction,
            )
        }

        /**
         * The height [placement] has, or a move from it starts from: where [preset] puts the text
         * once its lines are as wide as a move makes them; see [FreeSubtitlePane.heightAt].
         */
        fun heightOf(placement: SubtitlePlacement): SubtitleHeight {
            var fromPreset = 0
            val stack = layOut(placement.x ?: 0) { blockHeight, primaryTop ->
                presetTop(blockHeight, primaryTop).also { fromPreset = pane.heightAt(it, blockHeight) }
            }
            return SubtitleHeight(placement.y ?: fromPreset, canChange = pane.hasTravel(stack.height))
        }
    }

    /** See [SubtitleManager.heightOf]. Measures the lines on screen, or a single one between lines. */
    fun heightOf(placement: SubtitlePlacement): SubtitleHeight? {
        val playerView = playerViewRef.get() ?: return null
        val subtitleView = playerView.subtitleView ?: return null
        if (playerView.width <= 0 || playerView.height <= 0) return null
        val secondary = if (primaryIsUnseen(playerView)) emptyList() else stackedSecondaryCues()
        val primary = if (plainCues.isEmpty() && secondary.isEmpty()) listOf(unplacedCue("X")) else plainCues.asReversed()
        return FreeText(playerView, subtitleView, primary, secondary, placement.position).heightOf(placement)
    }

    /** [menuEdge] is where a menu docked on the right begins. */
    private fun freePane(host: FrameLayout, menuEdge: Int?): FreeSubtitlePane {
        val width = host.width
        val height = host.height
        val cutout = ViewCompat.getRootWindowInsets(host)?.getInsets(WindowInsetsCompat.Type.displayCutout())
        val location = host.locationInWindow()
        val belowHost = host.rootView.height - location.y - height
        val besideHost = host.rootView.width - location.x - width
        fun inset(cut: Int, outside: Int): Float = width * titleSafeFraction + (cut - outside).coerceIn(0, width / 4)
        val pane = FreeSubtitlePane.of(
            width.toFloat(),
            height.toFloat(),
            insetLeft = inset(cutout?.left ?: 0, location.x),
            insetRight = inset(cutout?.right ?: 0, besideHost),
        )
        val coveredTop = controlsReach.top - location.y
        val coveredBottom = controlsReach.bottom - belowHost
        val gap = height * MIN_SUBTITLE_BOTTOM_PADDING
        return pane.copy(
            right = min(pane.right, menuEdge?.coerceIn(width / 2, width)?.toFloat() ?: pane.right),
            controlsTop = if (coveredBottom > 0) (height - coveredBottom - gap).coerceIn(0f, pane.height) else pane.height,
            controlsBottom = if (coveredTop > 0) (coveredTop + gap).coerceIn(0f, pane.height) else 0f,
        )
    }

    private fun View.locationInWindow(): Point = IntArray(2).also(::getLocationInWindow).let { (x, y) -> Point(x, y) }

    private fun addFreeLayer() {
        val playerView = playerViewRef.get()?.takeUnless { isDisposed } ?: return
        removeFreeLayer()
        // In the player view: above the picture and its captions, below everything else.
        freeHost(playerView).let { it.addView(freeLayer, it.indexOfChild(contentFrameRef.get()) + 1) }
    }

    private fun removeFreeLayer() {
        (freeLayer.parent as? ViewGroup)?.removeView(freeLayer)
    }

    private fun placedSecondaryCues(playerView: PlayerView, subtitleView: SubtitleView, primary: List<Cue>): List<Cue> {
        val secondary = stackedSecondaryCues()
        val height = subtitleView.height - subtitleView.paddingTop - subtitleView.paddingBottom
        if (secondary.isEmpty() || subtitleView.width <= 0 || height <= 0) return emptyList()
        val canvas = SubtitleCueCanvas(
            width = subtitleView.width - subtitleView.paddingLeft - subtitleView.paddingRight,
            height = height,
            textSizePx = subtitleTextSizePx(playerView, presentation, appearance.fontSize),
            typeface = captionStyles?.forCues(primary + secondary)?.typeface,
        )
        val primaryUnseen = primaryIsUnseen(playerView)
        return secondary.mapNotNull { cue ->
            placeSecondaryCue(
                cue = cue,
                primary = primary,
                unseenPrimaryScale = if (primaryUnseen) height / (height + subtitleView.paddingBottom).toFloat() else null,
                position = appearance.position,
                bottomPaddingFraction = canvasBottomPaddingFraction
                    ?: subtitleBottomPaddingFraction(appearance.position, titleSafeFraction),
                freeTop = (coveredTopPx - subtitleView.paddingTop).coerceAtLeast(0) / height.toFloat(),
                canvas = canvas,
            )
        }
    }

    fun onCanvasPadded(subtitleView: SubtitleView) {
        if (playerViewRef.get()?.subtitleView === subtitleView) placeMeasuredCuesAgain()
    }

    /**
     * The second subtitle is placed by measuring the first on the canvas, and
     * moved text by measuring all of it, so another canvas size moves them.
     */
    private fun placeMeasuredCuesAgain() {
        if (secondaryCues.isNotEmpty() || measuresFreeCues) reforwardLastCues()
    }

    private fun reforwardLastCues() {
        if (isDisposed) return
        val playerView = playerViewRef.get() ?: return
        drawCues(playerView, coveringCues ?: lastCueGroup ?: CueGroup.EMPTY_TIME_ZERO)
    }

    override fun onLayoutChange(
        v: View,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        oldLeft: Int,
        oldTop: Int,
        oldRight: Int,
        oldBottom: Int,
    ) {
        update()
        if (measuresFreeCues && v === playerViewRef.get()) reforwardLastCues()
    }

    override fun onViewAttachedToWindow(v: View) {
        update()
    }

    override fun onViewDetachedFromWindow(v: View) {
        dispose(v)
    }

    private fun applyRect(playerView: PlayerView) {
        val subtitleView = playerView.subtitleView ?: return
        val resizeMode = playerView.resizeMode
        val gravity = Gravity.TOP or Gravity.START
        val position = appearance.position
        // Phone text follows the player's width and the window, which change on
        // rotation, folding and picture in picture.
        if (presentation == AndroidSubtitlePresentation.Phone) {
            applySubtitleTextSize(playerView, presentation, appearance.fontSize)
        }
        // The SubtitleView's parent is the content frame, so the player view's
        // bottom edge — the anchor the Bottom preset needs — is that many
        // pixels down in the space every rect here is written in.
        val contentFrame = contentFrameRef.get()
        val parentTop = contentFrame?.top ?: 0
        val parentHeight = contentFrame?.height ?: playerView.height
        val playerBottomInParentSpace = playerView.height - parentTop
        if (
            presentation == AndroidSubtitlePresentation.Phone &&
            (
                resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT ||
                    resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FILL
            ) &&
            !letterbox.isDetected &&
            titleSafeFraction <= 0f &&
            // MATCH_PARENT is the content frame, so it can only stand in for the
            // screen-anchored canvas while the frame already reaches the
            // player's bottom. A letterboxed phone frame falls through to the
            // explicit rect, which is what puts Bottom in the bar.
            !(
                position == SubtitlePositionPreset.Bottom &&
                    playerBottomInParentSpace > parentHeight
                )
        ) {
            val overlayMoved = libassBridge?.fillHost() == true
            applyLayoutParams(
                subtitleView = subtitleView,
                width = FrameLayout.LayoutParams.MATCH_PARENT,
                height = FrameLayout.LayoutParams.MATCH_PARENT,
                leftMargin = 0,
                topMargin = 0,
                gravity = gravity,
                childrenChanged = overlayMoved,
            )
            setContentFrameClipping(clipped = true)
            setCanvasClipping(subtitleView, clipped = true)
            applyBottomPadding(
                subtitleView = subtitleView,
                position = position,
                canvasHeight = parentHeight,
                canvasBottomInPlayerSpace = parentTop + parentHeight,
                playerHeight = playerView.height,
            )
            logSubtitleCanvasGeometry(
                playerView = playerView,
                subtitleView = subtitleView,
                appliedLabel = "MATCH_PARENT",
                resizeMode = resizeMode,
                bottomPaddingFraction = canvasBottomPaddingFraction,
                playerBottomInParentSpace = playerBottomInParentSpace,
            )
            return
        }

        val videoSize = playerView.player?.videoSize ?: VideoSize.UNKNOWN
        val displayedVideoRect = displayedSubtitleVideoRect(
            viewWidth = playerView.width,
            viewHeight = playerView.height,
            videoWidth = videoSize.width,
            videoHeight = videoSize.height,
            videoPixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
            resizeMode = resizeMode,
        )
        val videoRect = selectSubtitleCanvasRect(
            contentFrameRect = playerView.contentFrameSubtitleRect(),
            displayedVideoRect = displayedVideoRect,
        )
        val pictureRect = videoRect.insetByLetterbox(letterbox).insetByTitleSafe(titleSafeFraction)
        val rect = subtitleCanvasRectFor(
            position = position,
            pictureRect = pictureRect,
            playerBottomInParentSpace = playerBottomInParentSpace,
        )
        // The ASS overlay covers the whole video, not the canvas; see
        // libassOverlayRectInCanvas. Where that reaches outside the canvas
        // (the title-safe inset), the canvas must not clip it, and neither may
        // the frame, which clips the canvas's drawing to the canvas's bounds.
        val overlayRect = libassBridge
            ?.takeIf(LibassBridge::isRenderingSupported)
            ?.let {
                libassOverlayRectInCanvas(
                    videoRect = videoRect,
                    canvasRect = rect,
                    canvasPaddingLeft = subtitleView.paddingLeft,
                    canvasPaddingRight = subtitleView.paddingRight,
                )
            }
        val overlayOverflows = overlayRect?.overflows(rect.width, rect.height) == true
        // Otherwise only a canvas that actually reaches past the frame needs
        // the frame to stop clipping, and only while it does: extending back
        // over the title-safe bottom inset stays inside the frame and changes
        // nothing. The canvas never leaves the PlayerView, so the frame is the
        // one ancestor in the way.
        setContentFrameClipping(clipped = rect.top + rect.height <= parentHeight && !overlayOverflows)
        setCanvasClipping(subtitleView, clipped = !overlayOverflows)
        val overlayMoved = if (overlayRect == null) {
            libassBridge?.fillHost() == true
        } else {
            // The bridge scales this frame above the TV controls on layout.
            libassBridge.placeOverlay(overlayRect.left, overlayRect.top, overlayRect.width, overlayRect.height)
        }
        applyLayoutParams(
            subtitleView = subtitleView,
            width = rect.width,
            height = rect.height,
            leftMargin = rect.left,
            topMargin = rect.top,
            gravity = gravity,
            // The overlay's new params, written during this layout pass, need
            // the canvas laid out again even when the canvas itself is right.
            childrenChanged = overlayMoved,
        )
        applyBottomPadding(
            subtitleView = subtitleView,
            position = position,
            canvasHeight = rect.height,
            canvasBottomInPlayerSpace = parentTop + rect.top + rect.height,
            playerHeight = playerView.height,
        )
        logSubtitleCanvasGeometry(
            playerView = playerView,
            subtitleView = subtitleView,
            appliedLabel = "${rect.width}x${rect.height}@${rect.left},${rect.top}",
            resizeMode = resizeMode,
            bottomPaddingFraction = canvasBottomPaddingFraction,
            playerBottomInParentSpace = playerBottomInParentSpace,
        )
    }

    /**
     * Writes the resolved bottom padding to both cue paths at once. Media3
     * reads the text one straight off the view; the bitmap one is baked into
     * the cues, so a change has to re-forward whatever is on screen.
     */
    private fun applyBottomPadding(
        subtitleView: SubtitleView,
        position: SubtitlePositionPreset,
        canvasHeight: Int,
        canvasBottomInPlayerSpace: Int,
        playerHeight: Int,
    ) {
        val fraction = subtitleBottomPaddingFractionForCanvas(
            position = position,
            titleSafeFraction = titleSafeFraction,
            canvasHeight = canvasHeight,
            canvasBottomInPlayerSpace = canvasBottomInPlayerSpace,
            playerHeight = playerHeight,
        )
        subtitleView.setBottomPaddingFraction(fraction)
        canvasBottomPaddingFraction = fraction
    }

    /**
     * Lets the ASS overlay draw outside the caption canvas while it covers
     * video the canvas leaves out. Media3's own cue output stays inside the
     * canvas either way, so only the overlay can use it.
     */
    private fun setCanvasClipping(subtitleView: SubtitleView, clipped: Boolean) {
        if (subtitleView.clipChildren != clipped) subtitleView.clipChildren = clipped
        // A padded canvas (the TV lifts cues over its controls with bottom
        // padding) also clips children to the padded area on every side, which
        // would cut the overlay at the title-safe inset again.
        if (subtitleView.clipToPadding != clipped) subtitleView.clipToPadding = clipped
    }

    /**
     * The content frame clips its children, which is exactly right for the
     * video surface and exactly wrong for a caption canvas that is meant to
     * reach into the letterbox bar below the picture. Toggled rather than
     * disabled once, so a preset or aspect change puts the clip back, and
     * restored on [dispose] because the PlayerView outlives this sync.
     */
    private fun setContentFrameClipping(clipped: Boolean) {
        if (clipped == contentFrameClipped) return
        val frame = contentFrameRef.get() ?: return
        contentFrameClipped = clipped
        frame.clipChildren = clipped
        frame.clipToPadding = clipped
        // A parent's clipChildren clips each CHILD'S drawing to that child's own
        // bounds — so with the frame un-clipped, the PlayerView would still cut
        // the frame's overflow (our canvas in the bar) at the picture's edge.
        // Verified on a Shield: captions stopped exactly at the frame bottom
        // until this was released too. The PlayerView's own bounds are never
        // exceeded (the canvas ends at the PlayerView bottom), and its parent
        // keeps clipping to it, so nothing can escape the player surface.
        (frame.parent as? ViewGroup)?.let { host ->
            host.clipChildren = clipped
            host.clipToPadding = clipped
        }
    }

    /**
     * Writes the caption canvas geometry, and keeps writing until the VIEW —
     * not just its params object — has actually adopted it.
     *
     * The invariant this defends: `LayoutParams` are a request, `left/top/
     * width/height` are the answer, and the two can disagree indefinitely.
     * Writing the params and calling `requestLayout()` does not settle it. When
     * the video size arrives and `exo_content_frame` narrows to the letterboxed
     * aspect, the frame measures its children FIRST and dispatches
     * `onLayoutChange` after, so the canvas is measured at the outgoing aspect
     * and the corrected params land a beat too late. Nothing re-measures the
     * frame afterwards — see [requestSubtitleLayout] for why the follow-up
     * request never gets serviced — and a params-only diff sees no change on
     * every later pass and never asks again. Measured on a Shield: a 2.39:1
     * title after a 16:9 measurement left a 1728x972 canvas hanging 361px below
     * an 803px frame, bottom-anchored cues drawn off screen, for the whole
     * session.
     *
     * So: diff the params to decide what to WRITE, and diff the laid-out bounds
     * to decide whether the canvas still needs PLACING — by request first, and
     * by [placeSubtitleCanvas] when the request goes unanswered.
     */
    private fun applyLayoutParams(
        subtitleView: View,
        width: Int,
        height: Int,
        leftMargin: Int,
        topMargin: Int,
        gravity: Int,
        childrenChanged: Boolean = false,
    ) {
        val requested = RequestedCanvas(width, height, leftMargin, topMargin, gravity)
        if (requested != requestedCanvas) {
            requestedCanvas = requested
            relayoutAttempts = 0
        }
        val current = subtitleView.layoutParams as? FrameLayout.LayoutParams
        val params = current ?: FrameLayout.LayoutParams(width, height)
        if (
            current == null ||
            params.width != width ||
            params.height != height ||
            params.leftMargin != leftMargin ||
            params.topMargin != topMargin ||
            params.gravity != gravity
        ) {
            params.width = width
            params.height = height
            params.leftMargin = leftMargin
            params.topMargin = topMargin
            params.gravity = gravity
            subtitleView.layoutParams = params
            relayoutAttempts = 0
            requestSubtitleLayout(subtitleView)
            return
        }
        // Params already say the right thing, which is not the same as the view
        // having been laid out that way. `isLayoutRequested` is deliberately NOT
        // consulted: the stuck state IS a set flag that no ancestor acts on, so
        // reading it as "a layout is coming" is what makes the wedge permanent.
        // The laid-out bounds are the only honest signal.
        if (!childrenChanged && subtitleLayoutMatches(subtitleView, width, height, leftMargin, topMargin)) return
        if (childrenChanged) relayoutAttempts = 0
        requestSubtitleLayout(subtitleView)
        placeSubtitleCanvas(subtitleView, width, height, leftMargin, topMargin, force = childrenChanged)
    }

    /**
     * Asks the framework for a layout, bounded by [MAX_SUBTITLE_RELAYOUT_ATTEMPTS].
     *
     * This is the polite path and it is not sufficient on its own, which is why
     * [placeSubtitleCanvas] follows it. Measured on a Shield: the request does
     * reach `exo_content_frame` (its `isLayoutRequested` flips to true), and the
     * frame is then never laid out again — the PlayerView is hosted in a Compose
     * `AndroidView`, whose holder answers a child's `requestLayout()` by
     * invalidating its own Compose layout node rather than scheduling a View
     * traversal, and with the node's constraints unchanged nothing re-measures
     * the interop subtree. The frame keeps a pending request forever and the
     * canvas keeps the geometry of whichever aspect ratio was measured first.
     *
     * A request issued while the tree is in layout, or while the parent has its
     * own pending one, is posted instead: `View.requestLayout` is dropped
     * outright by `ViewRootImpl` in the first case and stops walking up in the
     * second.
     */
    private fun requestSubtitleLayout(subtitleView: View) {
        val parent = subtitleView.parent as? View
        if (subtitleView.isInLayout || parent?.isLayoutRequested == true) {
            if (pendingLayoutRequest) return
            pendingLayoutRequest = true
            subtitleView.post {
                pendingLayoutRequest = false
                if (!isDisposed && subtitleView.isAttachedToWindow) {
                    issueLayoutRequest(subtitleView)
                }
            }
            return
        }
        issueLayoutRequest(subtitleView)
    }

    private fun issueLayoutRequest(subtitleView: View) {
        if (relayoutAttempts >= MAX_SUBTITLE_RELAYOUT_ATTEMPTS) return
        relayoutAttempts++
        subtitleView.requestLayout()
    }

    /**
     * Measures and lays the caption canvas out directly, at the geometry this
     * sync just computed.
     *
     * Doing a child's layout by hand is unusual and deliberate: the whole point
     * of this class is that the subtitle canvas's bounds are ours to decide —
     * they are derived from the content frame, not negotiated with it — and the
     * hosting arrangement (see [requestSubtitleLayout]) provides no reliable way
     * to have the parent do it. The measurement is EXACTLY the requested size,
     * the same spec `FrameLayout` would produce from these params, so this is
     * the layout the parent would have run, run at the only moment anyone is
     * willing to run it. `SubtitleView.onLayout` still positions its own
     * children from here, so the ASS overlay keeps matching.
     *
     * Only reached when the bounds already disagree, so it cannot fight a
     * parent that is doing its job, or with [force] when the ASS overlay's
     * params changed under a canvas that is already right, so the canvas has
     * to lay that child out again. Deferred out of an in-progress layout pass,
     * where measuring another subtree is not safe.
     */
    private fun placeSubtitleCanvas(
        subtitleView: View,
        width: Int,
        height: Int,
        leftMargin: Int,
        topMargin: Int,
        force: Boolean = false,
    ) {
        if (subtitleView.isInLayout) {
            pendingCanvasPlacementForced = pendingCanvasPlacementForced || force
            if (pendingCanvasPlacement) return
            pendingCanvasPlacement = true
            subtitleView.post {
                pendingCanvasPlacement = false
                val forced = pendingCanvasPlacementForced
                pendingCanvasPlacementForced = false
                if (
                    !isDisposed &&
                    subtitleView.isAttachedToWindow &&
                    (forced || !subtitleLayoutMatches(subtitleView, width, height, leftMargin, topMargin))
                ) {
                    measureAndLayoutSubtitleCanvas(
                        subtitleView,
                        width,
                        height,
                        leftMargin,
                        topMargin,
                    )
                }
            }
            return
        }
        measureAndLayoutSubtitleCanvas(subtitleView, width, height, leftMargin, topMargin)
    }

    private fun measureAndLayoutSubtitleCanvas(
        subtitleView: View,
        width: Int,
        height: Int,
        leftMargin: Int,
        topMargin: Int,
    ) {
        val parent = subtitleView.parent as? View
        val resolvedWidth = if (width == FrameLayout.LayoutParams.MATCH_PARENT) {
            parent?.width ?: return
        } else {
            width
        }
        val resolvedHeight = if (height == FrameLayout.LayoutParams.MATCH_PARENT) {
            parent?.height ?: return
        } else {
            height
        }
        if (resolvedWidth <= 0 || resolvedHeight <= 0) return
        subtitleView.measure(
            View.MeasureSpec.makeMeasureSpec(resolvedWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(resolvedHeight, View.MeasureSpec.EXACTLY),
        )
        subtitleView.layout(
            leftMargin,
            topMargin,
            leftMargin + resolvedWidth,
            topMargin + resolvedHeight,
        )
    }

    /**
     * Whether the view's laid-out bounds already are the requested canvas.
     *
     * A child with exact params is measured EXACTLY, and the sync always lays
     * out TOP|START, so the margins are the expected origin inside the content
     * frame. A view that has never been laid out counts as matching: its first
     * layout is already on the way.
     */
    private fun subtitleLayoutMatches(
        subtitleView: View,
        width: Int,
        height: Int,
        leftMargin: Int,
        topMargin: Int,
    ): Boolean {
        if (subtitleView.width <= 0 && subtitleView.height <= 0) return true
        val parent = subtitleView.parent as? View
        val expectedWidth = if (width == FrameLayout.LayoutParams.MATCH_PARENT) {
            parent?.width ?: return true
        } else {
            width
        }
        val expectedHeight = if (height == FrameLayout.LayoutParams.MATCH_PARENT) {
            parent?.height ?: return true
        } else {
            height
        }
        return subtitleView.width == expectedWidth &&
            subtitleView.height == expectedHeight &&
            subtitleView.left == leftMargin &&
            subtitleView.top == topMargin
    }

    private fun dispose(view: View?) {
        if (isDisposed) return
        val playerView = (view as? PlayerView) ?: playerViewRef.get()
        setContentFrameClipping(clipped = true)
        playerView?.subtitleView?.alpha = 1f
        isDisposed = true
        removeFreeLayer()
        movedTextHost?.removeOnLayoutChangeListener(onHostLayout)
        reconciliationGeneration++
        clearPendingPostLayoutUpdate()
        clearPendingVerification(playerView)
        observedPlayer?.removeListener(this)
        observedPlayer = null
        // Cues hold decoded bitmaps; do not outlive the view they were for.
        lastCueGroup = null
        playerView?.removeCallbacks(cueClock)
        subtitleOffset.removeListener(onOffsetChanged)
        bitmapDimmer.clear()
        playerView?.removeOnLayoutChangeListener(this)
        playerView?.removeOnAttachStateChangeListener(this)
        contentFrameRef.get()?.removeOnLayoutChangeListener(this)
        playerView?.subtitleView?.removeOnLayoutChangeListener(onCanvasLayout)
    }

    private fun clearPendingPostLayoutUpdate() {
        pendingPreDrawObserver?.let { observer ->
            if (observer.isAlive) {
                observer.removeOnPreDrawListener(postLayoutUpdate)
            }
        }
        pendingPreDrawObserver = null
    }

    private fun clearPendingVerification(playerView: PlayerView?) {
        pendingVerification?.let { verification ->
            playerView?.removeCallbacks(verification)
        }
        pendingVerification = null
    }
}

@UnstableApi
private fun PlayerView.contentFrameSubtitleRect(): SubtitleVideoRect? {
    val frame = findViewById<AspectRatioFrameLayout>(
        androidx.media3.ui.R.id.exo_content_frame
    ) ?: return null
    return displayedSubtitleContentFrameRect(
        viewWidth = width,
        viewHeight = height,
        frameLeft = frame.left,
        frameTop = frame.top,
        frameWidth = frame.width,
        frameHeight = frame.height,
    )
}

internal fun resolveSubtitleUrl(serverUrl: String, url: String): String =
    resolvePlaybackStreamUrl(serverUrl, url)

internal data class SubtitleSelection(
    val mediaTrackGroup: TrackGroup,
    val trackIndex: Int,
)

internal fun resolveSubtitleSelection(
    tracks: Tracks,
    subtitleIndex: Int,
): SubtitleSelection? {
    var flatIndex = 0
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_TEXT) continue
        for (trackIndex in 0 until group.length) {
            if (flatIndex == subtitleIndex) {
                return SubtitleSelection(group.mediaTrackGroup, trackIndex)
            }
            flatIndex++
        }
    }
    return null
}

internal fun resolveSubtitleSelection(
    tracks: Tracks,
    subtitle: PlayerSubtitleInfo,
): SubtitleSelection? {
    val candidates = textTrackCandidates(tracks)
    val mounted = candidates.map(TextTrackCandidate::track)
    val match = resolveMountedSubtitle(subtitle, mounted) ?: return null
    return candidates.firstOrNull { it.track.index == match.track.index }?.selection
}

internal fun resolveSubtitleSelection(
    tracks: Tracks,
    identity: SubtitleIdentity,
): SubtitleSelection? {
    val candidates = textTrackCandidates(tracks)
    val match = resolveMountedSubtitle(identity, candidates.map(TextTrackCandidate::track)) ?: return null
    return candidates.firstOrNull { it.track.index == match.track.index }?.selection
}

/** Whether the exact resolved subtitle is selected in this published snapshot. */
fun isSubtitleSelected(tracks: Tracks, identity: SubtitleIdentity): Boolean {
    val selection = resolveSubtitleSelection(tracks, identity) ?: return false
    return tracks.groups.firstOrNull { it.mediaTrackGroup == selection.mediaTrackGroup }
        ?.isTrackSelected(selection.trackIndex) == true
}

/**
 * Whether the player shows what [identity] asks for: the exact track, or for
 * Off no text track at all. A local switch confirms itself with this.
 */
fun isSubtitleSelectionApplied(tracks: Tracks, identity: SubtitleIdentity): Boolean =
    if (identity == SubtitleIdentity.Off) {
        tracks.groups.none { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
    } else {
        isSubtitleSelected(tracks, identity)
    }

/**
 * Every text track in a snapshot that this device can render, in snapshot
 * order, described the way subtitle resolution sees it.
 */
fun renderableMountedTextTracks(tracks: Tracks): List<MountedSubtitleTrack> =
    textTrackCandidates(tracks).filter(TextTrackCandidate::supported).map(TextTrackCandidate::track)

private data class TextTrackCandidate(
    val selection: SubtitleSelection,
    val track: MountedSubtitleTrack,
    val supported: Boolean,
)

private fun textTrackCandidates(tracks: Tracks): List<TextTrackCandidate> {
    val candidates = mutableListOf<TextTrackCandidate>()
    var flatIndex = 0
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_TEXT) continue
        for (trackIndex in 0 until group.length) {
            val format = group.getTrackFormat(trackIndex)
            candidates += TextTrackCandidate(
                selection = SubtitleSelection(group.mediaTrackGroup, trackIndex),
                track = MountedSubtitleTrack(
                    index = flatIndex,
                    trackId = format.id,
                    label = format.label,
                    language = format.language,
                    codec = format.subtitleCodecOrMime(),
                    forced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                    hearingImpaired = format.isHearingImpairedSubtitle(),
                ),
                supported = group.isTrackSupported(trackIndex),
            )
            flatIndex++
        }
    }
    return candidates
}

private fun Format.isHearingImpairedSubtitle(): Boolean =
    roleFlags and (C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0 ||
        subtitleLabelIndicatesHearingImpaired(label)

/**
 * Bitmap (image-based) subtitle detection over codec names and mimes.
 * Normalization strips ALL non-alphanumerics so ffprobe names
 * ("dvb_subtitle", "hdmv_pgs_subtitle", "dvd_subtitle"), short names
 * ("dvbsub"/"dvbsubs"/"vobsub") and the Media3 mimes
 * (`MimeTypes.APPLICATION_PGS` / `APPLICATION_DVBSUBS`) all classify
 * identically — Apple parity with `ApplePlaybackRoutePlanner`'s token set.
 */
private fun Format.subtitleCodecOrMime(): String? =
    if (sampleMimeType == MEDIA3_CUES_MIME_TYPE) {
        codecs ?: sampleMimeType
    } else {
        sampleMimeType ?: codecs
    }

private fun Tracks.describeTextTracks(): String {
    val parts = mutableListOf<String>()
    var flatIndex = 0
    for (group in groups) {
        if (group.type != C.TRACK_TYPE_TEXT) continue
        for (trackIndex in 0 until group.length) {
            val format = group.getTrackFormat(trackIndex)
            parts += "$flatIndex:${format.label ?: format.language ?: "?"}" +
                "[selected=${group.isTrackSelected(trackIndex)} supported=${group.isTrackSupported(trackIndex)}]"
            flatIndex++
        }
    }
    return parts.joinToString(prefix = "[", postfix = "]")
}

private const val TAG = "SiloSubtitles"
private const val MEDIA3_CUES_MIME_TYPE = "application/x-media3-cues"

/**
 * Diagnostic tag for subtitle placement. Silent unless explicitly enabled:
 *
 *     adb shell setprop log.tag.SiloSubtitleGeom DEBUG
 *
 * Placement here spans three coordinate spaces — window, PlayerView, and the
 * content frame the SubtitleView is actually a child of — and then the cue's
 * own anchoring on top. A caption that lands in the wrong place looks identical
 * whichever of those is at fault, and static reading has twice now produced a
 * confident answer that the device disagreed with. These print the real numbers
 * so the space at fault can be read off rather than deduced.
 */
private const val SUBTITLE_GEOM_TAG = "SiloSubtitleGeom"

/**
 * Where the caption canvas ended up, in every space at once. Compare
 * `subtitleView` (on screen, after layout) against `player` and `frame`: if the
 * canvas is centred on screen and the text still is not, the cue is positioning
 * itself and [logSubtitleCueGeometry] has the answer instead.
 */
@UnstableApi
private fun logSubtitleCanvasGeometry(
    playerView: PlayerView,
    subtitleView: View,
    appliedLabel: String,
    resizeMode: Int,
    bottomPaddingFraction: Float? = null,
    playerBottomInParentSpace: Int? = null,
) {
    if (!Log.isLoggable(SUBTITLE_GEOM_TAG, Log.DEBUG)) return
    val frame = playerView.findViewById<AspectRatioFrameLayout>(
        androidx.media3.ui.R.id.exo_content_frame,
    )
    val playerLoc = IntArray(2).also(playerView::getLocationOnScreen)
    val subtitleLoc = IntArray(2).also(subtitleView::getLocationOnScreen)
    Log.d(
        SUBTITLE_GEOM_TAG,
        "resize=" + resizeMode +
            " player=" + playerView.width + "x" + playerView.height +
            "@" + playerLoc[0] + "," + playerLoc[1] +
            " frame=" + frame?.width + "x" + frame?.height +
            "@" + frame?.left + "," + frame?.top +
            " frameClip=" + frame?.clipChildren +
            " applied=" + appliedLabel +
            " playerBottomInParent=" + playerBottomInParentSpace +
            " bottomPad=" + bottomPaddingFraction +
            " subtitleView=" + subtitleView.width + "x" + subtitleView.height +
            "@" + subtitleLoc[0] + "," + subtitleLoc[1] +
            " subtitleBottomOnScreen=" + (subtitleLoc[1] + subtitleView.height) +
            " subtitleParent=" + (subtitleView.parent as? View)?.javaClass?.simpleName,
    )
}

/** The cue's own anchoring, which positions text independently of the canvas. */
private fun logSubtitleCueGeometry(cues: List<Cue>) {
    if (!Log.isLoggable(SUBTITLE_GEOM_TAG, Log.DEBUG)) return
    val cue = cues.firstOrNull() ?: return
    Log.d(
        SUBTITLE_GEOM_TAG,
        "cue bitmap=" + (cue.bitmap != null) +
            " position=" + cue.position +
            " positionAnchor=" + cue.positionAnchor +
            " size=" + cue.size +
            " line=" + cue.line +
            " lineType=" + cue.lineType +
            " lineAnchor=" + cue.lineAnchor +
            " textAlignment=" + cue.textAlignment +
            " text=" + cue.text?.toString()?.take(28), // i18n-ignore
    )
}
