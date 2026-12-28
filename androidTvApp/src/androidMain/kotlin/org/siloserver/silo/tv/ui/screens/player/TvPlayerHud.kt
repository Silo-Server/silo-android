package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.common.player.SubtitlePlacementPreview
import org.siloserver.silo.common.player.subtitlePlacementLabel
import org.siloserver.silo.common.player.videoCodecShortName
import org.siloserver.silo.common.player.sections
import org.siloserver.silo.common.player.SubtitlePositionControls
import org.siloserver.silo.common.player.audioFormatShortName
import org.siloserver.silo.common.player.playMethodLabel
import org.siloserver.silo.common.player.PlaybackStatsSection
import org.siloserver.silo.common.player.PlaybackStatsContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.ui.AbsoluteAlignment
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.text
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.setOutline
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.player.ArabicSubtitleTypeface
import org.siloserver.silo.common.ui.withSubtitleBrightness
import org.siloserver.silo.common.player.AudioOutputPath
import org.siloserver.silo.common.player.PlayerStatsSnapshot
import org.siloserver.silo.common.player.SleepTimerState
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.model.settings.SubtitleBrightness
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.model.settings.PlaybackSpeedOptions
import org.siloserver.silo.model.settings.QualityChoices
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.playback.PLAYBACK_QUALITY_AUTO
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.playback.SubtitleTimingActions
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFocusLog
import org.siloserver.silo.tv.ui.focus.TvFrameRelocationMaxAttempts
import org.siloserver.silo.tv.ui.focus.rememberTvContentInitialFocus
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.tv.ui.theme.LeftToRight
import org.siloserver.silo.tv.ui.theme.endTextAlign

// Geometry on a 960×540dp screen, following tvOS TVPlayerInfoHUD: the
// Audio, Subtitles and Playback menus sit at the trailing edge just above the
// timeline, so the picture and the transport stay in view; Info sits at the
// top centre on its own.
private val HudMenuWidth = 320.dp
/** Above the scrubber: 26dp inset, 44dp transport, 16dp gap, 54dp scrubber, and 12dp clear. */
private val HudMenuBottomInset = 152.dp
private val HudMenuTopInset = 24.dp

/**
 * Where a menu sits: above its button, which stays on the right in every
 * language with the rest of the transport row.
 */
private fun Modifier.hudMenuInsets(): Modifier =
    absolutePadding(top = HudMenuTopInset, right = TvPlayerChrome.SideInset, bottom = HudMenuBottomInset)
private val HudMenuPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
private val HudPickerWidth = 360.dp
private val HudStatsWidth = 520.dp
private val HudInfoWidth = 560.dp
private val HudInfoTop = 30.dp
private val HudPanelCorner = 16.dp
private val HudPanelPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 20.dp, bottom = 18.dp)
private val HudChapterCardWidth = 128.dp
private val HudChapterCardHeight = 72.dp
private val HudRowHeight = 34.dp
private val HudRowCorner = 6.dp
private val HudRowPadding = 10.dp
private val HudCheckColumn = 20.dp
private val HudPaneColumnGap = 26.dp
private val HudSectionGap = 12.dp

/** The left column of a two-column pane takes 330 of 736dp, as in the mockup. */
private const val HudLeftColumnWeight = 33f
private const val HudRightColumnWeight = 38f

/**
 * How far from the right edge an open menu can reach, so the title above the
 * timeline ends before it: the widest panel the menu presents, and a gap.
 * Info sits at the top and Chapters hides the title, so neither needs any.
 */
internal fun tvPlayerMenuTitleClearance(menu: TvPlayerMenu, detail: TvPlaybackDetail?): Dp = when {
    tvPlayerMenuShowsInfo(menu, detail) -> 0.dp
    menu == TvPlayerMenu.Playback && detail == TvPlaybackDetail.Chapters -> 0.dp
    menu == TvPlayerMenu.Playback -> HudStatsWidth + 16.dp
    else -> HudPickerWidth + 16.dp
}

/** Whether the open menu shows Info, which takes the top of the screen and hides the controls. */
internal fun tvPlayerMenuShowsInfo(menu: TvPlayerMenu, detail: TvPlaybackDetail?): Boolean =
    menu == TvPlayerMenu.Info || (menu == TvPlayerMenu.Playback && detail == TvPlaybackDetail.Info)

/**
 * Lets a [HudFocusedSettingRow] register its own focus requester as the row that
 * opened the shared picker dialog, so the HUD can return focus to it when the
 * picker closes. Provided by [TvPlayerHud]; null when a row is used outside it.
 */
private val LocalHudPickerReturnFocus =
    compositionLocalOf<((FocusRequester) -> Unit)?> { null }

/**
 * The player menus, mirroring `iosApp/.../tvOS/TVPlayerInfoHUD.swift`.
 *
 * [menu] names the menu open: Audio, Subtitles and Playback open from their
 * buttons on the transport row and sit above the timeline at the trailing
 * edge; Info opens with Down and sits at the top. Playback opens Chapters,
 * Info and Stats in its own place ([playbackDetail]); Back returns to the row
 * that opened them.
 *
 * Each editable option is a row that opens a picker in the menu's place, as
 * on tvOS. Choosing an option from a menu's own rows closes the HUD; choosing
 * one on a subtitle style page returns to the page. Toggles flip in place.
 */
@OptIn(ExperimentalComposeUiApi::class) // focusProperties exit
@Composable
internal fun TvPlayerHud(
    menu: TvPlayerMenu,
    playbackDetail: TvPlaybackDetail?,
    onPlaybackDetailChange: (TvPlaybackDetail?) -> Unit,
    title: String,
    seriesTitle: String?,
    year: Int?,
    overview: String?,
    positionSec: Double,
    durationSec: Double,
    seasonNumber: Int?,
    episodeNumber: Int?,
    /** The series' `episode_labels`; "air_date" (sports) shows [airDate] in place of the numbers. */
    episodeLabels: String? = null,
    airDate: String? = null,
    videoQualities: List<VideoQualityOption>,
    /** The session's quality preference, named when no row is lit. */
    videoQualityPreference: String? = null,
    /** The playing plan is on Auto under a learned buffering limit; the Auto row says so. */
    autoQualityLimited: Boolean = false,
    fileVersions: List<org.siloserver.silo.model.catalog.FileVersion> = emptyList(),
    selectedFileId: Int? = null,
    onSelectFileVersion: (Int) -> Unit = {},
    subtitlePresentation: TvSubtitleHudPresentation,
    secondarySubtitles: List<TvSecondarySubtitleOption> = emptyList(),
    stats: PlayerStatsSnapshot,
    /** What the stats need besides the analytics and what this HUD already knows. */
    statsContext: PlaybackStatsContext = PlaybackStatsContext(),
    playbackPlan: PlaybackExecutionPlan? = null,
    desiredAudioOrdinal: Int? = null,
    desiredAudioConfirmed: Boolean = false,
    videoFillMode: VideoFillMode,
    onSelectAudio: (Int) -> Unit,
    onSelectVideoQuality: (String) -> Unit,
    onVideoFillModeChanged: (VideoFillMode) -> Unit,
    playbackSpeed: Double,
    onPlaybackSpeedChanged: (Double) -> Unit,
    sleepTimerState: SleepTimerState,
    onStartSleepTimer: (Int) -> Unit,
    onCancelSleepTimer: () -> Unit,
    introSkipMode: IntroSkipMode,
    onIntroSkipModeChanged: (IntroSkipMode) -> Unit,
    autoPlayNext: Boolean,
    onAutoPlayNextChanged: (Boolean) -> Unit,
    audioDelayMs: Int,
    audioDelayEnabled: Boolean,
    onAudioDelayChanged: (Int) -> Unit,
    subtitleDelayMs: Int,
    subtitleDelayEnabled: Boolean,
    onSubtitleDelayChanged: (Int) -> Unit,
    subtitleAppearance: SubtitleAppearance,
    onEditSubtitleAppearance: ((SubtitleAppearance) -> SubtitleAppearance) -> Unit,
    subtitlesFollowSystemCaptions: Boolean,
    /** False when the server is known to discard subtitle text opacity. */
    subtitleTextOpacitySupported: Boolean = true,
    /** Null hides the brightness rows (a server older than revision 32). */
    subtitleBrightness: TvHudSubtitleBrightness? = null,
    subtitlePosition: SubtitlePositionControls,
    /** Open the Subtitles menu with focus on its Move row, where the viewer left it. */
    openAtSubtitlePosition: Boolean = false,
    onSubtitlesPaneShown: () -> Unit,
    onSearchSubtitles: (() -> Unit)?,
    onTranslateWithAi: (() -> Unit)?,
    subtitleSync: TvHudSubtitleSync = TvHudSubtitleSync(),
    onSyncSubtitle: (String) -> Unit = {},
    onResetSubtitleTiming: (String) -> Unit = {},
    hdrEnabled: Boolean,
    onHdrEnabledChanged: (Boolean) -> Unit,
    dolbyVisionEnabled: Boolean,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    /** True while a DV toggle's in-place session restart is still pending. */
    dolbyVisionSwitchInFlight: Boolean = false,
    chapters: List<VersionChapter>,
    onSelectChapter: (Int) -> Unit,
    /** A chapter card's still; null keeps the numbered card. */
    chapterThumbnail: suspend (Double) -> ImageBitmap? = { null },
    onDismiss: () -> Unit,
    /**
     * False in a Watch Party: the room plays one exact file at 1x, so the
     * version picker and the speed row are hidden. Quality stays (it is the
     * same file's ladder).
     */
    versionAndSpeedControlsVisible: Boolean = true,
    speedControlsVisible: Boolean = versionAndSpeedControlsVisible,
    modifier: Modifier = Modifier,
) {
    // The active picker, shared by every menu. Null = none. It takes the
    // menu's place; the menu stays composed underneath, out of sight and
    // focus, so focus can return to the row that opened it.
    var activePicker by remember { mutableStateOf<HudPickerPresentation?>(null) }
    val pickerReturnFocus = remember { mutableStateOf<FocusRequester?>(null) }
    val registerPickerReturnFocus = remember {
        { requester: FocusRequester -> pickerReturnFocus.value = requester }
    }
    var hudHasFocus by remember { mutableStateOf(false) }

    // Each menu attaches this to its first focusable row; only one menu is
    // composed at a time, so one requester serves them all.
    val menuEntryFocus = remember { FocusRequester() }
    var menuEntryFocused by remember { mutableStateOf(false) }
    LaunchedEffect(menu) {
        // Info is a single panel that claims its own focus.
        if (menu == TvPlayerMenu.Info) return@LaunchedEffect
        val claimed = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = menuEntryFocus::requestFocus,
            isFocused = { menuEntryFocused || hudHasFocus },
        )
        TvFocusLog.d { "hud initial focus menu=$menu claimed=$claimed" }
    }

    // When a picker closes, return focus to the row that opened it.
    LaunchedEffect(activePicker) {
        if (activePicker == null) {
            val target = pickerReturnFocus.value
            if (target != null) {
                pickerReturnFocus.value = null
                requestFocusUntilObserved(
                    maxAttempts = TvFrameRelocationMaxAttempts,
                    awaitAttempt = { withFrameNanos { } },
                    requestFocus = target::requestFocus,
                    isFocused = { hudHasFocus },
                )
            }
        }
    }

    // Subtitles opens its track list and style pages in place. Owned here so
    // Back can step out of a page before it closes the HUD.
    var subtitlePage by remember { mutableStateOf(HudSubtitlePage.Root) }

    // Playback's Chapters, Info and Stats rows: Back from each returns to it.
    val chaptersRowFocus = remember { FocusRequester() }
    val infoRowFocus = remember { FocusRequester() }
    val statsRowFocus = remember { FocusRequester() }
    var focusedPlaybackRow by remember { mutableStateOf<TvPlaybackDetail?>(null) }
    var lastPlaybackDetail by remember { mutableStateOf(playbackDetail) }
    LaunchedEffect(playbackDetail) {
        val previous = lastPlaybackDetail
        lastPlaybackDetail = playbackDetail
        if (playbackDetail != null || previous == null) return@LaunchedEffect
        // Chapters can leave the title while their strip is open.
        val row = if (previous == TvPlaybackDetail.Chapters && chapters.isEmpty()) TvPlaybackDetail.Info else previous
        val target = when (row) {
            TvPlaybackDetail.Chapters -> chaptersRowFocus
            TvPlaybackDetail.Info -> infoRowFocus
            TvPlaybackDetail.Stats -> statsRowFocus
        }
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { focusedPlaybackRow == row },
        )
    }
    LaunchedEffect(chapters.isEmpty()) {
        if (chapters.isEmpty() && playbackDetail == TvPlaybackDetail.Chapters) onPlaybackDetailChange(null)
    }
    fun Modifier.trackPlaybackRow(row: TvPlaybackDetail) = onFocusChanged { state ->
        if (state.isFocused) {
            focusedPlaybackRow = row
        } else if (focusedPlaybackRow == row) {
            focusedPlaybackRow = null
        }
    }

    // Every picker names the menu it came from above its title.
    val menuLabel = stringResource(menu.labelRes)
    val presentPicker: (HudPickerPresentation) -> Unit = { picker ->
        activePicker = if (picker.eyebrow == null) picker.copy(eyebrow = menuLabel) else picker
    }
    val closePicker: () -> Unit = { activePicker = null }

    // Back steps out one level: picker, subtitle page, Playback's detail, then
    // the HUD. Android 16 no longer dispatches KEYCODE_BACK to target-36 apps,
    // so these callbacks are the main path; when all are closed, the player
    // screen's callback closes the HUD.
    BackHandler(enabled = activePicker == null && subtitlePage == HudSubtitlePage.Root && playbackDetail != null) {
        onPlaybackDetailChange(null)
    }
    BackHandler(enabled = activePicker == null && subtitlePage != HudSubtitlePage.Root) {
        subtitlePage = HudSubtitlePage.Root
    }
    BackHandler(enabled = activePicker != null) { closePicker() }

    val pickerOpen = activePicker != null
    val menuEnabled = !pickerOpen

    Box(
        modifier = modifier
            .fillMaxSize()
            .onFocusChanged { hudHasFocus = it.hasFocus }
            .onPreviewKeyEvent { ev ->
                if (ev.key != Key.Back && ev.key != Key.Escape) return@onPreviewKeyEvent false
                TvFocusLog.d { "hud key BACK type=${ev.type} picker=${activePicker != null}" }
                when (ev.type) {
                    // Consume the DOWN too, not just the UP. Compose maps an
                    // unconsumed Back/Escape KeyDown to FocusDirection.Exit
                    // (FocusInteropUtils.toFocusDirection) and the root
                    // AndroidComposeView runs a focus search on it — which
                    // moves focus out of the HUD before the UP arrives, so the
                    // UP never reaches this handler.
                    KeyEventType.KeyDown -> true
                    KeyEventType.KeyUp -> {
                        // Pre-Android-16 remote and keyboard fallback. System
                        // Back uses the callbacks above and on TvPlayerScreen.
                        when {
                            activePicker != null -> activePicker = null
                            subtitlePage != HudSubtitlePage.Root -> subtitlePage = HudSubtitlePage.Root
                            playbackDetail != null -> onPlaybackDetailChange(null)
                            else -> {
                                TvFocusLog.d { "hud key BACK -> onDismiss" }
                                onDismiss()
                            }
                        }
                        true
                    }
                    else -> false
                }
            },
    ) {
        CompositionLocalProvider(LocalHudPickerReturnFocus provides registerPickerReturnFocus) {
            val activeVersion = fileVersions.firstOrNull { it.fileId == selectedFileId }
                ?: fileVersions.firstOrNull()
            val infoPane: @Composable () -> Unit = {
                val formatting = org.siloserver.silo.tv.ui.screens.detail.TvPlaybackFormatting
                HudInfoPane(
                    title = title,
                    seriesTitle = seriesTitle,
                    year = year,
                    overview = overview,
                    positionSec = positionSec,
                    durationSec = durationSec,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    episodeLabels = episodeLabels,
                    airDate = airDate,
                    stats = stats,
                    playbackPlan = playbackPlan,
                    // The track the Audio menu checks, by the name it has there.
                    audioLabel = formatting.audioSummaryForOrdinal(
                        version = activeVersion,
                        ordinal = formatting.effectiveAudioOrdinal(
                            tracks = activeVersion?.audioTracks.orEmpty(),
                            planOrdinal = desiredAudioOrdinal ?: playbackPlan?.selectedTracks?.audioIndex,
                            version = activeVersion,
                        ),
                        text = org.siloserver.silo.tv.ui.screens.detail.rememberTvPlaybackText(),
                    ),
                    subtitleLabel = subtitlePresentation.rows
                        .firstOrNull { row -> row.checked }
                        ?.let { row -> tvSubtitleRowParts(row.label).title }
                        ?: stringResource(CommonR.string.player_tracks_subtitlesOff),
                    chapters = chapters,
                )
            }
            val entryTracker = Modifier.onFocusChanged { menuEntryFocused = it.isFocused }

            when (menu) {
                TvPlayerMenu.Info -> HudInfoPanel(content = infoPane)
                TvPlayerMenu.Audio -> HudMenuPanel(hidden = pickerOpen) {
                    HudAudioMenu(
                        activeVersion = activeVersion,
                        // A locally-confirmed choice is the viewer's answer;
                        // the plan only names what the server last delivered.
                        planAudioOrdinal = desiredAudioOrdinal ?: playbackPlan?.selectedTracks?.audioIndex,
                        // Only an unconfirmed intent renders as pending.
                        pendingLocalAudioOrdinal = desiredAudioOrdinal?.takeUnless { desiredAudioConfirmed },
                        onSelectAudio = { ordinal ->
                            onSelectAudio(ordinal)
                            onDismiss()
                        },
                        audioDelayMs = audioDelayMs,
                        audioDelayEnabled = audioDelayEnabled,
                        onAudioDelayChanged = onAudioDelayChanged,
                        entryFocusRequester = menuEntryFocus,
                        entryModifier = entryTracker,
                        enabled = menuEnabled,
                        onPresentPicker = presentPicker,
                    )
                }
                TvPlayerMenu.Subtitles -> HudMenuPanel(hidden = pickerOpen) {
                    HudSubtitlesMenu(
                        presentation = subtitlePresentation,
                        secondary = secondarySubtitles,
                        page = subtitlePage,
                        onPageChange = { subtitlePage = it },
                        onTrackChosen = onDismiss,
                        subtitleDelayMs = subtitleDelayMs,
                        subtitleDelayEnabled = subtitleDelayEnabled,
                        onSubtitleDelayChanged = onSubtitleDelayChanged,
                        appearance = subtitleAppearance,
                        onEditAppearance = onEditSubtitleAppearance,
                        position = subtitlePosition,
                        openAtPosition = openAtSubtitlePosition,
                        followsSystemCaptions = subtitlesFollowSystemCaptions,
                        showTextOpacity = subtitleTextOpacitySupported,
                        brightness = subtitleBrightness,
                        onPaneShown = onSubtitlesPaneShown,
                        onSearchSubtitles = onSearchSubtitles,
                        onTranslateWithAi = onTranslateWithAi,
                        timing = subtitleSync.timing,
                        syncStatus = subtitleSync::statusFor,
                        onSyncSubtitle = onSyncSubtitle,
                        onResetTiming = onResetSubtitleTiming,
                        entryFocusRequester = menuEntryFocus,
                        entryModifier = entryTracker,
                        enabled = menuEnabled,
                        onPresentPicker = presentPicker,
                    )
                }
                TvPlayerMenu.Playback -> {
                    HudMenuPanel(hidden = pickerOpen || playbackDetail != null) {
                        HudPlaybackMenu(
                            hasChapters = chapters.isNotEmpty(),
                            onOpenDetail = onPlaybackDetailChange,
                            chaptersRowModifier = Modifier.trackPlaybackRow(TvPlaybackDetail.Chapters),
                            infoRowModifier = Modifier.trackPlaybackRow(TvPlaybackDetail.Info),
                            statsRowModifier = Modifier.trackPlaybackRow(TvPlaybackDetail.Stats),
                            chaptersRowFocus = chaptersRowFocus,
                            infoRowFocus = infoRowFocus,
                            statsRowFocus = statsRowFocus,
                            videoQualities = if (autoQualityLimited) {
                                val limitedAuto = stringResource(CommonR.string.bufferingQuality_autoLimited)
                                videoQualities.map { option ->
                                    if (option.id == PLAYBACK_QUALITY_AUTO) option.copy(label = limitedAuto) else option
                                }
                            } else {
                                videoQualities
                            },
                            videoQualityPreference = videoQualityPreference,
                            onSelectVideoQuality = onSelectVideoQuality,
                            fileVersions = if (versionAndSpeedControlsVisible) fileVersions else emptyList(),
                            selectedFileId = selectedFileId,
                            onSelectFileVersion = onSelectFileVersion,
                            hdrEnabled = hdrEnabled,
                            onHdrEnabledChanged = onHdrEnabledChanged,
                            dolbyVisionEnabled = dolbyVisionEnabled,
                            onDolbyVisionEnabledChanged = onDolbyVisionEnabledChanged,
                            dolbyVisionSwitchInFlight = dolbyVisionSwitchInFlight,
                            fillMode = videoFillMode,
                            onFillModeChanged = onVideoFillModeChanged,
                            playbackSpeed = playbackSpeed,
                            onPlaybackSpeedChanged = onPlaybackSpeedChanged,
                            speedRowVisible = speedControlsVisible,
                            sleepTimerState = sleepTimerState,
                            onStartSleepTimer = onStartSleepTimer,
                            onCancelSleepTimer = onCancelSleepTimer,
                            introSkipMode = introSkipMode,
                            onIntroSkipModeChanged = onIntroSkipModeChanged,
                            autoPlayNext = autoPlayNext,
                            onAutoPlayNextChanged = onAutoPlayNextChanged,
                            entryFocusRequester = menuEntryFocus,
                            entryModifier = entryTracker,
                            enabled = menuEnabled && playbackDetail == null,
                            onPresentPicker = presentPicker,
                        )
                    }
                    when (playbackDetail) {
                        TvPlaybackDetail.Chapters -> LeftToRight {
                            HudChapterStrip(
                                chapters = chapters,
                                positionSec = positionSec,
                                chapterThumbnail = chapterThumbnail,
                                onSelectChapter = { index ->
                                    onSelectChapter(index)
                                    onDismiss()
                                },
                            )
                        }
                        TvPlaybackDetail.Info -> HudInfoPanel(content = infoPane)
                        TvPlaybackDetail.Stats -> {
                            val subtitles = subtitlePresentation.rows
                                .firstOrNull { row -> row.checked }
                                ?.let { row -> tvSubtitleRowParts(row.label).title }
                                ?: stringResource(CommonR.string.player_tracks_subtitlesOff)
                            val secondary = secondarySubtitles
                                .firstOrNull { it.row.checked && it.row.identity != SubtitleIdentity.Off }
                                ?.let { tvSubtitleRowParts(it.row.label).title }
                            HudStatsPanel(
                                stats.sections(
                                    statsContext.copy(
                                        plan = playbackPlan,
                                        subtitles = secondary
                                            ?.let { stringResource(CommonR.string.player_stats_subtitlesWithSecondary, subtitles, it) }
                                            ?: subtitles,
                                        speed = playbackSpeed,
                                    ),
                                    LocalResources.current,
                                ),
                            )
                        }
                        null -> Unit
                    }
                }
            }

            // The picker takes the menu's place.
            val picker = activePicker
            if (picker != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .hudMenuInsets(),
                    contentAlignment = AbsoluteAlignment.BottomRight,
                ) {
                    HudPickerDialog(
                        presentation = picker,
                        onClose = closePicker,
                        // A choice from the menu's own rows is the change the
                        // viewer came for, so the HUD closes (tvOS onCommit).
                        onCommit = if (picker.dismissesHud) onDismiss else null,
                    )
                }
            }
        }
    }
}

