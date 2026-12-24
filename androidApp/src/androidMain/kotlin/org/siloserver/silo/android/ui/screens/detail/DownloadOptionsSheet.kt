package org.siloserver.silo.android.ui.screens.detail

import android.content.res.Resources
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.theme.DarkOutline
import org.siloserver.silo.android.ui.theme.DarkSurface
import org.siloserver.silo.android.ui.theme.DarkSurfaceVariant
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.PlaybackEdition
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.model.catalog.editionLabel
import org.siloserver.silo.model.catalog.hasEditionChoices
import org.siloserver.silo.model.catalog.playbackEditions
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.DownloadSizeEstimate
import org.siloserver.silo.common.R as CommonR

/** The versions a Download sheet picks from, and what the page shows when it opens. */
internal data class DownloadVersions(
    val versions: List<FileVersion>,
    val variants: List<PlaybackVariant>,
    val userData: LeafItemUserData?,
    val preferredQuality: String?,
    /** The version picked on the page; null when it is on Auto. */
    val pickedFileId: Int?,
    val pickedEditionId: String?,
)

/** A sheet to show for one title: what to choose from, and how to start what was chosen. */
internal class DownloadOptionsRequest(
    val title: String,
    val source: DownloadVersions,
    val onDownload: (FileVersion, DownloadQuality) -> Unit,
)

/**
 * The version a Download sheet saves. It opens on what the page shows and never
 * changes the page: what is picked here is not what Play uses.
 */
internal class DownloadVersionChoice(private val source: DownloadVersions) {
    val editions: List<PlaybackEdition> = playbackEditions(source.versions, source.variants)

    /** Null is Auto. */
    var fileId: Int? by mutableStateOf(source.pickedFileId)
        private set

    // The cut the sheet opens on stays its cut, so Auto never moves to another
    // one when the connection, and with it the preferred quality, changes.
    private var editionId: String? by mutableStateOf(source.pickedEditionId ?: editionOf(resolve(fileId, null))?.id)

    /** The file that is saved, Auto included. */
    val version: FileVersion? get() = resolve(fileId, editionId)
    val autoVersion: FileVersion? get() = resolve(null, editionId)
    val edition: PlaybackEdition? get() = editionOf(version) ?: editions.firstOrNull()
    val versions: List<FileVersion>
        get() = if (editions.hasEditionChoices()) edition?.versions.orEmpty() else source.versions

    fun pickVersion(fileId: Int?) {
        this.fileId = fileId
    }

    fun pickEdition(id: String) {
        editionId = id
        fileId = null
    }

    private fun editionOf(version: FileVersion?): PlaybackEdition? = editions.firstOrNull { version?.fileId in it.fileIds }

    /** The same answer the page's version row and Play give. */
    private fun resolve(fileId: Int?, editionId: String?): FileVersion? = source.versions.getOrNull(
        detailDisplayVersionIndex(
            versions = source.versions,
            variants = source.variants,
            explicitIndex = source.versions.indexOfFirst { it.fileId == fileId }.takeIf { it >= 0 },
            editionId = editionId,
            userData = source.userData,
            preferredQuality = source.preferredQuality,
            fallbackIndex = 0,
        ),
    )
}

/**
 * Download Options for one movie or episode: which version, in what quality,
 * and which languages come with it. Nothing starts until Download is tapped.
 */
@Composable
internal fun DownloadOptionsSheet(
    request: DownloadOptionsRequest,
    qualities: List<DownloadQuality>,
    defaultQuality: DownloadQuality,
    qualityLabel: @Composable (DownloadQuality) -> String,
    availableBytes: Long,
    onDownload: (FileVersion, DownloadQuality) -> Unit,
    onDismiss: () -> Unit,
) {
    val choice = remember(request) { DownloadVersionChoice(request.source) }
    var pickedQuality by remember { mutableStateOf(defaultQuality) }
    // The server's answer can change while the sheet is open.
    val quality = pickedQuality.takeIf { it in qualities } ?: qualities.first()
    val version = choice.version
    DownloadSheetScaffold(
        title = stringResource(CommonR.string.downloads_options_title),
        confirmEnabled = version != null,
        onConfirm = { version?.let { onDownload(it, quality) } },
        onDismiss = onDismiss,
    ) {
        DownloadSheetSection(title = stringResource(CommonR.string.downloads_options_summaryHeader)) {
            DownloadSummary(request.title, version, quality, qualityLabel, availableBytes)
        }
        DownloadVersionSections(choice)
        DownloadQualitySection(
            qualities = qualities,
            selected = quality,
            qualityLabel = qualityLabel,
            footer = stringResource(CommonR.string.downloads_options_qualityFooter),
            onSelect = { pickedQuality = it },
        )
        if (version != null) IncludedMediaSection(version)
    }
}

