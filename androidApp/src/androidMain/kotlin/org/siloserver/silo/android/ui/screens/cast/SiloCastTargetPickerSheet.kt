package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastPlay
import org.siloserver.silo.android.cast.isFailure
import org.siloserver.silo.android.cast.resolve
import org.siloserver.silo.android.ui.components.SiloGlassSheet
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.cast.SiloCastProtocol
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.cast.pickerNames
import org.siloserver.silo.common.cast.singleNamed
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.remote.ActiveRooms
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.launchTargets
import org.siloserver.silo.common.remote.names
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ServerRegistry

/**
 * TV picker sheet, mirroring silo-apple's `SiloControlTargetPickerView`:
 * searching → 8 s timeout empty state → found list with per-row context
 * ("Playing now", server name, cross-server and update-required hints) and a
 * per-row connecting spinner. Rows are tappable end to end.
 *
 * With something to [play] the sheet lists every discovered TV (cross-server
 * casts do the v2 profile handoff); without one it filters to TVs on the
 * active server, which are the only ones controllable without a handoff.
 *
 * Rokus (silo-roku `docs/silocontrol.md` section 4.4) list beside the other
 * TVs. A phone cannot open the Roku app, so a remembered Roku that discovery
 * doesn't find gets "Open Silo on your Roku". Scanning a Roku's pairing code
 * with the camera adds one on networks that block multicast.
 */
