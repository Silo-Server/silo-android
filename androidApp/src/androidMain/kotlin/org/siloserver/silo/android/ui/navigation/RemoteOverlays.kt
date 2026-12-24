package org.siloserver.silo.android.ui.navigation

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.ui.screens.cast.RemotePlaybackPrompt
import org.siloserver.silo.android.ui.screens.cast.RoomsPickerHost
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.RemotePlaybackStatus

/** Playback on other devices: its progress, the rooms picker and their requests. Only Silo's front window shows them. */
@Composable
internal fun BoxScope.RemoteOverlays(devices: RemoteDevices, cast: SiloCastController, overVideo: Boolean) {
    // Below the player's top bar, and above its centered controls.
    RemotePlaybackStatus(
        devices,
        tv = false,
        Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 72.dp, start = 16.dp, end = 16.dp),
    )
    // Above the player, which can close or open underneath it.
    RoomsPickerHost(devices, cast, immersive = overVideo)
    RemotePlaybackPrompt(devices, overVideo = overVideo)
}
