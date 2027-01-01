package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveTrack
import org.siloserver.silo.common.livetv.LiveTvControls
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.HudActionRow
import org.siloserver.silo.tv.ui.screens.player.HudAspectRow
import org.siloserver.silo.tv.ui.screens.player.HudInfoPanel
import org.siloserver.silo.tv.ui.screens.player.HudMenuPanel
import org.siloserver.silo.tv.ui.screens.player.HudMenuSection
import org.siloserver.silo.tv.ui.screens.player.HudPickerDialog
import org.siloserver.silo.tv.ui.screens.player.HudPickerOption
import org.siloserver.silo.tv.ui.screens.player.HudPickerOptionRow
import org.siloserver.silo.tv.ui.screens.player.HudPickerPresentation
import org.siloserver.silo.tv.ui.screens.player.HudPickerWidth
import org.siloserver.silo.tv.ui.screens.player.HudQualityRow
import org.siloserver.silo.tv.ui.screens.player.HudSleepTimerRow
import org.siloserver.silo.tv.ui.screens.player.HudStatsPanel
import org.siloserver.silo.tv.ui.screens.player.HudSubtitlePage
import org.siloserver.silo.tv.ui.screens.player.HudSubtitlesMenu
import org.siloserver.silo.tv.ui.screens.player.LocalHudMenuAnchor
import org.siloserver.silo.tv.ui.screens.player.LocalHudPickerReturnFocus
import org.siloserver.silo.tv.ui.screens.player.TvHudSubtitleBrightness
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerMenu
import org.siloserver.silo.tv.ui.screens.player.TvPlayerPictureCard
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.player.TvPlayerViewModel
import org.siloserver.silo.tv.ui.screens.player.buildTvSecondarySubtitleOptions
import org.siloserver.silo.tv.ui.screens.player.buildTvSubtitleHudOptions
import org.siloserver.silo.tv.ui.screens.player.buildTvSubtitleHudPresentation
import org.siloserver.silo.tv.ui.screens.player.chapterIndexAt
import org.siloserver.silo.tv.ui.screens.player.formatScrubberTime
import org.siloserver.silo.tv.ui.screens.player.hoursMinutesLabel
import org.siloserver.silo.tv.ui.screens.player.hudMenuInsets
import org.siloserver.silo.tv.ui.screens.player.labelRes
import org.siloserver.silo.tv.ui.screens.player.outerShadow
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.tv.ui.screens.player.tvChapterTitle
import org.siloserver.silo.tv.ui.screens.player.tvLabelResources
import org.siloserver.silo.tv.ui.theme.LeftToRight
import org.siloserver.silo.tv.ui.theme.TvSmoothBringIntoViewSpec

/** What the open menu shows in its own place: a choice of values, the chapters, the stats or a page of Subtitles. */
@Stable
internal class TvChannelMenuState {
    var picker by mutableStateOf<HudPickerPresentation?>(null)
    var showsChapters by mutableStateOf(false)
    var stats by mutableStateOf(false)
    var subtitlePage by mutableStateOf(HudSubtitlePage.Root)

    val isCovered: Boolean get() = picker != null || showsChapters || stats

    fun reset() {
        picker = null
        showsChapters = false
        stats = false
        subtitlePage = HudSubtitlePage.Root
    }

    /** One level back. False when the menu itself is next. */
    fun back(): Boolean {
        when {
            picker != null -> picker = null
            isCovered || subtitlePage != HudSubtitlePage.Root -> reset()
            else -> return false
        }
        return true
    }
}

