package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AspectRatio
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.TvOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import org.siloserver.silo.android.ui.components.GlassBackdrop
import org.siloserver.silo.android.ui.components.LocalGlassBackdrop
import org.siloserver.silo.android.ui.components.SiloGlassCapsule
import org.siloserver.silo.android.ui.components.TopBarGlassButton
import org.siloserver.silo.android.ui.components.TvRemoteIcon
import org.siloserver.silo.common.ui.components.RemoteLaunchIndicator
import org.siloserver.silo.android.ui.components.SiloMenuHeader
import org.siloserver.silo.android.ui.screens.player.formatDelayMs
import org.siloserver.silo.cast.SiloCastContextAction
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.RemoteControlBatteryOptimization
import org.siloserver.silo.android.cast.SiloCastArtwork
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.cast.SiloCastControllerState
import org.siloserver.silo.android.cast.SiloCastResourceReplaceText
import org.siloserver.silo.android.cast.SiloCastText
import org.siloserver.silo.android.cast.isFailure
import org.siloserver.silo.android.cast.resolve
import org.siloserver.silo.android.cast.tvErrorText
import org.siloserver.silo.android.ui.components.LeftToRight
import org.siloserver.silo.android.ui.components.SeekIntervalIcon
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.components.rememberVideoSeekIntervals
import org.siloserver.silo.android.ui.screens.detail.DetailPageSurface
import org.siloserver.silo.android.ui.screens.player.formatPlaybackSpeed
import org.siloserver.silo.android.ui.screens.player.mobileVideoGravityLabel
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.theme.SiloNavPillBorder
import org.siloserver.silo.android.ui.theme.SiloNavPillSurface
import org.siloserver.silo.android.ui.util.formatClockTime
import org.siloserver.silo.android.cast.span
import org.siloserver.silo.cast.SiloCastChannelState
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.activeRooms
import org.siloserver.silo.common.remote.names
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.settings.SeekIntervalPair

// Fixed dark palette: the remote renders over OLED black + blurred artwork
// regardless of the app theme, matching silo-apple's forced-dark remote.
private val RemoteOnSurface = Color(0xFFF2F2F5)
private val RemoteSecondary = Color(0xFFB9BAC3)
private val RemoteChipFill = Color(0x33FFFFFF)
private val RemoteSurfaceElevated = Color(0xFF23252E)

/**
 * Native "now-playing" remote for controlling Silo playback on a TV.
 * Mirrors silo-apple's `SiloControlRemoteView`: blurred-artwork backdrop,
 * poster, scrubber with optimistic clock, transport, volume, and
 * capability-gated secondary menus — with distinct connecting /
 * reconnecting / idle-connected / playing / error states.
 */
@Composable
fun SiloCastRemoteScreen(
    onBack: () -> Unit,
    controller: SiloCastController = koinInject(),
    devices: RemoteDevices = koinInject(),
) {
    val state by controller.state.collectAsState()
    val playback = state.playbackState
    val launch = state.launch
    val targetName = launch?.targetName?.takeIf { it.isNotBlank() }
        ?: state.targets.firstOrNull { it.deviceId == state.connectingDeviceId }?.pickerTitle
        ?: state.connectedTarget?.pickerTitle?.takeIf { it.isNotBlank() }
        ?: SILO_TV_NAME
    val transitioning = launch != null ||
        (playback != null && playback.isLoading && !playback.isPlaying && playback.duration <= 0)
    // A pending Next has a blank id until the TV supplies it. Never borrow
    // the outgoing episode's title or artwork during that gap.
    val artwork = rememberSiloCastArtwork(state)
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showTargetPicker by rememberSaveable { mutableStateOf(false) }
    var showBatteryPrompt by remember { mutableStateOf(false) }
    var batteryExempt by remember {
        mutableStateOf(RemoteControlBatteryOptimization.isExempt(context))
    }

    DisposableEffect(controller) {
        controller.setRemoteScreenVisible(true)
        onDispose { controller.setRemoteScreenVisible(false) }
    }

    // The TV ended the session (its viewer took control back): close, as
    // silo-apple's remote sheet does. AppNavigation shows the notice.
    val latestOnBack by rememberUpdatedState(onBack)
    LaunchedEffect(controller) {
        controller.endedByTv.collect { latestOnBack() }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryExempt = RemoteControlBatteryOptimization.isExempt(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.hasActiveSession, batteryExempt) {
        if (state.hasActiveSession &&
            !batteryExempt &&
            RemoteControlBatteryOptimization.shouldShowPrompt(context)
        ) {
            showBatteryPrompt = true
        }
    }

    val disconnect = {
        controller.disconnect()
        onBack()
    }
    val hasPlayback = launch != null || playback?.isIdle == false
    RemoteSurface(artwork, onBack) {
        RemoteTopBar(
            playback = playback?.takeUnless { transitioning || state.isReconnecting },
            // A channel can be stopped while it still opens.
            canStop = !state.isReconnecting && (state.channelId != null || !transitioning && playback?.isIdle == false),
            onMinimize = onBack,
            onChooseTv = { showTargetPicker = true },
            onStopPlayback = controller::stopPlayback,
            onSetVideoGravity = controller::setVideoGravity,
            onDisconnect = disconnect,
            showBatterySettings = !batteryExempt,
            onBatterySettings = { RemoteControlBatteryOptimization.openSettings(context) },
        ) {
            if (hasPlayback && !state.isReconnecting) {
                RemotePlaybackTarget(state, targetName, transitioning, devices)
            }
        }
        val playbackError = playback?.error?.takeIf { launch == null && it.isNotBlank() }
            ?.let { tvErrorText(it, state.connectedTarget?.isRoku == true) }
        val error = playbackError ?: state.error
        when {
            state.isReconnecting -> RemoteStatus(
                title = stringResource(CommonR.string.cast_reconnecting),
                detail = if (state.connectedTarget?.isRoku == true) {
                    stringResourceWithNames(CommonR.string.cast_picker_rokuMissing, targetName)
                } else {
                    targetName
                },
                busy = true,
                action = stringResource(CommonR.string.cast_remote_disconnect),
                onClick = disconnect,
            )
            hasPlayback -> RemoteNowPlaying(
                state = state,
                artwork = artwork,
                transitioning = transitioning,
                error = error,
                controller = controller,
                devices = devices,
            )
            playback != null -> RemoteStatus(
                title = stringResourceWithNames(CommonR.string.cast_remote_connectedTo, targetName),
                detail = stringResource(CommonR.string.cast_remote_idleHint),
                error = error,
                action = stringResource(CommonR.string.cast_remote_minimize),
                onClick = onBack,
            ) {
                // Another TV plays. The one connected here has nothing to show.
                val active = devices.activeRooms()
                if (active.isNotEmpty()) {
                    RoomsButton(
                        active.singleOrNull()?.let { stringResourceWithNames(CommonR.string.cast_playingOn, it.names()) }
                            ?: stringResource(CommonR.string.remote_devices_title),
                    ) { devices.openPicker(active.first().session) }
                }
            }
            else -> {
                val connecting = error == null && (state.isConnecting || state.connectedTarget != null)
                RemoteStatus(
                    title = if (connecting) {
                        stringResourceWithNames(CommonR.string.cast_remote_connectingTo, targetName)
                    } else {
                        stringResource(CommonR.string.cast_remote_notConnected)
                    },
                    error = error,
                    busy = connecting,
                    action = if (connecting) null else stringResource(CommonR.string.cast_remote_chooseTv),
                    onClick = { showTargetPicker = true },
                )
            }
        }
    }

    if (showTargetPicker) {
        SiloCastTargetPickerSheet(
            onDismiss = { showTargetPicker = false },
            controller = controller,
        )
    }

    SiloCastReplaceDialog(controller)

    if (showBatteryPrompt && !batteryExempt && state.isConnected && !showTargetPicker && state.pendingReplace == null && launch == null) {
        val dismissBatteryPrompt = {
            RemoteControlBatteryOptimization.markPromptShown(context)
            showBatteryPrompt = false
        }
        SiloConfirmDialog(
            title = stringResource(CommonR.string.remote_battery_title),
            body = stringResource(CommonR.string.remote_battery_message),
            confirmLabel = stringResource(CommonR.string.remote_battery_settings),
            dismissLabel = stringResource(CommonR.string.remote_battery_notNow),
            destructive = false,
            onConfirm = {
                dismissBatteryPrompt()
                RemoteControlBatteryOptimization.openSettings(context)
            },
            onDismiss = dismissBatteryPrompt,
        )
    }
}

/** The backdrop and poster, for the glass that floats over them. */
private val LocalRemoteGlass = staticCompositionLocalOf<HazeState?> { null }

/** A capsule of glass around [content], or a rounded panel when [cornerRadius] is set. */
@Composable
private fun RemoteGlass(modifier: Modifier = Modifier, cornerRadius: Dp? = null, content: @Composable () -> Unit) {
    Box(modifier) {
        SiloGlassCapsule(LocalRemoteGlass.current, Modifier.matchParentSize(), cornerRadius = cornerRadius)
        content()
    }
}

@Composable
private fun RemoteGlassButton(
    onClick: () -> Unit,
    onClickLabel: String? = null,
    content: @Composable RowScope.() -> Unit,
) {
    RemoteGlass(Modifier.minimumInteractiveComponentSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
                .heightIn(min = 40.dp)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            content = content,
        )
    }
}

