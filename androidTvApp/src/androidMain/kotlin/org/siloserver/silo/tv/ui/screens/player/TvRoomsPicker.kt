package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.Room
import org.siloserver.silo.common.remote.RoomsPicker
import org.siloserver.silo.common.remote.name
import org.siloserver.silo.common.remote.onlyText
import org.siloserver.silo.common.remote.rememberPosition
import org.siloserver.silo.common.remote.rememberRoomsPicker
import org.siloserver.silo.common.remote.statusText
import org.siloserver.silo.common.remote.stopText
import org.siloserver.silo.common.remote.text
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.settings.SeekIntervalPair
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.tv.ui.components.TvDialog
import org.siloserver.silo.tv.ui.components.TvDialogAction
import org.siloserver.silo.tv.ui.components.TvDialogActionStyle
import org.siloserver.silo.tv.ui.components.TvDialogDefaults
import org.siloserver.silo.tv.ui.components.TvSeekIntervalIcon
import org.siloserver.silo.tv.ui.components.TvTextInputDialog
import org.siloserver.silo.tv.ui.components.rememberTvDialogInitialFocus
import org.siloserver.silo.tv.ui.components.tvDialogSurface
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.theme.LeftToRight

/** What the picker names. Everything is empty until the catalog answers. */
internal data class TvRoomsTitle(val heading: String = "", val code: UiText? = null, val episode: String? = null)

/** The rooms picker over the player. Select switches a room, holding Select offers the rest. */
@Composable
fun TvRoomsPickerHost(
    devices: RemoteDevices,
    repository: CatalogRepository = koinInject(),
    seekIntervals: SeekIntervalStore = koinInject(),
) {
    val picker = rememberRoomsPicker(devices) ?: return
    val intervals by seekIntervals.state.collectAsState()
    val content = picker.source.contentId
    val title by produceState(TvRoomsTitle(), content) {
        value = TvRoomsTitle()
        val detail = content?.let { repository.getCachedItemDetail(it) ?: (repository.getItemDetail(it) as? ApiResult.Success)?.data }
        if (detail != null) value = detail.roomsTitle()
    }
    val channel = picker.channel
    val heading = if (channel == null) title else {
        TvRoomsTitle(channel.name, episode = stringResource(CommonR.string.tv_player_tuning).takeIf { channel.tuning })
    }
    Dialog(devices::closePicker, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(TvDialogDefaults.Scrim), contentAlignment = Alignment.Center) {
            TvRoomsPicker(picker, heading, devices, intervals.video(LEGACY_TV_VIDEO_SEEK_INTERVALS))
        }
    }
}

