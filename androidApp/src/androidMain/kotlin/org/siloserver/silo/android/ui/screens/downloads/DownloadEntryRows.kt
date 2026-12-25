package org.siloserver.silo.android.ui.screens.downloads

import androidx.compose.ui.platform.LocalConfiguration
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.util.formatBytes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import org.siloserver.silo.common.downloads.DownloadWaitReason
import org.siloserver.silo.common.downloads.DownloadWaitReasons
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.ebook.ebookFormatKey
import org.siloserver.silo.model.ebook.isInAppReadableEbookFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.koin.compose.koinInject
import org.siloserver.silo.common.i18n.isRightToLeftText
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal enum class DownloadRowAction {
    None,
    ReadInApp,
    OpenExternally,
    OpenInAppPlayer,
}

internal fun downloadItemHidesArtwork(item: DownloadItem, prefs: EpisodeSpoilerPrefs): Boolean =
    item.mediaType == DownloadMediaType.TvShow &&
        prefs.hidesImage(EpisodeSpoilers.isUnwatched(item.episodeUserData), item.posterIsEpisodeStill)

/** Every download under this entry. */
internal fun DownloadEntry.items(): List<DownloadItem> = when (this) {
    is DownloadEntry.Single -> listOf(item)
    is DownloadEntry.Season -> episodes.map { it.item }
    is DownloadEntry.Series -> seasons.flatMap { it.episodes }.map { it.item }
    is DownloadEntry.Author -> books.map { it.item }
}

internal fun downloadEntryHidesArtwork(entry: DownloadEntry, prefs: EpisodeSpoilerPrefs): Boolean {
    // A season row shows the series-wide poster, which may come from another
    // season's episode, so grouped rows name the download it came from.
    val declared = when (entry) {
        is DownloadEntry.Season -> entry.posterSource
        is DownloadEntry.Series -> entry.posterSource
        else -> null
    }
    val source = declared ?: entry.items().firstOrNull { it.posterUrl == entry.posterUrl } ?: return false
    return downloadItemHidesArtwork(source, prefs)
}

internal fun downloadRowAction(item: DownloadItem): DownloadRowAction {
    if (!item.isComplete || item.localUri.isNullOrBlank()) return DownloadRowAction.None
    if (item.mediaType == DownloadMediaType.Ebook) {
        val formatKey = ebookFormatKey(container = item.container, fileName = item.displayName)
        return if (formatKey.orEmpty().isInAppReadableEbookFormat()) {
            DownloadRowAction.ReadInApp
        } else {
            DownloadRowAction.OpenExternally
        }
    }
    return when (item.mediaType) {
        DownloadMediaType.Movie,
        DownloadMediaType.TvShow,
        DownloadMediaType.Audiobook -> DownloadRowAction.OpenInAppPlayer
        DownloadMediaType.Ebook,
        DownloadMediaType.Unknown -> DownloadRowAction.OpenExternally
    }
}

internal fun downloadExternalOpenAvailable(item: DownloadItem): Boolean =
    item.isComplete && !item.localUri.isNullOrBlank()

@Composable
private fun downloadRowActionLabel(action: DownloadRowAction): String =
    when (action) {
        DownloadRowAction.ReadInApp -> stringResource(CommonR.string.downloads_action_read)
        DownloadRowAction.OpenInAppPlayer -> stringResource(CommonR.string.common_play)
        DownloadRowAction.OpenExternally -> stringResource(CommonR.string.downloads_action_open)
        DownloadRowAction.None -> ""
    }

/**
 * Renders one full media-type section (Movies / TV / Audiobooks /
 * eBooks / Other) into a LazyColumn. Header row carries the section
 * title + aggregate size + a delete-all button; the body recursively
 * lays out the entries underneath.
 *
 * Delete handlers fan out:
 *   - leaf-level (Single)  → [onDeleteSingle]
 *   - middle (Season)      → [onDeleteEntry]
 *   - top (Series)         → [onDeleteEntry]
 *   - whole section        → [onDeleteSection]
 *
 * Storage size is shown at every level — section header sums the whole
 * section; series sums its seasons; season sums its episodes; episode
 * shows its own bytes.
 */
