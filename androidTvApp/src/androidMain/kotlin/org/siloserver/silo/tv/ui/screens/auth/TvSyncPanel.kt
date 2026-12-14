package org.siloserver.silo.tv.ui.screens.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.material3.OutlinedTextField
import org.siloserver.silo.common.pairing.PairingAdvertisement
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.pairing.PairingCommittedAccount
import org.siloserver.silo.common.sync.TvSync
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.tv.ui.components.tvOutlinedTextFieldColors
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeSetupSteps

@Composable
internal fun AdvertiseSyncCode(
    advertisement: PairingAdvertisement,
    onPaired: (List<PairingCommittedAccount>) -> Unit,
    sync: TvSync = koinInject(),
) {
    val paired by rememberUpdatedState(onPaired)
    val revision by sync.revision.collectAsState()
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, sync, advertisement, revision) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val accounts = sync.advertise(advertisement)
            if (accounts.isNotEmpty()) paired(accounts)
        }
    }
}

@Composable
internal fun TvSyncCode(sync: TvSync = koinInject()) {
    val expired by sync.expired.collectAsState()
    val code by sync.code.collectAsState()
    val value = code
    if (value == null) {
        TvMarqueeSetupSteps()
    } else {
        Column(
            Modifier.width(290.dp).background(Color.White.copy(alpha = 0.07f), RoundedCornerShape(24.dp)).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            QrCodePanel(value, size = 220.dp, description = stringResource(CommonR.string.sync_title))
            Text(stringResource(if (expired) CommonR.string.sync_pairExpired else CommonR.string.sync_tvScan), color = MarqueeColors.Ink, textAlign = TextAlign.Center, fontSize = 16.sp)
        }
    }
}

@Composable
internal fun TvSyncPrompt(sync: TvSync = koinInject()) {
    val request by sync.prompt.collectAsState()
    val invitation by sync.offerPrompt.collectAsState()
    val removal by sync.removal.collectAsState()
    if (request == null && removal != null) {
        AlertDialog(
            onDismissRequest = sync::dismissRemoval,
            containerColor = Color(0xFF1C1C1E),
            titleContentColor = MarqueeColors.Ink,
            textContentColor = MarqueeColors.InkSecondary,
            title = { Text(stringResource(CommonR.string.sync_tvRemoved)) },
            text = { Text(removal.orEmpty()) },
            confirmButton = {
                TvMarqueeButton(text = stringResource(CommonR.string.common_done), onClick = sync::dismissRemoval)
            },
        )
        return
    }
    val active = request ?: invitation ?: return
    AlertDialog(
        onDismissRequest = active::dismiss,
        title = { Text(stringResource(if (active.replacing) CommonR.string.sync_tvReplace else CommonR.string.sync_offer)) },
        text = {
            val store = active.store?.let { stringResource(CommonR.string.sync_serviceStore) + "\n" + it }
            Text(listOfNotNull(active.account, active.server, store).joinToString("\n"))
        },
        confirmButton = {
            TvMarqueeButton(text = stringResource(if (active.invitation) CommonR.string.accounts_addServer else CommonR.string.companion_continue), onClick = { active.answer(true) })
        },
        dismissButton = {
            TvMarqueeButton(text = stringResource(if (active.invitation) CommonR.string.sync_pageDecline else CommonR.string.common_cancel), onClick = { active.answer(false) },
                kind = TvMarqueeButtonKind.Plain)
        },
        containerColor = Color(0xFF1C1C1E),
        titleContentColor = MarqueeColors.Ink,
        textContentColor = MarqueeColors.InkSecondary,
    )
}

@Composable
internal fun TvSyncSettings(sync: TvSync = koinInject()) {
    var open by remember { mutableStateOf(false) }
    TvMarqueeButton(
        text = stringResource(CommonR.string.sync_selectService),
        onClick = { open = true },
        kind = TvMarqueeButtonKind.Plain,
    )
    if (!open) return
    var store by remember { mutableStateOf(sync.services.store) }
    var relay by remember { mutableStateOf(sync.services.relay) }
    var invalid by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { open = false },
        containerColor = Color(0xFF1C1C1E),
        titleContentColor = MarqueeColors.Ink,
        textContentColor = MarqueeColors.InkSecondary,
        title = { Text(stringResource(CommonR.string.sync_selectService)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(store, { store = it }, singleLine = true,
                    colors = tvOutlinedTextFieldColors(),
                    label = { Text(stringResource(CommonR.string.sync_serviceStore)) })
                OutlinedTextField(relay, { relay = it }, singleLine = true,
                    colors = tvOutlinedTextFieldColors(),
                    label = { Text(stringResource(CommonR.string.sync_serviceRelay)) })
                if (invalid) Text(stringResource(CommonR.string.sync_retry))
            }
        },
        confirmButton = {
            TvMarqueeButton(text = stringResource(CommonR.string.common_save), onClick = {
                try {
                    sync.configure(store, relay)
                    open = false
                } catch (_: IllegalArgumentException) {
                    invalid = true
                }
            })
        },
        dismissButton = {
            TvMarqueeButton(text = stringResource(CommonR.string.common_cancel), onClick = { open = false },
                kind = TvMarqueeButtonKind.Plain)
        },
    )
}
