package org.siloserver.silo.android.ui.screens.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.PlaybackStatsContext
import org.siloserver.silo.common.player.PlaybackStatsSection
import org.siloserver.silo.common.player.sections
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.player.trackLanguageDisplayName

@Composable
fun PlaybackStatsSheet(
    isVisible: Boolean,
    sections: List<PlaybackStatsSection>,
    onDismiss: () -> Unit,
    // Back affordance: hands over to the settings menu (wired in PlayerOverlay).
    onBack: (() -> Unit)? = null,
    tabletopPaneHeight: Dp? = null,
) {
    if (!isVisible) return

    val controller = rememberPlayerMenuController(onDismiss)

    PlayerMenu(controller = controller, tabletopPaneHeight = tabletopPaneHeight) {
        PlayerPanelHeader(
            title = stringResource(CommonR.string.player_stats_title),
            onClose = { controller.dismiss() },
            onBack = onBack?.let { back -> { controller.dismiss(then = back) } },
            backDescription = stringResource(CommonR.string.player_menu_backToSettings),
        )
        PlayerMenuScrollColumn(horizontalPadding = 12.dp) {
            if (sections.isEmpty()) {
                PlayerGroup {
                    StatsRow(label = stringResource(CommonR.string.player_stats_waiting), value = "", separator = false)
                }
            }
            sections.forEach { section ->
                PlayerSectionHeader(section.title)
                PlayerGroup {
                    section.rows.forEachIndexed { index, (label, value) ->
                        StatsRow(label = label, value = value, separator = index > 0 && label.isNotEmpty())
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun StatsRow(label: String, value: String, separator: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .playerGroupSeparator(separator)
            .heightIn(min = 40.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = PlayerType.RowDetail.copy(fontSize = PlayerType.Value.fontSize),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Column(modifier = Modifier.weight(1.4f)) {
            Text(
                text = value,
                style = PlayerType.Value.copy(color = PlayerChrome.Paper),
                textAlign = TextAlign.End,
                // The server's warnings are whole sentences.
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The stats as this phone knows them now; [PlaybackStatsSection]s only, so the sheet just draws. */
@Composable
internal fun PlayerViewModel.PlayerUiState.statsSections(
    speed: Double,
    secondarySubtitle: PlayerSubtitleInfo?,
): List<PlaybackStatsSection> {
    val strings = trackLabelStrings()
    val subtitles = subtitleTrackShortLabel(subtitleTracks.getOrNull(selectedSubtitleIndex), selectedSubtitleIndex, strings)
        ?: stringResource(CommonR.string.player_tracks_subtitlesOff)
    val secondary = subtitleTrackShortLabel(secondarySubtitle, subtitleTracks.indexOf(secondarySubtitle), strings)
    return stats.sections(
        PlaybackStatsContext(
            plan = playbackPlan,
            isOffline = playsLocalFile,
            container = container,
            audioLanguage = trackLanguageDisplayName(
                audioTracks.getOrNull(selectedAudioIndex)?.language,
                strings.languageLocale,
            ),
            subtitles = secondary
                ?.let { stringResource(CommonR.string.player_stats_subtitlesWithSecondary, subtitles, it) }
                ?: subtitles,
            speed = speed,
            isPlaying = isPlaying,
            isPaused = isPaused,
            hasEnded = upNextVideoEnded,
            bufferedAheadSeconds = (bufferedPosition - position).takeIf { streamUrl != null },
        ),
        LocalResources.current,
    )
}

/** A download plays, not a stream. */
internal val PlayerViewModel.PlayerUiState.playsLocalFile: Boolean
    get() = streamUrl?.let { it.startsWith("file://") || it.startsWith("content://") } == true