/** Pull at the top of a scrollable pane or swipe toward the trailing edge to minimize. */
@Composable
private fun RemoteSurface(
    artwork: SiloCastArtwork,
    onMinimize: () -> Unit,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val glass = rememberHazeState()
        val menuGlass = rememberHazeState()
        val window = LocalView.current.rootView
        Box(
            Modifier
                .remoteDismissGestures(constraints.maxWidth, constraints.maxHeight, onMinimize)
                .hazeSource(menuGlass),
        ) {
            Box(Modifier.fillMaxSize().hazeSource(glass)) {
                DetailPageSurface(
                    backdropUrl = artwork.backdropUrl ?: artwork.posterUrl,
                    backdropThumbhash = if (artwork.backdropUrl != null) artwork.backdropThumbhash else artwork.posterThumbhash,
                    tint = SiloNavPillSurface,
                ) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
                }
            }
            // The remote has a window of its own, so its menus and sheets show it and not the page below.
            CompositionLocalProvider(
                LocalRemoteGlass provides glass,
                LocalGlassBackdrop provides remember(menuGlass, window) { GlassBackdrop(menuGlass, window) },
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    content()
                }
            }
        }
    }
}

/** Asks before the TV's title gives way to the one picked here. */
@Composable
internal fun SiloCastReplaceDialog(controller: SiloCastController) {
    val state by controller.state.collectAsState()
    val pending = state.pendingReplace ?: return
    val replaceText = SiloCastResourceReplaceText(LocalResources.current)
    SiloConfirmDialog(
        title = stringResource(CommonR.string.remote_replace_title),
        body = pending.message(replaceText),
        confirmLabel = pending.confirmLabel(replaceText),
        dismissLabel = stringResource(CommonR.string.common_cancel),
        destructive = false,
        onConfirm = controller::confirmReplace,
        onDismiss = controller::cancelReplace,
    )
}