/** A sheet that scrolls between its title and a Download button that stays in view. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadSheetScaffold(
    title: String,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = DarkSurface,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .semantics { heading() },
        )
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                // Not saved: after a turn or fold the sheet is closed, and must open at the top again.
                .verticalScroll(remember { ScrollState(initial = 0) })
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            content = content,
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Button(
                onClick = onConfirm,
                enabled = confirmEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp),
            ) {
                Text(stringResource(CommonR.string.detail_download))
            }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(CommonR.string.common_cancel))
            }
        }
    }
}

/** A titled card of rows, with an optional note under it. */
@Composable
internal fun DownloadSheetSection(
    title: String,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .semantics { heading() },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(DarkSurfaceVariant.copy(alpha = 0.7f))
                .border(1.dp, DarkOutline, RoundedCornerShape(12.dp)),
            content = content,
        )
        if (footer != null) {
            Text(
                text = footer,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/** The Edition and Version cards; a title with one edition shows versions only. */
@Composable
internal fun DownloadVersionSections(choice: DownloadVersionChoice) {
    val resources = localizedResources()
    if (choice.editions.hasEditionChoices()) {
        DownloadSheetSection(title = stringResource(CommonR.string.detail_edition)) {
            choice.editions.forEachIndexed { index, edition ->
                if (index > 0) HorizontalDivider(color = DarkOutline)
                val count = edition.versions.size
                SiloMenuItem(
                    label = edition.label,
                    detail = pluralStringResource(
                        CommonR.plurals.downloads_options_versionCount, count, count, LocaleFormat.integer(count),
                    ),
                    checked = edition.id == choice.edition?.id,
                    onClick = { choice.pickEdition(edition.id) },
                )
            }
        }
    }
    val rows = downloadVersionRows(resources, choice.versions)
    DownloadSheetSection(title = stringResource(CommonR.string.detail_version)) {
        SiloMenuItem(
            label = stringResource(CommonR.string.detail_auto),
            // Names the file, so Auto never hides what will be saved.
            detail = rows.firstOrNull { it.version.fileId == choice.autoVersion?.fileId }
                ?.let { listOf(it.title, it.detail).filter(String::isNotEmpty).joinToString(" · ") }
                .orEmpty(),
            checked = choice.fileId == null,
            onClick = { choice.pickVersion(null) },
        )
        rows.forEach { row ->
            HorizontalDivider(color = DarkOutline)
            SiloMenuItem(
                label = row.title,
                detail = row.detail,
                checked = row.version.fileId == choice.fileId,
                onClick = { choice.pickVersion(row.version.fileId) },
            )
        }
    }
}

@Composable
internal fun DownloadQualitySection(
    qualities: List<DownloadQuality>,
    selected: DownloadQuality,
    qualityLabel: @Composable (DownloadQuality) -> String,
    footer: String,
    onSelect: (DownloadQuality) -> Unit,
) {
    DownloadSheetSection(title = stringResource(CommonR.string.options_quality), footer = footer) {
        qualities.forEachIndexed { index, quality ->
            if (index > 0) HorizontalDivider(color = DarkOutline)
            SiloMenuItem(
                label = qualityLabel(quality),
                detail = downloadQualityDescription(quality),
                checked = quality == selected,
                onClick = { onSelect(quality) },
            )
        }
    }
}

/** The preset in the viewer's language, with the server's resolution ceiling: "10 Mbps, up to 1080p". */
@Composable
internal fun downloadQualityLabel(quality: DownloadQuality, capability: DownloadCapability?): String {
    val name = stringResource(
        when (quality) {
            DownloadQuality.Original -> CommonR.string.settingsManifest_downloads_default_quality_option_original
            DownloadQuality.Mbps20 -> CommonR.string.settingsManifest_downloads_default_quality_option_20mbps
            DownloadQuality.Mbps10 -> CommonR.string.settingsManifest_downloads_default_quality_option_10mbps
            DownloadQuality.Mbps5 -> CommonR.string.settingsManifest_downloads_default_quality_option_5mbps
            DownloadQuality.Mbps2 -> CommonR.string.settingsManifest_downloads_default_quality_option_2mbps
            DownloadQuality.Mbps1 -> CommonR.string.settingsManifest_downloads_default_quality_option_1mbps
        },
    )
    val maxHeight = capability?.qualityOptions?.firstOrNull { it.preset == quality.wire }?.maxHeight ?: 0
    if (maxHeight <= 0) return name
    val resolution = if (maxHeight >= 2160) "4K" else "${maxHeight}p"
    return stringResource(CommonR.string.settings_quality_summaryUpTo, name, resolution)
}

/** The audio and subtitle languages saved with [version]. */
@Composable
internal fun IncludedMediaSection(version: FileVersion) {
    DownloadSheetSection(
        title = stringResource(CommonR.string.downloads_options_includedMedia),
        footer = stringResource(CommonR.string.downloads_options_includedMediaFooter),
    ) {
        IncludedMediaRow(stringResource(CommonR.string.detail_audio), trackLanguages(version.audioTracks.orEmpty().map { it.language }))
        HorizontalDivider(color = DarkOutline)
        IncludedMediaRow(stringResource(CommonR.string.detail_subtitles), trackLanguages(version.subtitleTracks.orEmpty().map { it.language }))
    }
}

private data class DownloadVersionRow(val version: FileVersion, val title: String, val detail: String)

/**
 * A row per version with its container and size. Rows that would read the same
 * add what tells them apart: the edition, else the file name, else the file id.
 */
private fun downloadVersionRows(resources: Resources, versions: List<FileVersion>): List<DownloadVersionRow> {
    val rows = versions.map { version ->
        DownloadVersionRow(
            version = version,
            title = formatVersionMenuLabel(resources, version),
            detail = listOfNotNull(
                version.container?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
                version.fileSize.takeIf { it > 0 }?.let { formatBytes(it) },
            ).joinToString(" · "),
        )
    }
    val distinctions = listOf<(FileVersion) -> String?>(
        { it.editionLabel },
        { it.fileName?.substringAfterLast('/')?.trim()?.takeIf(String::isNotEmpty) },
        { resources.getString(CommonR.string.downloads_options_fileFallback, it.fileId.toString()) },
    )
    return distinctions.fold(rows) { current, distinction ->
        val alike = current.groupBy { it.title to it.detail }.filterValues { group ->
            group.size > 1 && group.distinctBy { distinction(it.version) }.size > 1
        }
        current.map { row ->
            if ((row.title to row.detail) !in alike) return@map row
            row.copy(detail = listOfNotNull(row.detail.ifEmpty { null }, distinction(row.version)).joinToString(" · "))
        }
    }
}

@Composable
private fun DownloadSummary(
    title: String,
    version: FileVersion?,
    quality: DownloadQuality,
    qualityLabel: @Composable (DownloadQuality) -> String,
    availableBytes: Long,
) {
    val resources = localizedResources()
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = listOfNotNull(version?.let { formatVersionMenuLabel(resources, it) }, qualityLabel(quality)).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (version != null) DownloadSizeLines(version, quality, availableBytes)
    }
}

/** The source file's size, and a warning when the download is large or won't fit. */
@Composable
internal fun DownloadSizeLines(version: FileVersion, quality: DownloadQuality, availableBytes: Long) {
    val estimate = DownloadSizeEstimate.estimate(listOf(version), version.fileId) ?: return
    Text(
        text = stringResource(CommonR.string.detail_downloadQuality_sourceSize, formatBytes(estimate.maxBytes)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // The size of a prepared file isn't known yet; it is at most the source's.
    val warning = downloadEstimateWarning(estimate.copy(isRange = quality != DownloadQuality.Original), availableBytes)
    if (warning != null) {
        Text(text = warning, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFF9F0A))
    }
}

@Composable
private fun IncludedMediaRow(label: String, languages: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(
            text = languages,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

/** "English, French, German +4 more" for a file's tracks, or how many there are when none names a language. */
@Composable
private fun trackLanguages(codes: List<String?>): String {
    if (codes.isEmpty()) return stringResource(CommonR.string.detail_none)
    val names = codes.mapNotNull { code -> trackHeadline(code, title = null) }.distinct()
    if (names.isEmpty()) {
        return pluralStringResource(CommonR.plurals.downloads_options_trackCount, codes.size, codes.size, LocaleFormat.integer(codes.size))
    }
    val shown = names.take(SHOWN_LANGUAGES).joinToString(", ")
    val hidden = names.size - SHOWN_LANGUAGES
    return if (hidden <= 0) shown
    else pluralStringResource(CommonR.plurals.downloads_options_languagesMore, hidden, hidden, shown, LocaleFormat.integer(hidden))
}

/** A file with dozens of tracks would otherwise fill the row with names. */
private const val SHOWN_LANGUAGES = 3

/** A download that starts without the sheet and is over 5 GB or bigger than the free space, held until the viewer agrees. */
internal class LargeDownload private constructor(
    val estimate: DownloadSizeEstimate,
    val availableBytes: Long,
    /** What Choose Options opens, or null when there is nothing else to pick. */
    val options: DownloadOptionsRequest?,
    val start: () -> Unit,
) {
    companion object {
        /** Null when there is nothing to warn about, including when the size or the free space is unknown. */
        fun of(
            version: FileVersion,
            quality: DownloadQuality,
            availableBytes: Long,
            options: DownloadOptionsRequest?,
            start: () -> Unit,
        ): LargeDownload? {
            val estimate = DownloadSizeEstimate.estimate(listOf(version), version.fileId) ?: return null
            if (!estimate.exceedsLargeThreshold && !estimate.exceedsAvailableSpace(availableBytes)) return null
            // The size of a prepared file isn't known yet; it is at most the source's.
            return LargeDownload(estimate.copy(isRange = quality != DownloadQuality.Original), availableBytes, options, start)
        }
    }
}

@Composable
internal fun LargeDownloadDialog(
    large: LargeDownload,
    onConfirm: () -> Unit,
    onChooseOptions: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    SiloDialog(
        title = stringResource(CommonR.string.downloads_large_title),
        message = stringResource(
            CommonR.string.downloads_large_message,
            downloadEstimateWarning(large.estimate, large.availableBytes).orEmpty(),
        ),
        onDismissRequest = onDismiss,
        actions = listOfNotNull(
            SiloDialogAction(
                label = stringResource(CommonR.string.downloads_large_downloadAnyway),
                onClick = onConfirm,
                style = SiloDialogActionStyle.Primary,
            ),
            onChooseOptions?.let { SiloDialogAction(label = stringResource(CommonR.string.downloads_large_chooseOptions), onClick = it) },
            SiloDialogAction(label = stringResource(CommonR.string.common_cancel), onClick = onDismiss),
        ),
    )
}

/**
 * Mirrors iOS DownloadSizeEstimate.warningMessage — a low-space or
 * large-download caveat (never blocks the download). Free space of 0 means
 * the lookup failed, which never warns.
 */
@Composable
internal fun downloadEstimateWarning(
    estimate: DownloadSizeEstimate,
    availableBytes: Long,
): String? {
    val size = formatBytes(estimate.maxBytes)
    if (estimate.exceedsAvailableSpace(availableBytes)) {
        val free = formatBytes(availableBytes)
        return if (estimate.isRange) {
            stringResource(CommonR.string.detail_downloadQuality_lowSpaceUpTo, size, free)
        } else {
            stringResource(CommonR.string.detail_downloadQuality_lowSpace, size, free)
        }
    }
    if (estimate.exceedsLargeThreshold) {
        return if (estimate.isRange) {
            stringResource(CommonR.string.detail_downloadQuality_largeUpTo, size)
        } else {
            stringResource(CommonR.string.detail_downloadQuality_large, size)
        }
    }
    return null
}

@Composable
internal fun downloadQualityDescription(quality: DownloadQuality): String =
    when (quality) {
        DownloadQuality.Original -> stringResource(CommonR.string.detail_downloadQuality_originalDescription)
        else -> stringResource(CommonR.string.detail_downloadQuality_presetDescription)
    }