@Composable
fun SiloCastTargetPickerSheet(
    play: SiloCastPlay? = null,
    onDismiss: () -> Unit,
    onLaunched: () -> Unit = {},
    /** Shows the full remote for the TV that is connected or connecting. */
    onOpenRemote: () -> Unit = {},
    controller: SiloCastController = koinInject(),
    serverRegistry: ServerRegistry = koinInject(),
    devices: RemoteDevices = koinInject(),
) {
    val state by controller.state.collectAsState()
    val activeServer = serverRegistry.activeEntry.collectAsState().value
    val activeServerId = activeServer?.id
    val activeServerIdentity = activeServer?.verifiedServerId
    var searchTimedOut by remember { mutableStateOf(false) }
    // Remote-only mode keeps the sheet open through the connect (the row shows
    // a spinner, like Apple's picker) and dismisses once the session is up.
    var pendingConnectDeviceId by rememberSaveable { mutableStateOf<String?>(null) }

    fun select(target: SiloCastTarget) {
        if (play == null) {
            val here = state.connectedTarget?.deviceId == target.deviceId
            if (here || target.isPlaying && !controller.needsPairing(target)) {
                if (!here) controller.connect(target)
                onDismiss()
                onOpenRemote()
            } else {
                pendingConnectDeviceId = target.deviceId
                controller.connect(target)
            }
        } else {
            // Launch mode dismisses straight into the remote — the
            // connect/handoff handshake renders there (Apple's auto-present).
            controller.launchOnTarget(target, play)
            onDismiss()
            onLaunched()
        }
    }

    LaunchedEffect(controller) {
        controller.startBrowsing()
        delay(8_000)
        searchTimedOut = true
    }

    // pendingConnectDeviceId must be a key: tapping the already-connected TV
    // changes only the pending id (the connection state never moves), and the
    // sheet still has to dismiss.
    LaunchedEffect(pendingConnectDeviceId, state.connectedTarget?.deviceId, state.isConnecting, state.isConnected) {
        val pending = pendingConnectDeviceId ?: return@LaunchedEffect
        if (state.isConnected && !state.isConnecting && state.connectedTarget?.deviceId == pending) {
            onDismiss()
        }
    }

    val displayedTargets = if (play != null) {
        state.targets
    } else {
        state.targets.filter {
            AndroidServerRegistry.serversMatch(it.serverId, it.serverIdentity, activeServerId, activeServerIdentity)
        }
    }

    val names = remember(displayedTargets) { displayedTargets.pickerNames() }
    // Another TV to control is a different choice from where a title plays.
    val playing = if (play == null) devices.activeRooms() else emptyList()
    // A phone or tablet only has to have the app open. It asks whoever holds it.
    val phones = devices.launchTargets(channel = play is SiloCastPlay.Channel)
        .takeIf { play != null && play.serverId == activeServerId && (play as? SiloCastPlay.Title)?.let { it.request.playback.fileId == null } != true }
        .orEmpty()
    val missingRoku = remember(state.targets, searchTimedOut) {
        if (searchTimedOut) controller.missingRememberedRoku() else null
    }
    val rokuHint = missingRoku?.let { stringResourceWithNames(CommonR.string.cast_picker_rokuMissing, it.name) }

    SiloGlassSheet(
        title = stringResource(
            if (play == null) CommonR.string.cast_picker_remoteControl else CommonR.string.cast_picker_playOnSiloTv,
        ),
        onDismiss = onDismiss,
    ) {
        if (playing.isNotEmpty()) {
            SectionTitle(stringResource(CommonR.string.cast_picker_playingNow))
            SheetGroup(playing, { it.session }) { rooms ->
                PlayingRow(rooms) {
                    // A TV this phone cannot reach itself is still controlled through the server.
                    val tv = rooms.tvs.firstNotNullOfOrNull { displayedTargets.singleNamed(it.name, it.isRoku) }
                    if (tv != null && !controller.needsPairing(tv)) {
                        select(tv)
                    } else {
                        devices.openPicker(rooms.session)
                        onDismiss()
                    }
                }
            }
            SectionTitle(stringResource(CommonR.string.cast_remote_chooseTv), Modifier.padding(top = 24.dp))
        }
        state.error?.let { error ->
            Text(
                error.resolve(),
                color = if (error.isFailure) SiloAccent.Red else SheetSecondary,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 8.dp),
            )
        }
        if (displayedTargets.isEmpty() && phones.isNotEmpty()) {
            // There is something to pick, so the search takes a line instead of the sheet.
            Text(
                rokuHint ?: stringResource(if (searchTimedOut) CommonR.string.cast_picker_noneFound else CommonR.string.cast_picker_searching),
                style = MaterialTheme.typography.bodyMedium,
                color = SheetSecondary,
                modifier = Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        } else if (displayedTargets.isEmpty()) {
            PickerStatus(searchTimedOut, rokuHint)
        } else {
            SheetGroup(displayedTargets, { it.deviceId }) { target ->
                TargetRow(
                    target = target,
                    pickerName = names.getValue(target.deviceId),
                    activeServerId = activeServerId,
                    activeServerIdentity = activeServerIdentity,
                    isConnected = state.isConnected && state.connectedTarget?.deviceId == target.deviceId,
                    isConnectingToThis = state.connectingDeviceId == target.deviceId,
                    needsPairing = controller.needsPairing(target),
                    onSelect = { select(target) },
                    onForget = if (controller.isRememberedRoku(target.deviceId)) {
                        { controller.forgetRoku(target.deviceId) }
                    } else {
                        null
                    },
                )
            }
            if (rokuHint != null) {
                Text(
                    rokuHint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SheetSecondary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        if (phones.isNotEmpty() && play != null) {
            SectionTitle(stringResource(CommonR.string.remote_devices_phones), Modifier.padding(top = 24.dp))
            SheetGroup(phones, { it.id }) { phone ->
                PhoneRow(phone.name) {
                    when (play) {
                        is SiloCastPlay.Title -> controller.launchOnPhone(devices, phone, play.request.playback)
                        is SiloCastPlay.Channel -> devices.launch(phone, play.channel)
                    }
                    onDismiss()
                }
            }
        }
        // Play goes to a TV until the viewer lets go of it.
        if (play == null && state.hasActiveSession) {
            Text(
                stringResource(CommonR.string.topBar_remote_turnOff),
                style = MaterialTheme.typography.titleMedium,
                color = SiloAccent.Red,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(top = 20.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color.White.copy(alpha = 0.07f))
                    .clickable(role = Role.Button) { controller.disconnect() }
                    .padding(16.dp),
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = SheetSecondary,
        modifier = modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp).semantics { heading() },
    )
}

/** Rows of one lighter card on the glass, as an inset list on iOS. */
@Composable
private fun <T> SheetGroup(items: List<T>, id: (T) -> Any?, row: @Composable (T) -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color.White.copy(alpha = 0.07f))) {
        items.forEachIndexed { index, item ->
            key(id(item)) {
                if (index > 0) {
                    HorizontalDivider(Modifier.padding(start = RowTextInset, end = RowPadding), color = Color.White.copy(alpha = 0.14f))
                }
                row(item)
            }
        }
    }
}

private val RowPadding = 16.dp
private val RowGlyph = 44.dp
private val RowSpacing = 14.dp
private val RowTextInset = RowPadding + RowGlyph + RowSpacing
private val SheetSecondary = Color.White.copy(alpha = 0.62f)

/** A title that plays, with its rooms. Opens the rooms picker. */
@Composable
private fun PlayingRow(rooms: ActiveRooms, onOpen: () -> Unit) {
    val artwork = rooms.channel?.let { rememberChannelArtwork(it.id) } ?: rememberSiloCastArtwork(rooms.contentId)
    val title = rooms.channel?.name ?: artwork.title
    val where = stringResourceWithNames(CommonR.string.cast_playingOn, rooms.names())
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RowSpacing),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(horizontal = RowPadding, vertical = 14.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.width(RowGlyph).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp))
                .background(Color.White.copy(alpha = 0.1f)),
        ) {
            if (artwork.posterUrl.isNullOrBlank() && artwork.channel != null) {
                LiveTvChannelTile(artwork.channel, RowGlyph)
            } else if (artwork.posterUrl.isNullOrBlank()) {
                Icon(RoomsIcon, contentDescription = null, modifier = Modifier.size(20.dp))
            } else {
                ThumbhashImage(
                    url = artwork.posterUrl,
                    thumbhash = artwork.posterThumbhash,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                title ?: where,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (title != null) where else stringResource(CommonR.string.remote_devices_title),
                style = MaterialTheme.typography.bodyMedium,
                color = SheetSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = SheetSecondary,
        )
    }
}