/** Where Subtitles is: its menu, the track list, or a style page. */
internal enum class HudSubtitlePage { Root, Tracks, SecondaryTracks, Appearance, Brightness }

/**
 * The HUD's subtitle brightness: the stored per-range values, the range on
 * screen, the brightness the layer draws at, and this setting's own "Only on
 * This Device". [enabled] is false while captions follow the system style.
 */
internal data class TvHudSubtitleBrightness(
    val brightness: SubtitleBrightness,
    val activeRange: SubtitleDynamicRange,
    val effectivePercent: Int,
    val deviceOverride: Boolean,
    val enabled: Boolean,
    val onChange: (SubtitleDynamicRange, Int) -> Unit,
    val onDeviceOverrideChanged: (Boolean) -> Unit,
)

private val HudPreviewCorner = 12.dp

/**
 * The window the subtitle sample cuts in the panel, in panel coordinates.
 * The panel draws its fill around it, so the sample sits on the live picture.
 */
private class HudPanelWindow {
    var panel: LayoutCoordinates? = null
    var bounds by mutableStateOf<Rect?>(null)

    fun report(source: LayoutCoordinates?) {
        val panelCoordinates = panel
        bounds = if (source == null || panelCoordinates == null || !source.isAttached || !panelCoordinates.isAttached) {
            null
        } else {
            // Clipped to every scroll viewport in between, so a sample that
            // scrolls partly away never opens a hole outside its column.
            panelCoordinates.localBoundingBoxOf(source, clipBounds = true).takeIf { !it.isEmpty }
        }
    }
}

private val LocalHudPanelWindow = staticCompositionLocalOf<HudPanelWindow?> { null }

/**
 * The glass every HUD panel shares, with a hairline and a shadow outside the
 * clip. The subtitle sample cuts a window in it.
 */
private fun Modifier.hudPanel(window: HudPanelWindow? = null): Modifier {
    val shape = RoundedCornerShape(HudPanelCorner)
    return outerShadow(shape)
        .clip(shape)
        .then(if (window != null) Modifier.onPlaced { window.panel = it } else Modifier)
        .drawBehind {
            val corner = CornerRadius(HudPanelCorner.toPx())
            val outline = Path().apply { addRoundRect(RoundRect(size.toRect(), corner)) }
            val hole = window?.bounds
            if (hole == null) {
                drawPath(outline, TvPlayerChrome.PanelGlass)
            } else {
                val cut = Path().apply { addRoundRect(RoundRect(hole, CornerRadius(HudPreviewCorner.toPx()))) }
                drawPath(Path.combine(PathOperation.Difference, outline, cut), TvPlayerChrome.PanelGlass)
            }
        }
        .border(width = 1.dp, color = TvPlayerChrome.GlassStroke, shape = shape)
}

/** A shadow drawn only around [shape]: under see-through glass it would show as a darker frame. */
internal fun Modifier.outerShadow(shape: Shape): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val panel = Path().apply { addOutline(outline) }
    val shadow = obtainGraphicsLayer().apply {
        record {}
        setOutline(outline)
        shadowElevation = 24.dp.toPx()
        ambientShadowColor = Color.Black.copy(alpha = 0.6f)
        spotShadowColor = Color.Black.copy(alpha = 0.6f)
    }
    onDrawBehind {
        clipPath(panel, ClipOp.Difference) { drawLayer(shadow) }
    }
}

/**
 * A menu at the trailing edge above the timeline. It wraps its rows up to the
 * room above the timeline and scrolls past that. [hidden] keeps it composed
 * but out of sight while a picker or one of Playback's details has its place.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HudMenuPanel(
    hidden: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val window = remember { HudPanelWindow() }
    val scroll = rememberScrollState()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .hudMenuInsets(),
        contentAlignment = AbsoluteAlignment.BottomRight,
    ) {
        Column(
            modifier = Modifier
                .width(HudMenuWidth)
                .graphicsLayer { alpha = if (hidden) 0f else 1f }
                // Out of sight is out of TalkBack's path too.
                .then(if (hidden) Modifier.clearAndSetSemantics {} else Modifier)
                // Focus stays in the menu; the transport under it is out of the graph.
                .focusGroup()
                .focusProperties { exit = { FocusRequester.Cancel } }
                // Outside the resize animation, which clips to its bounds and would square off the shadow.
                .hudPanel(window)
                .animateContentSize(animationSpec = tween(160))
                .hudFadingEdges(scroll)
                .verticalScroll(scroll)
                .padding(HudMenuPadding),
            verticalArrangement = Arrangement.spacedBy(HudSectionGap),
        ) {
            CompositionLocalProvider(LocalHudPanelWindow provides window) {
                content()
            }
        }
    }
}

/**
 * A read-only panel that holds focus, so Back and the remote have somewhere to
 * land; Up and Down page a [scroll] when there is one.
 */
@Composable
private fun HudReadOnlyPanel(
    focusRequester: FocusRequester,
    onFocusedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    scroll: androidx.compose.foundation.ScrollState? = null,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    Box(
        modifier = modifier
            .hudPanel()
            .focusRequester(focusRequester)
            .onFocusChanged { onFocusedChange(it.isFocused) }
            .focusable()
            .onPreviewKeyEvent { event ->
                // Every direction stays here: nothing beside the panel takes
                // focus while it is open, and a search must not wander off.
                val step = (scroll?.viewportSize ?: 0) * 0.85f
                when (event.key) {
                    Key.DirectionUp, Key.DirectionDown -> {
                        if (scroll != null && event.type == KeyEventType.KeyDown) {
                            scope.launch { scroll.animateScrollBy(if (event.key == Key.DirectionUp) -step else step) }
                        }
                        true
                    }
                    Key.DirectionLeft, Key.DirectionRight -> true
                    else -> false
                }
            }
            .then(if (scroll != null) Modifier.hudFadingEdges(scroll).verticalScroll(scroll) else Modifier)
            .padding(HudPanelPadding),
    ) {
        content()
    }
}

/** A read-only panel's focus, claimed when the panel appears. */
private class HudPanelFocus {
    val requester = FocusRequester()
    var focused by mutableStateOf(false)
        private set

    fun onFocusedChange(value: Boolean) {
        focused = value
    }
}

