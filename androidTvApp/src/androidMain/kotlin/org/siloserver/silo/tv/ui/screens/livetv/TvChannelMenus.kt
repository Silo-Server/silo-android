package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveTrack
import org.siloserver.silo.common.livetv.LiveTvControls
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.HudActionRow
import org.siloserver.silo.tv.ui.screens.player.HudAspectRow
import org.siloserver.silo.tv.ui.screens.player.HudFocusedSettingRow
import org.siloserver.silo.tv.ui.screens.player.HudInfoPanel
import org.siloserver.silo.tv.ui.screens.player.HudMenuPanel
import org.siloserver.silo.tv.ui.screens.player.HudMenuSection
import org.siloserver.silo.tv.ui.screens.player.HudPickerDialog
import org.siloserver.silo.tv.ui.screens.player.HudPickerOption
import org.siloserver.silo.tv.ui.screens.player.HudPickerOptionRow
import org.siloserver.silo.tv.ui.screens.player.HudPickerPresentation
import org.siloserver.silo.tv.ui.screens.player.HudPickerWidth
import org.siloserver.silo.tv.ui.screens.player.HudSleepTimerRow
import org.siloserver.silo.tv.ui.screens.player.HudStatsPanel
import org.siloserver.silo.tv.ui.screens.player.LocalHudMenuAnchor
import org.siloserver.silo.tv.ui.screens.player.LocalHudPickerReturnFocus
import org.siloserver.silo.tv.ui.screens.player.TvPlayerMenu
import org.siloserver.silo.tv.ui.screens.player.chapterIndexAt
import org.siloserver.silo.tv.ui.screens.player.formatScrubberTime
import org.siloserver.silo.tv.ui.screens.player.hoursMinutesLabel
import org.siloserver.silo.tv.ui.screens.player.hudMenuInsets
import org.siloserver.silo.tv.ui.screens.player.labelRes
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.screens.player.tvChapterTitle

/** What the open menu shows in its own place: a choice of values, or the stats. */
@Stable
internal class TvChannelMenuState {
    var picker by mutableStateOf<HudPickerPresentation?>(null)
    var stats by mutableStateOf(false)

    /** The program's chapters that [picker] offers. Another program has others, or none. */
    var chapters: List<VersionChapter>? = null

    val isCovered: Boolean get() = picker != null || stats

    fun reset() {
        picker = null
        stats = false
        chapters = null
    }

    /** One level back. False when the menu itself is next. */
    fun back(): Boolean = isCovered.also { if (it) reset() }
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
    span: () -> LiveSpan?,
    sleepTimer: SleepTimerController,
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
            // Unless the program changed, and with it the rows.
            if (!from.claimFocusOrReport(target = "channel_menu", action = "back_from_choice")) {
                entry.claimFocusOrReport(target = "channel_menu", action = "row_is_gone")
            }
        }
    }
    LaunchedEffect(picture.chapters) {
        if (state.chapters != null && state.chapters != picture.chapters) state.reset()
    }
    CompositionLocalProvider(
        LocalHudMenuAnchor provides with(LocalDensity.current) { anchorPx.toDp() },
        LocalHudPickerReturnFocus provides { openedFrom = it },
    ) {
        when (menu) {
            TvPlayerMenu.Info -> ChannelDetails(controls, picture, description, onClose)
            TvPlayerMenu.Audio, TvPlayerMenu.Subtitles -> HudMenuPanel(hidden = false) {
                HudMenuSection(stringResource(menu.labelRes)) {
                    Tracks(if (menu == TvPlayerMenu.Audio) picture.audio else picture.subtitles, entry, entryModifier, onClose)
                }
            }
            TvPlayerMenu.Playback -> {
                val sleep by sleepTimer.state.collectAsState()
                val enabled = !state.isCovered
                val chapters = picture.chapters
                HudMenuPanel(hidden = state.isCovered) {
                    HudMenuSection(stringResource(R.string.player_hud_playback)) {
                        if (chapters.isNotEmpty()) {
                            val current = chapterIndexAt(chapters, span()?.position ?: 0.0)
                            val title = stringResource(R.string.options_tabChapters)
                            val notAired = stringResource(R.string.tv_player_notAired)
                            val names = chapters.map { tvChapterTitle(it) }
                            HudFocusedSettingRow(
                                label = title, value = names[current], enabled = enabled,
                                entryFocusRequester = entry, modifier = entryModifier,
                                onActivate = {
                                    val live = span()?.live ?: 0.0
                                    state.chapters = chapters
                                    state.picker = HudPickerPresentation(
                                        title = title,
                                        options = chapters.mapIndexed { index, chapter ->
                                            val aired = chapter.startSeconds <= live
                                            HudPickerOption(
                                                id = index.toString(), label = names[index],
                                                labelLines = 4,
                                                detail = notAired.takeUnless { aired },
                                                trailing = formatScrubberTime(chapter.startSeconds),
                                                enabled = aired,
                                            )
                                        },
                                        selectedId = current.toString(),
                                        dismissesHud = true,
                                        onSelect = { id -> id.toIntOrNull()?.let(chapters::getOrNull)?.let { onSeek(it.startSeconds) } },
                                    )
                                },
                            )
                        }
                        HudAspectRow(
                            picture.fillMode, { picture.fillMode = it }, enabled, { state.picker = it },
                            entryFocusRequester = entry.takeIf { chapters.isEmpty() },
                            modifier = if (chapters.isEmpty()) entryModifier else Modifier,
                        )
                        HudSleepTimerRow(sleep, sleepTimer::start, sleepTimer::cancel, enabled) { state.picker = it }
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
                if (state.stats) HudStatsPanel(picture.stats())
                state.picker?.let { picker ->
                    Box(Modifier.fillMaxSize().hudMenuInsets(HudPickerWidth), contentAlignment = AbsoluteAlignment.BottomLeft) {
                        HudPickerDialog(picker, onClose = state::reset, onCommit = onClose.takeIf { picker.dismissesHud })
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
