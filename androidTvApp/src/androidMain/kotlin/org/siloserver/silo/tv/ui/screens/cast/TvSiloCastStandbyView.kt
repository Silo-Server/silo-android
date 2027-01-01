package org.siloserver.silo.tv.ui.screens.cast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material.icons.outlined.TvOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.ui.components.RemoteLaunchIndicator
import org.siloserver.silo.tv.cast.TvSiloCastReceiver

/** The standby screen owns focus until the player registers. */
@Composable
fun TvSiloCastStandbyView(
    state: TvSiloCastReceiver.StandbyState,
    onDisconnect: () -> Unit,
    onBack: () -> Unit = onDisconnect,
) {
    val disconnectFocus = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    // The page below can ask for the focus as well, as the guide does when a phone stops its channel.
    // OK would then start something nobody sees.
    LaunchedEffect(hasFocus) { if (!hasFocus) disconnectFocus.requestFocus() }
    BackHandler(onBack = onBack)
    RemoteStatus(state, onDisconnect, Modifier.focusRequester(disconnectFocus).onFocusChanged { hasFocus = it.isFocused })
}

/** Instead of the guide for the moment until the phone's profile, whose guide it is, is signed out. Nothing can be picked. */
@Composable
internal fun TvHandBackScreen(receiver: TvSiloCastReceiver) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    // With a phone connected, the standby screen is over this one and takes Back.
    val standby by receiver.standbyState.collectAsState()
    BackHandler(enabled = standby == null) { }
    val loading = stringResource(CommonR.string.common_loading)
    Box(
        Modifier.fillMaxSize().background(Color.Black).focusRequester(focus).focusable().semantics { contentDescription = loading },
        contentAlignment = Alignment.Center,
    ) { RemoteLaunchIndicator(Modifier.size(96.dp), RemoteBlue) }
}

/** Never steal focus from the player or cover a recovery prompt. */
@Composable
internal fun TvRemotePlaybackTransition(
    preparing: TvSiloCastReceiver.StandbyState.Preparing,
    joining: Boolean = false,
) {
    RemoteStatus(TvSiloCastReceiver.StandbyState(preparing.controllerName, null, preparing), joining = joining)
}

private val RemoteBlue = Color(0xFFA6CBFF)

@Composable
private fun RemoteStatus(
    state: TvSiloCastReceiver.StandbyState,
    onDisconnect: (() -> Unit)? = null,
    disconnect: Modifier = Modifier,
    joining: Boolean = false,
) {
    val preparing = state.preparing
    val loading = preparing != null
    val gradient = remember(loading) {
        Brush.radialGradient(
            listOf(if (loading) Color(0xFF152941) else Color(0xFF101A28), Color.Black),
        )
    }
    Box(Modifier.fillMaxSize().background(gradient), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.padding(horizontal = 96.dp, vertical = 24.dp),
        ) {
            Box(
                modifier = Modifier.size(128.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (loading) {
                    RemoteLaunchIndicator(Modifier.fillMaxSize(), RemoteBlue)
                } else {
                    Box(
                        Modifier.size(115.dp)
                            .background(RemoteBlue.copy(alpha = 0.09f), CircleShape)
                            .border(1.dp, RemoteBlue.copy(alpha = 0.18f), CircleShape),
                    )
                }
                Icon(
                    imageVector = Icons.Outlined.SettingsRemote,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(52.dp),
                )
            }
            if (preparing != null) {
                Row(
                    modifier = Modifier.background(RemoteBlue.copy(alpha = 0.12f), CircleShape)
                        .padding(horizontal = 15.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (preparing.isSwitching) {
                        Icon(Icons.Default.SwapHoriz, null, tint = RemoteBlue, modifier = Modifier.size(20.dp))
                    }
                    Text(
                        stringResource(if (joining) CommonR.string.remote_devices_joining else CommonR.string.cast_startingPlayback),
                        color = RemoteBlue,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    text = if (preparing == null) readyFor(state)
                        else preparing.title?.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.common_loading),
                    color = Color.White,
                    fontSize = 40.sp,
                    lineHeight = 46.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (preparing != null) {
                        state.controllerName?.takeIf { it.isNotBlank() }
                            ?.let { stringResourceWithNames(CommonR.string.cast_standby_from, it) }
                            ?: stringResource(CommonR.string.cast_standby_fromYourPhone)
                    } else {
                        state.serverName ?: stringResource(CommonR.string.cast_standby_active)
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
            if (onDisconnect != null) {
                Button(onClick = onDisconnect, modifier = disconnect) {
                    Icon(Icons.Outlined.TvOff, null, modifier = Modifier.padding(end = 8.dp).size(18.dp))
                    Text(stringResource(CommonR.string.cast_standby_disconnect))
                }
            }
        }
    }
}

/** "Ready for <phone>", naming how many other devices also wait. */
@Composable
private fun readyFor(state: TvSiloCastReceiver.StandbyState): String {
    val name = state.controllerName?.takeIf { it.isNotBlank() }
    val others = state.otherControllerCount
    return when {
        others <= 0 -> name?.let { stringResourceWithNames(CommonR.string.cast_standby_readyFor, it) }
            ?: stringResource(CommonR.string.cast_standby_readyForPhone)
        else -> name?.let { pluralStringResource(CommonR.plurals.cast_standby_readyForOthers, others, others, it) }
            ?: pluralStringResource(CommonR.plurals.cast_standby_readyForPhoneOthers, others, others)
    }
}
