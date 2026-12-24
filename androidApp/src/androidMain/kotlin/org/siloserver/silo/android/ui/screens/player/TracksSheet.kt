package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.subtitle.SecondarySubtitles
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.playback.SubtitleTimingActions
import org.siloserver.silo.player.formatSubtitleTrackDisplayLabel
import org.siloserver.silo.player.orderTraits
import org.siloserver.silo.player.subtitleDisplayOrder

/** The two HUD buttons share track rows and actions, but open separate lists. */
enum class TrackPicker { Subtitles, Audio }

@Composable
fun TracksSheet(
    picker: TrackPicker?,
    audioTracks: List<AudioTrack>,
    selectedAudioIndex: Int,
    subtitles: List<PlayerSubtitleInfo>,
    selectedSubtitleIndex: Int,
    /** The subtitle language whose tracks lead the list; null when there is none. */
    preferredSubtitleLanguage: String?,
    onSelectAudio: (Int) -> Unit,
    onSelectSubtitle: (Int) -> Unit,
    onDismiss: () -> Unit,
    showSearchAction: Boolean = false,
    showTranslateAction: Boolean = false,
    onSearchSubtitles: () -> Unit = {},
    onTranslateWithAi: () -> Unit = {},
    subtitleStatus: (PlayerSubtitleInfo) -> UiText? = { null },
    timingActions: SubtitleTimingActions? = null,
    onSyncSubtitle: (String) -> Unit = {},
    onResetTiming: (String) -> Unit = {},
    tabletopPaneHeight: Dp? = null,
    /** The AI subtitle on screen while it is being made, in place of the selected one. */
    liveSubtitleLabel: String? = null,
    secondarySubtitles: SecondarySubtitles.State = SecondarySubtitles.State(),
    /** Null for off. */
    onSelectSecondarySubtitle: (PlayerSubtitleInfo?) -> Unit = {},
) {
    if (picker == null) return

    val controller = rememberPlayerMenuController(onDismiss)
    fun choose(select: () -> Unit) {
        select()
        controller.dismiss()
    }
    var showTiming by rememberSaveable(picker) { mutableStateOf(false) }
    val trackStrings = trackLabelStrings()

    PlayerMenu(controller = controller, tabletopPaneHeight = tabletopPaneHeight) {
        if (showTiming && timingActions != null) {
            PlayerPanelHeader(
                title = stringResource(CommonR.string.player_tracks_timing),
                onClose = { controller.dismiss() },
                onBack = { showTiming = false },
                backDescription = stringResource(CommonR.string.player_tracks_backToTracks),
            )
            PlayerMenuScrollColumn(horizontalPadding = 12.dp) {
                Spacer(Modifier.height(8.dp))
                SubtitleTimingGroup(
                    actions = timingActions,
                    onSync = { onSyncSubtitle(timingActions.key) },
                    onReset = { onResetTiming(timingActions.key) },
                )
            }
            return@PlayerMenu
        }

        PlayerPanelHeader(
            title = stringResource(
                if (picker == TrackPicker.Audio) CommonR.string.player_tracks_audio else CommonR.string.player_tracks_subtitles,
            ),
            onClose = { controller.dismiss() },
        )
        when (picker) {
            TrackPicker.Subtitles -> {
                val languageLocale = LocaleFormat.interfaceLocale()
                // Rows move, but each keeps its place in [subtitles]: that is what is selected.
                val order = remember(subtitles, preferredSubtitleLanguage, languageLocale) {
                    subtitleDisplayOrder(
                        subtitles.map(PlayerSubtitleInfo::orderTraits),
                        preferredSubtitleLanguage,
                        languageLocale,
                    )
                }
                PlayerMenuScrollColumn {
                    PlayerTrackRow(
                        title = stringResource(CommonR.string.player_tracks_subtitlesOff),
                        selected = selectedSubtitleIndex == -1 && liveSubtitleLabel == null,
                        onClick = { choose { onSelectSubtitle(-1) } },
                    )
                    if (liveSubtitleLabel != null) {
                        PlayerTrackRow(title = liveSubtitleLabel, selected = true, onClick = { controller.dismiss() })
                    }
                    val unsupportedFormat = stringResource(CommonR.string.subtitle_trackUnsupportedFormat)
                    @Composable
                    fun SubtitleRow(
                        subtitle: PlayerSubtitleInfo,
                        index: Int,
                        selected: Boolean,
                        enabled: Boolean,
                        revealSelected: Boolean = true,
                        onSelect: () -> Unit,
                    ) {
                        // A track no route can show stays listed, disabled, so
                        // the rows keep their places and the viewer sees why.
                        val status = if (subtitle.unplayable) unsupportedFormat else subtitleStatus(subtitle)?.text()
                        val presentation = subtitleTrackPresentation(subtitle, index, trackStrings, status)
                        PlayerTrackRow(
                            title = presentation.title,
                            chips = presentation.chips + presentation.formatAndSource,
                            detail = presentation.detail,
                            maxLines = Int.MAX_VALUE,
                            selected = selected,
                            enabled = enabled,
                            revealSelected = revealSelected,
                            onClick = { choose(onSelect) },
                        )
                    }
                    order.forEach { index ->
                        val subtitle = subtitles[index]
                        SubtitleRow(
                            subtitle = subtitle,
                            index = index,
                            selected = index == selectedSubtitleIndex && liveSubtitleLabel == null,
                            enabled = !subtitle.unplayable,
                            onSelect = { onSelectSubtitle(index) },
                        )
                    }
                    if (secondarySubtitles.choices.isNotEmpty()) {
                        PlayerSectionHeader(stringResource(CommonR.string.player_tracks_secondarySubtitles))
                        PlayerTrackRow(
                            title = stringResource(CommonR.string.player_tracks_subtitlesOff),
                            selected = secondarySubtitles.selected == null,
                            revealSelected = false,
                            onClick = { choose { onSelectSecondarySubtitle(null) } },
                        )
                        subtitleDisplayOrder(
                            secondarySubtitles.choices.map(PlayerSubtitleInfo::orderTraits),
                            preferredSubtitleLanguage,
                            languageLocale,
                        ).map(secondarySubtitles.choices::get).forEach { subtitle ->
                            SubtitleRow(
                                subtitle = subtitle,
                                index = subtitles.indexOf(subtitle),
                                selected = subtitle == secondarySubtitles.selected,
                                enabled = subtitle != secondarySubtitles.primary,
                                revealSelected = false,
                                onSelect = { onSelectSecondarySubtitle(subtitle) },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                if (showSearchAction || showTranslateAction || timingActions != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (showSearchAction) {
                            PlayerFooterButton(
                                icon = Icons.Rounded.Search,
                                label = stringResource(CommonR.string.player_tracks_findMore),
                                onClick = { controller.dismiss(then = onSearchSubtitles) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (showTranslateAction) {
                            PlayerFooterButton(
                                icon = Icons.Rounded.AutoAwesome,
                                label = stringResource(CommonR.string.player_tracks_translate),
                                onClick = { controller.dismiss(then = onTranslateWithAi) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (timingActions != null) {
                            PlayerFooterButton(
                                icon = Icons.Rounded.Schedule,
                                label = stringResource(CommonR.string.player_tracks_timing),
                                onClick = { showTiming = true },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            TrackPicker.Audio -> PlayerMenuScrollColumn {
                audioTracks.forEachIndexed { index, track ->
                    val presentation = audioTrackPresentation(track, index, trackStrings)
                    PlayerTrackRow(
                        title = presentation.title,
                        detail = presentation.detail,
                        selected = index == selectedAudioIndex,
                        onClick = { choose { onSelectAudio(index) } },
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/**
 * "Sync to audio" and "Reset timing" for the selected subtitle, stored or a
 * file next to the media, with a running sync's progress and the last result.
 * Anyone who can play the file may retime it; after a refusal (demo mode) the
 * actions give way to a short explanation.
 */
@Composable
private fun SubtitleTimingGroup(
    actions: SubtitleTimingActions,
    onSync: () -> Unit,
    onReset: () -> Unit,
) {
    if (actions.forbidden) {
        PlayerFootnote(SubtitleTimingActions.FORBIDDEN_MESSAGE.text())
        return
    }
    if (actions.canSync || actions.canReset) {
        PlayerGroup {
            if (actions.canSync) {
                PlayerActionRow(
                    icon = Icons.Rounded.Sync,
                    label = stringResource(
                        if (actions.inProgress) CommonR.string.player_tracks_syncing else CommonR.string.player_tracks_syncToAudio,
                    ),
                    onClick = onSync,
                    enabled = actions.actionsEnabled,
                )
            }
            if (actions.canReset) {
                PlayerActionRow(
                    icon = Icons.Rounded.Restore,
                    label = stringResource(CommonR.string.player_tracks_resetTiming),
                    onClick = onReset,
                    enabled = actions.actionsEnabled,
                    separator = actions.canSync,
                )
            }
        }
    }
    if (actions.inProgress) {
        SyncProgressRow(
            percent = actions.percent ?: 0,
            label = actions.phaseLabel?.text(),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
    actions.result?.let { result ->
        TimingMessage(result.text.text(), color = if (result.warning) TimingWarningColor else null)
    }
    actions.note?.let { TimingMessage(it.text(), color = PlayerChrome.Faint) }
    actions.error?.let { TimingMessage(it.text(), color = MaterialTheme.colorScheme.error) }
}

private val TimingWarningColor = Color(0xFFFDE68A).copy(alpha = 0.85f)

@Composable
private fun TimingMessage(text: String, color: Color? = null) {
    Text(
        text = text,
        style = PlayerType.Footnote.copy(color = color ?: PlayerChrome.Graphite),
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp),
    )
}

internal fun subtitleTrackLabel(sub: PlayerSubtitleInfo, index: Int): String =
    formatSubtitleTrackDisplayLabel(
        rawLabel = sub.label,
        language = sub.language,
        codecOrMime = sub.codec,
        isForced = sub.forced == true,
        index = index,
    )
