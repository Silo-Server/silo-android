package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.AccountAccess
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.sync.SyncMatchSummary

@Composable
internal fun syncStatusLabel(state: PhoneSyncState) = stringResource(when {
    state.needsAttention -> R.string.siloSync_attention
    state.enabled -> R.string.settings_on
    else -> R.string.settings_off
})

@Composable
internal fun SyncRow(label: String, detail: String? = null, count: Int? = null, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = detail?.let { { Text(it) } },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (count != null) Text(count.toString(), style = MaterialTheme.typography.titleMedium)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
internal fun SyncAttention(state: PhoneSyncState, retry: () -> Unit) {
    if (!state.needsAttention) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.siloSync_attention), style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.error)
        if (state.deletePending) Text(stringResource(R.string.sync_deleteUncertain))
        if (state.recoveryPending) Text(stringResource(R.string.sync_recoveryUncertain))
        if (state.unavailable) Text(stringResource(R.string.sync_hostUnavailable))
        if (state.backupPending) Text(stringResource(R.string.sync_backupPending))
        if (state.unpublished || (state.pending && !state.pendingTv && !state.logoutPending &&
                state.signOuts.isEmpty() && state.pendingApps.isEmpty() && state.pendingProfiles.isEmpty())) {
            Text(stringResource(R.string.sync_pending))
        }
        if (state.pendingTv) Text(stringResource(R.string.siloSync_pendingTV))
        for (account in state.pendingProfiles) {
            Text(stringResource(R.string.sync_profilePending))
            Text("${account.name} · ${account.server}", style = MaterialTheme.typography.bodySmall)
        }
        for (job in state.signOuts) {
            Text(stringResource(R.string.siloSync_signOutPending))
            val tasks = listOfNotNull(
                if (job.televisions) stringResource(R.string.sync_pendingTvSessions) else null,
                if (job.players) stringResource(R.string.sync_connectedApps) else null,
                if (job.keys) stringResource(R.string.sync_pendingServerKeys) else null,
            )
            Text((listOf(job.account, job.server) + tasks).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            if (job.recovery != null) Text(stringResource(R.string.sync_logoutPending))
        }
        if (state.pendingDevices.isNotEmpty() ||
            (state.logoutPending && state.signOuts.isEmpty() && state.pendingApps.isEmpty() && !state.pendingTv)) {
            Text(stringResource(R.string.siloSync_removalPending))
            state.pendingDevices.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        if (state.pendingApps.isNotEmpty()) {
            Text(stringResource(R.string.sync_pendingAppAccess))
            state.pendingApps.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        TextButton(onClick = retry) { Text(stringResource(R.string.common_retry)) }
    }
}

@Composable
internal fun SyncMatchSummary(
    summary: SyncMatchSummary,
    access: Map<SyncAccount, AccountAccess>,
    restore: () -> Unit,
    signIn: (SyncAccount) -> Unit,
    remove: () -> Unit,
    reload: () -> Unit,
) {
    var confirming by remember(summary) { mutableStateOf(false) }
    if (summary.empty) {
        Text(stringResource(R.string.siloSync_matchEmpty))
        return
    }
    if (!summary.blocked && summary.add.isEmpty() && summary.remove.isEmpty()) {
        Text(stringResource(R.string.siloSync_matchComplete))
    }
    if (summary.add.isNotEmpty()) {
        Text(stringResource(R.string.siloSync_matchAdd), style = MaterialTheme.typography.titleMedium)
        for (account in summary.add) {
            Text("${account.name} · ${account.server}")
            if (!summary.blocked) {
                val status = access[account]
                when (status) {
                    AccountAccess.SignIn -> TextButton(onClick = { signIn(account) }) { Text(stringResource(R.string.common_signIn)) }
                    AccountAccess.Approval -> Text(stringResource(R.string.sync_approval))
                    AccountAccess.Offline -> Text(stringResource(R.string.sync_introOffline))
                    AccountAccess.ChangedKey -> Text(stringResource(R.string.sync_serverKeyChanged))
                    else -> Unit
                }
            }
        }
        if (!summary.blocked && summary.add.any { access[it] != AccountAccess.SignIn }) {
            Text(stringResource(R.string.siloSync_matchIntro))
            Button(onClick = restore, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.siloSync_matchRestore))
            }
        }
    }
    if (summary.keep.isNotEmpty()) {
        Text(stringResource(R.string.siloSync_matchKeep), style = MaterialTheme.typography.titleMedium)
        summary.keep.forEach { Text("${it.name} · ${it.server}") }
    }
    if (summary.remove.isNotEmpty()) {
        Text(stringResource(R.string.siloSync_matchRemove), style = MaterialTheme.typography.titleMedium)
        summary.remove.forEach { Text("${it.name}\n${it.server}") }
        if (summary.canRemove) {
            TextButton(onClick = { confirming = true }) {
                Text(stringResource(R.string.siloSync_matchConfirm), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (summary.shared) Text(stringResource(R.string.siloSync_matchShared))
    if (summary.blocked) {
        Text(stringResource(R.string.siloSync_matchBlocked))
        TextButton(onClick = reload) { Text(stringResource(R.string.common_retry)) }
    }
    if (confirming && summary.canRemove) {
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.siloSync_matchConfirm)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    summary.remove.forEach { Text("${it.name}\n${it.server}") }
                    Text(stringResource(R.string.siloSync_matchWarning))
                }
            },
            confirmButton = {
                TextButton(onClick = { confirming = false; remove() }) {
                    Text(stringResource(R.string.siloSync_matchConfirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}