internal fun LazyListScope.renderSection(
    section: DownloadTypeSection,
    onItemClick: (DownloadItem) -> Unit,
    onReadEbook: (DownloadItem) -> Unit,
    onOpenExternalDownload: (DownloadItem) -> Unit,
    onDeleteSingle: (DownloadItem) -> Unit,
    onDeleteEntry: (DownloadEntry) -> Unit,
    transfers: DownloadTransferActions,
    onDeleteSection: (DownloadTypeSection) -> Unit,
    bytesPerSecond: (String) -> Long,
    selecting: Boolean = false,
    selectedIds: Set<String> = emptySet(),
    onToggleSelect: (DownloadEntry) -> Unit = {},
    monitoredSeriesIds: Set<String> = emptySet(),
) {
    val sectionKey = section.mediaType?.wire ?: "downloading"
    item(
        key = "section_header_$sectionKey",
        contentType = "download-section-header",
    ) {
        SectionHeaderRow(
            section = section,
            deleteEnabled = !selecting,
            onDeleteSection = { onDeleteSection(section) },
        )
    }
    section.entries.forEach { entry ->
        item(
            key = "section_${sectionKey}_entry_${entry.id}",
            contentType = "download-entry",
        ) {
            val content: @Composable () -> Unit = {
                renderEntry(
                    entry = entry,
                    depth = 0,
                    monitored = entry is DownloadEntry.Series && entry.seriesKey in monitoredSeriesIds,
                    onItemClick = onItemClick,
                    onReadEbook = onReadEbook,
                    onOpenExternalDownload = onOpenExternalDownload,
                    onDeleteSingle = onDeleteSingle,
                    onDeleteEntry = onDeleteEntry,
                    bytesPerSecond = bytesPerSecond,
                    transfers = transfers,
                )
            }
            if (selecting) {
                SelectableEntryRow(
                    selected = entry.id in selectedIds,
                    onToggle = { onToggleSelect(entry) },
                    content = content,
                )
            } else {
                content()
            }
        }
    }
}

/**
 * Downloads that ended without a playable file, above the media sections so
 * they aren't lost among finished ones. Each says why and can be started again
 * or removed. They hold nothing to free, so select mode leaves them out.
 */
internal fun LazyListScope.renderNeedsAttention(
    items: List<DownloadItem>,
    busyIds: Set<String>,
    onRetry: (DownloadItem) -> Unit,
    onDelete: (DownloadItem) -> Unit,
) {
    if (items.isEmpty()) return
    item(key = "needs_attention_header", contentType = "download-section-header") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { heading() }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(CommonR.string.downloads_manager_sectionNeedsAttention).displayUppercase(),
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
            )
            Text(
                text = LocaleFormat.integer(items.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
            )
        }
    }
    items(items, key = { "needs_attention_${it.id}" }, contentType = { "download-attention" }) { item ->
        SingleRow(
            item = item,
            onItemClick = {},
            onReadEbook = {},
            onOpenExternalDownload = {},
            onDeleteClick = { onDelete(item) },
            onRetryClick = { onRetry(item) },
            busy = item.id in busyIds,
        )
    }
}

/**
 * Select-mode wrapper for a top-level entry: a leading selection circle plus
 * the regular row content, with a full-size tap interceptor so the row's own
 * click targets (open / expand / delete) can't fire while selecting —
 * mirrors iOS's edit-mode selection circles. Selecting an aggregate (series
 * or author) selects all of its descendants.
 */
@Composable
private fun SelectableEntryRow(
    selected: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            contentDescription = stringResource(
                if (selected) CommonR.string.downloads_select_selected else CommonR.string.downloads_select_notSelected,
            ),
            tint = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(start = 16.dp),
        )
        Box(modifier = Modifier.weight(1f)) {
            content()
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(onClick = onToggle),
            )
        }
    }
}

/**
 * Recursive entry renderer. [depth] drives the left-inset so nested
 * children visually align under their parent.
 */
