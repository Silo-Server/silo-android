package org.siloserver.silo.android.ui.screens.cast

import org.siloserver.silo.common.i18n.stringResourceWithNames
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.resolve
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.cast.SiloCastLaunchRequest
import org.siloserver.silo.cast.SiloCastProtocol
import org.siloserver.silo.common.cast.SiloCastTarget
import org.siloserver.silo.common.cast.pickerNames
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
) {
    val state by controller.state.collectAsState()
    val activeServer = serverRegistry.activeEntry.collectAsState().value
    val activeServerId = activeServer?.id
    val activeServerIdentity = activeServer?.verifiedServerId
    var searchTimedOut by remember { mutableStateOf(false) }
    // Remote-only mode keeps the sheet open through the connect (the row shows
    // a spinner, like Apple's picker) and dismisses once the session is up.
    var pendingConnectDeviceId by remember { mutableStateOf<String?>(null) }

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
    LaunchedEffect(pendingConnectDeviceId, state.connectedTarget?.deviceId, state.isConnecting) {
        val pending = pendingConnectDeviceId ?: return@LaunchedEffect
        if (!state.isConnecting && state.connectedTarget?.deviceId == pending) {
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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 4.dp),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.CenterStart),
                ) { Text(stringResource(CommonR.string.common_done)) }
                Text(
                    stringResource(
                        if (launchRequest == null) CommonR.string.cast_picker_remoteControl else CommonR.string.cast_picker_playOnSiloTv,
                    ),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            when {
                displayedTargets.isNotEmpty() -> {
                    val names = displayedTargets.pickerNames()
                    displayedTargets.forEach { target ->
                        TargetRow(
                            target = target,
                            pickerName = names.getValue(target.deviceId),
                            launchRequest = launchRequest,
                            activeServerId = activeServerId,
                            activeServerIdentity = activeServerIdentity,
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
                searchTimedOut -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Tv,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(36.dp),
                        )
                        Text(
                            stringResource(CommonR.string.cast_picker_noneFound),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            stringResource(CommonR.string.cast_picker_noneFoundHint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                else -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            stringResource(CommonR.string.cast_picker_searching),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Rokus can't be opened from a phone; say what to do instead.
            val missingRoku = remember(state.targets, searchTimedOut) {
                if (searchTimedOut) controller.missingRememberedRoku() else null
            }
            missingRoku?.let { roku ->
                Text(
                    stringResourceWithNames(CommonR.string.cast_picker_rokuMissing, roku.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            state.error?.let { error ->
                Text(
                    error.resolve(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun TargetRow(
    target: SiloCastTarget,
    pickerName: String,
    launchRequest: SiloCastLaunchRequest?,
    activeServerId: String?,
    activeServerIdentity: String?,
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
    val enabled = !needsUpdate && !rokuOnOtherServer

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onSelect)
            .padding(vertical = 10.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(38.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
        ) {
            Icon(
                Icons.Outlined.Tv,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                pickerName,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val subtitle: Pair<String, androidx.compose.ui.graphics.Color>? = when {
                needsUpdate ->
                    stringResource(CommonR.string.cast_picker_updateTv) to MaterialTheme.colorScheme.onSurfaceVariant
                rokuOnOtherServer ->
                    (
                        target.serverName?.let { stringResourceWithNames(CommonR.string.cast_picker_playsFrom, it) }
                            ?: stringResource(CommonR.string.cast_picker_playsFromOther)
                        ) to MaterialTheme.colorScheme.onSurfaceVariant
                needsPairing ->
                    stringResource(CommonR.string.cast_picker_scanPairing) to MaterialTheme.colorScheme.onSurfaceVariant
                target.isPlaying ->
                    stringResource(CommonR.string.cast_picker_playingNow) to MaterialTheme.colorScheme.primary
                targetsActiveServer && target.serverName != null ->
                    target.serverName!! to MaterialTheme.colorScheme.onSurfaceVariant
                target.serverId != null && !targetsActiveServer ->
                    stringResource(CommonR.string.cast_picker_temporaryServer) to MaterialTheme.colorScheme.onSurfaceVariant
                else -> null
            }
            val detail = listOfNotNull(target.deviceLabel, subtitle?.first).joinToString(" · ")
            if (detail.isNotEmpty()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = subtitle?.second ?: MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (isConnectingToThis) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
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
