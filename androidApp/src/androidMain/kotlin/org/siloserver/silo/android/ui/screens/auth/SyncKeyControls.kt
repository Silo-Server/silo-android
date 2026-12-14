package org.siloserver.silo.android.ui.screens.auth

import android.app.Activity
import android.os.Build
import androidx.activity.compose.LocalActivity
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
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SyncPasskeys
import org.siloserver.silo.common.sync.SyncPrfUnavailable
import org.siloserver.silo.common.sync.addPasskey
import org.siloserver.silo.common.sync.hasTransferredKey
import org.siloserver.silo.common.sync.openPasskey
import org.siloserver.silo.common.sync.openTransferredKey

private class CredentialPasskeys(private val activity: Activity) : SyncPasskeys {
    private val manager = CredentialManager.create(activity)

    override suspend fun create(request: String): String = withContext(Dispatchers.Main.immediate) {
        val result = manager.createCredential(activity, CreatePublicKeyCredentialRequest(request))
        (result as CreatePublicKeyCredentialResponse).registrationResponseJson
    }

    override suspend fun get(request: String): String = withContext(Dispatchers.Main.immediate) {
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
    imports: Set<org.siloserver.silo.common.sync.SyncAccount>? = null,
    onDone: () -> Unit,
) {
    val activity = LocalActivity.current ?: return
    if (!state.enabled && state.accounts.isNotEmpty() && imports == null) return
    if (state.openerLost) {
        Text(stringResource(R.string.sync_openerLost))
        TextButton(onClick = { work { sync.acknowledgeLostOpener() } }) { Text(stringResource(R.string.common_done)) }
    }
    var transferred by remember(state.enabled) { mutableStateOf(false) }
    var unavailable by remember(state.enabled) { mutableStateOf(false) }
    LaunchedEffect(sync, state.enabled) {
        if (!state.enabled) transferred = sync.hasTransferredKey()
    }
    if (transferred) {
        TextButton(onClick = { confirm { sync.openTransferredKey(imports); onDone() } }) {
            Text(stringResource(R.string.sync_openTransferred))
        }
    }
    if (Build.VERSION.SDK_INT >= 28) {
        val name = stringResource(R.string.sync_passkeyName)
        TextButton(onClick = {
            unavailable = false
            confirm {
                try {
                    val provider = CredentialPasskeys(activity)
                    if (state.enabled) sync.addPasskey(provider, name) else sync.openPasskey(provider, imports)
                    onDone()
                } catch (_: SyncPrfUnavailable) {
                    unavailable = true
                } catch (e: CreateCredentialException) {
                    unavailable = e !is CreateCredentialCancellationException
                } catch (e: GetCredentialException) {
                    unavailable = e !is GetCredentialCancellationException
                }
            }
        }) {
            Text(stringResource(if (state.enabled) R.string.sync_addPasskey else R.string.sync_openPasskey))
        }
        if (unavailable) Text(stringResource(R.string.sync_passkeyUnavailable))
    }
}
