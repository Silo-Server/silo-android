package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import org.siloserver.silo.common.R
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
import org.siloserver.silo.tv.ui.screens.player.HudSectionSpacer
import org.siloserver.silo.tv.ui.screens.player.HudSleepTimerRow
import org.siloserver.silo.tv.ui.screens.player.HudStatsPane
import org.siloserver.silo.tv.ui.screens.player.HudStatsPanel
import org.siloserver.silo.tv.ui.screens.player.LocalHudMenuAnchor
import org.siloserver.silo.tv.ui.screens.player.LocalHudPickerReturnFocus
import org.siloserver.silo.tv.ui.screens.player.TvPlayerMenu
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.player.chapterIndexAt
import org.siloserver.silo.tv.ui.screens.player.formatScrubberTime
import org.siloserver.silo.tv.ui.screens.player.hudMenuInsets
import org.siloserver.silo.tv.ui.screens.player.labelRes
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
            TvPlayerMenu.Info -> HudInfoPanel(onSelect = onClose) { ChannelDetails(controls, picture, description) }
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

@Composable
private fun ChannelDetails(controls: LiveTvControls, picture: TvChannelPicture, description: String?) {
    val program = controls.program
    val format = controls.format
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(controls.title, style = TvPlayerType.Title)
        program?.let { format.episodeLine(it.program) }?.let { Text(it, style = TvPlayerType.Row) }
        Text(
            listOfNotNull(
                LiveTvFormat.channelName(controls.station),
                program?.let { format.timeRange(it.startMs, it.endMs) },
                format.zoneName().takeIf { format.showsZoneLine },
            ).joinToString(" · "),
            style = TvPlayerType.RowDetail,
        )
        if (!description.isNullOrBlank()) Text(description, style = TvPlayerType.Body, modifier = Modifier.padding(top = 8.dp))
        controls.next?.let {
            Text(
                stringResource(R.string.tv_player_next, format.upNext(it)),
                style = TvPlayerType.Row, modifier = Modifier.padding(top = 8.dp),
            )
        }
        HudSectionSpacer()
        HudStatsPane(picture.stats())
    }
}