@Composable
private fun RemoteTopBar(
    playback: SiloCastPlaybackState?,
    canStop: Boolean,
    onMinimize: () -> Unit,
    onChooseTv: () -> Unit,
    onStopPlayback: () -> Unit,
    onSetVideoGravity: (String) -> Unit,
    onDisconnect: () -> Unit,
    showBatterySettings: Boolean,
    onBatterySettings: () -> Unit,
    target: @Composable () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var aspectMenuExpanded by remember(playback?.contentId) { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TopBarGlassButton(LocalRemoteGlass.current, onMinimize) {
            Icon(
                Icons.Filled.KeyboardArrowDown,
                contentDescription = stringResource(CommonR.string.cast_remote_minimize),
                tint = RemoteOnSurface,
            )
        }
        Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) { target() }
        Box {
            TopBarGlassButton(LocalRemoteGlass.current, { menuExpanded = true }) {
                Icon(
                    Icons.Filled.MoreHoriz,
                    contentDescription = stringResource(CommonR.string.cast_remote_moreOptions),
                    tint = RemoteOnSurface,
                )
            }
            SiloDropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                SiloMenuItem(
                    label = stringResource(CommonR.string.cast_remote_chooseDifferentTv),
                    icon = Icons.Outlined.Tv,
                    onClick = {
                        menuExpanded = false
                        onChooseTv()
                    },
                )
                if (canStop) {
                    SiloMenuItem(
                        label = stringResource(CommonR.string.cast_remote_stopPlayback),
                        icon = Icons.Filled.Stop,
                        onClick = {
                            menuExpanded = false
                            onStopPlayback()
                        },
                    )
                }
                if (playback?.supportsVideoGravity == true) {
                    SiloMenuItem(
                        label = stringResource(CommonR.string.cast_remote_aspectRatio),
                        icon = Icons.Outlined.AspectRatio,
                        onClick = {
                            menuExpanded = false
                            aspectMenuExpanded = true
                        },
                    )
                }
                if (showBatterySettings) {
                    SiloMenuItem(
                        label = stringResource(CommonR.string.remote_battery_settings),
                        icon = Icons.Outlined.SettingsRemote,
                        onClick = {
                            menuExpanded = false
                            onBatterySettings()
                        },
                    )
                }
                SiloMenuItem(
                    label = stringResource(CommonR.string.cast_remote_disconnect),
                    icon = Icons.Outlined.TvOff,
                    destructive = true,
                    showDivider = true,
                    onClick = {
                        menuExpanded = false
                        onDisconnect()
                    },
                )
            }
            SiloDropdownMenu(
                expanded = aspectMenuExpanded && playback?.supportsVideoGravity == true,
                onDismissRequest = { aspectMenuExpanded = false },
            ) {
                Text(
                    stringResource(CommonR.string.cast_remote_aspectRatio),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                listOf("fit", "fill", "stretch")
                    .forEach { id ->
                        val label = stringResource(mobileVideoGravityLabel(id))
                        val selected = playback?.videoGravity == id ||
                            (id == "fill" && playback?.videoGravity in listOf("zoom", "crop"))
                        SiloMenuItem(
                            label = label,
                            checked = selected,
                            onClick = {
                                aspectMenuExpanded = false
                                onSetVideoGravity(id)
                            },
                        )
                    }
            }
        }
    }
}

@Composable
private fun RemoteStatus(
    title: String,
    detail: String? = null,
    error: SiloCastText? = null,
    busy: Boolean = false,
    action: String?,
    onClick: () -> Unit,
    rooms: @Composable () -> Unit = {},
) {
    Column(
        modifier = Modifier.widthIn(max = 440.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        if (busy) {
            CircularProgressIndicator(color = RemoteOnSurface, strokeWidth = 3.dp)
        } else {
            val failed = error?.isFailure == true
            Icon(
                if (failed) Icons.Outlined.TvOff else TvRemoteIcon,
                contentDescription = null,
                tint = if (failed) SiloAccent.Red else RemoteOnSurface,
                modifier = Modifier.size(52.dp),
            )
        }
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            color = RemoteOnSurface,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (!detail.isNullOrBlank()) {
            Text(detail, style = MaterialTheme.typography.bodyLarge, color = RemoteSecondary, textAlign = TextAlign.Center)
        }
        if (error != null) RemoteErrorBanner(error)
        rooms()
        if (action != null) {
            RemoteGlassButton(onClick) { RemoteButtonLabel(action) }
        }
    }
}

@Composable
private fun RemoteErrorBanner(error: SiloCastText) {
    val message = error.resolve().ifBlank { return }
    val color = if (error.isFailure) SiloAccent.Red else RemoteOnSurface
    Text(
        message,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            .background(color.copy(alpha = 0.10f), RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun RemotePlaybackTarget(
    state: SiloCastControllerState,
    targetName: String,
    transitioning: Boolean,
    devices: RemoteDevices,
) {
    val launch = state.launch
    val playing = state.isConnected && !state.isConnecting && !transitioning
    val session = state.playbackState?.sessionId.takeIf { playing }
    val rooms = if (session == null) null else devices.activeRooms(session).firstOrNull()
    val name = rooms?.names() ?: targetName
    val status = when {
        state.isConnecting || !state.isConnected -> stringResourceWithNames(CommonR.string.cast_remote_connectingTo, targetName)
        transitioning && (launch == null || launch.sawLoading) ->
            listOf(stringResource(CommonR.string.common_loading), targetName).joinToString(" · ")
        transitioning -> stringResourceWithNames(CommonR.string.cast_startingOn, targetName)
        else -> stringResourceWithNames(CommonR.string.cast_playingOn, name)
    }
    // Only shorten the visible text. Replace its semantics so TalkBack reads the
    // full status once, leaving the button action and the chip's live region intact.
    val compact = playing && LocalDensity.current.fontScale > 1.5f
    val label = if (compact) name else status
    val labelModifier = if (compact) Modifier.clearAndSetSemantics { contentDescription = status } else Modifier
    if (rooms == null) {
        RemoteStatusChip(label, transitioning, launch?.isSwitching == true, labelModifier)
    } else {
        RoomsButton(label, labelModifier) { devices.openPicker(session) }
    }
}

@Composable
private fun RemoteNowPlaying(
    state: SiloCastControllerState,
    artwork: SiloCastArtwork,
    transitioning: Boolean,
    error: SiloCastText?,
    controller: SiloCastController,
    devices: RemoteDevices,
) {
    val launch = state.launch
    val playback = state.playbackState
    val title = if (launch != null) {
        launch.title?.takeIf { it.isNotBlank() } ?: artwork.title
            ?: stringResource(if (launch.isNextEpisode) CommonR.string.cast_remote_nextEpisode else CommonR.string.common_loading)
    } else {
        playback?.title?.takeUnless { it.isBlank() || (transitioning && it == "Loading") }
            ?: artwork.title ?: stringResource(CommonR.string.common_loading)
    }
    val subtitle = playback?.subtitle?.takeIf { launch == null && it.isNotBlank() }
    BoxWithConstraints(
        modifier = Modifier.widthIn(max = 940.dp).fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        // Measure the actual window so changing a fold or split-screen divider
        // keeps one remote and the same transport session.
        val paneHeight = maxHeight
        val paneWidth = maxWidth
        val split = paneWidth >= 600.dp || (paneWidth >= 480.dp && paneWidth > paneHeight)
        val compact = maxHeight < 540.dp
        val gap = if (compact) 6.dp else 14.dp
        val active = playback?.takeUnless { transitioning }
        // Also while the TV changes channel, so the next press need not wait for it.
        val onChannel = state.channelId != null
        val store: LiveTvStore = koinInject()
        val lineup by store.available.collectAsState()
        val scope = rememberCoroutineScope()
        val steps = remember(scope, store, controller, devices) {
            RemoteChannelSteps(
                scope, store::channelBeside, controller::press, controller::stands,
                current = { controller.state.value.let { devices.tuningTo(it.playbackState?.sessionId) ?: it.channelId } },
                tune = { channel, press ->
                    if (!controller.tuneRooms(devices, channel)) controller.launchChannelOnConnectedTarget(channel, press)
                },
            )
        }
        val actions = active?.contextActions.orEmpty()
        val next = actions.firstOrNull { it.name == SiloCastContextAction.PlayNext }
        val controls: @Composable () -> Unit = {
            Column(
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                // Remove the old sliders and menus immediately on a launch.
                // This also cancels a queued scrub for a previous episode.
                val item = listOf(state.connectedTarget?.deviceId, playback?.contentId, playback?.sessionId, transitioning)
                key(item) { RemoteScrubber(active, state.connectedTarget?.deviceId, controller, onChannel) }
                // The channel buttons stay under the finger while one press leads to the next channel.
                key(if (onChannel) Unit else item) {
                    RemoteTransport(active, state.isPlaying, controller, steps.takeIf { onChannel && lineup && state.isConnected })
                    if (onChannel) RemoteGoLive(active, state.isPlaying, controller)
                }
                key(item) {
                    if (state.volumeMuteOnly) {
                        RemoteMuteToggle(active, controller)
                    } else {
                        RemoteVolumeRow(active, split, state.connectedTarget?.deviceId, controller)
                    }
                    if (active == null) {
                        Spacer(Modifier.height(60.dp))
                    } else {
                        RemoteSecondaryControls(active, state.supportsPlaybackSpeed, split, controller)
                    }
                }
                if (error != null) RemoteErrorBanner(error)
            }
        }
        val nowPlaying: @Composable () -> Unit = {
            RemoteArtworkColumn(gap, controls = if (split) null else controls, poster = {
                RemotePoster(
                    artwork, transitioning,
                    maxHeight = if (!split) 340.dp else if (artwork.wideForeground) 300.dp else 460.dp,
                )
                if (next == null) {
                    RemoteActions(active, controller, Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))
                }
            }) {
                RemoteHeading(title, subtitle)
                if (next != null) {
                    RemoteNextUp(
                        title = active?.nextEpisodeTitle,
                        play = next,
                        keep = actions.firstOrNull { it.name == SiloCastContextAction.KeepWatching },
                        onAction = controller::performAction,
                    )
                }
            }
        }
        if (split) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = if (paneWidth < 660.dp) 12.dp else 24.dp),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 20.dp else 36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(if (paneWidth < 660.dp) 0.64f else 0.9f)) { nowPlaying() }
                Box(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = gap),
                    contentAlignment = Alignment.Center,
                ) { controls() }
            }
        } else {
            Box(Modifier.widthIn(max = 508.dp).padding(horizontal = if (paneWidth < 360.dp) 12.dp else 24.dp)) {
                nowPlaying()
            }
        }
    }
}