@Composable
private fun renderEntry(
    entry: DownloadEntry,
    depth: Int,
    monitored: Boolean = false,
    onItemClick: (DownloadItem) -> Unit,
    onReadEbook: (DownloadItem) -> Unit,
    onOpenExternalDownload: (DownloadItem) -> Unit,
    onDeleteSingle: (DownloadItem) -> Unit,
    onDeleteEntry: (DownloadEntry) -> Unit,
    /** Only a top-level row can be running. */
    bytesPerSecond: (String) -> Long = { 0 },
    transfers: DownloadTransferActions,
) {
    val leftInset = (depth * 12).dp
    when (entry) {
        is DownloadEntry.Single -> SingleRow(
            item = entry.item,
            modifier = Modifier.padding(start = leftInset),
            onItemClick = { onItemClick(entry.item) },
            onReadEbook = { onReadEbook(entry.item) },
            onOpenExternalDownload = { onOpenExternalDownload(entry.item) },
            onDeleteClick = { onDeleteSingle(entry.item) },
            bytesPerSecond = bytesPerSecond,
            onPauseClick = { transfers.onPause(entry.item) },
            onResumeClick = { transfers.onResume(entry.item) },
            busy = entry.item.id in transfers.busyIds,
        )

        is DownloadEntry.Series -> ExpandableAggregateRow(
            entry = entry,
            // Single-season case: skip the season level — go straight
            // to episode rows under the series. Reduces visual clutter
            // for the common 1-season scenario.
            children = if (entry.seasons.size == 1) entry.seasons.first().episodes else entry.seasons,
            monitored = monitored,
            modifier = Modifier.padding(start = leftInset),
            onItemClick = onItemClick,
            onReadEbook = onReadEbook,
            onOpenExternalDownload = onOpenExternalDownload,
            onDeleteSingle = onDeleteSingle,
            onDeleteEntry = onDeleteEntry,
            transfers = transfers,
            depth = depth,
        )

        is DownloadEntry.Season -> ExpandableAggregateRow(
            entry = entry,
            children = entry.episodes,
            modifier = Modifier.padding(start = leftInset),
            onItemClick = onItemClick,
            onReadEbook = onReadEbook,
            onOpenExternalDownload = onOpenExternalDownload,
            onDeleteSingle = onDeleteSingle,
            onDeleteEntry = onDeleteEntry,
            transfers = transfers,
            depth = depth,
        )

        is DownloadEntry.Author -> ExpandableAggregateRow(
            entry = entry,
            children = entry.books,
            modifier = Modifier.padding(start = leftInset),
            onItemClick = onItemClick,
            onReadEbook = onReadEbook,
            onOpenExternalDownload = onOpenExternalDownload,
            onDeleteSingle = onDeleteSingle,
            onDeleteEntry = onDeleteEntry,
            transfers = transfers,
            depth = depth,
        )
    }
}