@Composable
private fun rememberHudPanelFocus(name: String): HudPanelFocus {
    val focus = remember { HudPanelFocus() }
    LaunchedEffect(Unit) {
        val claimed = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = focus.requester::requestFocus,
            isFocused = { focus.focused },
        )
        TvFocusLog.d { "hud initial focus panel=$name claimed=$claimed" }
    }
    return focus
}

/** Info at the top centre, clear of faces and of the controls it hides. */
@Composable
private fun HudInfoPanel(content: @Composable () -> Unit) {
    val focus = rememberHudPanelFocus("info")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = HudInfoTop),
        contentAlignment = Alignment.TopCenter,
    ) {
        HudReadOnlyPanel(
            focusRequester = focus.requester,
            onFocusedChange = focus::onFocusedChange,
            modifier = Modifier.width(HudInfoWidth),
            // A long synopsis runs past the screen; Up and Down page it.
            scroll = rememberScrollState(),
            content = content,
        )
    }
}

/** Stats in Playback's place, wide enough for its two columns. */
@Composable
private fun HudStatsPanel(sections: List<PlaybackStatsSection>) {
    val focus = rememberHudPanelFocus("stats")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .hudMenuInsets(),
        contentAlignment = AbsoluteAlignment.BottomRight,
    ) {
        HudReadOnlyPanel(
            focusRequester = focus.requester,
            onFocusedChange = focus::onFocusedChange,
            modifier = Modifier.width(HudStatsWidth),
            scroll = rememberScrollState(),
        ) {
            HudStatsPane(sections)
        }
    }
}

/** A labelled group of rows in a menu: "VIDEO", "TIMING". */
@Composable
private fun HudMenuSection(
    header: String?,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        header?.let { HudEyebrow(it) }
        content()
    }
}

/**
 * Audio: the title's tracks, one press to switch (which closes the HUD), and
 * the delay when the output decodes to PCM.
 */
@Composable
private fun HudAudioMenu(
    activeVersion: org.siloserver.silo.model.catalog.FileVersion?,
    planAudioOrdinal: Int?,
    pendingLocalAudioOrdinal: Int?,
    onSelectAudio: (Int) -> Unit,
    audioDelayMs: Int,
    audioDelayEnabled: Boolean,
    onAudioDelayChanged: (Int) -> Unit,
    entryFocusRequester: FocusRequester,
    entryModifier: Modifier,
    enabled: Boolean,
    onPresentPicker: (HudPickerPresentation) -> Unit,
) {
    val playbackText = org.siloserver.silo.tv.ui.screens.detail.rememberTvPlaybackText()
    val formatting = org.siloserver.silo.tv.ui.screens.detail.TvPlaybackFormatting
    // The catalog decides WHICH tracks exist. Media3 only shows what this
    // stream delivered, which a transcode collapses to one.
    val catalogAudio = activeVersion?.audioTracks.orEmpty()
    val effectiveOrdinal = formatting.effectiveAudioOrdinal(
        tracks = catalogAudio,
        planOrdinal = planAudioOrdinal,
        version = activeVersion,
    )
    val applying = stringResource(CommonR.string.player_hud_applying)
    val hasChoice = catalogAudio.size > 1
    val entryOrdinal = effectiveOrdinal?.takeIf { it in catalogAudio.indices } ?: 0

    if (hasChoice) {
        HudMenuSection(header = stringResource(CommonR.string.options_tabAudio)) {
            catalogAudio.indices.forEach { ordinal ->
                key(ordinal) {
                    HudPickerOptionRow(
                        option = HudPickerOption(
                            id = ordinal.toString(),
                            label = formatting.audioChoiceLabelForOrdinal(catalogAudio, ordinal, playbackText)
                                ?: stringResource(CommonR.string.options_track, LocaleFormat.integer(ordinal + 1)),
                            // A request in flight is pending, not fact.
                            detail = applying.takeIf { ordinal == pendingLocalAudioOrdinal },
                            enabled = enabled,
                        ),
                        isSelected = ordinal == effectiveOrdinal,
                        focusRequester = entryFocusRequester.takeIf { ordinal == entryOrdinal },
                        modifier = if (ordinal == entryOrdinal) entryModifier else Modifier,
                        onFocused = {},
                        onSelect = { onSelectAudio(ordinal) },
                    )
                }
            }
        }
    }

    val audioDelayTitle = stringResource(CommonR.string.player_settings_audioDelay)
    HudMenuSection(header = stringResource(CommonR.string.player_tracks_timing)) {
        HudFocusedSettingRow(
            label = stringResource(CommonR.string.player_hud_audioDelayPcmOnly),
            // Passthrough and offload skip the app's PCM processing, so there
            // is nothing to delay.
            value = if (audioDelayEnabled) delayLabel(audioDelayMs) else stringResource(CommonR.string.player_hud_unavailable),
            enabled = enabled && audioDelayEnabled,
            entryFocusRequester = entryFocusRequester.takeIf { !hasChoice },
            modifier = if (!hasChoice) entryModifier else Modifier,
            onActivate = {
                onPresentPicker(
                    delayPicker(
                        title = audioDelayTitle,
                        current = audioDelayMs,
                        from = -1_000,
                        to = 1_000,
                        step = 50,
                        onSet = onAudioDelayChanged,
                    ),
                )
            },
        )
    }
}

/**
 * Playback: Chapters and Info, which open in its place; the picture rows; and
 * what the player does on its own, with Stats last (tvOS HUDVideoPane).
 */
@Composable
private fun HudPlaybackMenu(
    hasChapters: Boolean,
    onOpenDetail: (TvPlaybackDetail) -> Unit,
    chaptersRowModifier: Modifier,
    infoRowModifier: Modifier,
    statsRowModifier: Modifier,
    chaptersRowFocus: FocusRequester,
    infoRowFocus: FocusRequester,
    statsRowFocus: FocusRequester,
    videoQualities: List<VideoQualityOption>,
    videoQualityPreference: String?,
    onSelectVideoQuality: (String) -> Unit,
    fileVersions: List<org.siloserver.silo.model.catalog.FileVersion>,
    selectedFileId: Int?,
    onSelectFileVersion: (Int) -> Unit,
    hdrEnabled: Boolean,
    onHdrEnabledChanged: (Boolean) -> Unit,
    dolbyVisionEnabled: Boolean,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    dolbyVisionSwitchInFlight: Boolean,
    fillMode: VideoFillMode,
    onFillModeChanged: (VideoFillMode) -> Unit,
    playbackSpeed: Double,
    onPlaybackSpeedChanged: (Double) -> Unit,
    speedRowVisible: Boolean,
    sleepTimerState: SleepTimerState,
    onStartSleepTimer: (Int) -> Unit,
    onCancelSleepTimer: () -> Unit,
    introSkipMode: IntroSkipMode,
    onIntroSkipModeChanged: (IntroSkipMode) -> Unit,
    autoPlayNext: Boolean,
    onAutoPlayNextChanged: (Boolean) -> Unit,
    entryFocusRequester: FocusRequester,
    entryModifier: Modifier,
    enabled: Boolean,
    onPresentPicker: (HudPickerPresentation) -> Unit,
) {
    val playbackText = org.siloserver.silo.tv.ui.screens.detail.rememberTvPlaybackText()
    val versionLabel = stringResource(CommonR.string.detail_version)
    val qualityLabel = stringResource(CommonR.string.options_quality)
    val playbackSpeedTitle = stringResource(CommonR.string.player_speed_title)
    val normalSpeedLabel = stringResource(CommonR.string.player_settings_speedNormal)
    val aspectLabel = stringResource(CommonR.string.player_hud_aspect)
    val fillModeLabels = VideoFillMode.entries.associateWith { stringResource(fillModeLabel(it)) }
    val sleepTimerTitle = stringResource(CommonR.string.player_sleepTimer_title)
    val cancelTimerLabel = stringResource(CommonR.string.player_sleepTimer_cancel)
    val sleepOffLabel = stringResource(CommonR.string.player_sleepTimer_off)
    val sleepPresetLabels = SLEEP_TIMER_PRESETS.map { hoursMinutesLabel(it) }

    HudMenuSection(header = null) {
        if (hasChapters) {
            HudActionRow(
                label = stringResource(CommonR.string.options_tabChapters),
                icon = Icons.Rounded.ViewCarousel,
                enabled = enabled,
                focusRequester = chaptersRowFocus,
                entryFocusRequester = entryFocusRequester,
                modifier = chaptersRowModifier.then(entryModifier),
                onClick = { onOpenDetail(TvPlaybackDetail.Chapters) },
            )
        }
        HudActionRow(
            label = stringResource(CommonR.string.options_tabInfo),
            icon = Icons.Rounded.Info,
            enabled = enabled,
            focusRequester = infoRowFocus,
            entryFocusRequester = entryFocusRequester.takeIf { !hasChapters },
            modifier = if (hasChapters) infoRowModifier else infoRowModifier.then(entryModifier),
            onClick = { onOpenDetail(TvPlaybackDetail.Info) },
        )
    }

    HudMenuSection(header = stringResource(CommonR.string.options_tabVideo)) {
        // Version — the server's file versions (4K / 1080p encodes).
        // Switching restarts the session on that file at the current position.
        if (fileVersions.size > 1) {
            val currentVersion = fileVersions.firstOrNull { it.fileId == selectedFileId }
                ?: fileVersions.firstOrNull()
            HudFocusedSettingRow(
                label = versionLabel,
                value = org.siloserver.silo.tv.ui.screens.detail.TvPlaybackFormatting
                    .versionShortLabel(currentVersion, playbackText),
                enabled = enabled,
                onActivate = {
                    onPresentPicker(
                        HudPickerPresentation(
                            title = versionLabel,
                            // Disambiguated as a set: two 4K DV files
                            // otherwise render as two identical rows.
                            options = org.siloserver.silo.tv.ui.screens.detail
                                .TvPlaybackFormatting.versionPickerLabels(fileVersions, playbackText)
                                .mapIndexed { index, label ->
                                    HudPickerOption(id = fileVersions[index].fileId.toString(), label = label)
                                },
                            selectedId = (currentVersion?.fileId ?: -1).toString(),
                            dismissesHud = true,
                            onSelect = { id -> id.toIntOrNull()?.let(onSelectFileVersion) },
                        ),
                    )
                },
            )
        }

        // Quality — the plan's quality menu: Auto, then the server's entries
        // in its order, each re-planned on the server when picked. Hidden
        // only when there is no plan.
        if (videoQualities.isNotEmpty()) {
            val selectedQuality = videoQualities.firstOrNull { it.isSelected }
            HudFocusedSettingRow(
                label = qualityLabel,
                // No row lit: a saved resolution the source plays under.
                value = selectedQuality?.label ?: QualityChoices.resolutionLabel(videoQualityPreference).text(),
                enabled = enabled,
                onActivate = {
                    onPresentPicker(
                        HudPickerPresentation(
                            title = qualityLabel,
                            options = videoQualities.map {
                                HudPickerOption(id = it.id, label = it.label, trailing = it.bitrateLabel)
                            },
                            selectedId = selectedQuality?.id.orEmpty(),
                            dismissesHud = true,
                            onSelect = { id -> onSelectVideoQuality(id) },
                        ),
                    )
                },
            )
        }

        HudFocusedSettingRow(
            label = aspectLabel,
            value = fillModeLabels.getValue(fillMode),
            enabled = enabled,
            onActivate = {
                onPresentPicker(
                    HudPickerPresentation(
                        title = aspectLabel,
                        options = VideoFillMode.entries.map { HudPickerOption(it.name, fillModeLabels.getValue(it)) },
                        selectedId = fillMode.name,
                        dismissesHud = true,
                        onSelect = { id -> VideoFillMode.entries.firstOrNull { it.name == id }?.let(onFillModeChanged) },
                    ),
                )
            },
        )

        HudFocusedSettingRow(
            label = stringResource(CommonR.string.player_hud_hdrPassthrough),
            value = onOffLabel(hdrEnabled),
            enabled = enabled,
            showsChevron = false,
            onActivate = { onHdrEnabledChanged(!hdrEnabled) },
        )

        // Off plays DV sources as their base layer (HDR10) — some users prefer
        // HDR10 even on DV-capable displays. Profile 5 always plays as DV (no
        // watchable base layer). Apple parity (silo-apple e9bd775).
        HudFocusedSettingRow(
            label = "Dolby Vision",
            // A toggle on a DV file restarts the session so the server can
            // re-plan the layer; say so on the row and swallow presses until
            // the replacement is playing, so a second press can't queue a
            // second restart. Swallow, not disable: a disabled row is not
            // focusable, and taking focus off the row the viewer just pressed
            // left the next press landing on nothing.
            value = if (dolbyVisionSwitchInFlight) {
                "${onOffLabel(dolbyVisionEnabled)} · ${stringResource(CommonR.string.player_hud_applying)}"
            } else {
                onOffLabel(dolbyVisionEnabled)
            },
            enabled = enabled,
            showsChevron = false,
            onActivate = {
                if (!dolbyVisionSwitchInFlight) onDolbyVisionEnabledChanged(!dolbyVisionEnabled)
            },
        )
    }

    HudMenuSection(header = stringResource(CommonR.string.player_hud_playback)) {
        if (speedRowVisible) {
            HudFocusedSettingRow(
                label = stringResource(CommonR.string.player_settings_speed),
                value = formatTvPlaybackSpeed(playbackSpeed),
                enabled = enabled,
                onActivate = {
                    val speeds = PlaybackSpeedOptions.choices(playbackSpeed)
                    onPresentPicker(
                        HudPickerPresentation(
                            title = playbackSpeedTitle,
                            options = speeds.map {
                                if (it == 1.0) {
                                    HudPickerOption(speedOptionId(it), normalSpeedLabel, trailing = formatTvPlaybackSpeed(it))
                                } else {
                                    HudPickerOption(speedOptionId(it), formatTvPlaybackSpeed(it))
                                }
                            },
                            selectedId = speedOptionId(playbackSpeed),
                            dismissesHud = true,
                            onSelect = { id ->
                                speeds.firstOrNull { speedOptionId(it) == id }?.let(onPlaybackSpeedChanged)
                            },
                        ),
                    )
                },
            )
        }

        // Three values, so Select cycles rather than toggles — the same
        // one-press shape as the rows around it. Settings has the list.
        HudFocusedSettingRow(
            label = stringResource(CommonR.string.settings_introSkip_title),
            value = stringResource(introSkipModeLabel(introSkipMode)),
            enabled = enabled,
            showsChevron = false,
            onActivate = { onIntroSkipModeChanged(introSkipMode.next()) },
        )

        HudFocusedSettingRow(
            label = stringResource(CommonR.string.options_autoplayNext),
            value = onOffLabel(autoPlayNext),
            enabled = enabled,
            showsChevron = false,
            onActivate = { onAutoPlayNextChanged(!autoPlayNext) },
        )

        val activeSleep = sleepTimerState as? SleepTimerState.Active
        HudFocusedSettingRow(
            label = sleepTimerTitle,
            value = activeSleep?.let {
                stringResource(CommonR.string.player_sleepTimer_sleepingIn, formatSleepRemaining(it.remainingSeconds))
            } ?: sleepOffLabel,
            enabled = enabled,
            onActivate = {
                onPresentPicker(
                    HudPickerPresentation(
                        title = sleepTimerTitle,
                        options = buildList {
                            if (activeSleep != null) add(HudPickerOption("cancel", cancelTimerLabel))
                            add(HudPickerOption("off", sleepOffLabel))
                            addAll(
                                SLEEP_TIMER_PRESETS.zip(sleepPresetLabels) { minutes, label ->
                                    HudPickerOption(minutes.toString(), label)
                                },
                            )
                        },
                        selectedId = if (activeSleep != null) "cancel" else "off",
                        dismissesHud = true,
                        onSelect = { id ->
                            when (id) {
                                "cancel", "off" -> onCancelSleepTimer()
                                else -> id.toIntOrNull()?.let(onStartSleepTimer)
                            }
                        },
                    ),
                )
            },
        )

        HudActionRow(
            label = stringResource(CommonR.string.options_tabStats),
            icon = Icons.Rounded.BarChart,
            enabled = enabled,
            focusRequester = statsRowFocus,
            modifier = statsRowModifier,
            onClick = { onOpenDetail(TvPlaybackDetail.Stats) },
        )
    }
}

