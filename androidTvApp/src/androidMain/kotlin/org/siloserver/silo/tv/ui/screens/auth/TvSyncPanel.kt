package org.siloserver.silo.tv.ui.screens.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.pairing.PairingAdvertisement
import org.siloserver.silo.common.pairing.PairingCommittedAccount
import org.siloserver.silo.common.sync.TvSync
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.model.auth.DeviceCodeFormat
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.tv.ui.components.TvDialog
import org.siloserver.silo.tv.ui.components.TvDialogAction
import org.siloserver.silo.tv.ui.components.TvDialogActionStyle
import org.siloserver.silo.tv.ui.components.TvHideStockImeOnDispose
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCodeTiles
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeSetupSteps
import org.siloserver.silo.tv.ui.components.tvOutlinedTextFieldColors

@Composable
internal fun AdvertiseSyncCode(
    advertisement: PairingAdvertisement,
    onPaired: (List<PairingCommittedAccount>) -> Unit,
    renewal: AccountEntry? = null,
    sync: TvSync = koinInject(),
    retry: Int = 0,
) {
    val paired by rememberUpdatedState(onPaired)
    val revision by sync.revision.collectAsState()
    val requestedRetry by rememberUpdatedState(retry)
    val owner = LocalLifecycleOwner.current
    val comparison by sync.comparisonCode.collectAsState()
    var attempt by remember { mutableStateOf(0) }
    comparison?.let { code ->
        val cancel = { attempt += 1 }
        TvDialog(
            title = stringResource(CommonR.string.tvPairing_confirmTitle),
            message = stringResource(CommonR.string.tvPairing_confirmDetail),
            onDismissRequest = cancel,
            actions = listOf(TvDialogAction(stringResource(CommonR.string.common_cancel), cancel)),
        ) {
            TvMarqueeCodeTiles(DeviceCodeFormat.display(code))
        }
    }
    LaunchedEffect(owner, sync, advertisement, renewal) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Retire the old listener before starting its replacement. The
            // previous attempt clears the shared code as it shuts down.
            snapshotFlow { Triple(revision, attempt, requestedRetry) }.collectLatest {
                val accounts = sync.advertise(advertisement, renewal)
                if (accounts.isNotEmpty()) paired(accounts)
            }
        }
    }
}

@Composable
internal fun TvSyncCode(value: String?, connected: Boolean, unavailable: Boolean, renewal: Boolean) {
    if (connected) {
        Text(stringResource(CommonR.string.tvPairing_chip_connected), color = MarqueeColors.Ink)
        return
    }
    if (value == null) {
        if (renewal) {
            Text(
                stringResource(if (unavailable) CommonR.string.sync_tabletUnavailable else CommonR.string.tvSignIn_status_gettingCode),
                color = MarqueeColors.Ink,
                modifier = Modifier.width(380.dp),
            )
        } else if (unavailable) {
            TvMarqueeSetupSteps()
        } else {
            CircularProgressIndicator(color = MarqueeColors.Ink)
        }
        return
    }
    Column(
        Modifier.width(320.dp).background(Color.White.copy(alpha = 0.07f), RoundedCornerShape(24.dp)).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        QrCodePanel(
            value,
            size = 252.dp,
            description = stringResource(CommonR.string.sync_tvCode),
            modifier = Modifier.background(Color.White, RoundedCornerShape(12.dp)).padding(12.dp),
        )
        Text(stringResource(CommonR.string.tvSignIn_step_scan), color = MarqueeColors.Ink, textAlign = TextAlign.Center, fontSize = 16.sp)
    }
}

/** Only a live pairing initiated from setup can request a modal approval. */
@Composable
internal fun TvSyncPrompt(sync: TvSync = koinInject()) {
    val request by sync.prompt.collectAsState()
    val active = request ?: return
    val store = active.store?.let { stringResource(CommonR.string.sync_serviceStore) + "\n" + it }
    TvDialog(
        onDismissRequest = active::dismiss,
        title = stringResource(if (active.replacing) CommonR.string.sync_tvReplace else CommonR.string.sync_offer),
        message = listOfNotNull(active.account, active.server, store).joinToString("\n"),
        actions = listOf(
            TvDialogAction(stringResource(CommonR.string.common_cancel), { active.answer(false) }),
            TvDialogAction(stringResource(CommonR.string.companion_continue), { active.answer(true) }, TvDialogActionStyle.Primary),
        ),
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
    if (open) TvSyncServiceDialog(sync, onDismiss = { open = false })
}

@Composable
internal fun TvSyncServiceDialog(sync: TvSync, onDismiss: () -> Unit) {
    var store by remember { mutableStateOf(sync.services.store) }
    var relay by remember { mutableStateOf(sync.services.relay) }
    var invalid by remember { mutableStateOf(false) }
    val firstField = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    TvHideStockImeOnDispose()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1C1C1E),
        titleContentColor = MarqueeColors.Ink,
        textContentColor = MarqueeColors.InkSecondary,
        title = { Text(stringResource(CommonR.string.sync_selectService)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ClaimInitialFocus(firstField, { focused }, "sync.services")
                OutlinedTextField(store, { store = it; invalid = false }, singleLine = true,
                    modifier = Modifier.focusRequester(firstField).onFocusChanged { focused = it.isFocused },
                    colors = tvOutlinedTextFieldColors(),
                    label = { Text(stringResource(CommonR.string.sync_serviceStore)) })
                OutlinedTextField(relay, { relay = it; invalid = false }, singleLine = true,
                    colors = tvOutlinedTextFieldColors(),
                    label = { Text(stringResource(CommonR.string.sync_serviceRelay)) })
                if (invalid) Text(
                    stringResource(CommonR.string.sync_retry),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        },
        confirmButton = {
            TvMarqueeButton(text = stringResource(CommonR.string.common_save), onClick = {
                try {
                    sync.configure(store, relay)
                    onDismiss()
                } catch (_: IllegalArgumentException) {
                    invalid = true
                }
            })
        },
        dismissButton = {
            TvMarqueeButton(text = stringResource(CommonR.string.common_cancel), onClick = onDismiss,
                kind = TvMarqueeButtonKind.Plain)
        },
    )
}
