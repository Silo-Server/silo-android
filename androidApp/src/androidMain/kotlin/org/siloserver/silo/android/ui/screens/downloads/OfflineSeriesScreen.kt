package org.siloserver.silo.android.ui.screens.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.ProgressIndicator
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.metadata.LocalManagement
import org.siloserver.silo.android.ui.screens.detail.AdaptiveDetailHero
import org.siloserver.silo.android.ui.screens.detail.SeasonChips
import org.siloserver.silo.android.ui.screens.detail.SectionHeader
import org.siloserver.silo.android.ui.screens.detail.computePlayLabel
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartySoloGuardDialog
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartySoloGuard
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.ui.resumeFraction
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.settings.EpisodeSpoilers

/**
 * The page of a downloaded series: its saved seasons and episodes, and a
 * button for the next one to watch. It opens without a connection.
 */
@Composable
fun OfflineSeriesScreen(
    seriesKey: String,
    viewModel: DownloadsViewModel,
    onPlay: (item: DownloadItem, startOver: Boolean) -> Unit,
    onBackClick: () -> Unit,
) {
    // Coming back from the player moves the next episode.
    FollowWatchState(viewModel)
    val state by viewModel.uiState.collectAsState()
    val current = state.sections.flatMap { it.entries }.filterIsInstance<DownloadEntry.Series>().firstOrNull { it.seriesKey == seriesKey }
    // The page keeps its content while it closes after a delete.
    var deleted by remember { mutableStateOf<DownloadEntry.Series?>(null) }
    val series = current ?: deleted
    var pickedSeason by rememberSaveable { mutableStateOf<Int?>(null) }
    val season = series?.let { it.seasons.firstOrNull { season -> season.seasonNumber == pickedSeason } ?: it.seasonToWatch() }
    val soloGuard = rememberWatchPartySoloGuard()
    var pendingEpisodeDelete by remember { mutableStateOf<DownloadItem?>(null) }
    var confirmsDeleteAll by remember { mutableStateOf(false) }
    val hidesPoster = series != null && downloadEntryHidesArtwork(series, LocalEpisodeSpoilerPrefs.current)
    val posterUrl = series?.posterUrl?.takeUnless { hidesPoster }

    // Its season chips would otherwise offer to manage a season this page can't name to the server.
    CompositionLocalProvider(LocalManagement provides null) {
        OfflineDetailPage(
            title = series?.let { downloadEntryTitle(it) }.orEmpty(),
            artworkUrl = posterUrl,
            artworkThumbhash = series?.posterThumbhash,
            isLoading = series == null && state.isLoading,
            missingText = stringResource(CommonR.string.downloads_offlineSeries_noEpisodes).takeIf { series == null },
            onBackClick = onBackClick,
        ) { tint ->
            if (series == null || season == null) return@OfflineDetailPage
            item(contentType = "detail-hero") {
                OfflineSeriesHero(
                    series = series,
                    posterUrl = posterUrl,
                    next = season.episodeToWatch(),
                    tint = tint,
                    onPlay = { item, startOver -> soloGuard.run { onPlay(item, startOver) } },
                    onDelete = { confirmsDeleteAll = true },
                )
            }
            if (series.seasons.size > 1) {
                item(contentType = "season-chips") {
                    SeasonChips(
                        seasons = remember(series.seasons) {
                            series.seasons.map { Season(contentId = it.id, seasonNumber = it.seasonNumber, episodeCount = it.episodes.size) }
                        },
                        selectedSeasonNumber = season.seasonNumber,
                        onSeasonSelected = { pickedSeason = it },
                        modifier = Modifier.padding(top = 24.dp),
                    )
                }
            }
            item(contentType = "season-header") {
                SectionHeader(
                    title = downloadEntryTitle(season),
                    trailingText = pluralStringResource(
                        CommonR.plurals.downloads_offlineSeries_seasonOnDevice,
                        season.episodes.size,
                        season.episodes.size,
                        LocaleFormat.integer(season.episodes.size),
                        formatBytes(season.totalBytesUsed, currentFormatLocale()),
                    ),
                    modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
                )
            }
            items(season.episodes, key = { it.id }, contentType = { "episode" }) { episode ->
                OfflineEpisodeRow(
                    item = episode.item,
                    seriesTitle = series.seriesTitle,
                    onPlay = { soloGuard.run { onPlay(episode.item, false) } },
                    onDelete = { pendingEpisodeDelete = episode.item },
                )
            }
        }
    }
    WatchPartySoloGuardDialog(soloGuard)
    pendingEpisodeDelete?.let { item ->
        DeleteDownloadDialog(
            item = item,
            name = episodeTitle(item, series?.seriesTitle.orEmpty()),
            onConfirm = {
                pendingEpisodeDelete = null
                viewModel.removeDownload(item.id)
            },
            onDismiss = { pendingEpisodeDelete = null },
        )
    }
    if (confirmsDeleteAll && series != null) {
        val count = series.recordIds.size
        SiloConfirmDialog(
            title = stringResource(CommonR.string.downloads_bulk_title),
            body = pluralStringResource(CommonR.plurals.downloads_bulk_body, count, count),
            confirmLabel = pluralStringResource(CommonR.plurals.downloads_bulk_confirm, count, count, LocaleFormat.integer(count)),
            onConfirm = {
                confirmsDeleteAll = false
                deleted = series
                viewModel.removeEntry(series)
                onBackClick()
            },
            onDismiss = { confirmsDeleteAll = false },
        )
    }
}