@Composable
private fun SectionHeaderRow(
    section: DownloadTypeSection,
    onDeleteSection: () -> Unit,
    deleteEnabled: Boolean = true,
) {
    val title = section.mediaType?.displayName ?: stringResource(CommonR.string.downloads_manager_sectionDownloading)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
            )
            Text(
                text = pluralStringResource(
                    CommonR.plurals.downloads_section_summary,
                    section.itemCount,
                    section.itemCount,
                    formatBytes(section.totalBytesUsed),
                    LocaleFormat.integer(section.itemCount),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onDeleteSection, enabled = deleteEnabled) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = stringResource(CommonR.string.downloads_section_deleteAll, title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SingleRow(
    item: DownloadItem,
    modifier: Modifier = Modifier,
    onItemClick: () -> Unit,
    onReadEbook: () -> Unit,
    onOpenExternalDownload: () -> Unit,
    onDeleteClick: () -> Unit,
    onRetryClick: (() -> Unit)? = null,
    bytesPerSecond: (String) -> Long = { 0 },
    onPauseClick: () -> Unit = {},
    onResumeClick: () -> Unit = {},
    busy: Boolean = false,
) {
    val ebookDetail = if (item.mediaType == DownloadMediaType.Ebook) {
        listOfNotNull(item.displayName, item.container?.uppercase()).joinToString(" · ")
    } else {
        storedDownloadSubtitle(item.subtitle, item.mediaType)
    }
    val title = storedDownloadTitle(item.title, item.mediaType)
    val rowAction = downloadRowAction(item)
    val canOpenExternally = downloadExternalOpenAvailable(item)
    val showPrimaryAction = rowAction != DownloadRowAction.None
    val showExternalAction = canOpenExternally && rowAction != DownloadRowAction.OpenExternally
    val waits by koinInject<DownloadWaitReasons>().byId.collectAsStateWithLifecycle()
    val wait = waits[item.id]?.takeIf { downloadShowsWait(item, it) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = rowAction != DownloadRowAction.None) {
                when (rowAction) {
                    DownloadRowAction.ReadInApp -> onReadEbook()
                    DownloadRowAction.OpenExternally -> onOpenExternalDownload()
                    DownloadRowAction.OpenInAppPlayer -> onItemClick()
                    DownloadRowAction.None -> Unit
                }
            }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SpoilerImage(
            url = item.posterUrl,
            thumbhash = item.posterThumbhash,
            hidden = downloadItemHidesArtwork(item, LocalEpisodeSpoilerPrefs.current),
            contentDescription = title,
            modifier = Modifier
                .width(56.dp)
                // Audiobook covers are square, as on every other card.
                .aspectRatio(if (item.mediaType == DownloadMediaType.Audiobook) 1f else 2f / 3f)
                .clip(MaterialTheme.shapes.small),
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
            ebookDetail?.takeIf { it.isNotBlank() }?.let { sub ->
                Text(
                    text = sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            // A reason needs the row's width, and a failed download has no size to show.
            item.failure?.let { failure ->
                Text(
                    text = stringResource(failure.message),
                    style = MaterialTheme.typography.labelSmall,
                    // The scheme's error red is too dark to read at this size on the page.
                    color = SiloAccent.Red,
                    fontWeight = FontWeight.SemiBold,
                )
            } ?: if (item.status == DownloadStatus.Downloading && item.fileSizeBytes > 0 && wait == null) {
                Text(
                    text = downloadTransferLine(item, bytesPerSecond),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = downloadSizeText(item),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val isProblemStatus = wait == DownloadWaitReason.StorageLimit || item.status.isProblemStatus(item.isMissingLocal)
                Text(
                    text = wait?.let { downloadWaitLabel(stringResource(it.message), item.progress) } ?: downloadStatusLabel(
                        status = item.status,
                        progress = item.progress,
                        isMissingLocal = item.isMissingLocal,
                        labels = downloadStatusLabels(),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isProblemStatus) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    fontWeight = if (isProblemStatus) FontWeight.SemiBold else FontWeight.Normal,
                )
                if (item.isComplete && item.isWatched) WatchedMark(item.mediaType)
            }
            if (!item.isComplete && !item.isFailed && item.progress > 0f) {
                Spacer(modifier = Modifier.height(4.dp))
                org.siloserver.silo.android.ui.components.ProgressIndicator(
                    progress = item.progress,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (showPrimaryAction || showExternalAction) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (showPrimaryAction) {
                        TextButton(
                            onClick = {
                                when (rowAction) {
                                    DownloadRowAction.ReadInApp -> onReadEbook()
                                    DownloadRowAction.OpenExternally -> onOpenExternalDownload()
                                    DownloadRowAction.OpenInAppPlayer -> onItemClick()
                                    DownloadRowAction.None -> Unit
                                }
                            },
                        ) {
                            Text(downloadRowActionLabel(rowAction))
                        }
                    }
                    if (showExternalAction) {
                        TextButton(onClick = onOpenExternalDownload) {
                            Text(stringResource(CommonR.string.downloads_action_open))
                        }
                    }
                }
            }
        }
        onRetryClick?.let { retry ->
            IconButton(onClick = retry, enabled = !busy) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = stringResource(CommonR.string.common_retry),
                )
            }
        }
        when (downloadTransferAction(item, wait)) {
            DownloadTransferAction.Pause -> IconButton(onClick = onPauseClick, enabled = !busy) {
                Icon(
                    imageVector = Icons.Default.Pause,
                    contentDescription = stringResource(CommonR.string.downloads_activeRow_pauseDownload),
                )
            }
            DownloadTransferAction.Resume -> IconButton(onClick = onResumeClick, enabled = !busy) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = stringResource(CommonR.string.downloads_activeRow_resumeDownload),
                )
            }
            null -> Unit
        }
        IconButton(onClick = onDeleteClick, enabled = !busy) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = stringResource(CommonR.string.downloads_entry_remove),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Expandable aggregate row shared by Series and Season entries: an
 * [AggregateRow] header with a remembered expand state, plus the
 * recursively rendered [children] while expanded. Child selection
 * (seasons vs. flattened episodes) is decided at the call site.
 */
@Composable
private fun ExpandableAggregateRow(
    entry: DownloadEntry,
    children: List<DownloadEntry>,
    modifier: Modifier = Modifier,
    onItemClick: (DownloadItem) -> Unit,
    onReadEbook: (DownloadItem) -> Unit,
    onOpenExternalDownload: (DownloadItem) -> Unit,
    onDeleteSingle: (DownloadItem) -> Unit,
    onDeleteEntry: (DownloadEntry) -> Unit,
    transfers: DownloadTransferActions,
    depth: Int,
    monitored: Boolean = false,
) {
    var expanded by remember(entry.id) { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxWidth()) {
        AggregateRow(
            title = downloadEntryTitle(entry),
            subtitle = downloadEntrySubtitle(entry),
            size = downloadEntrySize(entry),
            progress = entry.progress,
            isComplete = entry.isComplete,
            posterUrl = entry.posterUrl,
            posterThumbhash = entry.posterThumbhash,
            hidden = downloadEntryHidesArtwork(entry, LocalEpisodeSpoilerPrefs.current),
            expanded = expanded,
            onToggleExpand = { expanded = !expanded },
            monitored = monitored,
            onDelete = { onDeleteEntry(entry) },
        )
        AnimatedVisibility(visible = expanded) {
            Column {
                children.forEach { child ->
                    renderEntry(
                        entry = child,
                        depth = depth + 1,
                        onItemClick = onItemClick,
                        onReadEbook = onReadEbook,
                        onOpenExternalDownload = onOpenExternalDownload,
                        onDeleteSingle = onDeleteSingle,
                        onDeleteEntry = onDeleteEntry,
                        transfers = transfers,
                    )
                }
            }
        }
    }
}

/** A tick with "Watched", or "Finished" for a book, at the end of a download's status line. */
@Composable
private fun WatchedMark(mediaType: DownloadMediaType) {
    val isBook = mediaType == DownloadMediaType.Audiobook || mediaType == DownloadMediaType.Ebook
    // One piece, so a narrow row or large text moves the tick to the next line with its word.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
        Spacer(modifier = Modifier.width(2.dp))
        Text(
            text = stringResource(if (isBook) CommonR.string.detail_audiobook_finished else CommonR.string.downloads_row_watched),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** An aggregate row's title: "Specials" or "Season N", the series, else the entry's own. */
@Composable
private fun downloadEntryTitle(entry: DownloadEntry): String = when (entry) {
    // Season zero is Specials, which the detail page labels the same way.
    is DownloadEntry.Season -> if (entry.seasonNumber == 0) {
        stringResource(CommonR.string.detail_specials)
    } else {
        stringResource(CommonR.string.downloads_entry_season, LocaleFormat.integer(entry.seasonNumber))
    }
    // Empty when no download named the series.
    is DownloadEntry.Series -> storedDownloadTitle(entry.title.ifEmpty { DownloadEnqueuer.UNKNOWN_SERIES_TITLE }, DownloadMediaType.TvShow)
    else -> entry.title
}

/** What an aggregate row holds: "8 episodes · 2 seasons", or "N of M episodes" / "N of M books" while some are missing. */
@Composable
private fun downloadEntrySubtitle(entry: DownloadEntry): String = when (entry) {
    is DownloadEntry.Season ->
        if (entry.isComplete) episodeCount(entry.episodes.size) else episodesDone(entry.completedCount, entry.episodes.size)
    is DownloadEntry.Series ->
        if (entry.isComplete) {
            val season = entry.seasons.singleOrNull()
            val seasons = when {
                season == null -> pluralStringResource(CommonR.plurals.downloads_seriesRow_seasons, entry.seasons.size, entry.seasons.size)
                // Its row isn't shown, so nothing else names it. Below zero nobody knows which season it is.
                season.seasonNumber >= 0 -> downloadEntryTitle(season)
                else -> null
            }
            listOfNotNull(episodeCount(entry.totalEpisodes), seasons).joinToString(" · ")
        } else {
            episodesDone(entry.completedEpisodes, entry.totalEpisodes)
        }
    is DownloadEntry.Author -> pluralStringResource(
        CommonR.plurals.downloads_entry_booksDone,
        entry.books.size,
        entry.books.size,
        LocaleFormat.integer(entry.completedCount),
        LocaleFormat.integer(entry.books.size),
    )
    is DownloadEntry.Single -> storedDownloadSubtitle(entry.subtitle, entry.item.mediaType).orEmpty()
}

@Composable
private fun episodeCount(count: Int): String =
    pluralStringResource(CommonR.plurals.downloads_seriesRow_episodes, count, count, LocaleFormat.integer(count))

@Composable
private fun episodesDone(done: Int, total: Int): String = pluralStringResource(
    CommonR.plurals.downloads_entry_episodesDone, total, total, LocaleFormat.integer(done), LocaleFormat.integer(total),
)

/** An aggregate row's size, and for episodes how many are watched. */
@Composable
private fun downloadEntrySize(entry: DownloadEntry): String {
    val episodes = when (entry) {
        is DownloadEntry.Season -> entry.episodes
        is DownloadEntry.Series -> entry.seasons.flatMap { it.episodes }
        else -> emptyList()
    }
    val watchedCount = episodes.count { it.item.isWatched }
    val watched = when (watchedCount) {
        0 -> null
        episodes.size -> stringResource(CommonR.string.downloads_seriesRow_allWatched)
        else -> pluralStringResource(
            CommonR.plurals.downloads_seriesRow_watchedCount, watchedCount, watchedCount, LocaleFormat.integer(watchedCount),
        )
    }
    return listOfNotNull(isolated(formatBytes(entry.totalBytesUsed, currentFormatLocale())), watched).joinToString(" · ")
}

/**
 * A title saved with a download, as shown. The English placeholders a series
 * download is saved under when its title or numbers are unknown are stored
 * data, so they stay English there and show as the catalog's words here.
 */
@Composable
internal fun storedDownloadTitle(stored: String, mediaType: DownloadMediaType): String =
    if (mediaType == DownloadMediaType.TvShow && stored == DownloadEnqueuer.UNKNOWN_SERIES_TITLE) {
        stringResource(CommonR.string.downloads_entry_seriesFallback)
    } else {
        stored
    }

/**
 * A stored subtitle for display: the episode fallback translated, and a
 * movie's, which is its year as digits (D44), in the app's digits (D77).
 */
@Composable
internal fun storedDownloadSubtitle(stored: String?, mediaType: DownloadMediaType): String? = when {
    stored == DownloadEnqueuer.UNKNOWN_EPISODE_SUBTITLE -> stringResource(CommonR.string.downloads_entry_episodeFallback)
    mediaType == DownloadMediaType.Movie -> stored?.toIntOrNull()?.let { LocaleFormat.integer(it, currentNumberLocale()) } ?: stored
    else -> stored
}

/**
 * Common chrome for the Series + Season aggregate rows: poster, title,
 * "X of Y" subtitle, total bytes, expand chevron, delete button.
 */
@Composable
private fun AggregateRow(
    title: String,
    subtitle: String,
    size: String,
    progress: Float,
    isComplete: Boolean,
    posterUrl: String?,
    posterThumbhash: String?,
    hidden: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onDelete: () -> Unit,
    monitored: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleExpand)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SpoilerImage(
            url = posterUrl,
            thumbhash = posterThumbhash,
            hidden = hidden,
            contentDescription = title,
            modifier = Modifier
                .width(56.dp)
                .aspectRatio(2f / 3f)
                .clip(MaterialTheme.shapes.small),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (monitored) {
                    Icon(
                        imageVector = Icons.Default.Sensors,
                        contentDescription = stringResource(CommonR.string.downloads_seriesRow_monitored),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = size,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!isComplete && progress > 0f) {
                Spacer(modifier = Modifier.height(4.dp))
                org.siloserver.silo.android.ui.components.ProgressIndicator(
                    progress = progress,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (expanded) {
                    Icons.Default.KeyboardArrowDown
                } else {
                    Icons.AutoMirrored.Filled.KeyboardArrowRight
                },
                contentDescription = stringResource(
                    if (expanded) CommonR.string.downloads_entry_collapse else CommonR.string.downloads_entry_expand,
                ),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = stringResource(CommonR.string.downloads_entry_removeAll, title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** "42% · 1.2 GB of 3 GB · 12 MB/s · 3 min left". The speed and the time left go away while nothing arrives. */
@Composable
private fun downloadTransferLine(item: DownloadItem, bytesPerSecond: (String) -> Long): String {
    // Read each second: a stalled transfer reports nothing that would redraw the row and clear its last speed.
    val speed by produceState(0L, item.id) {
        while (true) {
            value = bytesPerSecond(item.id)
            delay(1_000)
        }
    }
    val locale = currentFormatLocale()
    val saved = isolated(formatBytes(item.fileSizeBytes, locale))
    val sizeKnown = item.expectedBytes > 0
    return listOfNotNull(
        if (sizeKnown) LocaleFormat.percent((item.progress * 100).toInt()) else null,
        if (sizeKnown) stringResource(CommonR.string.downloads_activity_bytes, saved, isolated(formatBytes(item.expectedBytes, locale))) else saved,
        if (speed > 0) isolated(stringResource(CommonR.string.downloads_activeRow_speed, formatBytes(speed, locale))) else null,
        if (speed > 0 && item.expectedBytes > item.fileSizeBytes) {
            downloadTimeLeft((item.expectedBytes - item.fileSizeBytes) / speed)
        } else null,
    ).joinToString(" · ")
}

/** Keeps a number with its own unit in a right-to-left line, where "3 GB · 12 MB/s" would swap them. */
@Composable
private fun isolated(size: String): String = if (isRightToLeftText()) "\u2068$size\u2069" else size

@Composable
private fun downloadTimeLeft(seconds: Long): String {
    val minutes = (seconds / 60.0).roundToInt()
    return when {
        minutes < 1 -> stringResource(CommonR.string.downloads_activeRow_underMinuteLeft)
        minutes < 60 -> stringResource(CommonR.string.downloads_activeRow_minutesLeft, minutes)
        else -> stringResource(CommonR.string.downloads_activeRow_hoursMinutesLeft, minutes / 60, minutes % 60)
    }
}

/** What the Pause and Resume buttons do, and the downloads they can't act on yet. */
internal class DownloadTransferActions(
    val busyIds: Set<String>,
    val onPause: (DownloadItem) -> Unit,
    val onResume: (DownloadItem) -> Unit,
)

/** The button beside Remove on a download that isn't finished. */
internal enum class DownloadTransferAction { Pause, Resume }

internal fun downloadTransferAction(item: DownloadItem, wait: DownloadWaitReason?): DownloadTransferAction? = when {
    item.status == DownloadStatus.Paused -> DownloadTransferAction.Resume
    // It has no transfer to pause, and starts once its series has room.
    wait == DownloadWaitReason.SeriesStorageLimit -> null
    item.status in DownloadEnqueuer.PAUSABLE -> DownloadTransferAction.Pause
    else -> null
}

/** What a download holds on this device. A paused one also says of how much. */
@Composable
private fun downloadSizeText(item: DownloadItem): String {
    val locale = currentFormatLocale()
    val saved = isolated(formatBytes(item.fileSizeBytes, locale))
    return if (item.status == DownloadStatus.Paused && item.expectedBytes > 0) {
        stringResource(CommonR.string.downloads_activity_bytes, saved, isolated(formatBytes(item.expectedBytes, locale)))
    } else {
        saved
    }
}

/** A download row's status wording; [downloadStatusLabels] gives the catalog's. */
internal class DownloadStatusLabels(
    val missingFile: String,
    val preparing: String,
    val queued: String,
    val downloading: String,
    /** "Downloading · 42%" from the percent already formatted, such as "42". */
    val downloadingPercent: (String) -> String,
    val ready: String,
    val failed: String,
    val cancelled: String,
    val paused: String,
    val needsAttention: String,
)

@Composable
internal fun downloadStatusLabels(): DownloadStatusLabels {
    val resources = LocalResources.current
    // Built once per configuration, not once per row recomposition.
    return remember(LocalConfiguration.current) { DownloadStatusLabels(
        missingFile = resources.getString(CommonR.string.downloads_status_missingFile),
        preparing = resources.getString(CommonR.string.downloads_status_preparing),
        queued = resources.getString(CommonR.string.downloads_status_queued),
        downloading = resources.getString(CommonR.string.downloads_status_downloading),
        downloadingPercent = { percent -> resources.getString(CommonR.string.downloads_status_downloadingPercent, percent) },
        ready = resources.getString(CommonR.string.downloads_status_ready),
        failed = resources.getString(CommonR.string.downloads_status_failed),
        cancelled = resources.getString(CommonR.string.downloads_status_cancelled),
        paused = resources.getString(CommonR.string.downloads_activeRow_paused),
        needsAttention = resources.getString(CommonR.string.downloads_status_needsAttention),
    ) }
}

/**
 * Whether [item]'s row names [reason]. While the server prepares its file, the server is what it waits for,
 * and a paused one waits for the viewer.
 * The storage limit is only reached once the file is ready, so a row still at Preparing then is out of date.
 */
internal fun downloadShowsWait(item: DownloadItem, reason: DownloadWaitReason): Boolean =
    !item.isComplete && !item.isFailed && item.status != DownloadStatus.Paused &&
        (item.status != DownloadStatus.Preparing || reason == DownloadWaitReason.StorageLimit)

/** "Waiting for Wi-Fi", with how far it got once it had started: "Waiting for Wi-Fi · 42%". */
internal fun downloadWaitLabel(reason: String, progress: Float): String {
    val percent = (progress.coerceIn(0f, 1f) * 100).toInt()
    return if (percent > 0) "$reason · ${LocaleFormat.percent(percent)}" else reason
}

internal fun downloadStatusLabel(
    status: DownloadStatus,
    progress: Float,
    isMissingLocal: Boolean = false,
    labels: DownloadStatusLabels,
): String =
    if (isMissingLocal) {
        labels.missingFile
    } else when (status) {
        // Early transcode lifecycle (issue #20): the server is building the
        // artifact, then it is ready to fetch — both read as "getting ready".
        DownloadStatus.Preparing -> labels.preparing
        DownloadStatus.Ready -> labels.queued
        DownloadStatus.Queued -> labels.queued
        DownloadStatus.Downloading -> {
            val percent = (progress.coerceIn(0f, 1f) * 100).toInt()
            if (percent > 0) labels.downloadingPercent("$percent") else labels.downloading
        }
        DownloadStatus.Completed -> labels.ready
        DownloadStatus.Failed -> labels.failed
        DownloadStatus.Cancelled -> labels.cancelled
        DownloadStatus.Paused -> {
            val percent = (progress.coerceIn(0f, 1f) * 100).toInt()
            if (percent > 0) "${labels.paused} · ${LocaleFormat.percent(percent)}" else labels.paused
        }
        DownloadStatus.Unknown -> labels.needsAttention
    }

private fun DownloadStatus.isProblemStatus(isMissingLocal: Boolean = false): Boolean =
    isMissingLocal ||
        this == DownloadStatus.Failed ||
        this == DownloadStatus.Cancelled ||
        this == DownloadStatus.Unknown
