package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import org.siloserver.silo.android.cast.resolve
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.theme.SiloNavPillBorder
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastProtocol
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.cast.pickerNames
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.remote.ActiveRooms
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.launchTargets
import org.siloserver.silo.common.remote.names
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ServerRegistry

/**
 * TV picker sheet, mirroring silo-apple's `SiloControlTargetPickerView`:
 * searching → 8 s timeout empty state → found list with per-row context
 * ("Playing now", server name, cross-server and update-required hints) and a
 * per-row connecting spinner. Rows are tappable end to end.
 *
 * With a [launchRequest] the sheet lists every discovered TV (cross-server
 * casts do the v2 profile handoff); without one it filters to TVs on the
 * active server, which are the only ones controllable without a handoff.
 *
 * Rokus (silo-roku `docs/silocontrol.md` section 4.4) list beside the other
 * TVs. A phone cannot open the Roku app, so a remembered Roku that discovery
 * doesn't find gets "Open Silo on your Roku". Scanning a Roku's pairing code
 * with the camera adds one on networks that block multicast.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SiloCastTargetPickerSheet(
    launchRequest: SiloCastLaunchRequest? = null,
    onDismiss: () -> Unit,
    onLaunched: () -> Unit = {},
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
        if (launchRequest == null) {
            pendingConnectDeviceId = target.deviceId
            controller.connect(target)
        } else {
            // Launch mode dismisses straight into the remote — the
            // connect/handoff handshake renders there (Apple's auto-present).
            controller.launchOnTarget(target, launchRequest)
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

    val displayedTargets = if (launchRequest != null) {
        state.targets
    } else {
        state.targets.filter {
            AndroidServerRegistry.serversMatch(it.serverId, it.serverIdentity, activeServerId, activeServerIdentity)
        }
    }

    val names = remember(displayedTargets) { displayedTargets.pickerNames() }
    // Another TV to control is a different choice from where a title plays.
    val playing = if (launchRequest == null) devices.activeRooms() else emptyList()
    // A phone or tablet only has to have the app open. It asks whoever holds it.
    val phones = devices.launchTargets()
        .takeIf { launchRequest?.playback?.fileId != null && launchRequest.serverId == activeServerId }.orEmpty()
    val missingRoku = remember(state.targets, searchTimedOut) {
        if (searchTimedOut) controller.missingRememberedRoku() else null
    }
    val rokuHint = missingRoku?.let { stringResourceWithNames(CommonR.string.cast_picker_rokuMissing, it.name) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(
                        if (launchRequest == null) CommonR.string.cast_picker_remoteControl else CommonR.string.remote_devices_title,
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = stringResource(CommonR.string.cast_picker_close))
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (playing.isNotEmpty()) {
                    SectionTitle(stringResource(CommonR.string.cast_picker_playingNow))
                    playing.forEach { rooms ->
                        key(rooms.session) {
                            PlayingRow(rooms) {
                                devices.openPicker(rooms.session)
                                onDismiss()
                            }
                        }
                    }
                    SectionTitle(stringResource(CommonR.string.cast_remote_chooseTv), Modifier.padding(top = 12.dp))
                }
                state.error?.let { error ->
                    Text(
                        error.resolve(),
                        color = SiloAccent.Red,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 8.dp),
                    )
                }
                if (displayedTargets.isEmpty() && phones.isNotEmpty()) {
                    // There is something to pick, so the search takes a line instead of the sheet.
                    Text(
                        rokuHint ?: stringResource(if (searchTimedOut) CommonR.string.cast_picker_noneFound else CommonR.string.cast_picker_searching),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                } else if (displayedTargets.isEmpty()) {
                    PickerStatus(searchTimedOut, rokuHint)
                } else {
                    displayedTargets.forEach { target ->
                        key(target.deviceId) {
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
                    }
                    if (rokuHint != null) {
                        Text(
                            rokuHint,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
                if (phones.isNotEmpty() && launchRequest != null) {
                    SectionTitle(stringResource(CommonR.string.remote_devices_phones), Modifier.padding(top = 12.dp))
                    phones.forEach { phone ->
                        key(phone.id) {
                            PhoneRow(phone.name) {
                                controller.launchOnPhone(devices, phone, launchRequest.playback)
                                onDismiss()
                            }
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 4.dp).semantics { heading() },
    )
}

/** A title that plays, with its rooms. Opens the rooms picker. */
@Composable
private fun PlayingRow(rooms: ActiveRooms, onOpen: () -> Unit) {
    val artwork = rememberSiloCastArtwork(rooms.contentId)
    val where = stringResourceWithNames(CommonR.string.cast_playingOn, rooms.names())
    val shape = RoundedCornerShape(20.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, SiloNavPillBorder, shape)
            .clickable(role = Role.Button, onClickLabel = stringResource(CommonR.string.remote_devices_title), onClick = onOpen)
            .padding(14.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.width(44.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        ) {
            if (artwork.posterUrl.isNullOrBlank()) {
                Icon(Icons.Outlined.Devices, contentDescription = null, tint = SiloAccent.Mint, modifier = Modifier.size(20.dp))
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
                artwork.title ?: where,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (artwork.title != null) where else stringResource(CommonR.string.remote_devices_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PhoneRow(name: String, onSelect: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, SiloNavPillBorder, shape)
            .clickable(role = Role.Button, onClick = onSelect)
            .padding(14.dp),
    ) {
        Box(Modifier.size(44.dp).background(tint.copy(alpha = 0.1f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Smartphone, contentDescription = null, tint = tint, modifier = Modifier.size(23.dp))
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
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        } else {
            CircularProgressIndicator(color = SiloAccent.Blue, strokeWidth = 3.dp)
            Text(
                stringResource(CommonR.string.cast_picker_searching),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    val shape = RoundedCornerShape(20.dp)
    val accent = when {
        isConnectingToThis || isConnected -> SiloAccent.Blue
        needsUpdate || rokuOnOtherServer || needsPairing -> SiloAccent.Amber
        target.isPlaying -> SiloAccent.Mint
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isConnected) SiloAccent.Blue.copy(alpha = 0.11f) else MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, if (isConnected) SiloAccent.Blue.copy(alpha = 0.36f) else SiloNavPillBorder, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onSelect)
            .padding(14.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(44.dp)
                .background(accent.copy(alpha = 0.1f), CircleShape),
        ) {
            Icon(
                Icons.Outlined.Tv,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(23.dp),
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                pickerName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled || isConnectingToThis) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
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
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
