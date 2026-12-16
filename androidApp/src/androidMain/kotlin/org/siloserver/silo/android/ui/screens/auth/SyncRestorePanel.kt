package org.siloserver.silo.android.ui.screens.auth

import android.os.Build
import android.os.SystemClock
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.AccountAccess
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.sync.hasTransferredKey
import org.siloserver.silo.common.sync.isSyncRecoveryKit
import org.siloserver.silo.common.sync.openTransferredKey

@Composable
internal fun SyncRestorePanel(
    sync: PhoneSync,
    imports: Set<SyncAccount>?,
    onRestored: () -> Unit,
    onSharedTablet: () -> Unit,
    onConnectServer: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val state by sync.state.collectAsState()
    val actions = rememberSecretActions()
    val unlock = rememberSyncUnlock(actions)
    var unlockedAt by remember { mutableStateOf<Long?>(null) }
    val unlocked = unlockedAt != null
    var receiving by remember { mutableStateOf(false) }
    var qr by remember { mutableStateOf<String?>(null) }
    var services by remember { mutableStateOf(false) }
    var transferred by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf(Build.VERSION.SDK_INT < 28) }
    var kit by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(false) }
    val offer = rememberSyncWatchOffer()
    val local = state.enabled || state.accounts.isNotEmpty() || state.hasProfiles || state.pending
    val idle = !actions.busy

    fun clear() {
        password = ""
        kit = ""
        scanning = false
        qr = null
    }

    fun finish() {
        clear()
        val latest = sync.state.value
        if (latest.enabled) offer.finish()
        if (latest.accounts.isEmpty() || latest.access.values.any { it != AccountAccess.Connected }) {
            results = true
        } else onRestored()
    }

    fun back() {
        when {
            receiving -> {
                actions.cancel()
                receiving = false
                qr = null
            }
            !idle -> return
            scanning -> scanning = false
            services -> services = false
            else -> {
                clear()
                onClose()
            }
        }
        actions.failure = null
    }

    // Every opener saves an app key with an authenticated Android Keystore key.
    fun authorize(action: suspend () -> Unit) {
        // Reserve part of the keystore's minute for the network round trip.
        if (unlockedAt?.let { SystemClock.elapsedRealtime() - it < 45_000L } == true) {
            actions.work(action)
            return
        }
        unlock {
            unlockedAt = SystemClock.elapsedRealtime()
            action()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (!actions.external) {
            actions.cancel()
            clear()
            unlockedAt = null
            onClose()
        }
    }
    LaunchedEffect(sync, services, local, unlocked) {
        transferred = false
        if (!services && (!local || unlocked) && !state.enabled) transferred = sync.hasTransferredKey()
    }
    SyncSecretDialog(actions, R.string.siloSync_signIn, ::back) {
        when {
            receiving -> {
                Text(stringResource(R.string.sync_scanDevice, stringResource(R.string.sync_devices),
                    stringResource(R.string.siloSync_addDevice), stringResource(R.string.sync_addDevice)))
                qr?.let { SyncQr(it) }
            }
            results -> {
                if (state.accounts.isEmpty()) {
                    Text(stringResource(R.string.siloSync_ready))
                    if (onConnectServer != null) {
                        Button(onClick = onConnectServer) { Text(stringResource(R.string.sync_connectServer)) }
                    }
                }
                for (account in state.accounts) {
                    val access = state.access[account] ?: continue
                    Text(account.name)
                    Text(account.server)
                    Text(stringResource(when (access) {
                        AccountAccess.Connected -> R.string.siloSync_accountAdded
                        AccountAccess.SignIn -> R.string.sync_introSignIn
                        AccountAccess.Approval -> R.string.sync_approval
                        AccountAccess.Offline -> R.string.sync_introOffline
                        AccountAccess.ChangedKey -> R.string.sync_serverKeyChanged
                        AccountAccess.Waiting -> R.string.sync_pending
                    }))
                    if (access == AccountAccess.SignIn) {
                        TextButton(enabled = idle, onClick = { actions.work { sync.signInOnServer(account) } }) {
                            Text(stringResource(R.string.common_signIn))
                        }
                    } else if (access != AccountAccess.Connected) {
                        TextButton(enabled = idle, onClick = { actions.work {
                            sync.retryRestoration(account)
                            finish()
                        } }) { Text(stringResource(R.string.common_retry)) }
                    }
                }
                Button(enabled = idle, onClick = onRestored) { Text(stringResource(R.string.companion_continue)) }
                return@SyncSecretDialog
            }
            local && !unlocked -> {
                Button(enabled = idle, onClick = {
                    authorize { if (sync.state.value.enabled) finish() }
                }) { Text(stringResource(R.string.sync_continueScreenLock)) }
            }
            state.enabled -> {
                Button(enabled = idle, onClick = ::finish) { Text(stringResource(R.string.companion_continue)) }
            }
            state.accounts.isNotEmpty() && imports == null -> Text(stringResource(R.string.sync_importWarning))
            services -> RestoreServices(sync, actions) { services = false }
            scanning -> SyncScanner { value ->
                scanning = false
                kit = if (isSyncRecoveryKit(value)) value.trim() else {
                    actions.failure = R.string.sync_retry
                    ""
                }
            }
            else -> {
                if (transferred) {
                    TextButton(enabled = idle, onClick = {
                        authorize { sync.openTransferredKey(imports); finish() }
                    }) { Text(stringResource(R.string.sync_openTransferred)) }
                }
                SyncPasskeyAction(sync, false, imports, ::authorize, ::finish, enabled = idle, primary = true,
                    onUnavailable = { recovery = true }, onPrompt = { actions.credentialPrompt = it })
                TextButton(enabled = idle, onClick = {
                    authorize {
                        receiving = true
                        try {
                            sync.receiveDevice(imports) { qr = it }
                            finish()
                        } finally {
                            receiving = false
                            qr = null
                        }
                    }
                }) { Text(stringResource(R.string.sync_useAnotherDevice)) }
                if (idle && !local) SharedTabletSetup(onSignedIn = onSharedTablet)
                TextButton(enabled = idle, onClick = {
                    clear()
                    recovery = !recovery
                }) { Text(stringResource(R.string.sync_useRecovery)) }
                if (recovery) {
                    Text(stringResource(R.string.siloSync_recoverInfo))
                    SyncSecretField(R.string.sync_recoveryCode, kit, idle) { kit = it }
                    TextButton(enabled = idle, onClick = {
                        actions.failure = null
                        scanning = true
                    }) { Text(stringResource(R.string.sync_scan)) }
                    SyncSecretField(R.string.sync_passwordOptional, password, idle) { password = it }
                    Button(enabled = idle && kit.isNotBlank(), onClick = {
                        if (!isSyncRecoveryKit(kit)) actions.failure = R.string.sync_retry
                        else authorize {
                            try {
                                sync.restore(kit.trim(), password.ifEmpty { null }, imports)
                                finish()
                            } finally {
                                clear()
                            }
                        }
                    }) { Text(stringResource(R.string.companion_continue)) }
                }
                TextButton(enabled = idle, onClick = {
                    clear()
                    authorize { services = true }
                }) { Text(stringResource(R.string.sync_selectService)) }
                if (onConnectServer != null) {
                    TextButton(enabled = idle, onClick = onConnectServer) { Text(stringResource(R.string.sync_connectServer)) }
                }
            }
        }
        TextButton(enabled = idle || receiving, onClick = ::back) { Text(stringResource(R.string.common_cancel)) }
    }
}

@Composable
private fun RestoreServices(sync: PhoneSync, actions: SyncSecretActions, saved: () -> Unit) {
    var store by remember { mutableStateOf(sync.services.store) }
    var relay by remember { mutableStateOf(sync.services.relay) }
    var page by remember { mutableStateOf(sync.services.page) }
    val idle = !actions.busy
    OutlinedTextField(store, { store = it }, singleLine = true, enabled = idle,
        label = { Text(stringResource(R.string.sync_serviceStore)) })
    OutlinedTextField(relay, { relay = it }, singleLine = true, enabled = idle,
        label = { Text(stringResource(R.string.sync_serviceRelay)) })
    OutlinedTextField(page, { page = it }, singleLine = true, enabled = idle,
        label = { Text(stringResource(R.string.siloSync_page)) })
    Text(stringResource(R.string.sync_customPageHelp))
    Button(enabled = idle, onClick = {
        actions.work {
            sync.configure(store, relay, page)
            saved()
        }
    }) { Text(stringResource(R.string.common_save)) }
}
