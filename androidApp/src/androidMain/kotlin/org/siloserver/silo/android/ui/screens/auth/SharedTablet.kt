package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.TvSync
import org.siloserver.silo.common.sync.TvSyncApproval

private val tabletDialog = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)

@Composable
internal fun SharedTabletSetup(openInitially: Boolean = false, onSignedIn: () -> Unit) {
    var open by remember { mutableStateOf(openInitially) }
    TextButton(onClick = { open = true }) { Text(stringResource(CommonR.string.sync_sharedTablet)) }
    if (!open) return

    val receiver = koinInject<TvSync>()
    val owner = LocalLifecycleOwner.current
    val signedIn by rememberUpdatedState(onSignedIn)
    var attempt by remember { mutableStateOf(0) }
    var unavailable by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    val prompt by receiver.prompt.collectAsState()

    // Only the TV conversation accepts these scans. No personal device invitation is created.
    LaunchedEffect(owner, receiver, attempt) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            unavailable = false
            notice = null
            var previous: String? = null
            val codes = launch {
                receiver.code.collectLatest { fresh ->
                    code = fresh
                    if (fresh != null) {
                        unavailable = false
                        notice = when {
                            receiver.expired.value -> CommonR.string.sync_pairExpired
                            previous != null && previous != fresh -> CommonR.string.sync_tabletFailed
                            else -> null
                        }
                        previous = fresh
                    } else {
                        // An active exchange hides its QR until the conversation ends.
                        delay(if (previous == null) 15_000L else 305_000L)
                        unavailable = true
                    }
                }
            }
            try {
                if (receiver.advertise().isNotEmpty()) {
                    open = false
                    signedIn()
                } else unavailable = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                unavailable = true
            } finally {
                codes.cancel()
                code = null
            }
        }
    }

    val approval = prompt
    if (approval != null) {
        TabletApproval(approval, receiver.services.store)
        return
    }
    AlertDialog(
        properties = tabletDialog,
        onDismissRequest = { open = false },
        title = { Text(stringResource(CommonR.string.sync_sharedTablet)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val active = code
                when {
                    unavailable -> Text(stringResource(CommonR.string.sync_tabletUnavailable))
                    active == null -> CircularProgressIndicator()
                    else -> {
                        notice?.let { Text(stringResource(it)) }
                        Text(stringResource(CommonR.string.sync_tabletScan))
                        SyncQr(active)
                    }
                }
                Text(stringResource(CommonR.string.sync_serviceRelay))
                Text(receiver.services.relay)
            }
        },
        confirmButton = {
            if (unavailable) TextButton(onClick = { attempt++ }) { Text(stringResource(CommonR.string.common_retry)) }
        },
        dismissButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(CommonR.string.common_cancel)) }
        },
    )
}

@Composable
private fun TabletApproval(request: TvSyncApproval, store: String? = null) {
    AlertDialog(
        properties = tabletDialog,
        onDismissRequest = { request.dismiss() },
        title = {
            Text(stringResource(if (request.replacing) CommonR.string.sync_tabletReplace else CommonR.string.sync_tabletApprove))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                request.account?.let { Text(it) }
                Text(request.server)
                (request.store ?: store)?.let {
                    Text(stringResource(CommonR.string.sync_serviceStore))
                    Text(it)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { request.answer(true) }) { Text(stringResource(CommonR.string.tvPairing_allow)) }
        },
        dismissButton = {
            TextButton(onClick = { request.answer(false) }) { Text(stringResource(CommonR.string.sync_pageDecline)) }
        },
    )
}

@Composable
internal fun SharedTabletInbox(receiver: TvSync = koinInject()) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, receiver) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            receiver.foreground {}
        }
    }
    val pairing by receiver.prompt.collectAsState()
    if (pairing != null) return
    val removal by receiver.removal.collectAsState()
    val invitation by receiver.offerPrompt.collectAsState()
    val label = removal
    if (label != null) {
        AlertDialog(
            properties = tabletDialog,
            onDismissRequest = receiver::dismissRemoval,
            title = { Text(stringResource(CommonR.string.sync_tabletRemoved)) },
            text = { Text(label) },
            confirmButton = {
                TextButton(onClick = receiver::dismissRemoval) { Text(stringResource(CommonR.string.common_done)) }
            },
        )
    } else {
        invitation?.let { TabletApproval(it) }
    }
}
