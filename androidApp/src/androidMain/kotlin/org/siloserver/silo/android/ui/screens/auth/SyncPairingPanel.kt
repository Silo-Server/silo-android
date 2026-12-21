package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.siloserver.silo.android.ui.screens.pairing.AccountPicker
import org.siloserver.silo.android.ui.screens.pairing.MatchConfirmation
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.pairing.CompanionAccountChoice
import org.siloserver.silo.common.pairing.CompanionPairingApproval
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.message
import org.siloserver.silo.common.pairing.text
import org.siloserver.silo.common.sync.TvOutcome
import org.siloserver.silo.common.sync.endPairing
import org.siloserver.silo.common.sync.DevicePairRequest
import org.siloserver.silo.common.sync.PagePairRequest
import org.siloserver.silo.common.sync.PairExpired
import org.siloserver.silo.common.sync.PairPurpose
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.TvPairingRequest
import org.siloserver.silo.common.sync.WrongPairPurpose

private sealed interface PairReview {
    class Accounts(val choice: CompanionAccountChoice) : PairReview {
        val selection = CompletableDeferred<Set<String>>()
    }
    class Compare(val approval: CompanionPairingApproval) : PairReview {
        val accepted = CompletableDeferred<Boolean>()
    }
    class Personal(val name: String) : PairReview {
        val accepted = CompletableDeferred<Boolean>()
    }
    data object SendingDevice : PairReview
    class Page(val request: PagePairRequest) : PairReview
    class Waiting(val name: String) : PairReview
    class Results(val name: String, val chosen: List<CompanionPairingDestination>, val outcomes: Map<String, TvOutcome>) : PairReview
    class Failed(val message: Int) : PairReview
}

