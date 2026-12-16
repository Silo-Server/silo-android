package org.siloserver.silo.android.ui.screens.auth

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.credentials.exceptions.CreateCredentialCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.siloserver.silo.android.sync.RecoveryKitExport
import org.siloserver.silo.common.R as CommonR

@Composable
internal fun RecoveryKitActions(code: String, onExternal: (Boolean) -> Unit = {}) = key(code) {
    val context = LocalContext.current
    val export = remember { RecoveryKitExport(code) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<Int?>(null) }

    fun save(action: suspend () -> Unit) {
        busy = true
        status = null
        scope.launch {
            try {
                action()
                status = CommonR.string.sync_recoveryExported
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: CreateCredentialCancellationException) {
                // The person dismissed the system sheet.
            } catch (_: Exception) {
                status = CommonR.string.sync_recoveryExportFailed
            } finally {
                onExternal(false)
                busy = false
            }
        }
    }

    val document = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        onExternal(false)
        if (uri != null) save { export.savePdf(context, uri) }
    }
    TextButton(enabled = !busy, onClick = {
        status = null
        try {
            onExternal(true)
            document.launch(export.filename)
        } catch (_: android.content.ActivityNotFoundException) {
            onExternal(false)
            status = CommonR.string.sync_recoveryExportFailed
        }
    }) { Text(stringResource(CommonR.string.sync_saveRecoveryPdf)) }
    TextButton(enabled = !busy, onClick = {
        onExternal(true)
        save { export.saveCredential(context) }
    }) { Text(stringResource(CommonR.string.sync_saveRecoveryManager)) }
    status?.let { Text(stringResource(it)) }
}
