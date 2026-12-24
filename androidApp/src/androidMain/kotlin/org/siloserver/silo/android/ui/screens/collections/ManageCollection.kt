package org.siloserver.silo.android.ui.screens.collections

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.theme.SiloDestructive
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text

/** Rename and Delete, for a collection the active profile made. */
@Composable
internal fun ManageCollectionMenu(onSelect: (CollectionDialog) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val select = { dialog: CollectionDialog ->
        expanded = false
        onSelect(dialog)
    }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(CommonR.string.detail_moreOptions))
        }
        SiloDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SiloDropdownMenuItem(
                text = { Text(stringResource(CommonR.string.accounts_rename)) },
                onClick = { select(CollectionDialog.Rename) },
                leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
            )
            SiloDropdownMenuItem(
                text = { Text(stringResource(CommonR.string.profiles_delete_action)) },
                onClick = { select(CollectionDialog.Delete) },
                leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                destructive = true,
            )
        }
    }
}

@Composable
internal fun ManageCollectionDialog(state: CollectionDetailUiState, viewModel: CollectionDetailViewModel) {
    val cancel = SiloDialogAction(
        label = stringResource(CommonR.string.common_cancel),
        onClick = viewModel::closeDialog,
        enabled = !state.isSaving,
    )
    // The collection has to be read again before another write.
    val retry = SiloDialogAction(
        label = stringResource(CommonR.string.common_retry),
        onClick = viewModel::loadEditor,
        style = SiloDialogActionStyle.Primary,
    ).takeIf { !state.editorReady && state.dialogError != null }
    val canWrite = state.editorReady && !state.isSaving

    when (state.dialog) {
        null -> Unit
        CollectionDialog.Rename -> {
            val canRename = canWrite && state.draftName.isNotBlank()
            SiloDialog(
                title = stringResource(CommonR.string.accounts_rename),
                onDismissRequest = viewModel::closeDialog,
                actions = listOf(
                    retry ?: SiloDialogAction(
                        label = stringResource(CommonR.string.common_save),
                        onClick = viewModel::rename,
                        style = SiloDialogActionStyle.Primary,
                        enabled = canRename,
                    ),
                    cancel,
                ),
            ) {
                OutlinedTextField(
                    value = state.draftName,
                    onValueChange = viewModel::setDraftName,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(CommonR.string.collections_create_nameLabel)) },
                    enabled = !state.isSaving,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canRename) viewModel.rename() }),
                )
                if (state.isSaving) LinearProgressIndicator(Modifier.fillMaxWidth())
                CollectionDialogError(state.dialogError)
            }
        }
        CollectionDialog.Delete -> SiloDialog(
            // The named "Delete X?" strings say "profile" in some languages.
            title = stringResource(CommonR.string.profiles_delete_action),
            message = listOfNotNull(
                // Read with the version Delete sends; a page refresh can still change the page's title.
                state.draftName,
                stringResource(CommonR.string.profiles_delete_cannotUndo),
                state.dialogError?.text(),
            ).joinToString("\n\n"),
            onDismissRequest = viewModel::closeDialog,
            icon = Icons.Outlined.Delete,
            iconTint = SiloDestructive,
            actions = listOf(
                retry ?: SiloDialogAction(
                    label = stringResource(CommonR.string.profiles_delete_action),
                    onClick = viewModel::deleteCollection,
                    style = SiloDialogActionStyle.Destructive,
                    enabled = canWrite,
                ),
                cancel,
            ),
        )
    }
}

/** Red error text under a dialog's name field. TalkBack reads it out when it appears. */
@Composable
internal fun CollectionDialogError(error: UiText?) {
    if (error == null) return
    Text(
        text = error.text(),
        color = SiloAccent.Red,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