/** The menus above a channel's buttons, and all about its program. */
@Composable
internal fun TvChannelMenu(
    menu: TvPlayerMenu,
    state: TvChannelMenuState,
    /** Where its button starts. */
    anchorPx: Int,
    controls: LiveTvControls,
    picture: TvChannelPicture,
    description: String?,
    sleepTimer: SleepTimerController,
    /** Null where there is no other device. */
    onOpenRooms: (() -> Unit)?,
    onSeek: (Double) -> Unit,
    onClose: () -> Unit,
) {
    val entry = remember(menu) { FocusRequester() }
    var entryFocused by remember(menu) { mutableStateOf(false) }
    // The row that opened a choice, for the way back from it.
    var openedFrom by remember(menu) { mutableStateOf<FocusRequester?>(null) }
    val entryModifier = Modifier.onFocusChanged { entryFocused = it.isFocused }
    LaunchedEffect(menu, state.isCovered) {
        if (menu == TvPlayerMenu.Info || state.isCovered) return@LaunchedEffect
        val from = openedFrom
        if (from == null) {
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = entry::requestFocus,
                isFocused = { entryFocused },
            )
        } else {
            // The rows take focus again once they are back on screen.
            repeat(2) { withFrameNanos { } }
            // Unless the program or its stream changed, and with it the rows.
            if (!from.claimFocusOrReport(target = "channel_menu", action = "back_from_choice")) {
                entry.claimFocusOrReport(target = "channel_menu", action = "row_is_gone")
            }
        }
    }
    // Another program has its own player: a choice left open would still act on the last one.
    LaunchedEffect(picture.library) {
        state.picker = null
        state.subtitlePage = HudSubtitlePage.Root
    }
    // Another program has other chapters, or none.
    LaunchedEffect(picture.chapters) { state.showsChapters = false }
    // Before a live channel plays there is nothing to tell.
    val hasStats = controls.station.mode != "live" || controls.status.hasPicture
    LaunchedEffect(hasStats) {
        if (hasStats) return@LaunchedEffect
        state.stats = false
        openedFrom = null
        if (menu == TvPlayerMenu.Playback && !state.isCovered) entry.claimFocusOrReport(target = "channel_menu", action = "stats_are_gone")
    }
    CompositionLocalProvider(
        LocalHudMenuAnchor provides with(LocalDensity.current) { anchorPx.toDp() },
        LocalHudPickerReturnFocus provides { openedFrom = it },
    ) {
        when (menu) {
            TvPlayerMenu.Info -> ChannelDetails(controls, picture, description, onClose)
            TvPlayerMenu.Audio, TvPlayerMenu.Subtitles -> HudMenuPanel(hidden = state.isCovered) {
                val library = picture.library
                if (menu == TvPlayerMenu.Subtitles && library != null) {
                    LibrarySubtitles(library, state, entry, entryModifier, onClose)
                } else {
                    HudMenuSection(stringResource(menu.labelRes)) {
                        Tracks(if (menu == TvPlayerMenu.Audio) picture.audio else picture.subtitles, entry, entryModifier, onClose)
                    }
                }
            }
            TvPlayerMenu.Playback -> {
                val sleep by sleepTimer.state.collectAsState()
                val enabled = !state.isCovered
                val chapters = picture.chapters
                val aspect: @Composable (isEntry: Boolean) -> Unit = { isEntry ->
                    HudAspectRow(
                        picture.fillMode, picture.chooseFillMode, enabled, { state.picker = it },
                        entryFocusRequester = entry.takeIf { isEntry }, modifier = if (isEntry) entryModifier else Modifier,
                    )
                }
                HudMenuPanel(hidden = state.isCovered) {
                    if (chapters.isNotEmpty()) {
                        val chaptersRow = remember { FocusRequester() }
                        HudActionRow(
                            label = stringResource(R.string.options_tabChapters),
                            icon = Icons.Rounded.ViewCarousel,
                            enabled = enabled,
                            focusRequester = chaptersRow,
                            entryFocusRequester = entry,
                            modifier = entryModifier,
                        ) {
                            openedFrom = chaptersRow
                            state.showsChapters = true
                        }
                    }
                    picture.library?.let { library ->
                        val ui by library.presentationState.collectAsState()
                        val hasQualities = ui.videoQualities.isNotEmpty()
                        HudMenuSection(stringResource(R.string.options_tabVideo)) {
                            if (hasQualities) {
                                val isEntry = chapters.isEmpty()
                                HudQualityRow(
                                    ui.videoQualities, ui.videoQualityPreference, { library.switchQuality(it) }, enabled, { state.picker = it },
                                    entryFocusRequester = entry.takeIf { isEntry }, modifier = if (isEntry) entryModifier else Modifier,
                                )
                            }
                            aspect(chapters.isEmpty() && !hasQualities)
                        }
                    }
                    HudMenuSection(stringResource(R.string.player_hud_playback)) {
                        if (picture.library == null) aspect(chapters.isEmpty())
                        onOpenRooms?.let {
                            HudActionRow(stringResource(R.string.remote_devices_title), icon = RoomsIcon, enabled = enabled, onClick = it)
                        }
                        HudSleepTimerRow(sleep, sleepTimer::start, sleepTimer::cancel, enabled) { state.picker = it }
                        if (hasStats) {
                            val statsRow = remember { FocusRequester() }
                            HudActionRow(
                                label = stringResource(R.string.options_tabStats),
                                icon = Icons.Rounded.BarChart,
                                enabled = enabled,
                                focusRequester = statsRow,
                            ) {
                                openedFrom = statsRow
                                state.stats = true
                            }
                        }
                    }
                }
                if (state.stats) HudStatsPanel(picture.stats())
                if (state.showsChapters && chapters.isNotEmpty()) {
                    ChapterStrip(chapters, controls.actions.span) {
                        onSeek(it.startSeconds)
                        onClose()
                    }
                }
            }
        }
        state.picker?.let { picker ->
            Box(Modifier.fillMaxSize().hudMenuInsets(HudPickerWidth), contentAlignment = AbsoluteAlignment.BottomLeft) {
                HudPickerDialog(picker, onClose = { state.picker = null }, onCommit = onClose.takeIf { picker.dismissesHud })
            }
        }
    }
}