/**
 * Subtitles: the track (which opens the list in place), the ways to find or
 * make one, timing and style (tvOS HUDSubtitlesPane). The list and the style
 * pages take the menu's place; Back steps out (handled by the HUD).
 */
@Composable
private fun HudSubtitlesMenu(
    presentation: TvSubtitleHudPresentation,
    secondary: List<TvSecondarySubtitleOption>,
    page: HudSubtitlePage,
    onPageChange: (HudSubtitlePage) -> Unit,
    /** A track was chosen from the list; the HUD closes. */
    onTrackChosen: () -> Unit,
    subtitleDelayMs: Int,
    subtitleDelayEnabled: Boolean,
    onSubtitleDelayChanged: (Int) -> Unit,
    appearance: SubtitleAppearance,
    onEditAppearance: ((SubtitleAppearance) -> SubtitleAppearance) -> Unit,
    position: SubtitlePositionControls,
    openAtPosition: Boolean,
    followsSystemCaptions: Boolean,
    showTextOpacity: Boolean,
    brightness: TvHudSubtitleBrightness?,
    onPaneShown: () -> Unit,
    onSearchSubtitles: (() -> Unit)?,
    onTranslateWithAi: (() -> Unit)?,
    timing: SubtitleTimingActions?,
    syncStatus: (SubtitleIdentity) -> UiText?,
    onSyncSubtitle: (String) -> Unit,
    onResetTiming: (String) -> Unit,
    entryFocusRequester: FocusRequester,
    entryModifier: Modifier,
    enabled: Boolean,
    onPresentPicker: (HudPickerPresentation) -> Unit,
) {
    LaunchedEffect(Unit) { onPaneShown() }

    // Image (PGS/DVB) and burned-in tracks ignore most of the appearance block —
    // say so instead of offering rows that silently do nothing.
    val applicability = tvSubtitleAppearanceApplicability(presentation.committedIdentity)
    // Use system captions takes everything but the font and position from the
    // device, so those are the only two an edit here can change.
    val geometryEnabled = enabled && applicability.geometryApplies
    val sizeApplies = applicability.geometryApplies && !followsSystemCaptions
    val fontEnabled = enabled && applicability.stylingApplies
    val stylingEnabled = fontEnabled && !followsSystemCaptions
    val styleNote = if (followsSystemCaptions && applicability.geometryApplies) {
        CommonR.string.player_subtitles_systemCaptionsNote
    } else {
        applicability.note
    }
    // Brightness reaches text, image and ASS tracks alike; only a burn-in and
    // system-styled captions are out of its reach.
    val brightnessEnabled = enabled && applicability.brightnessApplies && brightness?.enabled == true
    val labelResources = tvLabelResources()
    val fontSizes = TvSubtitleAppearanceOptions.fontSizes(labelResources)
    val fontFamilies = TvSubtitleAppearanceOptions.fontFamilies(labelResources)
    val backgroundStyles = TvSubtitleAppearanceOptions.backgroundStyles(labelResources)
    val positions = TvSubtitleAppearanceOptions.positions(labelResources)
    val hasTracks = presentation.rows.any { row -> row.identity != SubtitleIdentity.Off }
    val subtitlesOn = presentation.rows.any { row -> row.checked && row.identity != SubtitleIdentity.Off }
    val entersAtPosition = subtitlesOn && position.canMove && openAtPosition

    // Moving between the menu and a page removes the focused row, so focus is
    // handed on explicitly: into a page's first row, or back to the row that
    // opened it. Observed through the rows' own focus, not the panel's.
    val tracksRowFocus = remember { FocusRequester() }
    val secondaryRowFocus = remember { FocusRequester() }
    val appearanceRowFocus = remember { FocusRequester() }
    val brightnessRowFocus = remember { FocusRequester() }
    val pageEntryFocus = remember { FocusRequester() }
    var focusedPageRow by remember { mutableStateOf<String?>(null) }
    var lastPage by remember { mutableStateOf(page) }
    suspend fun moveFocusTo(target: FocusRequester, key: String) {
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { focusedPageRow == key },
        )
    }
    LaunchedEffect(page) {
        val previous = lastPage
        lastPage = page
        if (previous == page) return@LaunchedEffect
        val (target, key) = when (page) {
            HudSubtitlePage.Root -> when (previous) {
                // The list closes on its own when its tracks go; the Tracks
                // row went with them, so focus takes the menu's entry row.
                HudSubtitlePage.Tracks -> if (hasTracks) tracksRowFocus to "root:tracks" else entryFocusRequester to "root:entry"
                HudSubtitlePage.SecondaryTracks -> when {
                    secondary.isNotEmpty() -> secondaryRowFocus to "root:secondary"
                    hasTracks -> tracksRowFocus to "root:tracks"
                    else -> entryFocusRequester to "root:entry"
                }
                HudSubtitlePage.Brightness -> brightnessRowFocus to "root:brightness"
                else -> appearanceRowFocus to "root:appearance"
            }
            else -> pageEntryFocus to "page:entry"
        }
        moveFocusTo(target, key)
    }
    // The track list can empty under the menu (a reload); step out of it.
    LaunchedEffect(hasTracks) {
        if (!hasTracks && page == HudSubtitlePage.Tracks) onPageChange(HudSubtitlePage.Root)
    }
    LaunchedEffect(secondary.isEmpty()) {
        if (secondary.isEmpty() && page == HudSubtitlePage.SecondaryTracks) onPageChange(HudSubtitlePage.Root)
    }
    // The focused track can leave the open list, as an AI subtitle's live row
    // does when the finished one replaces it. Focus then goes to the current
    // choice; otherwise the remote would have nothing to move from.
    val listOpen = page == HudSubtitlePage.Tracks || page == HudSubtitlePage.SecondaryTracks
    val listedRows = if (page == HudSubtitlePage.SecondaryTracks) secondary.map { it.row } else presentation.rows
    val trackIds = listedRows.map { row -> row.stableId }
    var focusedTrack by remember { mutableStateOf<String?>(null) }
    val focusedTrackLeft = focusedTrack != null && focusedTrack !in trackIds
    LaunchedEffect(trackIds) {
        if (focusedTrackLeft && listOpen) moveFocusTo(pageEntryFocus, "page:entry")
    }
    fun Modifier.trackRowFocus(stableId: String) = onFocusChanged { state ->
        if (state.isFocused) {
            focusedTrack = stableId
        } else if (focusedTrack == stableId) {
            focusedTrack = null
        }
    }
    fun Modifier.trackPageFocus(key: String) = onFocusChanged { state ->
        if (state.isFocused) {
            focusedPageRow = key
        } else if (focusedPageRow == key) {
            focusedPageRow = null
        }
    }

    when (page) {
        HudSubtitlePage.Root -> {
            if (hasTracks) {
                HudMenuSection(header = stringResource(CommonR.string.player_hud_tracks)) {
                    HudFocusedSettingRow(
                        label = stringResource(CommonR.string.player_hud_subtitles),
                        value = presentation.rows.firstOrNull { row -> row.checked }
                            ?.let { row -> tvSubtitleRowParts(row.label).title }
                            ?: stringResource(CommonR.string.player_tracks_subtitlesOff),
                        enabled = enabled,
                        focusRequester = tracksRowFocus,
                        entryFocusRequester = entryFocusRequester.takeUnless { entersAtPosition },
                        modifier = Modifier.trackPageFocus("root:tracks")
                            .then(if (entersAtPosition) Modifier else entryModifier),
                        onActivate = { onPageChange(HudSubtitlePage.Tracks) },
                    )
                    secondary.firstOrNull { it.row.checked }?.let { current ->
                        HudFocusedSettingRow(
                            label = stringResource(CommonR.string.player_tracks_secondarySubtitles),
                            value = tvSubtitleRowParts(current.row.label).title,
                            enabled = enabled,
                            focusRequester = secondaryRowFocus,
                            modifier = Modifier.trackPageFocus("root:secondary"),
                            onActivate = { onPageChange(HudSubtitlePage.SecondaryTracks) },
                        )
                    }
                }
            }

            if (onSearchSubtitles != null || onTranslateWithAi != null) {
                // Without tracks, the first of these rows is the menu's entry.
                val translateIsEntry = !hasTracks
                val searchIsEntry = !hasTracks && onTranslateWithAi == null
                val entryRowModifier = entryModifier.trackPageFocus("root:entry")
                HudMenuSection(header = stringResource(CommonR.string.player_hud_findMore)) {
                    if (onTranslateWithAi != null) {
                        HudActionRow(
                            label = stringResource(CommonR.string.player_aiTranslate_title),
                            icon = Icons.Rounded.AutoAwesome,
                            enabled = enabled,
                            entryFocusRequester = entryFocusRequester.takeIf { translateIsEntry },
                            modifier = if (translateIsEntry) entryRowModifier else Modifier,
                            onClick = onTranslateWithAi,
                        )
                    }
                    if (onSearchSubtitles != null) {
                        HudActionRow(
                            label = stringResource(CommonR.string.player_hud_searchOnline),
                            icon = Icons.Rounded.Search,
                            enabled = enabled,
                            entryFocusRequester = entryFocusRequester.takeIf { searchIsEntry },
                            modifier = if (searchIsEntry) entryRowModifier else Modifier,
                            onClick = onSearchSubtitles,
                        )
                    }
                }
            }

            if (hasTracks) {
                HudMenuSection(header = stringResource(CommonR.string.player_tracks_timing)) {
                    val subtitleDelayTitle = stringResource(CommonR.string.player_settings_subtitleDelay)
                    HudFocusedSettingRow(
                        label = stringResource(CommonR.string.player_hud_delay),
                        value = if (subtitleDelayEnabled) {
                            delayLabel(subtitleDelayMs)
                        } else {
                            stringResource(CommonR.string.player_hud_delayUnavailableBurnedIn)
                        },
                        enabled = enabled && subtitleDelayEnabled,
                        onActivate = {
                            onPresentPicker(
                                delayPicker(
                                    title = subtitleDelayTitle,
                                    current = subtitleDelayMs,
                                    from = -2_000,
                                    to = 2_000,
                                    step = 100,
                                    onSet = onSubtitleDelayChanged,
                                ),
                            )
                        },
                    )
                    if (timing != null) {
                        // Swallow, not disable: a running sync or a refusal
                        // would otherwise strand focus on a row that just
                        // stopped being focusable.
                        HudFocusedSettingRow(
                            label = stringResource(CommonR.string.player_tracks_syncToAudio),
                            value = subtitleTimingValue(timing),
                            enabled = enabled,
                            showsChevron = false,
                            onActivate = {
                                if (!timing.forbidden && timing.actionsEnabled && timing.canSync) {
                                    onSyncSubtitle(timing.key)
                                }
                            },
                        )
                        if (timing.canReset) {
                            HudFocusedSettingRow(
                                label = stringResource(CommonR.string.player_tracks_resetTiming),
                                value = "",
                                enabled = enabled,
                                showsChevron = false,
                                onActivate = {
                                    if (!timing.forbidden && timing.actionsEnabled) onResetTiming(timing.key)
                                },
                            )
                        }
                        HudSubtitleTimingDetail(timing)
                    }
                }

                HudMenuSection(header = stringResource(CommonR.string.player_hud_subtitleStyle)) {
                    HudFocusedSettingRow(
                        label = stringResource(CommonR.string.player_hud_subtitleAppearance),
                        value = if (followsSystemCaptions) {
                            stringResource(CommonR.string.player_subtitles_usingDevice)
                        } else {
                            subtitleAppearanceSummary(appearance)
                        },
                        // Size and position are geometry, so the page is useful
                        // even when only geometry applies (image subtitles).
                        enabled = geometryEnabled,
                        focusRequester = appearanceRowFocus,
                        modifier = Modifier.trackPageFocus("root:appearance"),
                        onActivate = { onPageChange(HudSubtitlePage.Appearance) },
                    )
                    val moveOnPicture = position.onMoveOnPicture
                    if (position.offersMove && subtitlesOn && moveOnPicture != null) {
                        HudFocusedSettingRow(
                            label = stringResource(CommonR.string.player_subtitles_move_title),
                            value = subtitlePlacementLabel(position.shownPlacement),
                            enabled = enabled && position.canMove,
                            entryFocusRequester = entryFocusRequester.takeIf { entersAtPosition },
                            modifier = if (entersAtPosition) entryModifier else Modifier,
                            onActivate = moveOnPicture,
                        )
                        HudResetPositionRow(position, enabled)
                        HudNote(stringResource(position.fixedReason ?: CommonR.string.player_subtitles_move_deviceNote))
                    }
                    if (brightness != null) {
                        // One row, as on tvOS: the range on screen and its
                        // level. The page lists every range.
                        val activeRangeName = stringResource(hudBrightnessRangeLabel(brightness.activeRange))
                        HudFocusedSettingRow(
                            label = stringResource(CommonR.string.player_subtitles_brightness),
                            value = if (followsSystemCaptions) {
                                stringResource(CommonR.string.player_subtitles_usingDevice)
                            } else {
                                "$activeRangeName · ${brightness.brightness.forRange(brightness.activeRange)}%"
                            },
                            enabled = brightnessEnabled,
                            focusRequester = brightnessRowFocus,
                            modifier = Modifier.trackPageFocus("root:brightness"),
                            onActivate = { onPageChange(HudSubtitlePage.Brightness) },
                        )
                    }
                    applicability.note?.let { note -> HudNote(stringResource(note)) }
                }
            }
        }

        HudSubtitlePage.Tracks -> {
            val trackCount = presentation.rows.count { row -> row.identity != SubtitleIdentity.Off }
            val subtitlesLabel = stringResource(CommonR.string.player_hud_subtitles)
            HudMenuSection(header = "$subtitlesLabel · ${LocaleFormat.integer(trackCount)}") {
                // Focus lands on the current choice; the first row when nothing is checked.
                val entryRow = presentation.rows.firstOrNull { row -> row.checked && !row.unplayable }
                    ?: presentation.rows.firstOrNull()
                presentation.rows.forEach { row ->
                    key(row.stableId) {
                        HudSubtitleTrackRow(
                            row = row,
                            syncStatus = syncStatus(row.identity)?.text(),
                            enabled = enabled,
                            focusRequester = pageEntryFocus.takeIf { row == entryRow },
                            modifier = Modifier
                                .then(if (row == entryRow) Modifier.trackPageFocus("page:entry") else Modifier)
                                .trackRowFocus(row.stableId),
                            onFocused = { presentation.onFocused(row.stableId) },
                            onSelect = {
                                presentation.onSelect(row.identity)
                                onTrackChosen()
                            },
                        )
                    }
                }
            }
        }

        HudSubtitlePage.SecondaryTracks -> {
            HudMenuSection(header = stringResource(CommonR.string.player_tracks_secondarySubtitles)) {
                secondary.forEach { option ->
                    key(option.row.stableId) {
                        HudSubtitleTrackRow(
                            row = option.row,
                            syncStatus = syncStatus(option.row.identity)?.text(),
                            enabled = enabled,
                            focusRequester = pageEntryFocus.takeIf { option.row.checked },
                            modifier = Modifier
                                .then(if (option.row.checked) Modifier.trackPageFocus("page:entry") else Modifier)
                                .trackRowFocus(option.row.stableId),
                            onFocused = {},
                            onSelect = {
                                option.select()
                                onTrackChosen()
                            },
                        )
                    }
                }
            }
        }

        HudSubtitlePage.Appearance -> {
            HudSubtitlePreview(appearance, position.shownPlacement, brightness = brightness?.effectivePercent ?: 100)
            HudMenuSection(header = stringResource(CommonR.string.player_hud_subtitleAppearance)) {
                // Focus enters on the first row that can take it.
                val entryRow = when {
                    sizeApplies -> CommonR.string.player_subtitles_style_size
                    applicability.stylingApplies -> CommonR.string.player_subtitles_style_font
                    else -> CommonR.string.player_subtitles_style_position
                }
                fun entryFocus(row: Int) = pageEntryFocus.takeIf { row == entryRow }
                fun entryModifier(row: Int) = if (row == entryRow) Modifier.trackPageFocus("page:entry") else Modifier
                val subtitleSizeTitle = stringResource(CommonR.string.player_hud_subtitleSizeTitle)
                HudFocusedSettingRow(
                    label = stringResource(CommonR.string.player_subtitles_style_size),
                    value = TvSubtitleAppearanceOptions.fontSizeLabel(appearance.fontSize, labelResources),
                    enabled = enabled && sizeApplies,
                    focusRequester = entryFocus(CommonR.string.player_subtitles_style_size),
                    modifier = entryModifier(CommonR.string.player_subtitles_style_size),
                    onActivate = {
                        onPresentPicker(
                            HudPickerPresentation(
                                title = subtitleSizeTitle,
                                options = fontSizes.map { HudPickerOption(it.first.name, it.second) },
                                selectedId = appearance.fontSize.name,
                                onSelect = { id ->
                                    fontSizes.firstOrNull { it.first.name == id }?.let { (size) ->
                                        onEditAppearance { it.copy(fontSize = size) }
                                    }
                                },
                            ),
                        )
                    },
                )
                val subtitleFontTitle = stringResource(CommonR.string.player_hud_subtitleFontTitle)
                HudFocusedSettingRow(
                    label = stringResource(CommonR.string.player_subtitles_style_font),
                    value = TvSubtitleAppearanceOptions.fontFamilyLabel(appearance.fontFamily, labelResources),
                    enabled = fontEnabled,
                    focusRequester = entryFocus(CommonR.string.player_subtitles_style_font),
                    modifier = entryModifier(CommonR.string.player_subtitles_style_font),
                    onActivate = {
                        onPresentPicker(
                            HudPickerPresentation(
                                title = subtitleFontTitle,
                                options = fontFamilies.map { HudPickerOption(it.first, it.second) },
                                selectedId = appearance.fontFamily,
                                onSelect = { id ->
                                    fontFamilies.firstOrNull { it.first == id }?.let { (family) ->
                                        onEditAppearance { it.copy(fontFamily = family) }
                                    }
                                },
                            ),
                        )
                    },
                )
                HudSwatchRow(
                    label = stringResource(CommonR.string.player_subtitles_style_textColor),
                    swatches = TEXT_COLOR_SWATCHES,
                    selectedHex = appearance.fontColor,
                    swatchLabel = { hex -> TvSubtitleAppearanceOptions.fontColorLabel(hex, labelResources) },
                    enabled = stylingEnabled,
                    onSelect = { hex -> onEditAppearance { it.copy(fontColor = hex) } },
                )
                if (showTextOpacity) {
                    val textOpacityLabel = stringResource(CommonR.string.player_subtitles_style_textOpacity)
                    HudFocusedSettingRow(
                        label = textOpacityLabel,
                        value = "${appearance.textOpacity}%",
                        enabled = stylingEnabled,
                        onActivate = {
                            onPresentPicker(
                                HudPickerPresentation(
                                    title = textOpacityLabel,
                                    options = TvSubtitleAppearanceOptions.percentOptions(
                                        TEXT_OPACITY_STEPS,
                                        appearance.textOpacity,
                                    ).map { HudPickerOption(it.toString(), "$it%") },
                                    selectedId = appearance.textOpacity.toString(),
                                    onSelect = { id ->
                                        id.toIntOrNull()?.let { percent -> onEditAppearance { it.copy(textOpacity = percent) } }
                                    },
                                ),
                            )
                        },
                    )
                }
                val subtitleBackgroundTitle = stringResource(CommonR.string.player_hud_subtitleBackgroundTitle)
                HudFocusedSettingRow(
                    label = stringResource(CommonR.string.player_subtitles_style_background),
                    value = backgroundStyles.firstOrNull { it.first == appearance.backgroundStyle }?.second
                        ?: appearance.backgroundStyle.name,
                    enabled = stylingEnabled,
                    onActivate = {
                        onPresentPicker(
                            HudPickerPresentation(
                                title = subtitleBackgroundTitle,
                                options = backgroundStyles.map { HudPickerOption(it.first.name, it.second) },
                                selectedId = appearance.backgroundStyle.name,
                                onSelect = { id ->
                                    backgroundStyles.firstOrNull { it.first.name == id }?.let { (style) ->
                                        onEditAppearance { it.copy(backgroundStyle = style) }
                                    }
                                },
                            ),
                        )
                    },
                )
                HudSwatchRow(
                    label = stringResource(CommonR.string.player_subtitles_style_backgroundColor),
                    swatches = BACKGROUND_COLOR_SWATCHES,
                    selectedHex = appearance.backgroundColor,
                    swatchLabel = { hex -> TvSubtitleAppearanceOptions.backgroundColorLabel(hex, labelResources) },
                    enabled = stylingEnabled,
                    onSelect = { hex -> onEditAppearance { it.copy(backgroundColor = hex) } },
                )
                val backgroundOpacityLabel = stringResource(CommonR.string.player_subtitles_style_backgroundOpacity)
                HudFocusedSettingRow(
                    label = backgroundOpacityLabel,
                    value = "${appearance.backgroundOpacity}%",
                    enabled = stylingEnabled,
                    onActivate = {
                        onPresentPicker(
                            HudPickerPresentation(
                                title = backgroundOpacityLabel,
                                options = TvSubtitleAppearanceOptions.percentOptions(
                                    OPACITY_STEPS,
                                    appearance.backgroundOpacity,
                                ).map { HudPickerOption(it.toString(), "$it%") },
                                selectedId = appearance.backgroundOpacity.toString(),
                                onSelect = { id ->
                                    id.toIntOrNull()?.let { percent -> onEditAppearance { it.copy(backgroundOpacity = percent) } }
                                },
                            ),
                        )
                    },
                )
                HudFocusedSettingRow(
                    label = stringResource(CommonR.string.player_hud_subtitleOutline),
                    value = onOffLabel(appearance.textOutline),
                    enabled = stylingEnabled,
                    showsChevron = false,
                    onActivate = { onEditAppearance { it.copy(textOutline = !it.textOutline) } },
                )
                if (appearance.textOutline) {
                    HudSwatchRow(
                        label = stringResource(CommonR.string.player_subtitles_style_outlineColor),
                        swatches = OUTLINE_COLOR_SWATCHES,
                        selectedHex = appearance.textOutlineColor,
                        swatchLabel = { hex -> TvSubtitleAppearanceOptions.outlineColorLabel(hex, labelResources) },
                        enabled = stylingEnabled,
                        onSelect = { hex -> onEditAppearance { it.copy(textOutlineColor = hex) } },
                    )
                }
                val subtitlePositionTitle = stringResource(CommonR.string.player_hud_subtitlePositionTitle)
                HudFocusedSettingRow(
                    label = stringResource(CommonR.string.player_subtitles_style_position),
                    value = positions.firstOrNull { it.first == position.preset }?.second
                        ?: stringResource(CommonR.string.player_subtitles_move_moved),
                    enabled = geometryEnabled,
                    focusRequester = entryFocus(CommonR.string.player_subtitles_style_position),
                    modifier = entryModifier(CommonR.string.player_subtitles_style_position),
                    onActivate = {
                        onPresentPicker(
                            HudPickerPresentation(
                                title = subtitlePositionTitle,
                                options = positions.map { HudPickerOption(it.first.name, it.second) },
                                selectedId = position.preset?.name.orEmpty(),
                                onSelect = { id ->
                                    positions.firstOrNull { it.first.name == id }?.let { (preset) -> position.onPreset(preset) }
                                },
                            ),
                        )
                    },
                )
                if (position.canMove) {
                    val heightLabel = stringResource(CommonR.string.player_subtitles_move_height)
                    HudFocusedSettingRow(
                        label = heightLabel,
                        value = LocaleFormat.integer(position.shownHeight),
                        enabled = enabled && position.canMoveUpAndDown,
                        onActivate = {
                            onPresentPicker(
                                numberPicker(heightLabel, position.shownHeight, SubtitlePlacement.Y_RANGE, position::moveToHeight),
                            )
                        },
                    )
                    val horizontalLabel = stringResource(CommonR.string.player_subtitles_move_horizontal)
                    HudFocusedSettingRow(
                        label = horizontalLabel,
                        value = LocaleFormat.integer(position.shownShift),
                        enabled = enabled,
                        onActivate = {
                            onPresentPicker(
                                numberPicker(horizontalLabel, position.shownShift, SubtitlePlacement.X_RANGE, position::shiftTo),
                            )
                        },
                    )
                    HudResetPositionRow(position, enabled)
                    HudNote(stringResource(CommonR.string.player_subtitles_move_deviceNote))
                }
                styleNote?.let { note -> HudNote(stringResource(note)) }
            }
        }

        HudSubtitlePage.Brightness -> if (brightness != null) {
            HudSubtitlePreview(appearance, position.shownPlacement, brightness = brightness.effectivePercent)
            HudMenuSection(header = stringResource(CommonR.string.player_subtitles_brightness)) {
                // The range on screen first, as on the menu.
                val ranges = listOf(brightness.activeRange) +
                    SubtitleDynamicRange.entries.filter { it != brightness.activeRange }
                ranges.forEachIndexed { index, range ->
                    // Keyed by range so focus stays on the range the user is
                    // on when the active range changes and rows reorder.
                    key(range) {
                        HudBrightnessRow(
                            // "Dolby Vision Brightness" for the range on
                            // screen, "SDR Brightness" for the others (tvOS).
                            label = if (range == brightness.activeRange) {
                                stringResource(
                                    CommonR.string.player_subtitles_brightnessActiveRange,
                                    stringResource(hudBrightnessRangeLabel(range)),
                                )
                            } else {
                                stringResource(hudBrightnessSettingsLabel(range))
                            },
                            range = range,
                            brightness = brightness,
                            enabled = brightnessEnabled,
                            focusRequester = pageEntryFocus.takeIf { index == 0 },
                            modifier = if (index == 0) Modifier.trackPageFocus("page:entry") else Modifier,
                            onPresentPicker = onPresentPicker,
                        )
                    }
                }
                HudFocusedSettingRow(
                    label = stringResource(CommonR.string.settings_subtitles_thisDeviceOnly),
                    value = onOffLabel(brightness.deviceOverride),
                    enabled = brightnessEnabled,
                    showsChevron = false,
                    onActivate = { brightness.onDeviceOverrideChanged(!brightness.deviceOverride) },
                )
                HudNote(
                    stringResource(
                        if (brightness.deviceOverride) CommonR.string.settings_subtitles_thisDeviceOnlyOnCaption
                        else CommonR.string.settings_subtitles_thisDeviceOnlyOffCaption,
                    ),
                )
                HudNote(stringResource(CommonR.string.player_subtitles_brightnessNote))
            }
        }
    }
}