private fun ItemDetail.roomsTitle(): TvRoomsTitle {
    val series = seriesTitle?.takeIf { type == "episode" && it.isNotBlank() } ?: return TvRoomsTitle(title)
    val season = seasonNumber
    val episode = episodeNumber
    val code = if (season != null && episode != null) {
        EpisodeLabel.text(season, episode, episodeLabels, airDate, EpisodeCodeStyle.Spaced)
    } else null
    return TvRoomsTitle(series, code, title.takeIf { it.isNotBlank() })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TvRoomsPicker(picker: RoomsPicker, title: TvRoomsTitle, devices: RemoteDevices, seek: SeekIntervalPair) {
    val first = remember { FocusRequester() }
    // The room a viewer most likely came to add.
    val target = remember { picker.rooms.firstOrNull { it.status == Room.Status.Off }?.device?.id ?: picker.rooms.firstOrNull()?.device?.id }
    var held by remember { mutableStateOf<Room?>(null) }
    var group by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf(false) }
    /** Counts presses on the last room that is on. Each one points at Stop. */
    var refusals by remember { mutableIntStateOf(0) }
    Row(
        Modifier.width(820.dp).heightIn(max = 470.dp).tvDialogSurface().tvModalFocusBoundary()
            .then(rememberTvDialogInitialFocus(first)).padding(28.dp),
        horizontalArrangement = Arrangement.spacedBy(32.dp),
    ) {
        Header(picker, title, devices, seek, Modifier.width(290.dp).align(Alignment.CenterVertically))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp)) {
            picker.everywhere?.let { on ->
                RoomRow(RoomsIcon, stringResource(CommonR.string.remote_devices_all), null, on = on) { devices.playEverywhere(!on) }
            }
            if (picker.saved.isNotEmpty()) {
                FlowRow(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(4.dp)) {
                    picker.saved.forEach { saved ->
                        TvAction(saved.group.name, selected = saved.on, onHold = { group = saved.group.id }) {
                            devices.playGroup(saved.group)
                        }
                    }
                }
            }
            picker.rooms.forEach { room ->
                key(room.device.id) {
                    val elsewhere = room.status == Room.Status.Elsewhere
                    RoomRow(
                        if (room.device.isTv) Icons.Outlined.Tv else Icons.Outlined.Smartphone,
                        listOfNotNull(room.name(), room.suffix).joinToString(" · "), room.statusText(picker),
                        Modifier.then(if (room.device.id == target) Modifier.focusRequester(first) else Modifier),
                        on = room.on.takeUnless { elsewhere }, joining = room.status == Room.Status.Joining, failed = room.failure != null,
                        onHold = { held = room.takeUnless { elsewhere || it.on && picker.on.size == 1 } },
                    ) {
                        if (elsewhere) devices.control(room.device)
                        else if (!devices.turn(room.device.id, !room.on)) refusals++
                    }
                }
            }
            Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp)) {
                if (picker.canGroup && picker.on.size > 1) {
                    TvAction(stringResource(CommonR.string.remote_devices_save), quiet = true) { naming = true }
                }
                TvAction(picker.stopText(), quiet = true, pointed = refusals) {
                    devices.stopEverywhere()
                    devices.closePicker()
                }
            }
        }
    }
    held?.let { room -> RoomActions(picker, room, devices) { held = null } }
    group?.let { id ->
        val saved = picker.saved.find { it.group.id == id }?.group
        TvDialog(
            title = saved?.name.orEmpty(), onDismissRequest = { group = null },
            actions = listOf(
                TvDialogAction(stringResource(CommonR.string.common_cancel), { group = null }),
                TvDialogAction(
                    stringResource(CommonR.string.remote_devices_remove),
                    { devices.deleteGroup(id); group = null },
                    TvDialogActionStyle.Destructive,
                ),
            ),
        )
    }
    if (naming) {
        TvTextInputDialog(
            title = stringResource(CommonR.string.remote_devices_save), label = stringResource(CommonR.string.remote_devices_name),
            confirmLabel = stringResource(CommonR.string.common_save), onDismiss = { naming = false },
            onConfirm = { name ->
                devices.saveGroup(name.trim().take(MAX_GROUP_NAME), picker.on)
                naming = false
            },
        )
    }
}

@Composable
private fun RoomActions(picker: RoomsPicker, room: Room, devices: RemoteDevices, dismiss: () -> Unit) {
    val change = stringResource(if (room.on) CommonR.string.remote_devices_remove else CommonR.string.remote_devices_add)
    TvDialog(
        title = room.name(), onDismissRequest = dismiss,
        actions = buildList {
            add(TvDialogAction(picker.onlyText(room), { devices.playOnly(room.device.id); dismiss() }, TvDialogActionStyle.Primary))
            if (picker.canGroup) add(TvDialogAction(change, { devices.turn(room.device.id, !room.on); dismiss() }))
        },
        initialFocusIndex = 0,
    )
}

@Composable
private fun Header(
    picker: RoomsPicker,
    title: TvRoomsTitle,
    devices: RemoteDevices,
    seek: SeekIntervalPair,
    modifier: Modifier,
) {
    val source = picker.source
    Column(modifier, Arrangement.spacedBy(6.dp)) {
        Text(title.heading, style = TvPlayerType.ConfirmTitle, maxLines = 3, overflow = TextOverflow.Ellipsis)
        val episode = listOfNotNull(title.code?.text(), title.episode).joinToString(" · ")
        if (episode.isNotEmpty()) Text(episode, style = TvPlayerType.Body, maxLines = 3, overflow = TextOverflow.Ellipsis)
        val duration = devices.durationHere(source)
        // A channel stays at live, so there is nothing to skip.
        val skips = picker.channel == null
        LeftToRight {
            if (duration != null) Progress(devices, picker, duration)
            Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                if (skips) SkipButton(forward = false, seek.backSeconds) { devices.jump(source, -seek.backSeconds) }
                TransportButton(
                    stringResource(if (picker.paused) CommonR.string.common_play else CommonR.string.player_controls_pause),
                    onClick = { devices.toggle(source) },
                ) {
                    Icon(if (picker.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, null, Modifier.size(26.dp))
                }
                if (skips) SkipButton(forward = true, seek.forwardSeconds) { devices.jump(source, seek.forwardSeconds) }
            }
        }
        Failure(devices)
    }
}

/** What went wrong with anything but a room, which says it on its own row. */
@Composable
private fun Failure(devices: RemoteDevices) {
    val state by devices.state.collectAsState()
    state.failure?.let {
        Text(it.text(), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, TvPlayerChrome.StopText, style = TvPlayerType.RowDetail)
    }
}

