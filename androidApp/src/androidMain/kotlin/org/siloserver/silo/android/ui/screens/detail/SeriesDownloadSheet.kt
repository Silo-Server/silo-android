package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.theme.DarkOutline
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.common.R as CommonR

/** What to download. It names the episode or season, so a choice can't come to mean another one. */
internal sealed interface SeriesDownloadScope {
    data class Episode(val contentId: String) : SeriesDownloadScope
    data class Season(val number: Int) : SeriesDownloadScope
    data object All : SeriesDownloadScope
}

/** What the series page has on screen, and how much of it is already on this device. */
internal class SeriesDownloadTarget(
    val seriesTitle: String,
    /** The selected episode, null when none is selected or its details have not arrived. */
    val episodeId: String?,
    /** Named as on its card. */
    val episodeTitle: String,
    val episodeState: DetailDownloadState,
    /** Null for a season the library has none of. */
    val season: Season?,
    val isSeasonDownloaded: Boolean,
    val isSeriesDownloaded: Boolean,
    /** The selected episode's versions. For a season or series, the one picked is what every episode should match. */
    val versions: DownloadVersions?,
)

/** Why the server refused a season or series, and the choice it refused. */
internal class SeriesDownloadRefusal(
    val scope: SeriesDownloadScope,
    val fileId: Int?,
    val quality: DownloadQuality,
    val reason: UiText,
)

private class ScopeOption(val scope: SeriesDownloadScope, val title: String, val detail: String, val enabled: Boolean)

/**
 * The series Download action: this episode, the season on screen or every
 * episode, in a version and quality the server takes for it.
 */
@Composable
internal fun SeriesDownloadSheet(
    target: SeriesDownloadTarget,
    offersSeason: Boolean,
    /** Whether a season or series can be downloaded in a quality other than Original. */
    offersBatchQuality: Boolean,
    offersBatchVersion: Boolean,
    qualities: List<DownloadQuality>,
    defaultQuality: DownloadQuality,
    qualityLabel: @Composable (DownloadQuality) -> String,
    availableBytes: Long,
    isSending: Boolean,
    /** Shown while the choice it is about is still the one picked. */
    refusal: SeriesDownloadRefusal?,
    onDownload: (SeriesDownloadScope, FileVersion?, DownloadQuality) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = scopeOptions(target, offersSeason)
    var pickedScope by remember { mutableStateOf(options.firstOrNull { it.enabled }?.scope) }
    // What was picked can finish downloading meanwhile. Then nothing is picked: another choice is the viewer's to make.
    val scope = options.firstOrNull { it.scope == pickedScope && it.enabled }?.scope
    val isEpisode = scope is SeriesDownloadScope.Episode

    // The episode's versions can load, or change, while the sheet is open.
    val pickedVersion = remember(target.episodeId) { mutableStateOf<DownloadVersionPick?>(null) }
    val choice = remember(pickedVersion, target.versions?.versions?.map { it.fileId }) {
        target.versions?.let { DownloadVersionChoice(it, pickedVersion) }
    }
    val showsVersions = target.versions?.versions.orEmpty().size > 1 && (isEpisode || offersBatchVersion)

    var pickedQuality by remember { mutableStateOf(defaultQuality) }
    val offeredQualities = if (isEpisode || offersBatchQuality) qualities else listOf(DownloadQuality.Original)
    val quality = pickedQuality.takeIf { it in offeredQualities } ?: offeredQualities.first()

    DownloadSheetScaffold(
        title = target.seriesTitle,
        confirmEnabled = scope != null && (!isEpisode || choice?.version != null),
        isWorking = isSending,
        problem = refusal?.takeIf { it.scope == scope && it.fileId == choice?.version?.fileId && it.quality == quality }?.reason?.text(),
        onConfirm = { if (scope != null) onDownload(scope, choice?.version, quality) },
        onDismiss = onDismiss,
    ) {
        DownloadSheetSection(title = null) {
            options.forEachIndexed { index, option ->
                if (index > 0) HorizontalDivider(color = DarkOutline)
                SiloMenuItem(
                    label = option.title,
                    detail = option.detail,
                    checked = option.scope == scope,
                    enabled = option.enabled,
                    onClick = { pickedScope = option.scope },
                )
            }
        }
        // One episode's size would read as the total of a season or series.
        if (choice != null && showsVersions) DownloadVersionSections(choice, showsSizes = isEpisode)
        DownloadQualitySection(
            qualities = offeredQualities,
            selected = quality,
            qualityLabel = qualityLabel,
            footer = stringResource(
                when {
                    isEpisode -> CommonR.string.downloads_options_qualityFooter
                    !offersBatchQuality -> CommonR.string.downloads_seriesSheet_batchOriginal
                    quality != DownloadQuality.Original -> CommonR.string.downloads_seriesSheet_skipUnconvertible
                    else -> CommonR.string.downloads_options_qualityFooter
                },
            ),
            onSelect = { pickedQuality = it },
        )
        val episodeVersion = choice?.version.takeIf { isEpisode }
        if (episodeVersion != null) {
            IncludedMediaSection(episodeVersion)
            Column(
                modifier = Modifier.padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DownloadSizeLines(episodeVersion, quality, availableBytes)
            }
        }
    }
}

@Composable
private fun scopeOptions(target: SeriesDownloadTarget, offersSeason: Boolean): List<ScopeOption> {
    val resources = localizedResources()
    val downloaded = stringResource(CommonR.string.detail_downloaded)
    return buildList {
        if (target.episodeId != null && target.versions != null) {
            add(
                ScopeOption(
                    scope = SeriesDownloadScope.Episode(target.episodeId),
                    title = target.episodeTitle,
                    detail = when {
                        target.episodeState.isDownloaded -> downloaded
                        target.episodeState.progress != null -> stringResource(CommonR.string.downloads_status_downloading)
                        else -> stringResource(CommonR.string.downloads_seriesSheet_thisEpisodeOnly)
                    },
                    enabled = !target.episodeState.isDownloaded && target.episodeState.progress == null,
                ),
            )
        }
        val season = target.season?.takeIf { offersSeason && it.episodeCount > 0 }
        if (season != null) {
            val count = season.episodeCount
            add(
                ScopeOption(
                    scope = SeriesDownloadScope.Season(season.seasonNumber),
                    title = phoneSeasonLabel(resources, season),
                    detail = if (target.isSeasonDownloaded) {
                        downloaded
                    } else {
                        pluralStringResource(CommonR.plurals.detail_episodeCount, count, count, LocaleFormat.integer(count))
                    },
                    enabled = !target.isSeasonDownloaded,
                ),
            )
        }
        add(
            ScopeOption(
                scope = SeriesDownloadScope.All,
                title = stringResource(CommonR.string.downloads_seriesSheet_allEpisodes),
                detail = if (target.isSeriesDownloaded) downloaded else stringResource(CommonR.string.downloads_seriesSheet_everySeason),
                enabled = !target.isSeriesDownloaded,
            ),
        )
    }
}