/**
 * Chapters in Playback's place: a strip of cards across the bottom, each the
 * chapter's preview still (a numbered card without one), its start and its
 * title (tvOS HUDChaptersPane). It opens on the current chapter; Select seeks
 * and closes the HUD.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HudChapterStrip(
    chapters: List<VersionChapter>,
    positionSec: Double,
    chapterThumbnail: suspend (Double) -> ImageBitmap?,
    onSelectChapter: (Int) -> Unit,
) {
    val currentIndex = chapters.indexOfLast { it.startSeconds <= positionSec }.coerceAtLeast(0)
    // Where the strip opened, so focus lands there even as playback moves on.
    val openingIndex = remember { currentIndex }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (openingIndex - 1).coerceAtLeast(0))
    val entry = remember { FocusRequester() }
    var entryFocused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = entry::requestFocus,
            isFocused = { entryFocused },
        )
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = TvPlayerChrome.SideInset, end = TvPlayerChrome.SideInset, bottom = HudMenuBottomInset),
        contentAlignment = Alignment.BottomEnd,
    ) {
        LazyRow(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .focusProperties { exit = { FocusRequester.Cancel } }
                .hudPanel(),
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(
                chapters,
                key = { _, chapter -> "${chapter.index}:${chapter.startSeconds}:${chapter.title}" },
                contentType = { _, _ -> "hud-chapter-card" },
            ) { index, chapter ->
                HudChapterCard(
                    number = index + 1,
                    chapter = chapter,
                    isCurrent = index == currentIndex,
                    chapterThumbnail = chapterThumbnail,
                    focusRequester = entry.takeIf { index == openingIndex },
                    onFocusedChange = { focused -> if (index == openingIndex) entryFocused = focused },
                    onSelect = { onSelectChapter(index) },
                )
            }
        }
    }
}

@Composable
private fun HudChapterCard(
    number: Int,
    chapter: VersionChapter,
    isCurrent: Boolean,
    chapterThumbnail: suspend (Double) -> ImageBitmap?,
    focusRequester: FocusRequester?,
    onFocusedChange: (Boolean) -> Unit,
    onSelect: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val colors = hudRowColors(focused = isFocused, current = isCurrent)
    val title = chapterTitle(chapter)
    val time = formatTime(chapter.startSeconds)
    // Only cards the strip has laid out ask for a still.
    val thumbnail by produceState<ImageBitmap?>(initialValue = null, chapter.startSeconds) {
        value = chapterThumbnail(chapter.startSeconds)
    }
    val nowPlaying = stringResource(CommonR.string.player_chapters_nowPlaying)

    Column(
        modifier = Modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged { onFocusedChange(it.isFocused) }
            .clip(RoundedCornerShape(12.dp))
            .background(colors.background)
            .clickable(interactionSource = interactionSource, indication = null) { onSelect() }
            .semantics {
                contentDescription = "$title, $time"
                selected = isCurrent
                if (isCurrent) stateDescription = nowPlaying
            }
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(width = HudChapterCardWidth, height = HudChapterCardHeight)
                .clip(RoundedCornerShape(8.dp)),
        ) {
            val still = thumbnail
            if (still != null) {
                Image(
                    bitmap = still,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(Brush.linearGradient(listOf(Color(0xFF454545), Color(0xFF1A1A1A)))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = LocaleFormat.integer(number, currentNumberLocale(), minDigits = 2),
                        style = TvPlayerType.Title,
                        color = TvPlayerChrome.Paper,
                    )
                }
            }
            Text(
                text = time,
                style = TvPlayerType.Figures.copy(fontWeight = FontWeight.SemiBold),
                color = TvPlayerChrome.Paper,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
        Row(
            modifier = Modifier.width(HudChapterCardWidth),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isCurrent) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = colors.content,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(
                text = title,
                style = TvPlayerType.Row.copy(fontWeight = FontWeight.SemiBold),
                color = colors.content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}


/** Info's two columns: 330 of 736dp on the left, a 26dp gutter, the rest on the right. The panel scrolls them together. */
@Composable
private fun HudColumns(
    left: @Composable ColumnScope.() -> Unit,
    right: @Composable ColumnScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(HudPaneColumnGap),
    ) {
        Column(modifier = Modifier.weight(HudLeftColumnWeight), content = left)
        Column(modifier = Modifier.weight(HudRightColumnWeight), content = right)
    }
}

