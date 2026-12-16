package org.siloserver.silo.android.ui.screens.auth

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.PhoneSync

private enum class BackupConfirmation { Skip, Replace, Revoke }

@Composable
internal fun SyncBackupPanel(
    sync: PhoneSync,
    issues: Boolean = false,
    onServices: (() -> Unit)? = null,
    onDone: () -> Unit,
) {
    val onboarding = onServices == null
    val state by sync.state.collectAsState()
    val actions = rememberSecretActions()
    val unlock = rememberSyncUnlock(actions)
    var expanded by remember { mutableStateOf(Build.VERSION.SDK_INT < 28 || state.recoveryPending) }
    var password by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf<String?>(null) }
    var previous by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<BackupConfirmation?>(null) }
    var locked by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val idle = !actions.busy && !exporting
    val protected = state.hasPasskey || state.hasRecovery

    fun clear() {
        password = ""
        draft = null
        previous = null
        confirmation = null
    }

    fun finish() {
        if (!idle || draft != null) return
        if (!onboarding || protected) onDone() else confirmation = BackupConfirmation.Skip
    }

    fun activate() {
        val item = draft ?: return
        confirmation = null
        actions.work {
            try {
                sync.saveRecovery(item, password.ifEmpty { null })
                expanded = false
            } finally {
                clear()
            }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (!exporting && !actions.external) {
            actions.cancel()
            locked = true
            clear()
            expanded = false
        }
    }
    LaunchedEffect(state.recoveryPending) {
        if (state.recoveryPending) {
            clear()
            expanded = true
        }
    }
    SyncSecretDialog(actions, R.string.siloSync_security, dismiss = {
        if (idle) when {
            confirmation != null -> confirmation = null
            draft != null -> clear()
            else -> finish()
        }
    }) {
        if (locked) {
            Button(enabled = idle, onClick = { unlock { locked = false } }) { Text(stringResource(R.string.sync_locked)) }
            return@SyncSecretDialog
        }
        if (onboarding) Text(
            stringResource(if (issues || state.needsAttention) R.string.siloSync_attention else R.string.siloSync_ready),
            style = MaterialTheme.typography.titleMedium,
        )
        val prompt = confirmation
        if (prompt != null) {
            val skip = prompt == BackupConfirmation.Skip
            Text(stringResource(if (skip) R.string.siloSync_skipWarning else R.string.sync_confirmRevokeRecovery))
            TextButton(enabled = idle, onClick = {
                confirmation = null
                when (prompt) {
                    BackupConfirmation.Skip -> onDone()
                    BackupConfirmation.Replace -> activate()
                    BackupConfirmation.Revoke -> {
                        val expected = previous
                        unlock { sync.revokeRecovery(expected); clear() }
                    }
                }
            }) {
                Text(stringResource(when (prompt) {
                    BackupConfirmation.Skip -> R.string.siloSync_setupLater
                    BackupConfirmation.Replace -> R.string.sync_replaceRecovery
                    BackupConfirmation.Revoke -> R.string.sync_revokeRecovery
                }))
            }
            TextButton(enabled = idle, onClick = { confirmation = null }) { Text(stringResource(R.string.common_cancel)) }
            return@SyncSecretDialog
        }

        val item = draft
        if (item != null) {
            Text(stringResource(R.string.sync_saveCode))
            SelectionContainer { Text(item) }
            SyncQr(item)
            RecoveryKitActions(item, onExternal = { exporting = it })
            Button(enabled = idle, onClick = {
                if (previous == null) activate() else confirmation = BackupConfirmation.Replace
            }) { Text(stringResource(R.string.sync_saved)) }
            TextButton(enabled = idle, onClick = ::clear) { Text(stringResource(R.string.common_cancel)) }
            return@SyncSecretDialog
        }

        if (state.openerLost) {
            Text(stringResource(R.string.sync_openerLost))
            TextButton(enabled = idle, onClick = { actions.work { sync.acknowledgeLostOpener() } }) {
                Text(stringResource(R.string.common_done))
            }
        }
        if (state.hasPasskey && onboarding) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.CheckCircle, contentDescription = stringResource(R.string.common_done))
                Text(stringResource(R.string.sync_addPasskey))
            }
        } else {
            SyncPasskeyAction(sync, true, null, unlock, onDone = {}, enabled = idle && !state.recoveryPending,
                primary = !state.hasPasskey, onUnavailable = { expanded = true }, onPrompt = { actions.credentialPrompt = it })
        }
        if (onboarding && !state.hasRecovery && !expanded) Text(stringResource(R.string.siloSync_savingLater))
        TextButton(enabled = idle && !state.recoveryPending, onClick = {
            expanded = !expanded
            if (!expanded) clear()
        }) {
            if (state.hasRecovery) Icon(Icons.Outlined.CheckCircle, contentDescription = stringResource(R.string.common_done))
            Text(stringResource(R.string.sync_recoveryCode))
        }
        if (state.recoveryPending) {
            Text(stringResource(R.string.sync_recoveryUncertain))
            Button(enabled = idle, onClick = { actions.work { sync.refresh() } }) { Text(stringResource(R.string.sync_refresh)) }
        } else if (expanded) {
            Text(stringResource(R.string.sync_saveCode))
            SyncSecretField(R.string.sync_passwordOptional, password, idle) { password = it }
            Button(enabled = idle && (password.isEmpty() || password.isNotBlank()), onClick = {
                previous = state.recovery
                actions.work { draft = sync.prepareRecovery(password.isNotEmpty()) }
            }) {
                Text(stringResource(if (state.hasRecovery) R.string.sync_replaceRecovery else R.string.sync_newRecoveryCode))
            }
            if (state.hasRecovery) {
                TextButton(enabled = idle, onClick = {
                    previous = state.recovery
                    confirmation = BackupConfirmation.Revoke
                }) { Text(stringResource(R.string.sync_revokeRecovery)) }
            }
        }
        if (onServices != null) {
            TextButton(enabled = idle, onClick = onServices) { Text(stringResource(R.string.sync_selectService)) }
        }
        if (state.recoveryConfirmed) Text(stringResource(R.string.sync_recoveryActive))
        if (protected) Button(enabled = idle, onClick = ::finish) { Text(stringResource(R.string.common_done)) }
        else TextButton(enabled = idle, onClick = ::finish) { Text(stringResource(R.string.common_done)) }
    }
}