/** Let the poster give up space to the prompt before the controls have to scroll. */
@Composable
private fun RemoteArtworkColumn(
    gap: Dp,
    controls: (@Composable () -> Unit)?,
    poster: @Composable BoxScope.() -> Unit,
    content: @Composable () -> Unit,
) {
    Layout(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = gap),
        content = {
            Box(contentAlignment = Alignment.Center, content = poster)
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(gap)) {
                content()
            }
            if (controls != null) Box { controls() }
        },
    ) { children, constraints ->
        // With a scrollable parent, minHeight is the viewport and maxHeight is unbounded.
        val loose = constraints.copy(minHeight = 0)
        val spacing = gap.roundToPx()
        val details = children[1].measure(loose)
        val transport = children.getOrNull(2)?.measure(loose)
        val fixed = details.height + spacing + (transport?.let { it.height + spacing } ?: 0)
        val space = maxOf(constraints.minHeight - fixed, 88.dp.roundToPx())
        val art = children[0].measure(loose.copy(minWidth = 0, maxHeight = space))
        val top = (space - art.height) / 2
        layout(constraints.maxWidth, space + fixed) {
            art.placeRelative((constraints.maxWidth - art.width) / 2, top)
            details.placeRelative(0, top + art.height + spacing)
            transport?.placeRelative(0, space + details.height + spacing * 2)
        }
    }
}