/**
 * Info pane, laid out as on Apple TV: what is playing on the left, what is
 * reaching the screen on the right. The exact figures are in Stats.
 */
@Composable
private fun HudInfoPane(
    title: String,
    seriesTitle: String?,
    year: Int?,
    overview: String?,
    positionSec: Double,
    durationSec: Double,
    seasonNumber: Int?,
    episodeNumber: Int?,
    /** The series' `episode_labels`; "air_date" (sports) shows [airDate] in place of the numbers. */
    episodeLabels: String? = null,
    airDate: String? = null,
    stats: PlayerStatsSnapshot,
    playbackPlan: PlaybackExecutionPlan?,
    audioLabel: String?,
    subtitleLabel: String,
    chapters: List<VersionChapter>,
) {
    val episodeTag = if (seasonNumber != null && episodeNumber != null) {
        EpisodeLabel.text(seasonNumber, episodeNumber, episodeLabels, airDate, EpisodeCodeStyle.Spaced).text()
    } else {
        null
    }
    val runtimeMinutes = (durationSec / 60).toInt()
    val facts = listOfNotNull(
        year?.let { LocaleFormat.integer(it, currentNumberLocale()) },
        if (runtimeMinutes > 0) hoursMinutesLabel(runtimeMinutes) else null,
    ).joinToString(" · ")
    val sourceLabel = stringResource(CommonR.string.player_hud_source)
    val alternateVersion = stringResource(CommonR.string.player_hud_alternateVersion)
    val videoLabel = stringResource(CommonR.string.player_hud_video)
    val audioRowLabel = stringResource(CommonR.string.player_hud_audio)
    val subtitlesLabel = stringResource(CommonR.string.player_hud_subtitles)
    val playbackLabel = stringResource(CommonR.string.player_hud_playback)
    val playMethod = playMethodLabel(playbackPlan, isOffline = false, LocalResources.current)
    val chapterLabel = stringResource(CommonR.string.player_hud_chapter)
    val currentChapter = currentChapterTitle(chapters, positionSec)
    val streamRows = buildList<Pair<String, String>> {
        playbackPlan?.takeIf {
            it.requestedMediaFileId != null &&
                it.effectiveMediaFileId != null &&
                it.requestedMediaFileId != it.effectiveMediaFileId
        }?.let { add(sourceLabel to alternateVersion) }
        // Names people know, not shouted mimes: "H.264" rather than
        // "AVC1.640029", "DTS-HD" rather than "AUDIO/VND.DTS.HD". Stats keeps
        // the raw strings for anyone who needs them.
        videoCodecShortName(stats.videoCodec)?.let { add(videoLabel to it) }
        (audioLabel ?: audioFormatShortName(stats.audioCodec))?.let { add(audioRowLabel to it) }
        // The adapter's COMMITTED identity, exactly as the Subtitles tab reads
        // it. This used to ask Media3 which text track was selected, which is a
        // different authority — so the two tabs could and did disagree.
        add(subtitlesLabel to subtitleLabel)
        playMethod?.let { add(playbackLabel to it) }
        currentChapter?.let { add(chapterLabel to it) }
    }
    val badges = buildList {
        playbackPlan.validatedHdrBadge()?.let { add(it) }
        stats.resolution?.let { add(it) }
    }

    HudColumns(
        left = {
            HudEyebrow(stringResource(CommonR.string.player_hud_title))
            Column(
                modifier = Modifier.padding(horizontal = HudRowPadding),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                seriesTitle?.takeIf { it.isNotBlank() }?.let {
                    Text(text = it.uppercase(), style = TvPlayerType.Eyebrow)
                }
                Text(
                    text = title.ifBlank { stringResource(CommonR.string.player_hud_nowPlaying) },
                    style = TvPlayerType.DialogTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                episodeTag?.let { Text(text = it, style = TvPlayerType.Row) }
                if (facts.isNotEmpty()) {
                    Text(text = facts, style = TvPlayerType.Figures)
                }
                if (badges.isNotEmpty()) {
                    Row(
                        modifier = Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        badges.forEach { badge -> HudChip(badge) }
                    }
                }
                overview?.takeIf { it.isNotBlank() }?.let {
                    Text(text = it, style = TvPlayerType.Body, modifier = Modifier.padding(top = 4.dp))
                }
            }
        },
        right = {
            HudEyebrow(stringResource(CommonR.string.player_hud_nowPlayingHeading))
            streamRows.forEach { (label, value) ->
                HudReadOnlyRow(label = label, value = value)
            }
        },
    )
}

private fun PlaybackExecutionPlan?.validatedHdrBadge(): String? {
    val claims = this?.claims?.video ?: return null
    return when {
        claims.dolbyVision -> "Dolby Vision"
        claims.hdr10Plus -> "HDR10+"
        claims.hdr10 -> "HDR10"
        claims.hlg -> "HLG"
        else -> null
    }
}

@Composable
private fun currentChapterTitle(chapters: List<VersionChapter>, positionSec: Double): String? {
    if (chapters.isEmpty()) return null
    val current = chapters.lastOrNull { it.startSeconds <= positionSec } ?: return null
    return chapterTitle(current)
}

/** A section label inside a pane, inset to line up with row text. */
@Composable
private fun HudEyebrow(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = HudRowPadding, end = HudRowPadding, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text.displayUppercase(),
            style = TvPlayerType.Eyebrow,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Text(text = trailing, style = TvPlayerType.Figures, maxLines = 1)
        }
    }
}

/** Space between two sections in one column. */
@Composable
private fun HudSectionSpacer() {
    Spacer(modifier = Modifier.height(HudSectionGap))
}

/** A small uppercase tag: SDH, FORCED, a resolution, an HDR format. */
@Composable
private fun HudChip(text: String, onPaper: Boolean = false) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(if (onPaper) TvPlayerChrome.Ink.copy(alpha = 0.10f) else TvPlayerChrome.Chip)
            .padding(horizontal = 5.dp, vertical = 2.dp),
    ) {
        Text(
            text = text.uppercase(),
            style = TvPlayerType.Chip,
            color = if (onPaper) TvPlayerChrome.InkMuted else TvPlayerType.Chip.color,
            maxLines = 1,
        )
    }
}

/**
 * Stats pane: what is playing on the left, whether it is keeping up and the
 * player's internals on the right. Two columns, so each value stays near its
 * label on a wide screen.
 */
@Composable
private fun HudStatsPane(sections: List<PlaybackStatsSection>, modifier: Modifier = Modifier) {
    if (sections.isEmpty()) {
        HudEmptyStatePane(stringResource(CommonR.string.player_hud_statsUnavailable), modifier)
        return
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(HudPaneColumnGap),
    ) {
        listOf(sections.take(1), sections.drop(1)).forEach { column ->
            Column(modifier = Modifier.weight(1f)) {
                column.forEachIndexed { index, section ->
                    if (index > 0) HudSectionSpacer()
                    HudEyebrow(section.title)
                    section.rows.forEach { row ->
                        // The server's warnings are whole sentences.
                        HudReadOnlyRow(label = row.label, value = row.value, maxValueLines = 5)
                    }
                }
            }
        }
    }
}

/**
 * Locale-independent option id for a playback speed. `"%.2f".format(...)` uses
 * the default locale, which on comma-decimal locales emits "1,25" — that never
 * round-trips through `toDoubleOrNull()`, silently no-op'ing the selection.
 * Format with [Locale.ROOT] so the id always matches on commit.
 */
private fun speedOptionId(speed: Double): String =
    String.format(java.util.Locale.ROOT, "%.2f", speed)

/**
 * 1.0 -> "1×", 1.25 -> "1.25×", 2.0 -> "2×": no trailing zero, as on the phone,
 * in the app language's digits and decimal separator. Only the label is
 * localized; [speedOptionId] stays dot-formatted for the commit.
 */
private fun formatTvPlaybackSpeed(speed: Double): String =
    "${LocaleFormat.decimal(speed, maxFractionDigits = 2)}×"

/** Sleep-timer presets (minutes) — mirrors the phone SleepTimerSheet. */
private val SLEEP_TIMER_PRESETS = listOf(15, 30, 45, 60, 90)

@Composable
private fun formatSleepRemaining(totalSeconds: Int): String {
    val s = totalSeconds.coerceAtLeast(0)
    val m = s / 60
    val sec = LocaleFormat.integer(s % 60)
    return if (m > 0) {
        stringResource(CommonR.string.catalog_runtimeMinutesSeconds, LocaleFormat.integer(m), sec)
    } else {
        stringResource(CommonR.string.catalog_runtimeSeconds, sec)
    }
}

@Composable
private fun hoursMinutesLabel(minutes: Int): String = when {
    minutes >= 60 && minutes % 60 != 0 -> stringResource(
        CommonR.string.catalog_runtimeHoursMinutes,
        LocaleFormat.integer(minutes / 60),
        LocaleFormat.integer(minutes % 60),
    )
    minutes >= 60 -> stringResource(CommonR.string.catalog_runtimeHours, LocaleFormat.integer(minutes / 60))
    else -> stringResource(CommonR.string.catalog_runtimeMinutesShort, LocaleFormat.integer(minutes))
}

/** Aspect (video-gravity) option labels — mirrors tvOS VideoGravity. */
@StringRes
private fun fillModeLabel(mode: VideoFillMode): Int = when (mode) {
    VideoFillMode.Fit -> CommonR.string.player_hud_aspectLetterbox
    VideoFillMode.Zoom -> CommonR.string.player_hud_aspectZoom
    VideoFillMode.Stretch -> CommonR.string.player_aspect_stretch
}

@Composable
private fun onOffLabel(value: Boolean): String =
    stringResource(if (value) CommonR.string.options_on else CommonR.string.options_off)

/**
 * A label/value row on the setting-row grid — same padding and type as
 * [HudFocusedSettingRow], no focus, no chevron. For facts that sit beside
 * settings and should line up with them.
 */
