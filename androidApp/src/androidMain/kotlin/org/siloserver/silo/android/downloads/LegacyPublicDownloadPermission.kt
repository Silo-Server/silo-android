package org.siloserver.silo.android.downloads

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.ContextCompat
import org.siloserver.silo.common.R as CommonR

const val LEGACY_PUBLIC_DOWNLOAD_PERMISSION: String = Manifest.permission.WRITE_EXTERNAL_STORAGE

fun requiresLegacyPublicDownloadPermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt < Build.VERSION_CODES.Q

fun hasLegacyPublicDownloadPermission(context: Context): Boolean =
    !requiresLegacyPublicDownloadPermission() ||
        ContextCompat.checkSelfPermission(
            context,
            LEGACY_PUBLIC_DOWNLOAD_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED

/**
 * Runs an action that needs the public download folders. Before Android 10 it
 * asks for storage access first; refused, it says so and doesn't run the action.
 */
@Composable
fun rememberLegacyPublicDownloadPermission(): (action: () -> Unit) -> Unit {
    val context = LocalContext.current
    val strings = LocalResources.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pending
        pending = null
        if (granted) {
            action?.invoke()
        } else {
            Toast.makeText(context, strings.getString(CommonR.string.detail_storagePermissionRequired), Toast.LENGTH_LONG).show()
        }
    }
    return { action ->
        if (hasLegacyPublicDownloadPermission(context)) {
            action()
        } else {
            pending = action
            launcher.launch(LEGACY_PUBLIC_DOWNLOAD_PERMISSION)
        }
    }
}