/** The effect owns one authenticated connection from select through confirmation. */
@Composable
internal fun SyncPairingPanel(
    sync: PhoneSync,
    initialLink: String? = null,
    expected: PairPurpose? = null,
    onClose: () -> Unit,
) {
    var link by remember { mutableStateOf(initialLink) }
    var input by remember { mutableStateOf("") }
    val startScanner = initialLink == null && cameraReady()
    var scanning by remember { mutableStateOf(startScanner) }
    var review by remember { mutableStateOf<PairReview?>(null) }

    LaunchedEffect(link) {
        val code = link ?: return@LaunchedEffect
        try {
            val request = sync.preparePairing(code, expected)
            try {
                when (request) {
                    is PagePairRequest -> {
                        sync.reload()
                        val state = sync.state.value
                        if (!state.enabled && !state.canEnroll) {
                            review = PairReview.Failed(CommonR.string.sync_pageUnavailable)
                            return@LaunchedEffect
                        }
                        review = PairReview.Page(request)
                        awaitCancellation()
                    }
                    is DevicePairRequest -> {
                        sync.reload()
                        if (!sync.state.value.enabled && sync.state.value.accounts.isEmpty()) {
                            review = PairReview.Failed(CommonR.string.sync_pageUnavailable)
                            return@LaunchedEffect
                        }
                        val prompt = PairReview.Personal(request.name)
                        review = prompt
                        if (!prompt.accepted.await()) {
                            request.decline()
                            onClose()
                            return@LaunchedEffect
                        }
                        review = PairReview.SendingDevice
                        sync.sendDevice(request)
                        onClose()
                    }
                    is TvPairingRequest -> {
                        val choice = sync.tvChoice(request)
                        if (choice.destinations.isEmpty()) {
                            review = PairReview.Failed(CommonR.string.pairing_error_noServers)
                            return@LaunchedEffect
                        }
                        val prompt = PairReview.Accounts(choice)
                        review = prompt
                        val chosen = choice.resolve(prompt.selection.await())
                        val waiting = PairReview.Waiting(request.name)
                        review = waiting
                        val result = sync.pairTv(request, chosen) { approval ->
                            val compare = PairReview.Compare(approval)
                            review = compare
                            try {
                                compare.accepted.await()
                            } finally {
                                review = waiting
                            }
                        }
                        if (result.values.all { it == TvOutcome.SignedIn }) onClose()
                        else review = PairReview.Results(request.name, chosen, result)
                    }
                }
            } finally {
                request.endPairing()
            }
        } catch (cancel: CancellationException) {
            currentCoroutineContext().ensureActive()
            review = PairReview.Failed(CommonR.string.sync_pairExpired)
        } catch (failure: Exception) {
            review = PairReview.Failed(when (failure) {
                is PairExpired -> CommonR.string.sync_pairExpired
                is WrongPairPurpose -> CommonR.string.sync_wrongPairCode
                else -> CommonR.string.sync_retry
            })
        }
    }

    val current = review
    if (current is PairReview.Page) {
        SyncPagePanel(sync, null, current.request, onClose)
        return
    }
    if (current is PairReview.Personal) {
        // Keep the peer's name on one line below Silo's own explanation.
        val name = remember(current) {
            val line = current.name.replace(Regex("""[\p{C}\p{Z}]+"""), " ").trim()
            line.substring(0, line.offsetByCodePoints(0, line.codePointCount(0, line.length).coerceAtMost(64)))
        }
        SyncPairingAlert(
            title = stringResource(CommonR.string.siloSync_reviewDeviceTitle),
            message = stringResource(CommonR.string.sync_confirmDevice),
            detail = if (name.isEmpty()) "" else "“$name”",
            onAllow = { current.accepted.complete(true) },
            onDecline = { current.accepted.complete(false) },
        )
        return
    }
    fun close() {
        when {
            scanning -> scanning = false
            current is PairReview.SendingDevice -> Unit
            current is PairReview.Compare -> current.accepted.complete(false)
            else -> onClose()
        }
    }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(24.dp), tonalElevation = 4.dp) {
            if (current is PairReview.Accounts) {
                Column(Modifier.fillMaxWidth().padding(22.dp)) {
                    AccountPicker(current.choice, { current.selection.complete(it) }, onClose)
                }
                return@Surface
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (current) {
                    is PairReview.Compare -> MatchConfirmation(current.approval,
                        onApprove = { current.accepted.complete(true) },
                        onDecline = { current.accepted.complete(false) })
                    PairReview.SendingDevice -> CircularProgressIndicator()
                    is PairReview.Waiting -> {
                        Text(stringResource(CommonR.string.companion_setupProgressAllow, current.name))
                        CircularProgressIndicator()
                    }
                    is PairReview.Results -> {
                        for (choice in current.chosen) {
                            Text(listOfNotNull(choice.account.username, choice.server.displayName).joinToString(" · "))
                            Text(current.outcomes.getValue(choice.key).message(current.name, choice.server.displayName).text())
                        }
                    }
                    is PairReview.Failed -> {
                        Text(stringResource(current.message), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { link = null; review = null; scanning = true }) {
                            Text(stringResource(CommonR.string.sync_scan))
                        }
                    }
                    null -> when {
                        link != null -> CircularProgressIndicator()
                        else -> {
                            val title = when (expected) {
                                PairPurpose.Tv -> CommonR.string.sync_pairTv
                                PairPurpose.Device -> CommonR.string.sync_addDevice
                                else -> CommonR.string.sync_pageOpen
                            }
                            Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
                            if (scanning) {
                                SyncScanner { code ->
                                    if (scanning && link == null) {
                                        scanning = false
                                        link = code.trim()
                                    }
                                }
                            } else {
                                Button(onClick = { scanning = true }) { Text(stringResource(CommonR.string.sync_scan)) }
                                OutlinedTextField(input, { input = it }, singleLine = true,
                                    label = { Text(stringResource(CommonR.string.sync_code)) },
                                    visualTransformation = PasswordVisualTransformation())
                                TextButton(onClick = { link = input.trim(); input = "" }, enabled = input.isNotBlank()) {
                                    Text(stringResource(CommonR.string.companion_continue))
                                }
                            }
                        }
                    }
                }
                if (current !is PairReview.Compare && current !is PairReview.SendingDevice) {
                    TextButton(onClick = ::close) {
                        Text(stringResource(when {
                            scanning -> CommonR.string.tvPair_enterCode
                            current is PairReview.Results -> CommonR.string.common_done
                            else -> CommonR.string.common_cancel
                        }))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SyncPairingAlert(
    title: String,
    message: String,
    detail: String,
    onAllow: () -> Unit,
    onDecline: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDecline,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(message)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.titleMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = onAllow) { Text(stringResource(CommonR.string.tvPairing_allow)) }
        },
        dismissButton = {
            TextButton(onClick = onDecline) { Text(stringResource(CommonR.string.tvPairing_dontAllow)) }
        },
    )
}
