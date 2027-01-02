package org.siloserver.silo.android.ui.screens.downloads

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.model.download.DownloadMediaType

/**
 * Every watched download, once the server was asked, with the ones it confirmed ([confirmedIds]) selected. The person can
 * keep any of them; Delete is the confirmation. Without an answer the sheet says so.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadReclaimSheet(
    items: List<DownloadItem>,
    check: ReviewCheck,
    confirmedIds: Set<String>,
    onCheckAgain: () -> Unit,
    onDelete: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        if (check == ReviewCheck.Checking) {
            Text(
                text = stringResource(CommonR.string.downloads_reclaim_sheetTitle),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
            )
            Text(
                text = stringResource(CommonR.string.downloads_monitored_checking),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                Text(stringResource(CommonR.string.downloads_reclaim_notNow))
            }
            Spacer(Modifier.height(8.dp))
            return@ModalBottomSheet
        }
        // Fixed as the list shows: one watched elsewhere meanwhile joins it without being picked for deletion.
        var selectedIds by rememberSaveable(check) {
            mutableStateOf(confirmedIds.toList())
        }
        val selected = items.filter { it.id in selectedIds }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(CommonR.string.downloads_reclaim_sheetTitle),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            val allSelected = selected.size == items.size
            if (items.isNotEmpty()) TextButton(onClick = { selectedIds = if (allSelected) emptyList() else items.map { it.id } }) {
                Text(stringResource(if (allSelected) CommonR.string.downloads_reclaim_deselectAll else CommonR.string.downloads_select_all))
            }
        }
        if (check == ReviewCheck.NoAnswer) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(CommonR.string.catalog_error_networkPleaseCheck),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCheckAgain) { Text(stringResource(CommonR.string.common_tryAgain)) }
            }
        }
        if (items.isEmpty()) {
            // They can go while the sheet is open: unwatched elsewhere, or deleted.
            Text(
                text = stringResource(CommonR.string.downloads_reclaim_caughtUpBody),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
        } else {
            Text(
                text = pluralStringResource(
                    CommonR.plurals.downloads_reclaim_finishedCount, items.size, items.size, LocaleFormat.integer(items.size),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            LazyColumn(modifier = Modifier.weight(1f, fill = false), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(items, key = { it.id }) { item ->
                    ReclaimRow(item, selected = item.id in selectedIds) { select ->
                        selectedIds = if (select) selectedIds + item.id else selectedIds - item.id
                    }
                }
            }
            Button(
                onClick = { onDelete(selected.mapTo(mutableSetOf()) { it.id }) },
                enabled = selected.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            ) {
                Text(
                    stringResource(
                        CommonR.string.downloads_bulk_deleteButton,
                        LocaleFormat.integer(selected.size),
                        formatBytes(selected.sumOf { it.fileSizeBytes }, currentFormatLocale()),
                    ),
                )
            }
        }
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            Text(stringResource(if (items.isEmpty()) CommonR.string.common_done else CommonR.string.downloads_reclaim_notNow))
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ReclaimRow(item: DownloadItem, selected: Boolean, onSelect: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = onSelect)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        SpoilerImage(
            url = item.posterUrl,
            thumbhash = item.posterThumbhash,
            // Everything here is watched.
            hidden = false,
            contentDescription = null,
            modifier = Modifier
                .width(36.dp)
                .aspectRatio(if (item.mediaType == DownloadMediaType.Audiobook) 1f else 2f / 3f)
                .clip(MaterialTheme.shapes.small),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = storedDownloadTitle(item.title, item.mediaType),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            storedDownloadSubtitle(item.subtitle, item.mediaType)?.takeIf { it.isNotBlank() }?.let { subtitle ->
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = formatBytes(item.fileSizeBytes, currentFormatLocale()),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