@Composable
private fun RemoteHeading(title: String, subtitle: String?) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = RemoteOnSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = RemoteSecondary,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RemoteStatusChip(status: String, transitioning: Boolean, switching: Boolean, labelModifier: Modifier) {
    val color = if (transitioning) RemoteOnSurface else RemoteSecondary
    val fill = if (transitioning) SiloAccent.Blue.copy(alpha = 0.18f) else RemoteOnSurface.copy(alpha = 0.10f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .padding(vertical = 4.dp)
            .background(fill, CircleShape)
            .then(if (transitioning) Modifier.border(1.dp, SiloAccent.Blue.copy(alpha = 0.4f), CircleShape) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    ) {
        Icon(
            if (switching) Icons.Filled.SkipNext else TvRemoteIcon,
            contentDescription = null,
            tint = if (transitioning) SiloAccent.Blue else color,
            modifier = Modifier.size(16.dp),
        )
        Text(
            status,
            modifier = labelModifier,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Says where playback is, and opens the rooms picker to change that. Mirrors silo-apple's `SiloRemoteRoomsButton`. */
@Composable
private fun RoomsButton(label: String, labelModifier: Modifier = Modifier, onClick: () -> Unit) {
    RemoteGlassButton(onClick, onClickLabel = stringResource(CommonR.string.remote_devices_chooseHint)) {
        Icon(RoomsIcon, contentDescription = null, tint = RemoteOnSurface, modifier = Modifier.size(20.dp))
        RemoteButtonLabel(label, Modifier.weight(1f, fill = false).then(labelModifier))
        Icon(
            Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            tint = RemoteOnSurface.copy(alpha = 0.6f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun RemoteButtonLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = RemoteOnSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun RemotePoster(artwork: SiloCastArtwork, transitioning: Boolean, maxHeight: Dp) {
    val shape = RoundedCornerShape(16.dp)
    val glass = LocalRemoteGlass.current
    val wide = artwork.wideForeground
    val url = if (wide) artwork.backdropUrl else artwork.posterUrl
    val reduce = rememberReduceMotion()
    val scale by animateFloatAsState(
        if (transitioning && !reduce) .97f else 1f,
        animationSpec = tween(if (reduce) 0 else 200),
        label = "remotePoster",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(max = maxHeight)
            .aspectRatio(if (wide) 16f / 9f else 2f / 3f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .shadow(elevation = 18.dp, shape = shape)
            .then(if (glass == null) Modifier else Modifier.hazeSource(glass, zIndex = 1f))
            .clip(shape)
            .background(Brush.radialGradient(listOf(Color(0xFF1C385D), RemoteSurfaceElevated)))
            .border(1.dp, SiloNavPillBorder, shape),
    ) {
        if (url != null) {
            ThumbhashImage(
                url = url,
                thumbhash = if (wide) artwork.backdropThumbhash else artwork.posterThumbhash,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        val overlay by animateFloatAsState(
            if (transitioning) 1f else 0f,
            animationSpec = tween(if (reduce) 0 else 180),
            label = "remoteArtworkOverlay",
        )
        if (overlay > 0f) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { alpha = overlay },
                contentAlignment = Alignment.Center,
            ) {
                if (url != null) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .32f)))
                RemoteLaunchIndicator(Modifier.size(98.dp), SiloAccent.Blue, reduce)
                Icon(Icons.Outlined.SettingsRemote, null, tint = RemoteOnSurface, modifier = Modifier.size(38.dp))
            }
        }
        if (url == null && artwork.channel != null) {
            LiveTvChannelTile(artwork.channel, 96.dp, Modifier.alpha(1f - overlay))
        } else if (url == null && overlay < 1f) {
            Icon(Icons.Outlined.Tv, null, tint = RemoteSecondary.copy(alpha = 1f - overlay), modifier = Modifier.size(38.dp))
        }
    }
}

@Composable
private fun RemoteScrubber(playback: SiloCastPlaybackState?, deviceId: String?, controller: SiloCastController, onChannel: Boolean) {
    val interactions = remember { MutableInteractionSource() }
    val dragging by interactions.collectIsDraggedAsState()
    // A channel's line runs from the oldest moment it keeps to live, and both move on.
    val channel = playback?.channel
    val span = channel?.span
    val from = span?.start ?: 0.0
    val duration = if (onChannel) span?.endInclusive ?: 0.0 else playback?.duration?.coerceAtLeast(0.0) ?: 0.0
    var preview by remember { mutableStateOf<Float?>(null) }
    // Read the clock here so a tick only redraws the timeline. Paused skips
    // still change the optimistic time without a new TV state.
    var time by remember { mutableDoubleStateOf(controller.displayTime()) }
    LaunchedEffect(controller, playback != null) {
        if (playback == null) return@LaunchedEffect
        while (isActive) {
            time = controller.displayTime()
            delay(250)
        }
    }
    fun commit() {
        val value = preview ?: return
        preview = null
        val current = controller.state.value
        if (playback != null && current.launch == null && current.isConnected &&
            current.connectedTarget?.deviceId == deviceId &&
            current.playbackState?.contentId == playback.contentId &&
            current.playbackState?.sessionId == playback.sessionId
        ) {
            time = value.toDouble()
            controller.seek(time)
        }
    }
    // An interrupted drag can lose its finish callback. Clear the preview
    // before seeking so release and the quiet period can only commit once.
    LaunchedEffect(preview, dragging) {
        if (!dragging && preview != null) {
            delay(250)
            commit()
        }
    }
    val live = (preview?.toDouble() ?: time).coerceIn(from, duration.coerceAtLeast(from))
    val behind = (duration - live).takeIf { span != null && channel.isBehind(live) }
    val position = stringResource(CommonR.string.player_progress_position)
    val elapsed = formatClockTime(live)
    val total = formatClockTime(duration)
    val positionState = when {
        !onChannel -> stringResource(CommonR.string.player_progress_positionState, elapsed, total)
        behind != null -> stringResource(CommonR.string.tv_live_atPosition, formatClockTime(behind))
        span == null -> ""
        else -> stringResource(CommonR.string.tv_player_live)
    }
    val timestamp = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace)
    LeftToRight {
        Column(Modifier.fillMaxWidth()) {
            if (playback == null) {
                Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.fillMaxWidth().height(4.dp).background(RemoteChipFill, CircleShape))
                }
            } else {
                RemoteSlider(
                    // A channel's line moves under the finger, so its slider only knows how far along it is. One that
                    // can't be rewound is always at live.
                    value = when {
                        !onChannel -> live.toFloat()
                        duration > from -> ((live - from) / (duration - from)).toFloat()
                        else -> 1f
                    },
                    interactions = interactions,
                    onValueChange = { preview = if (onChannel) (from + it * (duration - from)).toFloat() else it },
                    onValueChangeFinished = { commit() },
                    valueRange = if (onChannel) 0f..1f else 0f..duration.coerceAtLeast(1.0).toFloat(),
                    enabled = duration > from,
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = position
                        stateDescription = positionState
                    },
                )
            }
            Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    when {
                        onChannel -> behind?.let { "-" + formatClockTime(it) }.orEmpty()
                        playback == null -> "--:--"
                        else -> elapsed
                    },
                    style = timestamp, color = RemoteSecondary,
                )
                Text(
                    when {
                        onChannel -> stringResource(CommonR.string.tv_player_live)
                        playback == null -> "--:--"
                        duration > 0.0 -> "-" + formatClockTime(duration - live)
                        else -> total
                    },
                    style = timestamp,
                    color = RemoteSecondary,
                )
            }
        }
    }
}

/** Worth a way back to live, by the same measure as on the TV. Without a live position, nothing says it is there. */
private fun SiloCastChannelState.isBehind(position: Double): Boolean {
    val live = livePosition ?: return true
    return live - position > if (kind == SiloCastChannelState.Live) LiveSpan.AT_LIVE else LiveSpan.SCHEDULED_LAG
}

/** Takes its place also while the channel is at live, so nothing moves when it comes and goes. */
@Composable
private fun RemoteGoLive(playback: SiloCastPlaybackState?, isPlaying: Boolean, controller: SiloCastController) {
    val channel = playback?.channel
    val behind by produceState(false, playback, isPlaying) {
        while (true) {
            value = channel != null && !playback.isLoading && playback.error == null &&
                (!isPlaying || channel.isBehind(controller.displayTime()))
            delay(500)
        }
    }
    Box(Modifier.alpha(if (behind) 1f else 0f).then(if (behind) Modifier else Modifier.clearAndSetSemantics {})) {
        RemoteGlassButton(onClick = { if (behind) controller.goLive() }) {
            RemoteButtonLabel(stringResource(CommonR.string.tv_player_goLive))
        }
    }
}

