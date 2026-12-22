package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.player.KeepPlayerSheetImmersive
import org.siloserver.silo.android.ui.screens.player.PlayerChrome
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.RoomsPicker
import org.siloserver.silo.common.remote.name

/** Names a set of rooms, or changes the saved set [initial]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SavedRoomsSheet(
    picker: RoomsPicker,
    devices: RemoteDevices,
    initial: String?,
    immersive: Boolean,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = RoomsSurface,
        contentColor = PlayerChrome.Paper,
    ) {
        if (immersive) KeepPlayerSheetImmersive()
        SavedRoomsForm(
            picker, initial,
            onSave = { name, rooms ->
                devices.saveGroup(name, rooms, initial)
                onDismiss()
            },
            onDelete = {
                initial?.let(devices::deleteGroup)
                onDismiss()
            },
        )
    }
}

@Composable
internal fun SavedRoomsForm(
    picker: RoomsPicker,
    initial: String?,
    onSave: (name: String, rooms: List<String>) -> Unit,
    onDelete: () -> Unit,
) {
    val saved = picker.saved.find { it.group.id == initial }?.group
    var name by rememberSaveable(initial) { mutableStateOf(saved?.name.orEmpty()) }
    var rooms by rememberSaveable(initial) { mutableStateOf(saved?.deviceIds ?: picker.on) }
    val ready = name.isNotBlank() && rooms.size >= 2
    val save = { if (ready) onSave(name.trim(), rooms) }
    val title = stringResource(CommonR.string.remote_devices_save)
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding()
            .padding(horizontal = 20.dp).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        TextField(
            name, { if (it.length <= MAX_NAME) name = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(CommonR.string.remote_devices_name)) },
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
        )
        picker.rooms.forEach { room ->
            val id = room.device.id
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(id in rooms, role = Role.Checkbox) { on ->
                    rooms = if (on) rooms + id else rooms - id
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The name another device will see. "This device" means nothing there.
                Text(if (room.here) room.device.name else room.name(), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Checkbox(
                    id in rooms, onCheckedChange = null, Modifier.padding(12.dp),
                    colors = CheckboxDefaults.colors(checkedColor = PlayerChrome.Paper, checkmarkColor = PlayerChrome.Ink),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.End, Alignment.CenterVertically) {
            if (saved != null) {
                TextButton(onDelete) { Text(stringResource(CommonR.string.remote_devices_remove), color = PlayerChrome.Stop) }
            }
            Button(
                onClick = save, enabled = ready, modifier = Modifier.padding(start = 8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = PlayerChrome.Paper, contentColor = PlayerChrome.Ink),
            ) { Text(stringResource(CommonR.string.common_save)) }
        }
    }
}

private const val MAX_NAME = 80
