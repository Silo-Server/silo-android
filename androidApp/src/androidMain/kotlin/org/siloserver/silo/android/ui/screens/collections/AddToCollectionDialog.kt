package org.siloserver.silo.android.ui.screens.collections

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.runtime.mutableStateOf
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.pluralStringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.repository.CollectionRepository

/** Keep the picker in the calling screen when the menu closes. */
@Composable
internal fun rememberCollectionPicker(
    contentId: String,
    title: String,
    onChanged: () -> Unit = {},
): () -> Unit {
    val open = remember(contentId) { mutableStateOf(false) }
    if (open.value) {
        AddToCollectionDialog(contentId, title, onDismiss = { open.value = false }, onChanged = onChanged)
    }
    return { open.value = true }
}

@Composable
internal fun AddToCollectionRow(open: () -> Unit, dismiss: () -> Unit) {
    MediaActionRow(
        text = stringResource(CommonR.string.collections_addTo_menuAction),
        icon = Icons.Outlined.CreateNewFolder,
        accent = SiloAccent.Amber,
        onClick = {
            dismiss()
            open()
        },
    )
}

@Composable
internal fun AddToCollectionDialog(
    contentId: String,
    title: String,
    onDismiss: () -> Unit,
    onChanged: () -> Unit = {},
    onMembershipChanged: (String) -> Unit = {},
) {
    val repository = koinInject<CollectionRepository>()
    key(contentId) {
        val membershipChanged = rememberUpdatedState(onMembershipChanged)
        val state = remember(repository) {
            AddToCollectionState(repository, contentId) { membershipChanged.value(it) }
        }
        val scope = rememberCoroutineScope()
        LaunchedEffect(state) { state.load() }
        val close = {
            if (!state.saving) {
                onDismiss()
                if (state.changed) onChanged()
            }
        }
        SiloDialog(
            title = stringResource(CommonR.string.collections_addTo_title),
            message = title,
            onDismissRequest = close,
            actions = listOf(
                SiloDialogAction(
                    label = stringResource(CommonR.string.common_done),
                    onClick = close,
                    style = SiloDialogActionStyle.Primary,
                    enabled = !state.saving,
                ),
            ),
        ) {
            CollectionNameField(state) { scope.launch { state.create() } }
            if (state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it.text(), color = MaterialTheme.colorScheme.error) }
            if (state.needsReload || state.rows.any(state::isUnconfirmed)) {
                TextButton(onClick = { scope.launch { state.load() } }, enabled = !state.loading && !state.saving) {
                    Text(stringResource(CommonR.string.common_retry))
                }
            }
            when {
                state.loading -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(stringResource(CommonR.string.collections_addTo_loading))
                }
                state.rows.isEmpty() -> if (!state.needsReload && state.error == null) {
                    Text(stringResource(CommonR.string.collections_addTo_emptyBody))
                }
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    items(state.rows, key = { it.id }) { row ->
                        CollectionChoice(row, state.enabled, state.isUnconfirmed(row)) {
                            scope.launch { state.toggle(row) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CollectionNameField(state: AddToCollectionState, onCreate: () -> Unit) {
    val focus = LocalFocusManager.current
    val create = {
        if (state.enabled && state.name.isNotBlank()) {
            focus.clearFocus()
            onCreate()
        }
    }
    OutlinedTextField(
        value = state.name,
        onValueChange = { state.name = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(CommonR.string.collections_create_title)) },
        enabled = state.enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { create() }),
        trailingIcon = {
            IconButton(onClick = create, enabled = state.enabled && state.name.isNotBlank()) {
                Icon(Icons.Filled.AddCircle, contentDescription = stringResource(CommonR.string.collections_create_action))
            }
        },
    )
}

@Composable
private fun CollectionChoice(row: Collection, enabled: Boolean, unconfirmed: Boolean, onToggle: () -> Unit) {
    val checked = row.contains
    val action = when {
        unconfirmed -> Modifier
        checked == null -> Modifier.clickable(
            enabled = enabled,
            onClickLabel = stringResource(CommonR.string.collections_addTo_menuAction),
            role = Role.Button,
            onClick = onToggle,
        )
        else -> Modifier.toggleable(checked, enabled, role = Role.Checkbox, onValueChange = { onToggle() })
    }
    Row(
        modifier = Modifier.fillMaxWidth().then(action).heightIn(min = 56.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when {
            unconfirmed -> Icon(Icons.Outlined.Warning, stringResource(CommonR.string.detail_unknown))
            checked == null -> Icon(Icons.Outlined.AddCircleOutline, null, tint = MaterialTheme.colorScheme.primary)
            else -> Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        }
        Column {
            Text(row.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            row.itemCount?.let { count ->
                Text(
                    pluralStringResourceWithNames(CommonR.plurals.collections_itemCount, count),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
