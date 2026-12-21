package org.siloserver.silo.common.remote

import android.icu.text.ListFormatter
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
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
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion
import org.siloserver.silo.common.ui.components.RemoteLaunchIndicator
import org.siloserver.silo.network.apiv2.RemoteDevice

/** Recompose the player on membership changes, without following the roster's position samples. */
@Composable
fun RemoteDevices.isPlayingInGroup(session: String?): Boolean {
    val current = state.collectAsState()
    return remember(current, session) { derivedStateOf { current.value.isGrouped(session) } }.value
}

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
private fun Choice(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    click: () -> Unit,
) {
    var focus by remember { mutableStateOf(false) }
    Box(
        modifier.clip(RoundedCornerShape(18.dp)).background(if (focus) Accent else Color.White.copy(.09f))
            .onFocusChanged { focus = it.hasFocus }.clickable(role = Role.Button, onClick = click)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (focus) Sheet else Ink
        if (icon == null) {
            BasicText(text, style = TextStyle(color = tint, fontSize = 15.sp, fontWeight = FontWeight.Medium))
        } else {
            Image(icon, text, Modifier.size(26.dp), colorFilter = ColorFilter.tint(tint))
        }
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
            Choice(stringResource(R.string.remote_devices_decline), Modifier.weight(1f), click = decline)
            Choice(stringResource(R.string.remote_devices_accept), Modifier.weight(1f)) { devices.confirm(invite.id, true) }
        }
    }
}

@Composable
private fun RemoteFailure.text(): String = when {
    skipped.isNotEmpty() -> stringResourceWithNames(R.string.remote_devices_skipped, nameList(skipped))
    "limit" in reason -> stringResource(R.string.remote_devices_limit)
    else -> stringResource(R.string.remote_devices_failed)
}

private fun nameList(names: List<String>): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        ListFormatter.getInstance(LocaleFormat.interfaceLocale()).format(names)
    } else names.joinToString(", ")

/** What to say while no picker is open. The player that asked for it may already have closed. */
internal sealed interface RemoteStatus {
    data object Moving : RemoteStatus
    data object Joining : RemoteStatus
    data class Failed(val failure: RemoteFailure) : RemoteStatus
}

/** A TV player that opens for another screen covers the TV with its own progress. */
internal fun RemoteState.status(startCoversScreen: Boolean): RemoteStatus? = when {
    starting != null && startCoversScreen -> null
    pending?.action == "move" -> RemoteStatus.Moving
    pending?.action == "add" || starting?.joining == true -> RemoteStatus.Joining
    else -> failure?.takeIf { it.everywhere }?.let(RemoteStatus::Failed)
}

/**
 * Progress and errors of a move or add this device started, over whichever screen is open.
 * It never takes focus. A tap dismisses an error on a phone, [onBack] does on a TV.
 */
@Composable
fun RemotePlaybackStatus(
    devices: RemoteDevices,
    tv: Boolean,
    modifier: Modifier = Modifier,
    onBack: @Composable (dismiss: () -> Unit) -> Unit = {},
) {
    val state by devices.state.collectAsState()
    val pickers by devices.openPickers.collectAsState()
    val window = LocalConfiguration.current
    // Picture in Picture has no room for it.
    val status = state.status(startCoversScreen = tv)
        .takeIf { pickers == 0 && window.screenWidthDp >= 300 && window.screenHeightDp >= 240 }
    if (status is RemoteStatus.Failed) onBack(devices::dismissFailure)
    val fade = if (rememberReduceMotion()) snap<Float>() else tween(180)
    AnimatedContent(
        status, modifier, { fadeIn(fade) togetherWith fadeOut(fade) },
        contentAlignment = Alignment.TopCenter, label = "remoteStatus",
    ) { shown ->
        if (shown != null) StatusPill(shown, tv, devices::dismissFailure)
    }
}

@Composable
private fun StatusPill(status: RemoteStatus, tv: Boolean, dismiss: () -> Unit) {
    val failure = (status as? RemoteStatus.Failed)?.failure
    val shape = RoundedCornerShape(24.dp)
    val action = if (failure != null && !tv) {
        Modifier.clickable(onClickLabel = stringResource(R.string.watchParty_action_dismiss), onClick = dismiss)
    } else Modifier
    Row(
        Modifier.widthIn(max = if (tv) 520.dp else 380.dp).clip(shape).background(Sheet.copy(alpha = .96f))
            .border(1.dp, Color.White.copy(.12f), shape).then(action)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (failure == null) RemoteLaunchIndicator(Modifier.size(28.dp), Accent)
        Label(
            when (status) {
                RemoteStatus.Moving -> stringResource(R.string.remote_devices_moving)
                RemoteStatus.Joining -> stringResource(R.string.remote_devices_joining)
                is RemoteStatus.Failed -> status.failure.text()
            },
            Modifier.weight(1f, fill = false),
        )
        if (failure != null && !tv) {
            Image(Icons.Filled.Close, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(Ink.copy(alpha = .7f)))
        }
    }
}

