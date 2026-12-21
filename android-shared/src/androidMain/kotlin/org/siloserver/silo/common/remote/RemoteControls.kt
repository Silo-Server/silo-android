package org.siloserver.silo.common.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.flow.StateFlow
import org.siloserver.silo.common.R
import org.siloserver.silo.common.ui.components.RemoteLaunchIndicator
import org.siloserver.silo.network.apiv2.RemoteDevice

/** Read source time from the player, independent of the HUD's throttled presentation model. */
@Composable
fun <T> RemotePlayerBinding(
    devices: RemoteDevices,
    state: StateFlow<T>,
    owner: RemotePlayer,
    sample: (T) -> RemoteOutput,
) {
    DisposableEffect(devices, owner) {
        devices.attach(owner)
        onDispose { devices.detach(owner) }
    }
    val latest by androidx.compose.runtime.rememberUpdatedState(sample)
    LaunchedEffect(state, owner) {
        state.collect { devices.report(owner, latest(it)) }
    }
}

private val Ink = Color(0xFFF6F7FB)
private val Accent = Color(0xFFAFCAFF)
private val Sheet = Color(0xFF171B25)

@Composable
private fun Label(label: String, modifier: Modifier = Modifier, title: Boolean = false) {
    BasicText(label, modifier, style = TextStyle(
        color = Ink, fontSize = if (title) 21.sp else 16.sp,
        fontWeight = if (title) FontWeight.SemiBold else FontWeight.Medium,
    ))
}

@Composable
private fun Choice(text: String, modifier: Modifier = Modifier, click: () -> Unit) {
    var focus by remember { mutableStateOf(false) }
    Box(
        modifier.clip(RoundedCornerShape(18.dp)).background(if (focus) Accent else Color.White.copy(.09f))
            .onFocusChanged { focus = it.hasFocus }.clickable(role = Role.Button, onClick = click)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text, style = TextStyle(color = if (focus) Sheet else Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium))
    }
}

@Composable
private fun Panel(close: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = close) {
        Column(
            Modifier.widthIn(max = 450.dp).fillMaxWidth().background(Sheet, RoundedCornerShape(24.dp))
                .verticalScroll(rememberScrollState()).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }
}