/**
 * The library player's own menu. Without search and AI: what they find or make is added to the library, and
 * watching a channel changes nothing there. Nor does it sync a track, so there is no such row either.
 */
@Composable
private fun LibrarySubtitles(
    library: TvPlayerViewModel,
    state: TvChannelMenuState,
    entry: FocusRequester,
    entryModifier: Modifier,
    onClose: () -> Unit,
) {
    val ui by library.presentationState.collectAsState()
    val resources = tvLabelResources()
    val options = remember(ui.subtitleUrls, ui.subtitleTracks, ui.preferredTextLanguage, resources) {
        buildTvSubtitleHudOptions(ui.subtitleUrls, ui.subtitleTracks, ui.preferredTextLanguage, resources)
    }
    var focusedId by remember { mutableStateOf<String?>(null) }
    val presentation = buildTvSubtitleHudPresentation(
        options = options,
        committedIdentity = ui.committedSubtitleIdentity,
        pendingIdentity = ui.pendingSubtitleIdentity,
        hudOpen = true,
        focusedStableId = focusedId,
        resources = resources,
        onSelect = library::selectSubtitleOption,
        onFocused = { focusedId = it },
    )
    val secondary by library.secondarySubtitleState.collectAsState()
    val delayMs by library.subtitleDelayMs.collectAsState()
    val appearance by library.subtitleAppearance.collectAsState()
    val textOpacity by library.subtitleTextOpacitySupported.collectAsState()
    val sync by library.hudSubtitleSync.collectAsState()
    val brightness = library.subtitleBrightnessState
    val matchesDevice by brightness.matchesDevice.collectAsState()
    val brightnessSupported by brightness.supported.collectAsState()
    val storedBrightness by brightness.brightness.collectAsState()
    val activeRange by brightness.activeDynamicRange.collectAsState()
    val effectiveBrightness by brightness.effectiveBrightness.collectAsState()
    val brightnessOverride by brightness.deviceOverride.collectAsState()
    HudSubtitlesMenu(
        presentation = presentation,
        secondary = buildTvSecondarySubtitleOptions(
            secondary, ui.subtitleUrls, ui.preferredTextLanguage, resources, library::selectSecondarySubtitle,
        ),
        page = state.subtitlePage,
        onPageChange = { state.subtitlePage = it },
        onTrackChosen = onClose,
        subtitleDelayMs = delayMs,
        subtitleDelayEnabled = presentation.committedIdentity !is SubtitleIdentity.ServerBurnIn,
        onSubtitleDelayChanged = library::onSubtitleDelayChanged,
        appearance = appearance,
        onEditAppearance = library::onEditSubtitleAppearance,
        followsSystemCaptions = matchesDevice,
        showTextOpacity = textOpacity,
        brightness = if (!brightnessSupported) null else TvHudSubtitleBrightness(
            brightness = storedBrightness,
            activeRange = activeRange,
            effectivePercent = effectiveBrightness,
            deviceOverride = brightnessOverride,
            enabled = !matchesDevice,
            onChange = brightness::setBrightness,
            onDeviceOverrideChanged = brightness::setDeviceOverride,
        ),
        onPaneShown = {},
        onSearchSubtitles = null,
        onTranslateWithAi = null,
        timing = null,
        syncStatus = sync::statusFor,
        onSyncSubtitle = {},
        onResetTiming = {},
        entryFocusRequester = entry,
        entryModifier = entryModifier,
        enabled = state.picker == null,
        onPresentPicker = { state.picker = it },
    )
}

private val ChapterStripPicture = DpSize(128.dp, 72.dp)

/** A picture card with one line for its name, and the room around it. */
internal val ChapterStripHeight = 116.dp

/**
 * The chapters of a scheduled channel's program, side by side in the menu's place. Without pictures: they would
 * show scenes the channel has yet to air. One that hasn't aired leads to live.
 */