@Composable
fun RemoteControls(
    devices: RemoteDevices,
    session: String?,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit = rememberRemotePicker(devices, session),
) {
    val state by devices.state.collectAsState()
    val roster = state.roster ?: return
    if (!state.move && !state.group) return
    if (roster.devices.size < 2 || roster.controlSources(session).isEmpty()) return
    Choice(stringResource(R.string.remote_devices_title), modifier, click = onOpen)
}

/** The source TV yields before the destination starts. Only the trigger goes away during that gap. */
@Composable
fun RemoteTvControls(devices: RemoteDevices, session: String?) {
    val open = rememberRemotePicker(devices, session, closeOnSessionChange = false)
    if (session != null) RemoteControls(devices, session, onOpen = open)
}

/** A player's dialog belongs to its session, outside the controls that fade after inactivity. */
@Composable
fun rememberRemotePicker(
    devices: RemoteDevices,
    session: String?,
    closeOnSessionChange: Boolean = true,
): () -> Unit {
    val state by devices.state.collectAsState()
    val roster = state.roster
    val owner = session.takeIf { closeOnSessionChange }
    var opened by remember(devices, owner, roster?.selfId) { mutableStateOf(false) }
    val open = {
        // What went wrong last time says nothing about what the viewer picks now.
        devices.dismissFailure()
        opened = true
    }
    if (!opened || roster == null) return open
    DisposableEffect(devices) {
        devices.openPickers.value++
        onDispose { devices.openPickers.value-- }
    }
    Panel({ opened = false }) {
        Label(stringResource(R.string.remote_devices_title), title = true)
        val pending = state.pending
        var height by remember { mutableIntStateOf(0) }
        val motion = if (rememberReduceMotion()) Modifier else Modifier.animateContentSize(tween(180))
        Box(Modifier.fillMaxWidth().then(motion), contentAlignment = Alignment.Center) {
            if (pending != null) {
                // Hold the picker open at the last measured height while the server replies.
                Column(
                    Modifier.fillMaxWidth().heightIn(min = with(LocalDensity.current) { height.toDp() }),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        RemoteLaunchIndicator(Modifier.size(36.dp), Accent)
                        Label(stringResource(when (pending.action) {
                            "add" -> R.string.remote_devices_joining
                            "move" -> R.string.remote_devices_moving
                            else -> R.string.common_loading
                        }))
                    }
                    // A screen that never starts must not keep the others from being stopped.
                    val source = roster.devices.find { it.id == pending.sourceId && it.sessionId != null }
                    if (pending.action == "add" && source != null) StopEverywhere(devices, source)
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().onSizeChanged { height = it.height },
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    state.failure?.let {
                        Label(it.text(), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    roster.controlSources(session).forEach { source ->
                        DeviceChoices(devices, state, source)
                    }
                }
            }
        }
        Choice(stringResource(R.string.common_done), Modifier.fillMaxWidth()) {
            devices.dismissFailure()
            opened = false
        }
    }
    return open
}

@Composable
private fun StopEverywhere(devices: RemoteDevices, source: RemoteDevice) {
    Choice(stringResource(R.string.remote_devices_stopAll), Modifier.fillMaxWidth()) { devices.request("stop_all", source) }
}

@Composable
private fun DeviceChoices(devices: RemoteDevices, state: RemoteState, source: RemoteDevice) {
    val roster = state.roster ?: return
    val members = roster.devices.filter { it.id == source.id || (source.groupId != null && it.groupId == source.groupId) }
    val available = roster.devices.filter { it.idle }
    val allTvs = roster.availableTvs()
    val nameHere = stringResource(R.string.remote_devices_thisDevice)
    fun name(it: RemoteDevice) = if (it.id == roster.selfId) nameHere else it.name
    BasicText(
        members.joinToString(" · ", transform = ::name),
        style = TextStyle(color = Accent, fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    )
    if (state.group && source.groupId != null) {
        val paused = state.isPaused(source)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Choice(
                androidx.compose.ui.res.pluralStringResource(R.plurals.player_skip_back, 10, 10),
                Modifier.weight(1f), icon = Icons.Filled.Replay10,
            ) {
                devices.jump(source, -10)
            }
            Choice(
                stringResource(if (paused) R.string.common_play else R.string.player_controls_pause),
                Modifier.weight(1f), icon = if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
            ) {
                devices.toggle(source)
            }
            Choice(
                androidx.compose.ui.res.pluralStringResource(R.plurals.player_skip_forward, 30, 30),
                Modifier.weight(1f), icon = Icons.Filled.Forward30,
            ) {
                devices.jump(source, 30)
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
        StopEverywhere(devices, source)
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
