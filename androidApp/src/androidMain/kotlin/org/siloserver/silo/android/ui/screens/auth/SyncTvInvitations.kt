package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.EnrollmentPinRequired
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.sync.SyncDevice
import org.siloserver.silo.common.sync.inviteWithPin

private data class InvitationPin(val account: SyncAccount, val tv: SyncDevice, val request: EnrollmentPinRequired)

/** Enrollment offers TVs per account. Device settings offers accounts for one TV. */
@Composable
internal fun SyncTvInvitations(
    sync: PhoneSync,
    state: PhoneSyncState,
    accounts: List<SyncAccount>,
    device: SyncDevice? = null,
) {
    val tvs = state.devices.filter { it.tv && (device == null || it.id == device.id) }
    if (!state.enabled || tvs.isEmpty()) return
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<InvitationPin?>(null) }

    fun invite(account: SyncAccount, tv: SyncDevice, verification: InvitationPin? = null, pin: String = "") {
        if (busy) return
        busy = true
        failed = false
        prompt = null
        scope.launch {
            try {
                if (verification == null) sync.invite(tv, account)
                else sync.inviteWithPin(tv, account, verification.request.profile, pin)
            } catch (required: EnrollmentPinRequired) {
                prompt = InvitationPin(account, tv, required)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }

    if (device != null) {
        Text(tvs.single().name, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(CommonR.string.sync_chooseTv))
    }
    for (account in accounts) key(account.serverId, account.accountId) {
        val label = "${account.name} · ${account.server}"
        val offers = state.invitations.filter { it.matches(account) && tvs.any { tv -> tv.id == it.tv } }
        if (device != null) {
            TextButton(enabled = !busy && offers.isEmpty(), onClick = { invite(account, tvs.single()) }) {
                if (offers.any { it.sent }) InvitationCheck()
                Text(label)
            }
        } else {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Box {
                var expanded by remember { mutableStateOf(false) }
                TextButton(enabled = !busy, onClick = { expanded = true }) {
                    if (offers.any { it.sent }) InvitationCheck()
                    Text(stringResource(CommonR.string.sync_invitePaired))
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    for (tv in tvs) {
                        val offer = offers.firstOrNull { it.tv == tv.id }
                        DropdownMenuItem(
                            text = { Text(tv.name) },
                            enabled = !busy && offer == null,
                            trailingIcon = if (offer?.sent == true) ({ InvitationCheck() }) else null,
                            onClick = { expanded = false; invite(account, tv) },
                        )
                    }
                }
            }
        }
        if (offers.any { !it.sent }) Text(stringResource(CommonR.string.sync_pending))
    }
    if (busy) CircularProgressIndicator()
    if (failed) Text(stringResource(CommonR.string.sync_retry), color = MaterialTheme.colorScheme.error)
    prompt?.let { challenge ->
        var pin by remember(challenge) { mutableStateOf("") }
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { prompt = null },
            title = { Text("${challenge.account.name} · ${challenge.account.server} → ${challenge.tv.name}") },
            text = {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { if (it.length <= 4 && it.all { digit -> digit in '0'..'9' }) pin = it },
                    singleLine = true,
                    label = { Text(stringResource(CommonR.string.sync_profileMainPin)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = PasswordVisualTransformation(),
                    isError = challenge.request.wrong,
                    supportingText = if (challenge.request.wrong) ({ Text(stringResource(CommonR.string.pin_wrong)) }) else null,
                )
            },
            confirmButton = {
                TextButton(enabled = pin.length == 4, onClick = {
                    invite(challenge.account, challenge.tv, challenge, pin)
                    pin = ""
                }) { Text(stringResource(CommonR.string.sync_sendOffer)) }
            },
            dismissButton = {
                TextButton(onClick = { prompt = null }) { Text(stringResource(CommonR.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun InvitationCheck() {
    Icon(Icons.Outlined.CheckCircle, contentDescription = stringResource(CommonR.string.common_done))
}
