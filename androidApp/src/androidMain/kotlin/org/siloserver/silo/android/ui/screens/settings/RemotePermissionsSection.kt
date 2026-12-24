package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.remote.RemotePermission

/** The devices this phone always or never lets play something here, and the way back to being asked. */
@Composable
internal fun RemotePermissionsSection(permissions: List<RemotePermission>, onAskAgain: (device: String) -> Unit) {
    SettingsSection(
        title = stringResource(R.string.remote_devices_permissions),
        footer = stringResource(R.string.remote_devices_permissionsHint),
    ) {
        permissions.forEachIndexed { index, permission ->
            SettingsRow(
                label = permission.name,
                description = stringResource(if (permission.allowed) R.string.remote_devices_always else R.string.remote_devices_never),
                showDivider = index > 0,
                textAction = true,
            ) {
                TextButton(onClick = { onAskAgain(permission.device) }) { Text(stringResource(R.string.remote_devices_askAgain)) }
            }
        }
    }
}
