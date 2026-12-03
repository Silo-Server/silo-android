package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.labelFor

/** The height of a version's picture, from its resolution ("2160p", "4K", "1920x1080"…); null when unknown. */
internal fun plusVersionHeight(v: FileVersion): Int? {
    v.videoTracks?.firstOrNull()?.height?.takeIf { it > 0 }?.let { return it }
    val r = v.resolution?.lowercase()?.trim().orEmpty()
    return when {
        r.isEmpty() -> null
        r.contains("8k") || r.contains("4320") -> 4320
        r.contains("4k") || r.contains("2160") || r.contains("uhd") -> 2160
        r.contains("1440") -> 1440
        r.contains("1080") -> 1080
        r.contains("720") -> 720
        r.contains("576") -> 576
        r.contains("480") || r.contains("sd") -> 480
        r.contains('x') -> r.substringAfter('x').filter(Char::isDigit).toIntOrNull()
        else -> r.filter(Char::isDigit).toIntOrNull()
    }
}

/** "4K · HEVC · HDR · MKV · 58.2 GB" */
internal fun plusVersionLabel(v: FileVersion): String {
    val bits = ArrayList<String>()
    v.editionRaw?.takeIf { it.isNotBlank() }?.let { bits += it }
    val h = plusVersionHeight(v)
    when {
        h != null && h >= 2160 -> bits += "4K"
        h != null -> bits += "${h}p"
        !v.resolution.isNullOrBlank() -> bits += v.resolution!!
    }
    v.codecVideo?.takeIf { it.isNotBlank() }?.let { bits += it.uppercase() }
    if (v.hdr) bits += "HDR"
    v.container?.takeIf { it.isNotBlank() }?.let { bits += it.substringBefore(',').uppercase() }
    if (v.fileSize > 0) bits += formatBytes(v.fileSize)
    return bits.distinct().joinToString(" · ").ifBlank { v.fileName ?: "Version" }
}

/**
 * Silo+: what to download. Each version (file) of the title, its original
 * first, then only the smaller copies the server can make from it: a preset
 * appears under a version only when it is below that version's picture
 * height (or bitrate, when the height is unknown).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlusDownloadChoiceSheet(
    versions: List<FileVersion>,
    allowed: List<DownloadQuality>,
    capability: DownloadCapability?,
    onChoose: (FileVersion, DownloadQuality) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            Text(
                "Download",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Text(
                if (versions.size > 1) "Pick a version, then its original file or a smaller copy." else "The original file, or a smaller copy made from it.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            versions.forEach { v ->
                val h = plusVersionHeight(v)
                val below = allowed.filter { q ->
                    if (q == DownloadQuality.Original) return@filter false
                    val maxH = capability?.qualityOptions?.firstOrNull { it.preset == q.wire }?.maxHeight
                    when {
                        h != null && maxH != null && maxH > 0 -> maxH < h
                        v.bitrate > 0 && q.targetBitrateKbps != null -> q.targetBitrateKbps!! < v.bitrate / 1000
                        else -> true
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(top = 12.dp))
                Text(
                    plusVersionLabel(v),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp),
                )
                ListItem(
                    headlineContent = { Text("Original file") },
                    supportingContent = { Text(if (v.fileSize > 0) "Exactly as it is on the server · ${formatBytes(v.fileSize)}" else "Exactly as it is on the server") },
                    leadingContent = { Icon(Icons.Outlined.FileDownload, null, tint = MaterialTheme.colorScheme.primary) },
                    modifier = Modifier.fillMaxWidth().clickable { onChoose(v, DownloadQuality.Original) },
                )
                below.forEach { q ->
                    ListItem(
                        headlineContent = { Text(capability.labelFor(q)) },
                        supportingContent = { Text("A smaller copy made from this version") },
                        leadingContent = { Icon(Icons.Outlined.Tune, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                        modifier = Modifier.fillMaxWidth().clickable { onChoose(v, q) },
                    )
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("Cancel")
            }
        }
    }
}