@Composable
private fun RemoteChannelButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(icon, contentDescription = label, tint = RemoteOnSurface, modifier = Modifier.size(32.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteNextUp(
    title: String?,
    play: SiloCastContextAction,
    keep: SiloCastContextAction?,
    onAction: (SiloCastContextAction) -> Unit,
) {
    RemoteGlass(cornerRadius = 20.dp) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            val seconds = play.remainingSeconds?.takeIf { it > 0 }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (seconds != null) {
                    Icon(Icons.Outlined.Timer, null, tint = RemoteSecondary, modifier = Modifier.size(16.dp))
                }
                Text(
                    text = if (seconds == null) {
                        stringResource(CommonR.string.upNext_heading)
                    } else {
                        stringResource(CommonR.string.watchParty_next_countdown, LocaleFormat.integer(seconds))
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = RemoteSecondary,
                )
            }
            if (!title.isNullOrBlank()) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = RemoteOnSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RemoteNextUpButton(Modifier.weight(1f), stringResource(CommonR.string.watchParty_next_playNow), play, onAction)
                if (keep != null) {
                    RemoteNextUpButton(Modifier.weight(1f), stringResource(CommonR.string.upNext_keepWatching), keep, onAction)
                }
            }
        }
    }
}

@Composable
private fun RemoteNextUpButton(
    modifier: Modifier,
    label: String,
    action: SiloCastContextAction,
    onAction: (SiloCastContextAction) -> Unit,
) {
    val primary = action.name == SiloCastContextAction.PlayNext
    Surface(
        onClick = { onAction(action) },
        shape = CircleShape,
        color = if (primary) RemoteOnSurface else RemoteChipFill,
        contentColor = if (primary) Color.Black else RemoteOnSurface,
        modifier = modifier.heightIn(min = 48.dp).semantics { role = Role.Button },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (primary) Icon(Icons.Filled.PlayArrow, null, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun RemoteActions(playback: SiloCastPlaybackState?, controller: SiloCastController, modifier: Modifier) {
    val actions = playback?.contextActions.orEmpty()
    val duration = if (rememberReduceMotion()) 0 else 140
    AnimatedVisibility(
        visible = actions.isNotEmpty(),
        modifier = modifier,
        enter = fadeIn(tween(duration)),
        exit = fadeOut(tween(duration)),
    ) {
        val shown = remember { mutableStateOf(actions) }
        if (actions.isNotEmpty()) androidx.compose.runtime.SideEffect { shown.value = actions }
        RemoteActionButtons(shown.value, controller)
    }
}

@Composable
private fun RemoteActionButtons(actions: List<SiloCastContextAction>, controller: SiloCastController) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (action in actions) {
            val label = when (action.name) {
                SiloCastContextAction.SkipIntro -> CommonR.string.introSkip_pill_skip
                SiloCastContextAction.SkipRecap -> CommonR.string.marker_skipRecap
                SiloCastContextAction.SkipCredits -> CommonR.string.marker_skipCredits
                SiloCastContextAction.KeepWatching -> CommonR.string.upNext_keepWatching
                else -> continue
            }
            RemoteGlassButton({ controller.performAction(action) }) {
                RemoteButtonLabel(stringResource(label))
                action.remainingSeconds?.takeIf { it >= 0 }?.let { RemoteButtonLabel(formatClockTime(it.toDouble())) }
            }
        }
    }
}

@Composable
private fun RemoteTransport(
    playback: SiloCastPlaybackState?,
    isPlaying: Boolean,
    controller: SiloCastController,
    /** Changes channel; null where the TV is not on one, or this profile has none to step through. */
    steps: RemoteChannelSteps<*>?,
) {
    val channel = playback?.channel
    val canSeek = playback != null && (channel == null || channel.span != null)
    val canPause = playback != null && channel?.canPause != false
    val intervals = rememberVideoSeekIntervals(SeekIntervalPair(10, 30))
    val seekTint = if (!canSeek) RemoteOnSurface.copy(alpha = 0.32f) else RemoteOnSurface
    val loading = playback == null || playback.isLoading || playback.isBuffering
    val action = stringResource(if (isPlaying) CommonR.string.player_controls_pause else CommonR.string.common_play)
    val loadingLabel = stringResource(CommonR.string.common_loading)
    LeftToRight {
        BoxWithConstraints(Modifier.widthIn(max = 370.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val hasNext = playback?.hasNextEpisode == true
            val nextPrompt = playback?.contextActions?.any { it.name == SiloCastContextAction.PlayNext } == true
            val balanceNext = hasNext && maxWidth >= 260.dp
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.widthIn(max = if (hasNext || steps != null) 370.dp else 240.dp).fillMaxWidth(),
            ) {
                if (balanceNext) Spacer(Modifier.size(48.dp))
                if (steps != null) {
                    RemoteChannelButton(Icons.Filled.KeyboardArrowDown, stringResource(CommonR.string.tv_player_channelDown)) { steps.step(-1) }
                }
                IconButton(
                    enabled = canSeek,
                    onClick = {
                        controller.seek((controller.displayTime() - intervals.backSeconds).coerceAtLeast(channel?.span?.start ?: 0.0))
                    },
                ) {
                    SeekIntervalIcon(
                        forward = false,
                        seconds = intervals.backSeconds,
                        contentDescription = pluralStringResource(
                            CommonR.plurals.player_skip_back, intervals.backSeconds, intervals.backSeconds,
                        ),
                        tint = seekTint,
                        modifier = Modifier.size(34.dp),
                    )
                }

                Surface(
                    onClick = { controller.setPlaying(!isPlaying) },
                    enabled = canPause,
                    shape = CircleShape,
                    color = if (!canPause) RemoteChipFill else RemoteOnSurface,
                    modifier = Modifier.size(68.dp).semantics {
                        contentDescription = if (playback == null) loadingLabel else action
                        if (loading && playback != null) stateDescription = loadingLabel
                        role = Role.Button
                    },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (loading && playback != null) {
                            RemoteLaunchIndicator(Modifier.size(38.dp), Color.Black)
                        } else if (playback == null) {
                            Icon(Icons.Filled.PlayArrow, null, tint = seekTint, modifier = Modifier.size(36.dp))
                        } else {
                            Icon(
                                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(36.dp),
                            )
                        }
                    }
                }

                IconButton(
                    enabled = canSeek,
                    onClick = {
                        val requested = controller.displayTime() + intervals.forwardSeconds
                        val duration = channel?.span?.endInclusive ?: playback?.duration ?: 0.0
                        controller.seek(if (duration > 0) minOf(requested, duration) else requested)
                    },
                ) {
                    SeekIntervalIcon(
                        forward = true,
                        seconds = intervals.forwardSeconds,
                        contentDescription = pluralStringResource(
                            CommonR.plurals.player_skip_forward, intervals.forwardSeconds, intervals.forwardSeconds,
                        ),
                        tint = seekTint,
                        modifier = Modifier.size(34.dp),
                    )
                }
                if (steps != null) {
                    RemoteChannelButton(Icons.Filled.KeyboardArrowUp, stringResource(CommonR.string.tv_player_channelUp)) { steps.step(1) }
                }
                if (hasNext && nextPrompt) {
                    Spacer(Modifier.size(48.dp))
                } else if (hasNext) {
                    IconButton(onClick = controller::playNext) {
                        Icon(
                            Icons.Filled.SkipNext,
                            contentDescription = playback.nextEpisodeTitle?.takeIf { it.isNotBlank() }?.let {
                                stringResourceWithNames(CommonR.string.cast_remote_nextNamed, it)
                            } ?: stringResource(CommonR.string.cast_remote_nextEpisode),
                            tint = RemoteOnSurface,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun RemoteVolumeRow(
    playback: SiloCastPlaybackState?,
    split: Boolean,
    deviceId: String?,
    controller: SiloCastController,
) {
    val muted = playback?.isMuted == true
    var preview by remember(playback?.sessionId, playback?.contentId) { mutableStateOf<Float?>(null) }
    val shown = preview ?: if (muted || playback == null) 0f else playback.volume.toFloat().coerceIn(0f, 1f)
    val volumeLabel = stringResource(CommonR.string.player_controls_volume)
    val interactions = remember { MutableInteractionSource() }
    val dragging by interactions.collectIsDraggedAsState()
    var lastSent by remember { mutableStateOf<Float?>(null) }
    fun flush() {
        val value = preview ?: return
        if (value == lastSent) return
        val current = controller.state.value
        if (playback != null && current.isConnected && current.launch == null &&
            current.connectedTarget?.deviceId == deviceId &&
            current.playbackState?.sessionId == playback.sessionId &&
            current.playbackState?.contentId == playback.contentId
        ) {
            controller.setVolume(value.toDouble())
            lastSent = value
        }
    }
    fun clearPreview() {
        preview = null
        lastSent = null
    }
    LaunchedEffect(dragging, preview != null) {
        if (!dragging && preview != null) {
            // A cancelled drag skips onValueChangeFinished. One frame lets
            // ordinary taps and releases finish before dropping their preview.
            androidx.compose.runtime.withFrameNanos { }
            if (!dragging && preview != null) clearPreview()
        }
    }
    LaunchedEffect(preview != null) {
        while (preview != null) {
            flush()
            delay(90)
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .widthIn(max = if (split) 440.dp else 320.dp)
            .fillMaxWidth()
            .alpha(if (playback == null) 0.35f else 1f),
    ) {
        IconButton(enabled = playback != null, onClick = {
            clearPreview()
            controller.setMuted(!muted)
        }) {
            Icon(
                if (shown <= 0.001f) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeDown,
                contentDescription = stringResource(
                    if (muted) CommonR.string.cast_remote_unmute else CommonR.string.cast_remote_mute,
                ),
                tint = RemoteOnSurface,
            )
        }
        RemoteSlider(
            value = shown,
            interactions = interactions,
            enabled = playback != null,
            onValueChange = { preview = it },
            onValueChangeFinished = {
                flush()
                clearPreview()
            },
            modifier = Modifier.weight(1f).semantics { contentDescription = volumeLabel },
        )
        Icon(
            Icons.AutoMirrored.Filled.VolumeUp,
            contentDescription = null,
            tint = RemoteSecondary,
            modifier = Modifier.padding(horizontal = 12.dp).size(22.dp),
        )
    }
}

@Composable
internal fun RemoteMuteToggle(playback: SiloCastPlaybackState?, controller: SiloCastController) {
    val muted = playback?.isMuted == true
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(RemoteOnSurface.copy(alpha = 0.10f))
            .clickable(enabled = playback != null, role = Role.Button) { controller.setMuted(!muted) }
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        Icon(
            if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
            contentDescription = null,
            tint = RemoteOnSurface,
            modifier = Modifier.size(18.dp),
        )
        RemoteButtonLabel(stringResource(if (muted) CommonR.string.cast_remote_unmute else CommonR.string.cast_remote_mute))
    }
}

/** iOS's slider: a thin track from edge to edge under a white capsule. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteSlider(
    value: Float,
    interactions: MutableInteractionSource,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
) {
    val state = remember(valueRange) { SliderState(trackRange = valueRange) }
    state.value = value
    Slider(
        state = state,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        interactionSource = interactions,
        enabled = enabled,
        thumb = {
            Box(Modifier.size(SliderThumbWidth, 22.dp).shadow(3.dp, CircleShape).background(RemoteOnSurface, CircleShape))
        },
        track = {
            val played = ((it.value - valueRange.start) / (valueRange.endInclusive - valueRange.start)).coerceIn(0f, 1f)
            Canvas(Modifier.fillMaxWidth().height(5.dp)) {
                // Material ends the track at the middle of the thumb.
                val overhang = SliderThumbWidth.toPx() / 2
                val radius = CornerRadius(size.height / 2)
                val start = Offset(-overhang, 0f)
                drawRoundRect(RemoteChipFill, start, size.copy(width = size.width + overhang * 2), radius)
                drawRoundRect(RemoteOnSurface, start, size.copy(width = size.width * played + overhang), radius)
            }
        },
        modifier = modifier.height(48.dp),
    )
}

private val SliderThumbWidth = 34.dp

// --- Secondary controls: horizontal row of icon-caption chips, each opening
// --- a dropdown menu (Apple's Menu equivalents).

private data class MenuEntry(
    val label: String,
    val selected: Boolean,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteSecondaryControls(
    playback: SiloCastPlaybackState,
    showSpeed: Boolean,
    split: Boolean,
    controller: SiloCastController,
) {
    if (playback.qualityOptions.isEmpty() && playback.audioTracks.isEmpty() &&
        playback.subtitleTracks.isEmpty() && !showSpeed
    ) return
    // Keep an open menu stable across position and volume updates.
    val quality = remember(controller, playback.qualityOptions, playback.activeQualityId) {
        playback.qualityOptions.map { option ->
            MenuEntry(option.label, playback.activeQualityId == option.id) { controller.selectQuality(option.id) }
        }
    }
    val audio = remember(controller, playback.audioTracks, playback.selectedAudioTrackId) {
        playback.audioTracks.map { track ->
            MenuEntry(track.title, playback.selectedAudioTrackId == track.trackId) { controller.selectAudioTrack(track.trackId) }
        }
    }
    val off = stringResource(CommonR.string.cast_subtitles_off)
    val subtitles = remember(controller, playback.subtitleTracks, playback.selectedSubtitleTrackId, off) {
        subtitleMenuEntries(playback, controller, off)
    }
    val menus: @Composable () -> Unit = {
        FlowRow(
            maxItemsInEachRow = if (LocalDensity.current.fontScale > 1.25f) 2 else 4,
            modifier = Modifier.fillMaxWidth().padding(4.dp),
        ) {
            if (playback.qualityOptions.isNotEmpty()) {
                RemoteChipMenu(
                    icon = Icons.Outlined.Tune,
                    caption = stringResource(CommonR.string.cast_remote_quality),
                    enabled = !playback.isQualitySwitching,
                    entries = quality,
                    modifier = Modifier.weight(1f),
                )
            }

            if (playback.audioTracks.isNotEmpty()) {
                RemoteChipMenu(
                    icon = Icons.Outlined.GraphicEq,
                    caption = stringResource(CommonR.string.cast_remote_audio),
                    entries = audio,
                    modifier = Modifier.weight(1f),
                )
            }

            if (playback.subtitleTracks.isNotEmpty()) {
                RemoteChipMenu(
                    icon = Icons.Outlined.ClosedCaption,
                    caption = stringResource(CommonR.string.cast_subtitles_title),
                    entries = subtitles,
                    modifier = Modifier.weight(1f),
                ) {
                    if (playback.selectedSubtitleTrackId != null) {
                        SubtitleAdjustments(playback, controller)
                    }
                }
            }

            // The receiver or the current title can require normal speed.
            if (showSpeed) {
                RemoteChipMenu(
                    icon = Icons.Outlined.Speed,
                    caption = stringResource(CommonR.string.player_settings_speed),
                    entries = listOf(0.75, 1.0, 1.25, 1.5, 2.0).map { speed ->
                        MenuEntry(
                            label = "${formatPlaybackSpeed(speed)}×",
                            selected = kotlin.math.abs(playback.playbackSpeed - speed) < 0.01,
                            onClick = { controller.setPlaybackSpeed(speed) },
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
    // Beside the poster the menus sit on a panel of glass, as in silo-apple.
    if (split) RemoteGlass(cornerRadius = 20.dp, content = menus) else menus()
}

private fun subtitleMenuEntries(
    playback: SiloCastPlaybackState,
    controller: SiloCastController,
    offLabel: String,
): List<MenuEntry> = buildList {
    add(
        MenuEntry(
            label = offLabel,
            selected = playback.selectedSubtitleTrackId == null,
            onClick = { controller.selectSubtitleTrack(null) },
        ),
    )
    playback.subtitleTracks.forEach { track ->
        add(
            MenuEntry(
                label = track.title,
                selected = playback.selectedSubtitleTrackId == track.trackId,
                onClick = { controller.selectSubtitleTrack(track.trackId) },
            ),
        )
    }
}

@Composable
private fun RemoteChipMenu(
    icon: ImageVector,
    caption: String,
    entries: List<MenuEntry>,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    extra: @Composable () -> Unit = {},
) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    Box(modifier = modifier) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .semantics {
                    entries.firstOrNull { it.selected }?.let { stateDescription = it.label }
                }
                .clickable(enabled = enabled, role = Role.Button) { expanded = true }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (enabled) RemoteOnSurface.copy(alpha = 0.9f) else RemoteSecondary.copy(alpha = 0.5f),
                modifier = Modifier.size(22.dp),
            )
            Text(
                caption,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = if (enabled) RemoteOnSurface.copy(alpha = 0.9f) else RemoteSecondary.copy(alpha = 0.5f),
            )
        }
        SiloDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            extra()
            entries.forEach { entry ->
                SiloMenuItem(
                    label = entry.label,
                    checked = entry.selected,
                    onClick = {
                        expanded = false
                        entry.onClick()
                    },
                )
            }
        }
    }
}

@Composable
private fun SubtitleAdjustments(playback: SiloCastPlaybackState, controller: SiloCastController) {
    if (playback.supportsSubtitleDelay == true) {
        val delay = playback.subtitleSyncMs ?: 0
        var requested by remember(delay) { mutableStateOf(delay) }
        val label = stringResource(CommonR.string.player_settings_subtitleDelay)
        SiloMenuHeader(label)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val decrease = stringResource(CommonR.string.player_menu_decrease, label)
            val increase = stringResource(CommonR.string.player_menu_increase, label)
            TextButton(
                onClick = {
                    requested = (requested - 50).coerceAtLeast(-10000)
                    controller.setSubtitleSyncMs(requested)
                },
                modifier = Modifier.semantics { contentDescription = decrease },
            ) { Text("−") }
            TextButton(onClick = {
                requested = 0
                controller.setSubtitleSyncMs(0)
            }) { Text(formatDelayMs(requested)) }
            TextButton(
                onClick = {
                    requested = (requested + 50).coerceAtMost(10000)
                    controller.setSubtitleSyncMs(requested)
                },
                modifier = Modifier.semantics { contentDescription = increase },
            ) { Text("+") }
        }
    }
    if (playback.supportsSubtitlePosition == true) {
        SiloMenuHeader(stringResource(CommonR.string.player_subtitles_style_position))
        for ((value, label) in listOf(
            "bottom" to CommonR.string.player_subtitles_position_bottom,
            "lower-third" to CommonR.string.player_subtitles_position_lowerThird,
            "top" to CommonR.string.player_subtitles_position_top,
        )) {
            SiloMenuItem(
                label = stringResource(label),
                checked = playback.subtitlePosition == value,
                onClick = { controller.setSubtitlePosition(value) },
            )
        }
    }
    if (playback.supportsSubtitleDelay == true || playback.supportsSubtitlePosition == true) {
        SiloMenuHeader(stringResource(CommonR.string.cast_subtitles_title))
    }
}