@Composable
fun IncomingRemotePlayback(devices: RemoteDevices) {
    val state by devices.state.collectAsState()
    val invite = state.invite ?: return
    val decline = { devices.confirm(invite.id, false) }
    Panel(decline) {
        Label(stringResource(R.string.remote_devices_invite), title = true)
        invite.sourceName?.let { Label(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice(stringResource(R.string.remote_devices_decline), Modifier.weight(1f), decline)
            Choice(stringResource(R.string.remote_devices_accept), Modifier.weight(1f)) { devices.confirm(invite.id, true) }
        }
    }
}

@Composable
fun RemoteControls(
    devices: RemoteDevices,
    session: String?,
    modifier: Modifier = Modifier,
) {
    val state by devices.state.collectAsState()
    val roster = state.roster ?: return
    if (!state.move && !state.group) return
    val sources = roster.devices.filter { it.sessionId != null && (session == null || it.sessionId == session) }
    var opened by remember(roster.selfId) { mutableStateOf(false) }
    if (!opened && (sources.isEmpty() || roster.devices.size < 2)) return
    val label = stringResource(R.string.remote_devices_title)
    Choice(label, modifier) { opened = true }
    if (!opened) return
    Panel({ opened = false }) {
        Label(label, title = true)
        val pending = state.pending
        if (pending != null) {
            Row(
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RemoteLaunchIndicator(Modifier.size(32.dp), Accent)
                Label(stringResource(when (pending.action) {
                    "add" -> R.string.remote_devices_joining
                    "move" -> R.string.remote_devices_moving
                    else -> R.string.common_loading
                }))
            }
        } else {
            state.error?.let { code ->
                Label(stringResource(if ("limit" in code) R.string.remote_devices_limit else R.string.remote_devices_failed),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            sources.distinctBy { it.groupId ?: it.id }.forEach { source ->
                DeviceChoices(devices, state, source)
            }
        }
        Choice(stringResource(R.string.common_done), Modifier.fillMaxWidth()) {
            devices.dismissError()
            opened = false
        }
    }
}

@Composable
private fun DeviceChoices(devices: RemoteDevices, state: RemoteState, source: RemoteDevice) {
    val roster = state.roster ?: return
    val members = roster.devices.filter { it.id == source.id || (source.groupId != null && it.groupId == source.groupId) }
    val available = roster.devices.filter { it.idle }
    val allTvs = roster.availableTvs()
    val nameHere = stringResource(R.string.remote_devices_thisDevice)
    fun name(it: RemoteDevice) = if (it.id == roster.selfId) nameHere else it.name
    Label(members.joinToString(" · ", transform = ::name))
    if (state.group && source.groupId != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Choice(androidx.compose.ui.res.pluralStringResource(R.plurals.player_skip_back, 10, 10), Modifier.weight(1f)) {
                devices.request("seek", source, position = (source.position - 10).coerceAtLeast(0.0))
            }
            Choice(stringResource(if (source.paused) R.string.common_play else R.string.player_controls_pause), Modifier.weight(1f)) {
                devices.request(if (source.paused) "play" else "pause", source)
            }
            Choice(androidx.compose.ui.res.pluralStringResource(R.plurals.player_skip_forward, 30, 30), Modifier.weight(1f)) {
                devices.request("seek", source, position = source.position + 30)
            }
        }
        for (device in members) {
            Label(name(device))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Choice(stringResource(R.string.remote_devices_only), Modifier.weight(1f)) {
                    devices.request("only", source, listOf(device.id))
                }
                Choice(stringResource(R.string.remote_devices_remove), Modifier.weight(1f)) {
                    devices.request("remove", source, listOf(device.id))
                }
            }
        }
        Choice(stringResource(R.string.remote_devices_stopAll), Modifier.fillMaxWidth()) { devices.request("stop_all", source) }
    }
    for (device in available) {
        Label(name(device))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (state.move && source.groupId == null) {
                Choice(stringResource(if (device.id == roster.selfId) R.string.remote_devices_here else R.string.remote_devices_move),
                    Modifier.weight(1f)) { devices.request("move", source, listOf(device.id)) }
            }
            if (state.group) {
                Choice(stringResource(R.string.remote_devices_add), Modifier.weight(1f)) {
                    devices.request("add", source, listOf(device.id))
                }
            }
        }
    }
    if (!state.group) return
    if (allTvs.size >= 2 && allTvs.size + members.size <= 16) {
        Choice(stringResource(R.string.remote_devices_all) + " · " + allTvs.joinToString(", ", transform = ::name),
            Modifier.fillMaxWidth()) { devices.request("add", source, allTvs.map { it.id }) }
    }
    val memberIds = members.map { it.id }
    for (group in roster.groups) {
        val needed = group.deviceIds - memberIds.toSet()
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (needed.isNotEmpty() && needed.all { id -> available.any { it.id == id } }) {
                val targets = available.filter { it.id in needed }
                Choice(group.name + " · " + targets.joinToString(", ", transform = ::name), Modifier.weight(1f)) {
                    devices.request("add", source, needed)
                }
            } else Label(group.name, modifier = Modifier.weight(1f))
            Choice(stringResource(R.string.remote_devices_remove)) { devices.request("delete_group", groupId = group.id) }
        }
    }
    if (memberIds.size < 2) return
    var groupName by remember(memberIds) { mutableStateOf("") }
    val prompt = stringResource(R.string.remote_devices_name)
    BasicTextField(
        value = groupName,
        onValueChange = { if (it.length <= 80) groupName = it },
        singleLine = true,
        textStyle = TextStyle(color = Ink, fontSize = 16.sp),
        cursorBrush = SolidColor(Accent),
        modifier = Modifier.fillMaxWidth().background(Color.Black.copy(.25f), RoundedCornerShape(12.dp))
            .padding(14.dp).semantics { contentDescription = prompt },
        decorationBox = { field ->
            Box {
                if (groupName.isEmpty()) Label(prompt)
                field()
            }
        },
    )
    if (groupName.isNotBlank()) {
        Choice(stringResource(R.string.remote_devices_save), Modifier.fillMaxWidth()) {
            devices.request("save_group", targets = memberIds, name = groupName.trim())
        }
    }
}
