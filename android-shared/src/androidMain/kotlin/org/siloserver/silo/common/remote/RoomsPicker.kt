package org.siloserver.silo.common.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.siloserver.silo.common.R
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteGroup

/** One screen in the picker. */
data class Room(
    val device: RemoteDevice,
    val here: Boolean,
    val status: Status,
    val failure: RoomFailure? = null,
    /** Tells two rooms of the same name apart. */
    val suffix: String? = null,
) {
    enum class Status {
        Off,
        Joining,
        Playing,
        /** It plays another title. The picker can switch to that one, but not add this screen. */
        Elsewhere,
    }

    val on get() = status == Status.Joining || status == Status.Playing
}

data class SavedRooms(val group: RemoteGroup, val on: Boolean)

/** Everything a rooms picker shows, on a phone and on a TV. */
data class RoomsPicker(
    val source: RemoteDevice,
    val paused: Boolean,
    val rooms: List<Room>,
    /** Whether every TV plays, or null with fewer than two TVs around. */
    val everywhere: Boolean?,
    val saved: List<SavedRooms>,
    /** The server can play on several screens. Otherwise a room only replaces the last one. */
    val canGroup: Boolean,
    /** One screen hands the title to another. */
    val moving: Boolean = false,
    /** What plays is a channel: the one it is on, or changes to. */
    val channel: RoomsChannel? = null,
) {
    val on: List<String> get() = rooms.filter { it.on }.map { it.device.id }
}

/** [name] is its number and name. While it is [tuning] the rooms still come from another one. */
data class RoomsChannel(val id: String, val name: String, val tuning: Boolean = false)

private fun RemoteState.channel(source: RemoteDevice): RoomsChannel? =
    tuning?.takeIf { it.isFor(source) }?.channel?.let { RoomsChannel(it.id, LiveTvFormat.channelName(it), tuning = true) }
        ?: source.channelId?.let { RoomsChannel(it, source.channelTitle.orEmpty()) }

/** The leader, the other screens that play, this device, the rest. The order holds while the picker is open, so no row moves under a finger. */
internal fun RemoteState.roomOrder(): List<String> {
    val roster = roster ?: return emptyList()
    return roster.devices.sortedBy {
        when {
            it.id == rooms.source?.id -> 0
            it.id in rooms.playing -> 1
            it.id == roster.selfId -> 2
            it.idle -> 3
            else -> 4
        }
    }.map { it.id }.distinct()
}

internal fun RemoteState.picker(order: List<String>): RoomsPicker? {
    val roster = roster ?: return null
    val source = rooms.source ?: return null
    val switchable = roster.rooms(rooms).associateBy { it.id }
    // A free screen that can't play channels has nothing to do with one.
    val devices = roster.devices.distinctBy { it.id }.filter { !it.idle || it.id in switchable || source.channelId == null }
    val listed = devices.map { device ->
        Room(
            device, here = device.id == roster.selfId,
            status = when {
                device.id in rooms.on -> if (device.id in rooms.playing) Room.Status.Playing else Room.Status.Joining
                device.id in switchable -> Room.Status.Off
                else -> Room.Status.Elsewhere
            },
            failure = rooms.failures[device.id],
            suffix = device.id.takeLast(4).takeIf {
                device.id != roster.selfId && devices.any { it.name == device.name && it.id != device.id }
            },
        )
    }.sortedBy { room -> order.indexOf(room.device.id).let { if (it < 0) Int.MAX_VALUE else it } }
    val tvs = switchable.values.filter { it.isTv }
    return RoomsPicker(
        source = source,
        paused = isPaused(source),
        rooms = listed,
        everywhere = if (group && tvs.size > 1) tvs.all { it.id in rooms.on } else null,
        saved = if (!group) emptyList() else roster.groups.mapNotNull { saved ->
            val around = saved.deviceIds.filterTo(hashSetOf()) { it in switchable }
            if (around.isEmpty()) null else SavedRooms(saved, on = around == rooms.on)
        },
        canGroup = group,
        moving = rooms.moving,
        channel = channel(source),
    )
}

/** What the open picker shows, or null while it is closed. Closes it once nothing plays any more. */
@Composable
fun rememberRoomsPicker(devices: RemoteDevices): RoomsPicker? {
    val open by devices.picker.collectAsState()
    val state by devices.state.collectAsState()
    var order by rememberSaveable(open) { mutableStateOf(if (open) state.roomOrder() else emptyList()) }
    val over = state.rooms.playing.isEmpty() && state.rooms.on.isEmpty()
    LaunchedEffect(open, over) {
        if (!open || !over) return@LaunchedEffect
        // A player that restarts is away for a moment.
        delay(CLOSE_AFTER_MS)
        devices.closeEmptyPicker()
    }
    // The player this device is about to open needs the screen.
    LaunchedEffect(state.starting != null) { if (state.starting != null) devices.closePicker() }
    if (!open) return null
    val player = devices.playing.collectAsState()
    val channel = devices.playingChannel.collectAsState()
    val pausedHere by remember(player, channel) {
        derivedStateOf { player.value?.let { it.session to it.paused } ?: channel.value?.let { it.viewing to it.paused } }
    }
    val picker = state.picker(order)?.let { shown ->
        val alone = shown.source.groupId == null && shown.source.id == state.roster?.selfId
        pausedHere?.takeIf { alone && it.first == shown.source.sessionId }?.let { shown.copy(paused = it.second) } ?: shown
    } ?: return null
    LaunchedEffect(picker.rooms.size) {
        order = order + (picker.rooms.map { it.device.id } - order.toSet())
    }
    return picker
}

/** Where the title is, a few times a second. Nothing else redraws for it. */
@Composable
fun RemoteDevices.rememberPosition(source: RemoteDevice): () -> Double {
    var position by remember(source.id, source.contentId) { mutableDoubleStateOf(positionOf(source)) }
    LaunchedEffect(this, source) {
        while (isActive) {
            position = positionOf(source)
            delay(POSITION_MS)
        }
    }
    return { position }
}

@Composable
fun Room.name(): String = if (here) stringResource(R.string.remote_devices_thisDevice) else device.name

/** The quiet line under a room's name. */
@Composable
fun Room.statusText(picker: RoomsPicker): String? = when {
    failure != null -> RemoteFailure(failure.reason, if (failure.leaving) emptyList() else listOf(name())).text()
    status == Room.Status.Joining ->
        stringResource(if (picker.moving) R.string.remote_devices_moving else R.string.remote_devices_joining)
    status == Room.Status.Elsewhere -> stringResource(R.string.cast_picker_playingNow)
    status != Room.Status.Playing -> null
    picker.paused -> stringResource(R.string.player_seek_paused)
    else -> stringResource(R.string.cast_picker_playingNow)
}

/** The word for playing on this room and nowhere else. */
@Composable
fun RoomsPicker.onlyText(room: Room): String = stringResource(
    when {
        on.size > 1 || room.on -> R.string.remote_devices_only
        room.here -> R.string.remote_devices_here
        else -> R.string.remote_devices_move
    },
)

/** Ending playback on one room is stopping it. On several it needs to say so. */
@Composable
fun RoomsPicker.stopText(): String =
    stringResource(if (on.size > 1) R.string.remote_devices_stopAll else R.string.cast_remote_stopPlayback)

private const val CLOSE_AFTER_MS = 3_000L
private const val POSITION_MS = 250L
