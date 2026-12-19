package org.siloserver.silo.android.ui.screens.auth

import android.app.Activity
import android.app.KeyguardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.PairExpired
import org.siloserver.silo.common.sync.SyncListFull
import org.siloserver.silo.common.sync.SyncPasskeyServiceMismatch
import org.siloserver.silo.common.sync.SyncPinMismatch
import org.siloserver.silo.common.sync.SyncProblem
import org.siloserver.silo.common.sync.SyncReviewChanged
import org.siloserver.silo.common.sync.UnsupportedListFormat

internal class SyncSecretActions(private val scope: CoroutineScope) {
    var credentialPrompt by mutableStateOf(false)
    val external get() = credentialPrompt || afterUnlock != null
    var afterUnlock by mutableStateOf<(suspend () -> Unit)?>(null)
    var failure by mutableStateOf<Int?>(null)
    private var running by mutableStateOf<Job?>(null)
    val busy get() = running != null || afterUnlock != null

    fun cancel() {
        afterUnlock = null
        running?.cancel()
        failure = null
    }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        failure = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = when (error) {
                    is SyncPinMismatch -> R.string.sync_serverKeyChanged
                    is SyncReviewChanged -> R.string.sync_reviewAgain
                    is SyncListFull -> R.string.sync_listCapacity
                    is UnsupportedListFormat -> R.string.sync_updateRequired
                    is SyncPasskeyServiceMismatch -> R.string.sync_customPageHelp
                    is PairExpired -> R.string.sync_pairExpired
                    is SyncProblem -> if (error.isRateLimited) R.string.error_rate_limited else R.string.sync_retry
                    else -> R.string.sync_retry
                }
            }
        }
        running = job
        job.invokeOnCompletion { running = null }
        job.start()
    }
}

@Composable
internal fun rememberSecretActions(): SyncSecretActions {
    val scope = rememberCoroutineScope()
    return remember(scope) { SyncSecretActions(scope) }
}

@Composable
@Suppress("DEPRECATION")
internal fun rememberSyncUnlock(actions: SyncSecretActions): (suspend () -> Unit) -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val action = actions.afterUnlock
        actions.afterUnlock = null
        if (result.resultCode == Activity.RESULT_OK && action != null) actions.work(action)
    }
    return { action ->
        if (!actions.busy) {
            val manager = context.getSystemService(KeyguardManager::class.java)
            val intent = manager?.createConfirmDeviceCredentialIntent(context.getString(R.string.sync_locked), null)
            if (intent == null) actions.failure = R.string.sync_screenLock
            else {
                actions.afterUnlock = action
                launcher.launch(intent)
            }
        }
    }
}

@Composable
internal fun SyncSecretDialog(
    actions: SyncSecretActions,
    title: Int,
    dismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(24.dp), tonalElevation = 4.dp) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
                content()
                if (actions.busy) CircularProgressIndicator()
                actions.failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
internal fun SyncSecretField(label: Int, value: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(
        value, change, enabled = enabled, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
        label = { Text(stringResource(label)) },
    )
}