/** Specials are listed first, but the page opens on the first numbered season with something left to watch. */
private fun DownloadEntry.Series.seasonToWatch(): DownloadEntry.Season? {
    val numbered = seasons.filter { it.seasonNumber > 0 }
    return numbered.firstOrNull { season -> season.episodes.any { !it.item.isWatched } } ?: numbered.firstOrNull() ?: seasons.firstOrNull()
}

private fun DownloadEntry.Season.episodeToWatch(): DownloadItem? =
    (episodes.firstOrNull { !it.item.isWatched } ?: episodes.firstOrNull())?.item

@Composable
private fun OfflineSeriesHero(
    series: DownloadEntry.Series,
    posterUrl: String?,
    next: DownloadItem?,
    tint: Color,
    onPlay: (item: DownloadItem, startOver: Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val title = downloadEntryTitle(series)
    // The hero reads an item detail; the series fills the fields it draws.
    val detail = remember(series, title, posterUrl) {
        ItemDetail(
            contentId = series.seriesKey, type = "series", title = title,
            posterUrl = posterUrl, posterThumbhash = series.posterThumbhash,
        )
    }
    AdaptiveDetailHero(
        detail = detail,
        eyebrow = null,
        sourceTokens = emptyList(),
        factsLine = listOf(downloadEntrySubtitle(series), formatBytes(series.totalBytesUsed, currentFormatLocale())),
        dominantColor = tint,
        // The episodes matter more than the art, so they start on the first screen.
        compactArtworkHeightFactor = 0.8f,
        // A download keeps no backdrop of its series. Cropped, the poster's lettering would run into the title.
        coverAspectRatio = 2f / 3f,
    ) {
        if (next != null) {
            val resumeSeconds = next.resumeSeconds
            OfflineActions(
                playLabel = computePlayLabel(
                    localizedResources(),
                    detail,
                    nextEpisodeLabel = episodeCode(next, EpisodeCodeStyle.Dotted),
                    resumes = resumeSeconds != null,
                ),
                progress = resumeFraction(resumeSeconds, next.durationSeconds),
                onPlay = { onPlay(next, false) },
                onStartOver = { onPlay(next, true) }.takeIf { resumeSeconds != null },
                deleteDescription = stringResource(CommonR.string.downloads_manager_deleteAllEpisodes),
                onDelete = onDelete,
            )
        }
    }
}

@Composable
private fun OfflineEpisodeRow(item: DownloadItem, seriesTitle: String, onPlay: () -> Unit, onDelete: () -> Unit) {
    val prefs = LocalEpisodeSpoilerPrefs.current
    val title = episodeTitle(item, seriesTitle)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = stringResource(CommonR.string.common_play), onClick = onPlay)
            .padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SpoilerImage(
            url = item.stillUrl,
            thumbhash = null,
            hidden = prefs.hidesImage(EpisodeSpoilers.isUnwatched(item.episodeUserData), true),
            contentDescription = null,
            modifier = Modifier.width(96.dp).aspectRatio(16f / 9f).clip(MaterialTheme.shapes.small),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = formatBytes(item.fileSizeBytes, currentFormatLocale()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.isWatched) WatchedMark(item.mediaType)
            }
            resumeFraction(item.resumeSeconds, item.durationSeconds)?.let { progress ->
                Spacer(modifier = Modifier.height(6.dp))
                ProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth())
            }
        }
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "${stringResource(CommonR.string.downloads_entry_remove)}, $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "S1E1 · Title". A download started from the series page is saved with the series as its title and this as its subtitle. */
@Composable
private fun episodeTitle(item: DownloadItem, seriesTitle: String): String {
    val saved = storedDownloadSubtitle(item.subtitle, item.mediaType)?.takeIf { item.title == seriesTitle }
    return saved ?: listOfNotNull(episodeCode(item, EpisodeCodeStyle.Tag), item.title).joinToString(" · ")
}

@Composable
private fun episodeCode(item: DownloadItem, style: EpisodeCodeStyle): String? {
    val season = item.seasonNumber ?: return null
    val episode = item.episodeNumber ?: return null
    return EpisodeLabel.code(season, episode, style).text()
}