@Composable
private fun HudReadOnlyRow(label: String, value: String, maxValueLines: Int = 1) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HudRowHeight)
            .padding(horizontal = HudRowPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Fixed gap, weighted value: a lone weighted spacer collapses to 0dp
        // once the two texts fill the row ("SubtitlesArabic — SRT · Exter…").
        Text(text = label, style = TvPlayerType.Row, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = TvPlayerType.Value,
            maxLines = maxValueLines,
            overflow = TextOverflow.Ellipsis,
            textAlign = LocalLayoutDirection.current.endTextAlign,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Stays focusable at the usual place: disabling it on its own press would
 * strand focus. Also there for a subtitle that can't be moved: it changes the
 * setting, not the track.
 */
@Composable
private fun HudResetPositionRow(position: SubtitlePositionControls, enabled: Boolean) {
    HudFocusedSettingRow(
        label = stringResource(CommonR.string.player_subtitles_move_reset),
        value = "",
        enabled = enabled,
        showsChevron = false,
        onActivate = position.onReset,
    )
}

private fun numberPicker(title: String, current: Int, values: IntRange, onSet: (Int) -> Unit) = HudPickerPresentation(
    title = title,
    options = values.map { HudPickerOption(it.toString(), LocaleFormat.integer(it)) },
    selectedId = current.toString(),
    onSelect = { id -> id.toIntOrNull()?.let(onSet) },
)

/** "White · Box": the two appearance facts a viewer recognizes at a glance. */
@Composable
private fun subtitleAppearanceSummary(appearance: SubtitleAppearance): String {
    val color = TvSubtitleAppearanceOptions.fontColorLabel(appearance.fontColor, tvLabelResources())
    val background = stringResource(
        when (appearance.backgroundStyle) {
            SubtitleBackgroundStylePreset.None -> CommonR.string.player_hud_subtitleBackgroundNone
            SubtitleBackgroundStylePreset.Box -> CommonR.string.player_subtitles_background_box
            SubtitleBackgroundStylePreset.Shadow -> CommonR.string.player_subtitles_background_shadow
            SubtitleBackgroundStylePreset.Outline -> CommonR.string.player_subtitles_background_outline
        },
    )
    return "$color · $background"
}

/** The Timing row's value: the delay in seconds, or what a sync is doing. */
@Composable
private fun subtitleTimingSummary(
    delayMs: Int,
    delayEnabled: Boolean,
    timing: SubtitleTimingActions?,
): String = when {
    timing != null && (timing.busy || timing.inProgress) -> stringResource(CommonR.string.player_hud_working)
    delayEnabled -> delaySecondsLabel(delayMs)
    timing != null -> subtitleTimingValue(timing)
    else -> stringResource(CommonR.string.player_hud_unavailable)
}

/** 0 -> "0.0 s", 300 -> "+0.3 s", -1200 -> "−1.2 s" (true minus sign). */
private fun delaySecondsLabel(valueMs: Int): String {
    val seconds = String.format(LocaleFormat.locale(), "%.1f", kotlin.math.abs(valueMs) / 1000.0)
    return when {
        valueMs > 0 -> "+$seconds s"
        valueMs < 0 -> "−$seconds s"
        else -> "$seconds s"
    }
}

/**
 * A subtitle track's label split for a row: the language as the title, the
 * tags worth scanning for (Forced, SDH, AI) as chips, the rest as detail.
 * Labels arrive as "English — SRT · Forced · External" from
 * [subtitleChoiceLabel], or "English • SRT" from a player-only track.
 */
/**
 * A subtitle row split for layout. [aiKind] names how an AI track was made
 * ("Translation", "Transcription"); the row shows it as an "AI" chip plus the
 * first detail word, since the narrow pane has no room for a longer chip.
 */
internal data class TvSubtitleRowParts(
    val title: String,
    val chips: List<String>,
    val detail: String?,
    val aiKind: String? = null,
)

/**
 * Splits a [subtitleChoiceLabel] into its title, chips and detail. The label
 * writes "Forced" and "SDH" in the app language, so the caller passes those
 * words ([forcedLabel], [sdhLabel]) to find the chips in any language.
 */
internal fun tvSubtitleRowParts(
    label: String,
    forcedLabel: String = "Forced",
    sdhLabel: String = "SDH",
): TvSubtitleRowParts {
    val separator = listOf(" — ", " • ").firstOrNull { it in label }
    val title = separator?.let { label.substringBefore(it) } ?: label
    val facts = separator
        ?.let { label.substringAfter(it) }
        ?.split(" · ", " • ")
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        .orEmpty()
    fun chipName(fact: String): String? =
        TvSubtitleChipNames[fact.lowercase(java.util.Locale.US)] ?: when (fact) {
            forcedLabel -> "Forced"
            sdhLabel -> "SDH"
            else -> null
        }
    val chips = facts.mapNotNull(::chipName)
    val aiKind = facts.firstNotNullOfOrNull { fact -> TvSubtitleAiKinds[fact.lowercase(java.util.Locale.US)] }
    val detail = facts
        .filter { fact -> chipName(fact) == null }
        .joinToString(" · ")
        .ifBlank { null }
    return TvSubtitleRowParts(title = title.trim(), chips = chips.distinct(), detail = detail, aiKind = aiKind)
}

private val TvSubtitleChipNames = mapOf(
    "forced" to "Forced",
    "sdh" to "SDH",
    "cc" to "CC",
    "ai translation" to "AI",
    "ai transcription" to "AI",
)

private val TvSubtitleAiKinds = mapOf(
    "ai translation" to "Translation",
    "ai transcription" to "Transcription",
)

// [TvSubtitleRowParts] keeps the English chip and kind names (tests read
// them); the row shows the catalog text for each.
private val TvSubtitleChipLabels = mapOf(
    "Forced" to CommonR.string.detail_trackForced,
    "SDH" to CommonR.string.detail_trackSdh,
    "CC" to CommonR.string.overlays_subtitles,
    "AI" to CommonR.string.player_hud_subtitleChipAi,
)

private val TvSubtitleAiKindLabels = mapOf(
    "Translation" to CommonR.string.player_hud_subtitleKindTranslation,
    "Transcription" to CommonR.string.player_hud_subtitleKindTranscription,
)

/**
 * One inline subtitle track: a check column, the language with its chips,
 * and the format and source on the right. Select switches to it at once.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HudSubtitleTrackRow(
    row: TvSubtitleHudRow,
    syncStatus: String?,
    enabled: Boolean,
    focusRequester: FocusRequester?,
    onFocused: () -> Unit,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val colors = hudRowColors(focused = isFocused, current = row.checked)
    val forcedLabel = stringResource(CommonR.string.detail_trackForced)
    val sdhLabel = stringResource(CommonR.string.detail_trackSdh)
    val parts = remember(row.label, forcedLabel, sdhLabel) { tvSubtitleRowParts(row.label, forcedLabel, sdhLabel) }
    val unsupportedFormat = stringResource(CommonR.string.subtitle_trackUnsupportedFormat)
    val aiKind = parts.aiKind?.let { kind -> TvSubtitleAiKindLabels[kind]?.let { stringResource(it) } ?: kind }
    val detail = listOfNotNull(
        aiKind,
        row.status ?: unsupportedFormat.takeIf { row.unplayable } ?: syncStatus,
        parts.detail,
    ).joinToString(" · ").ifBlank { null }
    // A track no route can show is listed but, like a disabled setting row,
    // dimmed and out of the D-pad's path.
    val rowAlpha = if (row.unplayable) 0.35f else 1f

    // The checked row is revealed when the pane opens; focus reveals the rest.
    LaunchedEffect(Unit) { if (row.checked) bringIntoViewRequester.bringIntoView() }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoViewRequester)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged { state ->
                if (state.isFocused) {
                    onFocused()
                    scope.launch { bringIntoViewRequester.bringIntoView() }
                }
            }
            .graphicsLayer { alpha = rowAlpha }
            .hudRow(colors.background)
            .clickable(
                enabled = enabled && !row.unplayable,
                interactionSource = interactionSource,
                indication = null,
            ) { onSelect() }
            .semantics { selected = row.checked }
            .padding(horizontal = HudRowPadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HudCheckSlot(checked = row.checked, tint = colors.content)
        // The detail sits at the end of the row ("SRT · External"). One that
        // carries the track's own title and doesn't fit there moves to a
        // second line, as on Apple TV, so the title is never cut short.
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = parts.title,
                    style = TvPlayerType.Row,
                    color = colors.content,
                    modifier = Modifier.weight(1f, fill = false),
                )
                parts.chips.forEach { chip ->
                    Spacer(modifier = Modifier.width(6.dp))
                    HudChip(TvSubtitleChipLabels[chip]?.let { stringResource(it) } ?: chip, onPaper = isFocused)
                }
                Spacer(modifier = Modifier.width(12.dp))
            }
            if (detail != null) {
                Text(
                    text = detail,
                    style = TvPlayerType.RowDetail,
                    color = colors.detail,
                )
            }
        }
    }
}

/**
 * The subtitle sample: a 58dp strip that cuts a window in the panel, so the
 * line is drawn over the picture it will appear on. Updates live as the
 * appearance changes.
 */
@Composable
private fun HudSubtitlePreview(
    appearance: SubtitleAppearance,
    placement: SubtitlePlacement,
    modifier: Modifier = Modifier,
    /** Percent; the sample dims the way the player dims the cue. */
    brightness: Int = 100,
) {
    val safe = appearance.sanitized()
    val decoration = TvSubtitleAppearanceOptions.previewDecoration(safe)
    val fontSize = TvSubtitleAppearanceOptions.previewFontSizeSp(safe.fontSize).coerceAtMost(22f).sp
    val previewText = stringResource(CommonR.string.player_hud_subtitlePreview)
    val fontFamily = ArabicSubtitleTypeface.previewFontFamily(LocalContext.current, safe.fontFamily, previewText)
    val foreground = hexToColor(safe.fontColor).copy(
        alpha = TvSubtitleAppearanceOptions.previewOpacityAlpha(safe.textOpacity, floor = 1),
    ).withSubtitleBrightness(brightness)
    val outline = hexToColor(safe.textOutlineColor).withSubtitleBrightness(brightness)
    val backgroundColor = hexToColor(safe.backgroundColor).copy(
        alpha = if (safe.backgroundStyle == SubtitleBackgroundStylePreset.Box) {
            TvSubtitleAppearanceOptions.previewOpacityAlpha(safe.backgroundOpacity, floor = 0)
        } else {
            0f
        },
    ).withSubtitleBrightness(brightness)
    val textStyle = TvPlayerType.Row.copy(
        fontSize = fontSize,
        lineHeight = fontSize * 1.18f,
        fontFamily = fontFamily,
        fontWeight = FontWeight.SemiBold,
        shadow = if (decoration.shadow) {
            Shadow(color = outline.copy(alpha = 0.9f), offset = Offset(1f, 2f), blurRadius = 5f)
        } else {
            null
        },
    )
    val window = LocalHudPanelWindow.current
    DisposableEffect(window) { onDispose { window?.report(null) } }

    SubtitlePlacementPreview(
        placement = placement,
        titleSafe = TV_TITLE_SAFE_FRACTION,
        modifier = modifier
            .padding(bottom = HudSectionGap)
            .fillMaxWidth()
            .height(58.dp)
            .onGloballyPositioned { window?.report(it) }
            .clip(RoundedCornerShape(HudPreviewCorner))
            // A light veil keeps the sample legible over a bright frame.
            .background(Color.Black.copy(alpha = 0.14f))
            .padding(vertical = 7.dp),
    ) {
        val boxed = safe.backgroundStyle == SubtitleBackgroundStylePreset.Box
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(3.dp))
                .background(backgroundColor)
                .padding(horizontal = if (boxed) 8.dp else 0.dp, vertical = if (boxed) 2.dp else 0.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (decoration.outline) {
                listOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1).forEach { (x, y) ->
                    Text(
                        text = previewText,
                        color = outline,
                        style = textStyle.copy(shadow = null),
                        maxLines = 1,
                        modifier = Modifier.offset(x.dp, y.dp),
                    )
                }
            }
            Text(
                text = previewText,
                color = foreground,
                style = textStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * A row of colour swatches under its label. Swatches stay inline, as on
 * tvOS: a picker of colours would lose the at-a-glance palette.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun HudSwatchRow(
    label: String,
    swatches: List<String>,
    selectedHex: String,
    swatchLabel: (String) -> String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HudRowPadding, vertical = 6.dp)
            // Same 0.35 alpha HudFocusedSettingRow uses for a disabled row.
            .graphicsLayer { alpha = if (enabled) 1f else 0.35f },
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(text = label, style = TvPlayerType.Row, maxLines = 1)
        // Moving into the row lands on the current colour, not on whichever
        // swatch happens to sit under the row the viewer came from.
        val selectedFocus = remember { FocusRequester() }
        val hasSelected = swatches.any { it.equals(selectedHex, ignoreCase = true) }
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusProperties {
                    enter = { if (hasSelected) selectedFocus else FocusRequester.Default }
                }
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            swatches.forEach { hex ->
                val selected = selectedHex.equals(hex, ignoreCase = true)
                StyleColorSwatch(
                    hex = hex,
                    label = swatchLabel(hex),
                    selected = selected,
                    enabled = enabled,
                    focusRequester = selectedFocus.takeIf { selected },
                ) { onSelect(hex) }
            }
        }
    }
}

@Composable
private fun StyleColorSwatch(
    hex: String,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val swatchColor = hexToColor(hex)
    val isLightSwatch = isLightHexColor(hex)
    val checkTint = if (isLightSwatch) Color.Black.copy(alpha = 0.78f) else Color.White
    val selectedDescription = stringResource(CommonR.string.search_filterSelected, label)
    // Focus is a Paper ring outside the swatch, so it reads on any colour.
    Box(
        modifier = Modifier
            .size(32.dp)
            .border(
                width = 2.dp,
                color = if (isFocused) TvPlayerChrome.Paper else Color.Transparent,
                shape = CircleShape,
            )
            .padding(4.dp)
            .clip(CircleShape)
            .background(swatchColor)
            .border(
                width = 1.dp,
                color = if (selected && !isLightSwatch) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.22f),
                shape = CircleShape,
            )
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { onClick() }
            .semantics {
                contentDescription = if (selected) selectedDescription else label
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = checkTint,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/** One range's brightness; Select opens a 10–100% picker. */
@Composable
private fun HudBrightnessRow(
    label: String,
    range: SubtitleDynamicRange,
    brightness: TvHudSubtitleBrightness,
    enabled: Boolean,
    onPresentPicker: (HudPickerPresentation) -> Unit,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    val current = brightness.brightness.forRange(range)
    HudFocusedSettingRow(
        label = label,
        value = "$current%",
        enabled = enabled,
        focusRequester = focusRequester,
        modifier = modifier,
        onActivate = {
            onPresentPicker(
                HudPickerPresentation(
                    title = label,
                    options = TvSubtitleAppearanceOptions.percentOptions(
                        TvSubtitleAppearanceOptions.BRIGHTNESS_PERCENT_STEPS,
                        current,
                    ).reversed().map { HudPickerOption(it.toString(), "$it%") },
                    selectedId = current.toString(),
                    onSelect = { id -> id.toIntOrNull()?.let { brightness.onChange(range, it) } },
                ),
            )
        },
    )
}

private fun hudBrightnessRangeLabel(range: SubtitleDynamicRange): Int =
    TvSubtitleAppearanceOptions.BRIGHTNESS_RANGES.first { it.first == range }.third

/** "SDR Brightness": a range's own setting name. */
@StringRes
private fun hudBrightnessSettingsLabel(range: SubtitleDynamicRange): Int =
    TvSubtitleAppearanceOptions.BRIGHTNESS_RANGES.first { it.first == range }.second

/** A line of explanation under the rows it qualifies. Never takes focus. */
@Composable
private fun HudNote(text: String) {
    Text(
        text = text,
        style = TvPlayerType.RowDetail,
        modifier = Modifier.padding(horizontal = HudRowPadding, vertical = 6.dp),
    )
}

private fun hexToColor(hex: String): Color = try {
    val cleaned = if (hex.startsWith("#")) hex.drop(1) else hex
    Color(0xFF000000.toInt() or (cleaned.toLong(16).toInt() and 0x00FFFFFF))
} catch (_: NumberFormatException) {
    Color.White
}

private fun isLightHexColor(hex: String): Boolean {
    val cleaned = hex.removePrefix("#")
    val value = cleaned.toLongOrNull(16) ?: return false
    val red = ((value shr 16) and 0xFF) / 255.0
    val green = ((value shr 8) and 0xFF) / 255.0
    val blue = (value and 0xFF) / 255.0
    return (red * 0.299 + green * 0.587 + blue * 0.114) > 0.72
}

// Subtitle-appearance option sets are shared with the Settings → Subtitles
// Appearance block via [TvSubtitleAppearanceOptions] so the HUD and Settings
// always offer the identical choices.
private val OPACITY_STEPS = TvSubtitleAppearanceOptions.OPACITY_STEPS
private val TEXT_OPACITY_STEPS = TvSubtitleAppearanceOptions.TEXT_OPACITY_STEPS
private val TEXT_COLOR_SWATCHES = TvSubtitleAppearanceOptions.TEXT_COLOR_SWATCHES
private val BACKGROUND_COLOR_SWATCHES = TvSubtitleAppearanceOptions.BACKGROUND_COLOR_SWATCHES
private val OUTLINE_COLOR_SWATCHES = TvSubtitleAppearanceOptions.OUTLINE_COLOR_SWATCHES

/** Signed delay label — matches the phone's formatDelayMs (true minus sign). */
private fun delayLabel(valueMs: Int): String =
    when {
        valueMs > 0 -> "+$valueMs ms"
        valueMs < 0 -> "−${-valueMs} ms"
        else -> "0 ms"
    }

/**
 * Full-width action row for HUD panes: an icon, a label, a chevron. A true
 * click target: an explicit Select press is required (focus-driven commit
 * would fire dialogs during plain traversal).
 */
@Composable
private fun HudActionRow(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    /** The menu's entry point, when this row is its first. */
    entryFocusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val colors = hudRowColors(focused = isFocused)
    val rowAlpha = if (enabled) 1f else 0.35f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .then(if (entryFocusRequester != null) Modifier.focusRequester(entryFocusRequester) else Modifier)
            .graphicsLayer { alpha = rowAlpha }
            .hudRow(colors.background)
            .clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { onClick() }
            .padding(horizontal = HudRowPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = colors.content, modifier = Modifier.size(19.dp))
        Spacer(modifier = Modifier.width(9.dp))
        Text(
            text = label,
            style = TvPlayerType.Row,
            color = colors.content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        HudChevron(colors.chevron)
    }
}

/** What a row looks like at rest, when it is the current choice, and focused. */
private data class HudRowColors(
    val background: Color,
    val content: Color,
    val detail: Color,
    val chevron: Color,
)

private fun hudRowColors(focused: Boolean, current: Boolean = false): HudRowColors = when {
    focused -> HudRowColors(
        background = TvPlayerChrome.Paper,
        content = TvPlayerChrome.Ink,
        detail = TvPlayerChrome.InkMuted,
        chevron = TvPlayerChrome.Ink.copy(alpha = 0.45f),
    )
    current -> HudRowColors(
        background = TvPlayerChrome.Selected,
        content = TvPlayerChrome.Paper,
        detail = TvPlayerChrome.Graphite,
        chevron = TvPlayerChrome.Faint,
    )
    else -> HudRowColors(
        background = Color.Transparent,
        content = TvPlayerChrome.Paper,
        detail = TvPlayerChrome.Graphite,
        chevron = TvPlayerChrome.Faint,
    )
}

/** The shared row ground, filled by state. */
private fun Modifier.hudRow(background: Color): Modifier =
    heightIn(min = HudRowHeight)
        .clip(RoundedCornerShape(HudRowCorner))
        .background(background)

/** The leading check column, kept even when empty so labels line up. */
@Composable
private fun HudCheckSlot(checked: Boolean, tint: Color) {
    Box(modifier = Modifier.width(HudCheckColumn + 8.dp), contentAlignment = Alignment.CenterStart) {
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun HudChevron(tint: Color) {
    Icon(
        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        contentDescription = null,
        tint = tint,
        modifier = Modifier
            .padding(start = 4.dp)
            .offset(x = 4.dp)
            .size(18.dp),
    )
}

/**
 * Fades content at whichever edge it can scroll past, instead of cutting a
 * row in half at the panel's edge. Nothing fades when nothing scrolls.
 */
private fun Modifier.hudFadingEdges(
    state: ScrollableState,
    top: Dp = 16.dp,
    bottom: Dp = 36.dp,
): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        if (state.canScrollBackward) {
            drawRect(
                brush = Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, endY = top.toPx()),
                size = size.copy(height = top.toPx()),
                blendMode = BlendMode.DstIn,
            )
        }
        if (state.canScrollForward) {
            val height = bottom.toPx()
            drawRect(
                brush = Brush.verticalGradient(
                    0f to Color.Black,
                    1f to Color.Transparent,
                    startY = size.height - height,
                    endY = size.height,
                ),
                topLeft = Offset(0f, size.height - height),
                size = size.copy(height = height),
                blendMode = BlendMode.DstIn,
            )
        }
    }

/**
 * Empty pane used only for tabs that remain useful when their optional picker
 * data is empty, or for transient Stats rendering if analytics data disappears
 * between tab selection and composition.
 */
@Composable
private fun HudEmptyStatePane(message: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 110.dp)
            .padding(18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = message, style = TvPlayerType.Body)
    }
}

@Composable
private fun chapterTitle(chapter: VersionChapter): String =
    chapter.title.ifBlank {
        stringResource(CommonR.string.options_chapterNumbered, LocaleFormat.integer(chapter.index + 1))
    }


// ---------------------------------------------------------------------------
// Reusable tvOS row→picker-dialog primitives
// ---------------------------------------------------------------------------

/** An option in a [HudPickerDialog]. [colorHex] draws an inline swatch. */
internal data class HudPickerOption(
    val id: String,
    val label: String,
    val colorHex: String? = null,
    /** A short second line under the label, such as a subtitle's sync status. */
    val detail: String? = null,
    /** A short value at the row's end, such as "1×" beside "Normal" or a bitrate. */
    val trailing: String? = null,
    /** False lists the option dimmed, out of focus and Select. */
    val enabled: Boolean = true,
)

/**
 * A request to present a picker in a menu's place. Built by a menu row and
 * handed to the HUD, which owns the single active-picker slot.
 */
internal data class HudPickerPresentation(
    val title: String,
    /** Names where the picker came from ("Playback"); the HUD fills in its menu. */
    val eyebrow: String? = null,
    val options: List<HudPickerOption>,
    val selectedId: String,
    val focusedId: String = selectedId,
    val closeOnSelect: Boolean = true,
    /** Choosing closes the whole HUD: set for a menu's own rows, not a style page's. */
    val dismissesHud: Boolean = false,
    val onFocused: (String) -> Unit = {},
    val onSelect: (String) -> Unit,
)

/**
 * The Timing row's value: the refusal or failure when there is one, else the
 * sync state. The refusal is shortened to fit the row; the line under it says
 * it in full.
 */
@Composable
private fun subtitleTimingValue(timing: SubtitleTimingActions): String = when {
    timing.forbidden -> stringResource(CommonR.string.player_hud_syncNotAllowed)
    timing.busy -> stringResource(CommonR.string.player_hud_working)
    else -> (timing.error ?: timing.statusLabel)?.text() ?: stringResource(CommonR.string.player_hud_notSynced)
}

/**
 * What the Timing row cannot fit: a running sync's progress and phase, the
 * last result, what a sync does, or why the actions are missing. It never
 * takes focus.
 */
@Composable
private fun HudSubtitleTimingDetail(timing: SubtitleTimingActions) {
    val modifier = Modifier.padding(horizontal = HudRowPadding, vertical = 4.dp)
    val percent = timing.percent
    if (timing.inProgress && percent != null) {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TvSyncProgressBar(percent = percent)
            timing.phaseLabel?.let { HudTimingText(it.text()) }
        }
    }
    val message = if (timing.forbidden) {
        SubtitleTimingActions.FORBIDDEN_MESSAGE to null
    } else {
        timing.error?.let { it to Color(0xFFFCA5A5) }
            ?: timing.result?.let { it.text to if (it.warning) Color(0xFFFDE68A) else null }
            ?: timing.note?.let { it to null }
    }
    message?.let { (text, color) -> HudTimingText(text.text(), color, modifier) }
}

