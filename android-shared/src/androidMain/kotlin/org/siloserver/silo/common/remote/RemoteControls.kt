package org.siloserver.silo.common.remote

import android.icu.text.ListFormatter
import android.os.Build
import androidx.compose.animation.AnimatedContent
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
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

/** This player has its picture and waits for the rest of its group to reach it. */
@Composable
fun RemoteDevices.isCueing(attempt: String?): Boolean {
    if (attempt == null) return false
    val current = state.collectAsState()
    return remember(current, attempt) { derivedStateOf { current.value.isCueing(attempt) } }.value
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
    click: () -> Unit,
) {
    var focus by remember { mutableStateOf(false) }
    val color = if (focus) Sheet else Ink
    Row(
        modifier.clip(RoundedCornerShape(18.dp)).background(if (focus) Accent else Color.White.copy(.09f))
            .onFocusChanged { focus = it.hasFocus }.clickable(role = Role.Button, onClick = click)
            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        BasicText(text, style = TextStyle(color = color, fontSize = 15.sp, fontWeight = FontWeight.Medium))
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
    val answer = { reply: RemoteAnswer -> devices.confirm(invite.id, reply) }
    val name = invite.requestedByName
    Panel({ answer(RemoteAnswer.Decline) }) {
        Label(stringResource(R.string.remote_devices_invite), title = true)
        if (invite.requestedBy != null && name != null) {
            Label(stringResourceWithNames(R.string.remote_devices_asks, name))
            Choice(stringResource(R.string.remote_devices_always), Modifier.fillMaxWidth()) { answer(RemoteAnswer.Always) }
            Choice(stringResource(R.string.remote_devices_once), Modifier.fillMaxWidth()) { answer(RemoteAnswer.Once) }
            Choice(stringResource(R.string.remote_devices_never), Modifier.fillMaxWidth()) { answer(RemoteAnswer.Never) }
            Choice(stringResource(R.string.remote_devices_decline), Modifier.fillMaxWidth()) { answer(RemoteAnswer.Decline) }
        } else {
            // An older server does not say who asks, so there is nothing to remember.
            invite.sourceName?.let { Label(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(stringResource(R.string.remote_devices_decline), Modifier.weight(1f)) { answer(RemoteAnswer.Decline) }
                Choice(stringResource(R.string.remote_devices_accept), Modifier.weight(1f)) { answer(RemoteAnswer.Once) }
            }
        }
    }
}

@Composable
fun RemoteFailure.text(): String = when {
    "limit" in reason && channel -> stringResource(R.string.tv_live_refused_limit_title)
    // The limit says what to do about it.
    "limit" in reason -> stringResource(R.string.remote_devices_limit)
    // All screens play the same version, so another one has to be picked.
    reason == VERSION_UNSUPPORTED && skipped.isNotEmpty() ->
        stringResourceWithNames(R.string.remote_devices_unsupported, nameList(skipped))
    reason == DECLINED && skipped.isNotEmpty() ->
        stringResourceWithNames(R.string.remote_devices_declined, nameList(skipped))
    skipped.isNotEmpty() -> stringResourceWithNames(R.string.remote_devices_skipped, nameList(skipped))
    reason == CHANNEL_UNAVAILABLE -> stringResource(R.string.tv_player_channelGone_title)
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
    data object Tuning : RemoteStatus
    data class Asking(val name: String) : RemoteStatus
    data class Failed(val failure: RemoteFailure) : RemoteStatus
}

/** A player that opens for another screen shows its own progress. */
internal fun RemoteState.status(): RemoteStatus? = when {
    // Rooms that join after Stop everywhere belong to a newer choice.
    starting != null || stopping != null && rooms.joining.isEmpty() -> null
    rooms.moving -> RemoteStatus.Moving
    rooms.joining.isNotEmpty() -> RemoteStatus.Joining
    tuning != null -> RemoteStatus.Tuning
    asking != null -> RemoteStatus.Asking(asking.device.name)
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
    val picking by devices.picker.collectAsState()
    val window = LocalConfiguration.current
    // Picture in Picture has no room for it.
    val status = state.status()
        .takeIf { !picking && window.screenWidthDp >= 300 && window.screenHeightDp >= 240 }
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
                RemoteStatus.Tuning -> stringResource(R.string.tv_player_tuning)
                is RemoteStatus.Asking -> stringResourceWithNames(R.string.remote_devices_asking, status.name)
                is RemoteStatus.Failed -> status.failure.text()
            },
            Modifier.weight(1f, fill = false),
        )
        if (failure != null && !tv) {
            Image(Icons.Filled.Close, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(Ink.copy(alpha = .7f)))
        }
    }
}

/** A title that plays, and the rooms it plays in, to name on what opens the rooms picker. */
data class ActiveRooms(
    val session: String?,
    val contentId: String?,
    /** In the order of the roster. Null for this device. */
    val rooms: List<String?>,
    /** Those a phone can control itself, the one that leads first. */
    val tvs: List<ActiveTv> = emptyList(),
    /** What plays is this channel, and no title. */
    val channel: RoomsChannel? = null,
)

data class ActiveTv(val name: String, val isRoku: Boolean)

/** What the rooms picker can open: the playback on [session], or all of them. Empty where there is no other screen. */
internal fun RemoteState.activeRooms(session: String?): List<ActiveRooms> {
    val roster = roster ?: return emptyList()
    if (!move && !group || roster.devices.size < 2) return emptyList()
    return roster.controlSources(session).map { source ->
        val rooms = roster.devices.filter { it.id == source.id || source.groupId != null && it.groupId == source.groupId }
        ActiveRooms(
            source.sessionId, source.contentId, rooms.map { room -> room.name.takeIf { room.id != roster.selfId } },
            tvs = rooms.filter { it.isTv }.sortedBy { it.id != source.id }.map { ActiveTv(it.name, it.platform == "roku") },
            channel = source.channelId?.let { RoomsChannel(it, source.channelTitle.orEmpty()) },
        )
    }
}

/** Phones and tablets that have the app open and play nothing, and can play a [channel] if that is what starts. */
internal fun RemoteState.launchTargets(channel: Boolean = false): List<RemoteDevice> = roster?.takeIf { launch && (channels || !channel) }?.let { roster ->
    roster.devices.filter { it.idle && !it.isTv && it.id != roster.selfId && (it.channels || !channel) }
}.orEmpty()

@Composable
fun RemoteDevices.launchTargets(channel: Boolean = false): List<RemoteDevice> {
    val current = state.collectAsState()
    return remember(current, channel) { derivedStateOf { current.value.launchTargets(channel) } }.value
}

/** Changes with the rooms, and not with every position they report. */
@Composable
fun RemoteDevices.activeRooms(session: String? = null): List<ActiveRooms> {
    val current = state.collectAsState()
    return remember(current, session) { derivedStateOf { current.value.activeRooms(session) } }.value
}

/** "Bedroom and Kitchen", or "Bedroom +2". */
@Composable
fun ActiveRooms.names(): String {
    val here = stringResource(R.string.remote_devices_thisDevice)
    val names = rooms.map { it ?: here }
    return if (names.size > 2) "${names.first()} +${LocaleFormat.integer(names.size - 1)}" else nameList(names)
}