@Composable
private fun PhoneRow(name: String, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RowSpacing),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onSelect)
            .padding(horizontal = RowPadding, vertical = 14.dp),
    ) {
        Box(Modifier.size(RowGlyph).background(Color.White.copy(alpha = 0.1f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Smartphone, contentDescription = null, modifier = Modifier.size(23.dp))
        }
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PickerStatus(searchTimedOut: Boolean, rokuHint: String?) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        if (searchTimedOut) {
            Icon(Icons.Outlined.Tv, contentDescription = null, tint = SiloAccent.Blue, modifier = Modifier.size(40.dp))
            Text(
                stringResource(CommonR.string.cast_picker_noneFound),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Text(
                rokuHint ?: stringResource(CommonR.string.cast_picker_noneFoundHint),
                style = MaterialTheme.typography.bodyMedium,
                color = SheetSecondary,
                textAlign = TextAlign.Center,
            )
        } else {
            CircularProgressIndicator(color = SiloAccent.Blue, strokeWidth = 3.dp)
            Text(
                stringResource(CommonR.string.cast_picker_searching),
                style = MaterialTheme.typography.titleSmall,
                color = SheetSecondary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun TargetRow(
    target: SiloCastTarget,
    pickerName: String,
    activeServerId: String?,
    activeServerIdentity: String?,
    isConnected: Boolean,
    isConnectingToThis: Boolean,
    needsPairing: Boolean,
    onSelect: () -> Unit,
    /** A Roku added by link or address: forgets it and its pairing key. */
    onForget: (() -> Unit)?,
) {
    val needsUpdate = target.version < SiloCastProtocol.version
    val targetsActiveServer =
        AndroidServerRegistry.serversMatch(target.serverId, target.serverIdentity, activeServerId, activeServerIdentity)
    // A Roku plays only from its own server for now (silo-roku
    // `docs/silocontrol.md` section 8.4); it would refuse the handoff.
    val rokuOnOtherServer = target.isRoku && target.serverId != null && !targetsActiveServer
    val enabled = !needsUpdate && !rokuOnOtherServer && !isConnectingToThis
    val accent = when {
        isConnectingToThis || isConnected -> SiloAccent.Blue
        needsUpdate || rokuOnOtherServer || needsPairing -> SiloAccent.Amber
        target.isPlaying -> MaterialTheme.colorScheme.onSurface
        else -> SheetSecondary
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RowSpacing),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onSelect)
            .padding(horizontal = RowPadding, vertical = 14.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(RowGlyph)
                .background(Color.White.copy(alpha = 0.1f), CircleShape),
        ) {
            Icon(
                Icons.Outlined.Tv,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(23.dp),
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                pickerName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled || isConnectingToThis) MaterialTheme.colorScheme.onSurface else SheetSecondary,
            )
            val status = when {
                isConnectingToThis -> stringResource(CommonR.string.cast_picker_connecting)
                needsUpdate -> stringResource(CommonR.string.cast_picker_updateTv)
                rokuOnOtherServer -> target.serverName?.let { stringResourceWithNames(CommonR.string.cast_picker_playsFrom, it) }
                    ?: stringResource(CommonR.string.cast_picker_playsFromOther)
                needsPairing -> stringResource(CommonR.string.cast_picker_scanPairing)
                target.isPlaying -> stringResource(CommonR.string.cast_picker_playingNow)
                targetsActiveServer -> target.serverName
                target.serverId != null -> stringResource(CommonR.string.cast_picker_temporaryServer)
                else -> null
            }
            val detail = listOfNotNull(target.deviceLabel, status).joinToString(" · ")
            if (detail.isNotEmpty()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = accent,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }

        if (isConnectingToThis) {
            CircularProgressIndicator(modifier = Modifier.size(22.dp), color = accent, strokeWidth = 2.dp)
        } else if (isConnected && onForget == null) {
            Icon(Icons.Filled.Check, contentDescription = stringResource(CommonR.string.cast_miniBar_connected), tint = accent)
        } else if (onForget != null) {
            IconButton(onClick = onForget) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = stringResourceWithNames(CommonR.string.cast_picker_forget, pickerName),
                    tint = SheetSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
