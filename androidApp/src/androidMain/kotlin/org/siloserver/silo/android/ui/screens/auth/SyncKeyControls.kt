package org.siloserver.silo.android.ui.screens.auth

import android.app.Activity
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.AccountAccess
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.common.sync.SyncPasskeys
import org.siloserver.silo.common.sync.SyncPrfUnavailable
import org.siloserver.silo.common.sync.addPasskey
import org.siloserver.silo.common.sync.approveWithPasskey
import org.siloserver.silo.common.sync.hasTransferredKey
import org.siloserver.silo.common.sync.openPasskey
import org.siloserver.silo.common.sync.openTransferredKey

private class CredentialPasskeys(
    private val activity: Activity,
    private val onPrompt: (Boolean) -> Unit,
) : SyncPasskeys {
    private val manager = CredentialManager.create(activity)

    private suspend fun prompt(block: suspend () -> String) = withContext(Dispatchers.Main.immediate) {
        onPrompt(true)
        try {
            block()
        } finally {
            onPrompt(false)
        }
    }

    override suspend fun create(request: String): String = prompt {
        val result = manager.createCredential(activity, CreatePublicKeyCredentialRequest(request))
        (result as CreatePublicKeyCredentialResponse).registrationResponseJson
    }

    override suspend fun get(request: String): String = prompt {
        val options = GetCredentialRequest(listOf(GetPublicKeyCredentialOption(request)))
        val result = manager.getCredential(activity, options)
        (result.credential as PublicKeyCredential).authenticationResponseJson
    }
}

@Composable
internal fun SyncKeyControls(
    sync: PhoneSync,
    state: PhoneSyncState,
    confirm: (suspend () -> Unit) -> Unit,
    work: (suspend () -> Unit) -> Unit,
    imports: Set<SyncAccount>? = null,
    onDone: () -> Unit,
) {
    if (!state.enabled && state.accounts.isNotEmpty() && imports == null) return
    if (state.openerLost) {
        Text(stringResource(R.string.sync_openerLost))
        TextButton(onClick = { work { sync.acknowledgeLostOpener() } }) { Text(stringResource(R.string.common_done)) }
    }
    var transferred by remember(state.enabled) { mutableStateOf(false) }
    LaunchedEffect(sync, state.enabled) {
        if (!state.enabled) transferred = sync.hasTransferredKey()
    }
    if (transferred) {
        TextButton(onClick = { confirm { sync.openTransferredKey(imports); onDone() } }) {
            Text(stringResource(R.string.sync_openTransferred))
        }
    }
    SyncPasskeyAction(sync, state.enabled, imports, confirm, onDone)
    if (state.enabled && state.hasPasskey && state.access.values.any { it == AccountAccess.Approval }) {
        SyncPasskeyAction(sync, adding = false, imports = null, confirm = confirm, onDone = onDone)
    }
}

@Composable
internal fun SyncPasskeyAction(
    sync: PhoneSync,
    adding: Boolean,
    imports: Set<SyncAccount>?,
    confirm: (suspend () -> Unit) -> Unit,
    onDone: () -> Unit,
    enabled: Boolean = true,
    primary: Boolean = false,
    onUnavailable: () -> Unit = {},
    onPrompt: (Boolean) -> Unit = {},
    account: SyncAccount? = null,
) {
    val activity = LocalActivity.current ?: return
    if (Build.VERSION.SDK_INT < 28) return
    val name = stringResource(R.string.sync_title)
    val label = stringResource(if (adding) R.string.sync_addPasskey else R.string.sync_openPasskey)
    var unavailable by remember(adding, sync.services.page) { mutableStateOf(false) }
    fun prompt() {
        unavailable = false
        confirm {
            val provider = CredentialPasskeys(activity, onPrompt)
            try {
                when {
                    adding -> sync.addPasskey(provider, name)
                    account != null -> sync.approveWithPasskey(provider, account)
                    else -> sync.openPasskey(provider, imports)
                }
            } catch (_: CreateCredentialCancellationException) {
                return@confirm
            } catch (_: GetCredentialCancellationException) {
                return@confirm
            } catch (_: SyncPrfUnavailable) {
                unavailable = true
            } catch (_: CreateCredentialException) {
                unavailable = true
            } catch (_: GetCredentialException) {
                unavailable = true
            }
            if (unavailable) onUnavailable() else onDone()
        }
    }
    if (primary) Button(enabled = enabled, onClick = ::prompt) { Text(label) }
    else TextButton(enabled = enabled, onClick = ::prompt) { Text(label) }
    if (unavailable) Text(stringResource(R.string.siloSync_passkeyAlternative))
}
