package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastArtwork
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastControllerState
import org.siloserver.silo.android.ui.components.SiloGlassCapsule
import org.siloserver.silo.android.ui.navigation.AccessoryHeight
import org.siloserver.silo.android.ui.navigation.BarExpandedMaxWidth
import org.siloserver.silo.android.ui.navigation.BarMargin
import org.siloserver.silo.android.ui.navigation.barBottomMargin
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.names
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.common.ui.components.ThumbhashImage

private enum class MiniBarPlacement(val posterWidth: Dp) {
    Capsule(24.dp),
    Inline(22.dp),
}

/**
 * The tab bar hosts the remote above its tabs or [inline] beside the minimized
 * tab. Both placements use [sharedArtwork] so the poster survives the move.
 * Other screens set [drawsCard], which draws the tab bar's glass capsule over
 * the content on [hazeState], where the tab bar would be.
 */
@Composable
fun SiloCastMiniBar(
    controller: SiloCastController,
    onOpenRemote: () -> Unit,
    modifier: Modifier = Modifier,
    inline: Boolean = false,
    sharedArtwork: SiloCastArtwork? = null,
    drawsCard: Boolean = true,
    hazeState: HazeState? = null,
    devices: RemoteDevices = koinInject(),
) {
    val state by controller.state.collectAsState()
    val placement = if (inline) MiniBarPlacement.Inline else MiniBarPlacement.Capsule
    val content: @Composable () -> Unit = {
        CastBarRow(
            state = state,
            controller = controller,
            devices = devices,
            artwork = sharedArtwork ?: rememberSiloCastArtwork(state),
            placement = placement,
            onOpenRemote = onOpenRemote,
            modifier = if (drawsCard) Modifier else modifier,
        )
    }
    if (!drawsCard) {
        content()
        return
    }
    AnimatedVisibility(
        visible = state.showsMiniBar,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = modifier,
    ) {
        Box(
            Modifier
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                .padding(start = BarMargin, end = BarMargin, bottom = barBottomMargin())
                .widthIn(max = BarExpandedMaxWidth)
                .fillMaxWidth()
                .height(AccessoryHeight),
        ) {
            SiloGlassCapsule(hazeState, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().clip(CircleShape)) { content() }
        }
    }
}

@Composable
private fun CastBarRow(
    state: SiloCastControllerState,
    controller: SiloCastController,
    devices: RemoteDevices,
    artwork: SiloCastArtwork,
    placement: MiniBarPlacement,
    onOpenRemote: () -> Unit,
    modifier: Modifier,
) {
    val inline = placement == MiniBarPlacement.Inline
    val playback = state.playbackState?.takeUnless { it.isIdle }
    val launch = state.launch
    val targetName = launch?.targetName?.takeIf { it.isNotBlank() }
        ?: state.connectedTarget?.pickerTitle?.takeIf { it.isNotBlank() }
        ?: SILO_TV_NAME
    // A different controller can start a title too. Only first load replaces
    // Play/Pause, so a later rebuffer leaves the transport available.
    val loading = playback != null && playback.isLoading && !playback.isPlaying && playback.duration <= 0.0
    val starting = !state.isReconnecting && (launch != null || loading)
    val connecting = launch != null && (state.isConnecting || !state.isConnected)
    val rooms = devices.activeRooms(playback?.sessionId).firstOrNull()?.takeIf { !state.isReconnecting && !starting }
    Row(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(CommonR.string.topBar_remote_title),
                onClick = onOpenRemote,
            )
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (inline) 10.dp else 12.dp),
    ) {
        MiniBarThumb(artwork, placement)

        Column(modifier = Modifier.weight(1f)) {
            val title = when {
                state.isReconnecting -> stringResource(CommonR.string.cast_reconnecting)
                launch != null -> launch.title?.takeIf { it.isNotBlank() }
                    ?: artwork.title?.takeIf { it.isNotBlank() }
                    ?: if (launch.isNextEpisode) {
                        stringResource(CommonR.string.cast_remote_nextEpisode)
                    } else {
                        stringResource(CommonR.string.common_loading)
                    }
                playback != null -> playback.title.takeUnless { it.isBlank() || (loading && it == "Loading") }
                    ?: artwork.title ?: stringResource(CommonR.string.common_loading)
                inline -> stringResourceWithNames(CommonR.string.cast_remote_connectedTo, targetName)
                else -> stringResource(CommonR.string.cast_miniBar_connected)
            }
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (!inline) {
                val subtitle = when {
                    state.isReconnecting -> CommonR.string.cast_miniBar_toTv
                    connecting -> CommonR.string.cast_remote_connectingTo
                    starting -> CommonR.string.cast_startingOn
                    playback != null -> CommonR.string.cast_playingOn
                    else -> CommonR.string.cast_miniBar_toTv
                }
                Text(
                    text = stringResourceWithNames(subtitle, rooms?.takeIf { playback != null }?.names() ?: targetName),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (starting) SiloAccent.Blue else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        if (rooms != null) {
            IconButton(onClick = { devices.openPicker(playback?.sessionId) }) {
                Icon(RoomsIcon, contentDescription = stringResource(CommonR.string.remote_devices_title))
            }
        }
        if (state.isReconnecting) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), color = SiloAccent.Blue, strokeWidth = 2.dp)
        }
        Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            when {
                state.isReconnecting -> IconButton(onClick = {
                    if (controller.state.value.isReconnecting) controller.disconnect()
                }) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(CommonR.string.cast_remote_disconnect),
                    )
                }
                starting -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = SiloAccent.Blue,
                        strokeWidth = 2.5.dp,
                        trackColor = SiloAccent.Blue.copy(alpha = 0.22f),
                    )
                    if (launch?.isSwitching == true) {
                        Icon(
                            Icons.Filled.SkipNext,
                            contentDescription = null,
                            tint = SiloAccent.Blue,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                playback != null -> {
                    // Send the action shown, even if another controller just changed playback.
                    val playing = state.isPlaying
                    IconButton(enabled = playback.channel?.canPause != false, onClick = { controller.setPlaying(!playing) }) {
                        Icon(
                            if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = stringResource(
                                if (playing) CommonR.string.player_controls_pause else CommonR.string.common_play,
                            ),
                        )
                    }
                }
                else -> Icon(
                    Icons.Outlined.SettingsRemote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MiniBarThumb(artwork: SiloCastArtwork, placement: MiniBarPlacement) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(placement.posterWidth)
            .aspectRatio(2f / 3f)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        if (!artwork.posterUrl.isNullOrBlank()) {
            ThumbhashImage(
                url = artwork.posterUrl,
                thumbhash = artwork.posterThumbhash,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (artwork.channel != null) {
            LiveTvChannelTile(artwork.channel, placement.posterWidth)
        } else {
            Icon(
                Icons.Outlined.Tv,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(if (placement == MiniBarPlacement.Inline) 14.dp else 18.dp),
            )
        }
    }
}

/** An explicit Play can precede the connection. Keep silent resume probes hidden. */
val SiloCastControllerState.showsMiniBar: Boolean
    get() = launch != null || hasActiveSession

/** The name a TV goes by before it reports its own; a product name, not translated. */
internal const val SILO_TV_NAME = "Silo TV"
