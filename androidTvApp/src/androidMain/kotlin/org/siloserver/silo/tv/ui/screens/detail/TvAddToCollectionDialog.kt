package org.siloserver.silo.tv.ui.screens.detail

import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.collections.AddToCollectionState
import org.siloserver.silo.common.i18n.pluralStringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvOptionDialog

/**
 * A title's Add to Collection picker. Held by the page's view model, whose
 * scope saves the changes, so a change still being saved keeps its picker
 * when the dialog closes, the page scrolls or another page opens over it.
 */
@Stable
internal class TvCollectionPicker {
    var state by mutableStateOf<AddToCollectionState?>(null)
    /** The row whose change is being saved, while [state] is saving. */
    var savingId by mutableStateOf<String?>(null)
}

/**
 * The More menu's Add to Collection picker: the returned function opens it.
 * [scope] outlives the dialog, so Back never cancels a change being saved.
 */
@Composable
internal fun rememberTvCollectionPicker(
    contentId: String,
    scope: CoroutineScope,
    onChanged: () -> Unit,
    picker: TvCollectionPicker = remember(contentId) { TvCollectionPicker() },
): () -> Unit {
    val repository = koinInject<CollectionRepository>()
    val context = LocalContext.current
    var isOpen by remember(contentId) { mutableStateOf(false) }
    picker.state?.takeIf { isOpen }?.let { state ->
        TvAddToCollectionDialog(
            state = state,
            savingId = picker.savingId,
            onLoad = { scope.launch { state.load() } },
            onToggle = { row ->
                picker.savingId = row.id
                scope.launch {
                    // Leaving the page ends [scope], and must not drop the change.
                    withContext(NonCancellable) {
                        state.toggle(row)
                        // Closed before the answer: a refusal still has to be seen.
                        if (!isOpen) {
                            state.error?.let { Toast.makeText(context, it.text(context), Toast.LENGTH_LONG).show() }
                        }
                    }
                }
            },
            onDismiss = { isOpen = false },
        )
    }
    return {
        // Only the picker a change was made in learns how it ended, so while
        // one is being saved the same picker opens again. Otherwise the
        // collections are read afresh.
        if (picker.state?.saving != true) {
            val state = AddToCollectionState(repository, contentId, onMembershipChanged = { onChanged() })
            picker.state = state
            scope.launch { state.load() }
        }
        isOpen = true
    }
}

/**
 * The viewer's own manual collections, each checked when it holds the title,
 * as in the tvOS submenu. It stays open after a change so several can be made.
 */
@Composable
private fun TvAddToCollectionDialog(
    state: AddToCollectionState,
    /** The row whose change is being saved, while [AddToCollectionState.saving]. */
    savingId: String?,
    onLoad: () -> Unit,
    onToggle: (Collection) -> Unit,
    onDismiss: () -> Unit,
) {
    val retry = TvDialogOption(
        key = "retry",
        title = stringResource(CommonR.string.common_retry),
        icon = Icons.Rounded.Refresh,
        busy = state.loading,
        onClick = { if (!state.loading && !state.saving) onLoad() },
    )
    val rows = state.rows.map { row ->
        val unconfirmed = state.isUnconfirmed(row)
        TvDialogOption(
            key = row.id,
            title = row.name,
            subtitle = row.itemCount?.let { pluralStringResourceWithNames(CommonR.plurals.collections_itemCount, it) },
            selected = !unconfirmed && row.contains == true,
            icon = when {
                unconfirmed -> Icons.Rounded.WarningAmber
                row.contains == true -> null
                row.contains == null -> Icons.Rounded.CreateNewFolder
                else -> Icons.Rounded.FolderOpen
            },
            busy = state.saving && savingId == row.id,
            // Presses are ignored while one saves. Disabling the rows instead
            // would drop focus from the pressed one.
            onClick = { if (state.enabled && !unconfirmed) onToggle(row) },
        )
    }
    val isEmpty = rows.isEmpty() && !state.loading && !state.needsReload && state.error == null
    TvOptionDialog(
        title = stringResource(CommonR.string.collections_addTo_title),
        message = when {
            state.error != null -> state.error?.text()
            state.loading && rows.isEmpty() -> stringResource(CommonR.string.collections_addTo_loading)
            isEmpty -> stringResource(CommonR.string.collections_addTo_emptyTv)
            else -> null
        },
        options = buildList {
            if (state.needsReload || state.rows.any(state::isUnconfirmed)) add(retry)
            addAll(rows)
            if (isEmpty) {
                add(
                    TvDialogOption(
                        key = "back",
                        title = stringResource(CommonR.string.common_back),
                        icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                        onClick = onDismiss,
                    ),
                )
            }
        },
        onDismiss = onDismiss,
        // A new check must not pull focus to its row.
        initialFocusKey = rows.firstOrNull()?.key,
    )
}