@Composable
private fun HudTimingText(text: String, color: Color? = null, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = color ?: TvPlayerChrome.Graphite,
        style = TvPlayerType.RowDetail,
        modifier = modifier,
    )
}

/** A delay picker, opened from a menu's own row, so a choice closes the HUD. */
private fun delayPicker(
    title: String,
    current: Int,
    from: Int,
    to: Int,
    step: Int,
    onSet: (Int) -> Unit,
): HudPickerPresentation {
    val values = (generateSequence(from) { it + step }.takeWhile { it <= to } + current)
        .toSortedSet()
    return HudPickerPresentation(
        title = title,
        options = values.map { HudPickerOption(it.toString(), delayLabel(it)) },
        selectedId = current.toString(),
        dismissesHud = true,
        onSelect = { id -> id.toIntOrNull()?.let(onSet) },
    )
}

/**
 * Drill-in setting row: label, current value, chevron, inverting to Paper on
 * focus. Activating (Select) runs [onActivate], which the caller wires to
 * present a [HudPickerDialog] or a page. Mirrors tvOS `HUDFocusedSettingRow`.
 */
@Composable
internal fun HudFocusedSettingRow(
    label: String,
    value: String,
    enabled: Boolean = true,
    colorHex: String? = null,
    focusRequester: FocusRequester? = null,
    /**
     * A second requester for the same row — the pane's entry point, which the
     * HUD card's custom `enter` routes a Down from the rail to. Separate from
     * [focusRequester] so a pane can keep its own handle on the row too.
     */
    entryFocusRequester: FocusRequester? = null,
    /**
     * False for a toggle row: Select flips the value in place, so there is no
     * drill-in to advertise. Mirrors tvOS HUDToggleRow (showsChevron: false).
     */
    showsChevron: Boolean = true,
    modifier: Modifier = Modifier,
    onActivate: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    // Own focus requester so the HUD can return focus to this row after the
    // picker it opens is dismissed (registered via LocalHudPickerReturnFocus).
    val selfFocusRequester = remember { FocusRequester() }
    val registerPickerReturnFocus = LocalHudPickerReturnFocus.current

    val colors = hudRowColors(focused = isFocused)
    val rowAlpha = if (enabled) 1f else 0.35f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .focusRequester(selfFocusRequester)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .then(if (entryFocusRequester != null) Modifier.focusRequester(entryFocusRequester) else Modifier)
            .graphicsLayer { alpha = rowAlpha }
            .hudRow(colors.background)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
            ) {
                registerPickerReturnFocus?.invoke(selfFocusRequester)
                onActivate()
            }
            .padding(horizontal = HudRowPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A single weighted spacer used to be the only thing between label and
        // value. Compose measures unweighted children first, so once the two
        // texts filled the row that spacer resolved to 0dp and they abutted
        // ("BackgroundNo background", "SubtitlesDanish — SRT · E…").
        //
        // Now the gap is fixed and unconditional, and the value region carries
        // the weight: it still right-aligns, but it is the side that gives way
        // and ellipsizes when the row is cramped.
        Text(
            text = label,
            style = TvPlayerType.Row,
            color = colors.content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        ) {
            if (colorHex != null) {
                Box(
                    modifier = Modifier
                        .size(11.dp)
                        .clip(CircleShape)
                        .background(hexToColor(colorHex))
                        .border(0.5.dp, Color.White.copy(alpha = 0.45f), CircleShape),
                )
            }
            // Weighted so the swatch and chevron are measured first and the
            // value is what gives way. Unweighted, a long value consumes the
            // width and squeezes the trailing chevron toward zero.
            // fill = false keeps short values grouped against the right edge.
            Text(
                text = value,
                style = TvPlayerType.Value,
                color = colors.detail,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (showsChevron) HudChevron(colors.chevron)
        }
    }
}

/**
 * Modal option list mirroring tvOS `HUDPickerDialog`: an opaque card with an
 * eyebrow naming where it came from, a title, and the options, each with a
 * leading check column so the check stays visible on a focused row. The card
 * sizes to its options up to the room it is given, and scrolls past that.
 * Focus auto-lands on the selected option and scrolls it into view, Select
 * commits the option and closes (or runs [onCommit]), and Back closes
 * (handled by the HUD's key handler). Options commit on explicit Select, not
 * focus, so D-pad traversal doesn't change the value.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun HudPickerDialog(
    presentation: HudPickerPresentation,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** Runs instead of [onClose] after a choice; the HUD passes its own close. */
    onCommit: (() -> Unit)? = null,
) {
    val options = presentation.options
    // An action menu has no current choice, so nothing is marked selected.
    val selectedIndex = options.indexOfFirst { it.id == presentation.selectedId }
    val focusedIndex = options.indexOfFirst { it.id == presentation.focusedId }
        .takeIf { it >= 0 }
        ?: selectedIndex.coerceAtLeast(0)
    val focusRequester = remember { FocusRequester() }
    val listScroll = rememberScrollState()

    // Auto-focus the selected option on appear. Because every option is in the
    // focus graph, Compose's scroll container brings that focused row onscreen.
    val optionFocusModifier = rememberTvContentInitialFocus(
        target = focusRequester,
        contentKey = presentation.title,
    )

    Box(
        modifier = modifier
            .then(optionFocusModifier)
            .width(HudPickerWidth)
            .heightIn(max = 470.dp)
            .hudPanel()
            .focusGroup()
            .focusProperties { exit = { FocusRequester.Cancel } }
            .padding(start = 14.dp, end = 14.dp, top = 20.dp, bottom = 14.dp),
    ) {
        Column {
            Column(modifier = Modifier.padding(start = HudRowPadding, end = HudRowPadding, bottom = 12.dp)) {
                presentation.eyebrow?.let { eyebrow ->
                    Text(
                        text = eyebrow.displayUppercase(),
                        style = TvPlayerType.Eyebrow,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                Text(text = presentation.title, style = TvPlayerType.DialogTitle)
            }
            // Fully compose this modal list, also with a hundred heights, so every D-pad destination is
            // present in the focus graph. A lazy list made below-fold rows look
            // like the end of the modal and either trapped or leaked focus.
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .hudFadingEdges(listScroll)
                    .verticalScroll(listScroll),
            ) {
                options.forEachIndexed { index, option ->
                    key(option.id) {
                        HudPickerOptionRow(
                            option = option,
                            isSelected = index == selectedIndex,
                            focusRequester = if (index == focusedIndex) focusRequester else null,
                            onFocused = { presentation.onFocused(option.id) },
                            onSelect = {
                                presentation.onSelect(option.id)
                                if (presentation.closeOnSelect) (onCommit ?: onClose)()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HudPickerOptionRow(
    option: HudPickerOption,
    isSelected: Boolean,
    focusRequester: FocusRequester?,
    onFocused: () -> Unit,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val colors = hudRowColors(focused = isFocused, current = isSelected)
    val rowAlpha = if (option.enabled) 1f else 0.35f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = rowAlpha }
            .hudRow(colors.background)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .bringIntoViewRequester(bringIntoViewRequester)
            .onFocusChanged { state ->
                if (state.isFocused) {
                    onFocused()
                    scope.launch { bringIntoViewRequester.bringIntoView() }
                }
            }
            .clickable(enabled = option.enabled, interactionSource = interactionSource, indication = null) { onSelect() }
            .semantics { this.selected = isSelected }
            .padding(horizontal = HudRowPadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HudCheckSlot(checked = isSelected, tint = colors.content)
        if (option.colorHex != null) {
            Box(
                modifier = Modifier
                    .padding(end = 8.dp)
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(hexToColor(option.colorHex))
                    .border(0.5.dp, Color.White.copy(alpha = 0.45f), CircleShape),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = option.label,
                style = TvPlayerType.Row,
                color = colors.content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            option.detail?.let { detail ->
                Text(
                    text = detail,
                    style = TvPlayerType.RowDetail,
                    color = colors.detail,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        option.trailing?.let { trailing ->
            Text(
                text = trailing,
                style = TvPlayerType.Value,
                color = colors.detail,
                maxLines = 1,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }
}

private fun formatTime(seconds: Double): String {
    if (seconds <= 0 || seconds.isNaN()) return LocaleFormat.clock(0, 0, 0)
    val total = seconds.toInt()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return LocaleFormat.clock(h, m, s)
}

/** The label each intro-skip mode is offered under; the copy is contract-fixed. */
@StringRes
private fun introSkipModeLabel(mode: IntroSkipMode): Int = when (mode) {
    IntroSkipMode.NEVER -> CommonR.string.settings_introSkip_never
    IntroSkipMode.ASK -> CommonR.string.settings_introSkip_ask
    IntroSkipMode.ALWAYS -> CommonR.string.settings_introSkip_always
}

/** Declaration order, wrapping: never -> ask -> always -> never. */
private fun IntroSkipMode.next(): IntroSkipMode =
    IntroSkipMode.entries[(ordinal + 1) % IntroSkipMode.entries.size]
