package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.LocalGlassBackdrop
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.remote.RemoteAnswer
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.network.apiv2.RemoteCommand

/** Asks whoever holds this phone whether another device may play something on it. */
@Composable
internal fun RemotePlaybackPrompt(devices: RemoteDevices, overVideo: Boolean) {
    val state by devices.state.collectAsState()
    val invite = state.invite ?: return
    key(invite.id) {
        // The glass samples the app's own window. Under a sheet or the remote, that is not what the prompt covers.
        val window = LocalWindowInfo.current
        val overApp = remember { window.isWindowFocused }
        CompositionLocalProvider(LocalGlassBackdrop provides LocalGlassBackdrop.current.takeIf { overApp && !overVideo }) {
            RemotePlaybackPrompt(invite) { devices.confirm(invite.id, it) }
        }
    }
}

@Composable
private fun RemotePlaybackPrompt(invite: RemoteCommand, onAnswer: (RemoteAnswer) -> Unit) {
    val name = invite.requestedByName
    // An older server does not say who asks, so there is nothing to remember.
    val known = invite.requestedBy != null && name != null
    val answers = if (known) {
        listOf(
            CommonR.string.remote_devices_always to RemoteAnswer.Always,
            CommonR.string.remote_devices_once to RemoteAnswer.Once,
            CommonR.string.remote_devices_never to RemoteAnswer.Never,
            CommonR.string.remote_devices_decline to RemoteAnswer.Decline,
        )
    } else {
        listOf(
            CommonR.string.remote_devices_accept to RemoteAnswer.Once,
            CommonR.string.remote_devices_decline to RemoteAnswer.Decline,
        )
    }
    SiloDialog(
        title = stringResource(CommonR.string.remote_devices_invite),
        message = if (known) stringResourceWithNames(CommonR.string.remote_devices_asks, name.orEmpty()) else invite.sourceName,
        onDismissRequest = { onAnswer(RemoteAnswer.Decline) },
        actions = answers.map { (label, answer) -> SiloDialogAction(stringResource(label), { onAnswer(answer) }) },
        glass = true,
        // It opens on its own, so a tap that happens to come just before is not where it belongs.
        press = null,
    )
}