@Composable
private fun SkipButton(forward: Boolean, seconds: Int, onClick: () -> Unit) {
    val label = if (forward) CommonR.plurals.player_skip_forward else CommonR.plurals.player_skip_back
    TransportButton(pluralStringResource(label, seconds, seconds), onClick) {
        TvSeekIntervalIcon(forward, seconds, contentDescription = null, Modifier.size(26.dp), LocalContentColor.current)
    }
}

@Composable
private fun Progress(devices: RemoteDevices, picker: RoomsPicker, duration: Double) {
    val position = devices.rememberPosition(picker.source)
    val live = position().coerceIn(0.0, duration)
    Column(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth().height(4.dp).background(TvPlayerChrome.Chip, CircleShape)) {
            Box(Modifier.fillMaxWidth((live / duration).toFloat()).fillMaxHeight().background(TvPlayerChrome.Paper, CircleShape))
        }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Text(formatTimelineClock(live), style = TvPlayerType.Figures)
            Text("-" + formatTimelineClock(duration - live), style = TvPlayerType.Figures)
        }
    }
}

/** TV Surface, because holding Select on a remote does not reach foundation's long click reliably. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvPressable(
    onClick: () -> Unit,
    modifier: Modifier,
    round: Boolean = false,
    rest: Color = Color.Transparent,
    onHold: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick, onLongClick = onHold, modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(if (round) CircleShape else RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = rest, contentColor = TvPlayerChrome.Paper,
            focusedContainerColor = TvPlayerChrome.Paper, focusedContentColor = TvPlayerChrome.Ink,
            pressedContainerColor = TvPlayerChrome.Paper, pressedContentColor = TvPlayerChrome.Ink,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) { content() }
}

@Composable
private fun TransportButton(label: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    TvPressable(onClick, Modifier.size(48.dp).semantics { contentDescription = label }, round = true) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { icon() }
    }
}

@Composable
private fun TvAction(
    label: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    quiet: Boolean = false,
    /** Lights up for a moment each time this grows. */
    pointed: Int = 0,
    onHold: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    var lit by remember { mutableStateOf(false) }
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(pointed) {
        if (pointed == 0) return@LaunchedEffect
        lit = true
        view.bringIntoView()
        delay(POINT_MS)
        lit = false
    }
    val spoken = modifier.bringIntoViewRequester(view).semantics { if (selected) toggleableState = ToggleableState.On }
    TvPressable(onClick, spoken, round = true, rest = if (quiet && !lit) Color.Transparent else TvPlayerChrome.Chip, onHold = onHold) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            if (selected) Icon(Icons.Filled.Check, null, Modifier.size(18.dp))
            Text(label, style = TvPlayerType.Row, color = LocalContentColor.current, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RoomRow(
    icon: ImageVector,
    name: String,
    status: String?,
    modifier: Modifier = Modifier,
    /** Null for a screen that plays another title. */
    on: Boolean?,
    joining: Boolean = false,
    failed: Boolean = false,
    onHold: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val spoken = modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        if (on != null) toggleableState = ToggleableState(on)
        if (status != null) liveRegion = LiveRegionMode.Polite
    }
    TvPressable(onClick, spoken, onHold = onHold) {
        val tint = LocalContentColor.current
        Row(
            Modifier.heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 6.dp),
            Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(22.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = TvPlayerType.Row, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (status != null) {
                    // Red does not read on the light fill of a focused row.
                    val alert = failed && tint == TvPlayerChrome.Paper
                    Text(status, style = TvPlayerType.RowDetail, color = if (alert) TvPlayerChrome.StopText else tint.copy(alpha = 0.66f))
                }
            }
            if (on != null) RoomCheck(on, joining, tint)
        }
    }
}

@Composable
private fun RoomCheck(on: Boolean, joining: Boolean, tint: Color) {
    val still = rememberReduceMotion()
    Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
        if (joining) {
            val track = tint.copy(alpha = 0.3f)
            if (still) CircularProgressIndicator({ 0.75f }, Modifier.size(32.dp), tint, 1.5.dp, track, gapSize = 0.dp)
            else CircularProgressIndicator(Modifier.size(32.dp), tint, 1.5.dp, track)
        }
        if (on) {
            val mark = if (tint == TvPlayerChrome.Paper) TvPlayerChrome.Ink else TvPlayerChrome.Paper
            Box(Modifier.size(24.dp).background(tint, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Check, null, Modifier.size(16.dp), tint = mark)
            }
        } else {
            Box(Modifier.size(24.dp).border(1.5.dp, tint.copy(alpha = 0.45f), CircleShape))
        }
    }
}

private const val MAX_GROUP_NAME = 80
private const val POINT_MS = 700L