@OptIn(ExperimentalComposeUiApi::class) // focusProperties exit
@Composable
private fun ChapterStrip(chapters: List<VersionChapter>, span: () -> LiveSpan?, onSelect: (VersionChapter) -> Unit) {
    val latestSpan by rememberUpdatedState(span)
    // Chapters go on airing while the strip is open.
    val now by produceState(latestSpan(), chapters) {
        while (true) {
            delay(1_000)
            value = latestSpan()
        }
    }
    val current = chapterIndexAt(chapters, now?.position ?: 0.0)
    val start = remember(chapters) { current }
    val list = rememberLazyListState()
    val entry = remember { FocusRequester() }
    var entryFocused by remember { mutableStateOf(false) }
    LaunchedEffect(chapters) {
        list.scrollToItem(start)
        withFrameNanos { }
        // In the middle, as far as the row's ends allow.
        list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == start }?.let { card ->
            val room = list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset
            list.scrollToItem(start, -(room - card.size) / 2)
        }
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = entry::requestFocus,
            isFocused = { entryFocused },
        )
    }
    val width = LocalConfiguration.current.screenWidthDp.dp - TvPlayerChrome.SideInset * 2
    val shape = RoundedCornerShape(16.dp)
    Box(Modifier.fillMaxSize().hudMenuInsets(width), contentAlignment = AbsoluteAlignment.BottomLeft) {
        LeftToRight {
            CompositionLocalProvider(LocalBringIntoViewSpec provides TvSmoothBringIntoViewSpec) {
                LazyRow(
                    state = list,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(ChapterStripHeight)
                        .outerShadow(shape)
                        .clip(shape)
                        .background(TvPlayerChrome.PanelGlass)
                        .border(1.dp, TvPlayerChrome.GlassStroke, shape)
                        .focusProperties { exit = { FocusRequester.Cancel } }
                        .focusGroup(),
                ) {
                    itemsIndexed(chapters) { index, chapter ->
                        val aired by remember(chapter) { derivedStateOf { chapter.startSeconds <= (now?.live ?: 0.0) } }
                        TvPlayerPictureCard(
                            title = tvChapterTitle(chapter),
                            caption = null,
                            badge = formatScrubberTime(chapter.startSeconds),
                            isCurrent = index == current,
                            onClick = { onSelect(chapter) },
                            focus = if (index != start) Modifier else Modifier.focusRequester(entry).onFocusChanged { entryFocused = it.isFocused },
                            size = ChapterStripPicture,
                            titleLines = 1,
                            plays = index == current,
                            note = if (aired) null else stringResource(R.string.tv_player_notAired),
                        ) {
                            Box(
                                Modifier.matchParentSize().background(Brush.linearGradient(listOf(Color(0xFF454545), Color(0xFF1A1A1A)))),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    LocaleFormat.integer(index + 1, currentNumberLocale()),
                                    style = TvPlayerType.Title,
                                    modifier = Modifier.alpha(if (aired) 1f else 0.45f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Tracks(tracks: List<LiveTrack>, entry: FocusRequester, entryModifier: Modifier, onClose: () -> Unit) {
    val start = tracks.indexOfFirst { it.selected }.coerceAtLeast(0)
    tracks.forEachIndexed { index, track ->
        key(index) {
            HudPickerOptionRow(
                option = HudPickerOption(id = index.toString(), label = track.name),
                isSelected = track.selected,
                focusRequester = entry.takeIf { index == start },
                modifier = if (index == start) entryModifier else Modifier,
                onFocused = {},
                onSelect = {
                    track.select()
                    onClose()
                },
            )
        }
    }
}

/** All about the program. A scheduled channel plays a title of the library, and says what the library does of it. */
@Composable
private fun ChannelDetails(controls: LiveTvControls, picture: TvChannelPicture, description: String?, onClose: () -> Unit) {
    val program = controls.program
    val format = controls.format
    val channel = LiveTvFormat.channelName(controls.station)
    val time = program?.let { format.zonedTimeRange(it.startMs, it.endMs) }
    if (program == null || controls.station.mode == "live") {
        HudInfoPanel(
            title = controls.title,
            facts = listOf(listOf(program?.let { format.episodeLine(it.program) }), listOf(channel), listOf(time)),
            overview = description, stats = picture.stats, onSelect = onClose,
        )
        return
    }
    val summary = program.summary
    val season = program.seasonNumber
    val episode = program.episodeNumber
    val code = if (season == null || episode == null) null else EpisodeLabel.code(season, episode, EpisodeCodeStyle.Spaced).text()
    val title = program.episodeTitle ?: summary?.title?.ifBlank { null } ?: program.heading
    val year = (summary?.year ?: program.program.year)?.takeIf { it > 0 }?.let { LocaleFormat.integer(it, currentNumberLocale()) }
    val runtime = summary?.runtime?.takeIf { it > 0 }?.let { hoursMinutesLabel(it) }
    HudInfoPanel(
        title = title,
        facts = listOf(listOf(program.heading.takeIf { it != title }, code), listOf(year, runtime), listOf(channel, time)),
        overview = description, stats = picture.stats, onSelect = onClose,
    )
}
