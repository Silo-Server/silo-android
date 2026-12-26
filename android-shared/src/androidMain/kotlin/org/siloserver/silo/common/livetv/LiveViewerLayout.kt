package org.siloserver.silo.common.livetv

import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.common.pip.SiloPictureInPicturePlaybackState
import org.siloserver.silo.common.pip.SiloPictureInPictureSurface
import org.siloserver.silo.common.player.DisplayModeSwitchGuard
import org.siloserver.silo.common.player.rememberPlayerSpinnerVisible
import org.siloserver.silo.livetv.ChannelPhase
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

// Keep the sheet physically on the right in all locales. The picture and subtitles share the space left over.
internal fun channelSheetWidth(width: Dp): Dp = (width * .46f).coerceAtLeast(276.dp).coerceAtMost(width * .85f)

// The scheduled players draw their own captions inside the shared channel surface.
val LocalLiveControlsReachPx = compositionLocalOf { 0 }
enum class ChannelCaptionPane { Standard, Inline, BesideChannels }
val LocalChannelCaptionPane = compositionLocalOf { ChannelCaptionPane.Standard }

private val TvPreviewTop = 68.dp
private val TvPreviewWidth = 164.dp
private val TvPreviewHeight = 92.dp
private val TvPreviewInset = 35.dp
private val TvCloseSpace = 54.dp

private val ControlsShade = Brush.verticalGradient(0f to Color.Transparent, .34f to Color(0xD6000000), 1f to Color(0xF5000000))

/** The row of buttons under the list on a phone held upright. */
private val InlineButtonsHeight = 64.dp

/** How long a notice stays over a channel that plays. */
private const val NOTICE_SHOWN_MS = 10_000

private fun accessibleTimeout(accessibility: AccessibilityManager, ms: Int): Long =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) ms.toLong()
    else accessibility.getRecommendedTimeoutMillis(ms, AccessibilityManager.FLAG_CONTENT_TEXT).toLong()

@Composable
private fun BusySpinner(size: Dp) {
    AndroidView(
        factory = { context ->
            android.widget.ProgressBar(context).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        },
        modifier = Modifier.size(size),
    )
}

@Composable
private fun TuningIndicator(modifier: Modifier = Modifier, compact: Boolean = false, announced: Boolean = true) {
    val label = stringResource(R.string.tv_player_tuning)
    Row(
        modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xDC101116))
            .padding(horizontal = if (compact) 7.dp else 14.dp, vertical = 9.dp)
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                if (compact && announced) contentDescription = label
            },
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        BusySpinner(if (compact) 18.dp else 25.dp)
        if (!compact) LiveText(label, size = 16)
    }
}

/** What the panel over the picture says. */
internal data class ChannelMessage(
    @StringRes val title: Int,
    @StringRes val detail: Int? = null,
    val offerRetry: Boolean = false,
    /** The channel is being brought back without the viewer. */
    val busy: Boolean = false,
)

private val Reconnecting = ChannelMessage(R.string.tv_live_reconnecting, busy = true)

internal fun liveMessage(state: LiveSessionState): ChannelMessage? = when (state) {
    is LiveSessionState.Recovering -> if (state.notAnswering) {
        ChannelMessage(R.string.tv_live_refused_unavailable_title, R.string.tv_live_refused_unavailable_body, busy = true)
    } else Reconnecting
    is LiveSessionState.Stopped -> stopMessage(state.why)
    else -> null
}

internal fun stopMessage(why: LiveStop): ChannelMessage {
    fun retry(@StringRes title: Int, @StringRes detail: Int) = ChannelMessage(title, detail, offerRetry = true)
    fun noStream(@StringRes detail: Int) = retry(R.string.tv_live_refused_limit_title, detail)
    fun ended(@StringRes detail: Int) = retry(R.string.tv_live_ended_title, detail)
    return when (why) {
        LiveStop.NoStreamSource -> noStream(R.string.tv_live_refused_limit_source)
        LiveStop.NoStreamServer -> noStream(R.string.tv_live_refused_limit_server)
        LiveStop.NoStreamAccount -> noStream(R.string.tv_live_refused_limit_account)
        LiveStop.NoStream -> noStream(R.string.tv_live_refused_limit_unknown)
        LiveStop.ConversionLimit -> noStream(R.string.tv_live_refused_limit_conversion_limit)
        // No stream would free it, so it is not one more "No stream is free".
        LiveStop.ConversionOff ->
            ChannelMessage(R.string.tv_live_refused_unsupported_title, R.string.tv_live_refused_limit_conversion_off)
        LiveStop.Unsupported ->
            ChannelMessage(R.string.tv_live_refused_unsupported_title, R.string.tv_live_refused_unsupported_body)
        LiveStop.SourceRefused -> ChannelMessage(R.string.tv_live_refused_error_title, R.string.error_tv_source_refused)
        LiveStop.RepeatingClip -> retry(R.string.tv_live_refused_repeatingClip_title, R.string.tv_live_ended_repeatingClip)
        LiveStop.ChannelGone -> retry(R.string.tv_player_channelGone_title, R.string.tv_player_channelGone_body)
        LiveStop.Disabled -> ChannelMessage(R.string.tv_unavailable_title)
        LiveStop.StoppedByAdmin -> ended(R.string.tv_live_ended_stoppedByAdmin)
        LiveStop.Replaced -> ended(R.string.tv_live_ended_replaced)
        LiveStop.AccessChanged -> ended(R.string.tv_live_ended_access)
        LiveStop.Stopped -> ended(R.string.tv_live_ended_stopped)
        LiveStop.SignedOut -> ChannelMessage(R.string.tv_live_ended_title, R.string.tv_live_ended_signedOut)
        LiveStop.Failed -> retry(R.string.tv_live_refused_error_title, R.string.tv_live_refused_error_body)
        // The notice over the channel that plays on is one sentence here.
        LiveStop.SourceDown -> ChannelMessage(R.string.tv_live_refused_unavailable_title, offerRetry = true)
        LiveStop.ServerUnreachable ->
            retry(R.string.tv_live_refused_unreachable_title, R.string.tv_live_refused_unreachable_gaveUp)
        LiveStop.NotAnswering ->
            retry(R.string.tv_live_refused_unavailable_title, R.string.tv_live_refused_unavailable_gaveUp)
    }
}

@get:StringRes
internal val MovedToLive.text: Int
    get() = when (this) {
        MovedToLive.PausedTooLong -> R.string.tv_live_pausedTooLong
        MovedToLive.Restarted -> R.string.tv_live_restarted
    }

// ChannelSession owns the retry delay and slot changes. Reopening it would reset both.
internal fun scheduledMessage(phase: ChannelPhase): ChannelMessage? = when (phase) {
    // Neither is the program's fault: the server did not answer, or failed in passing.
    ChannelPhase.Unreachable, ChannelPhase.StartFailed(retrying = true) -> Reconnecting
    is ChannelPhase.StartFailed ->
        ChannelMessage(R.string.tv_player_startFailed_title, R.string.tv_player_startFailed_nextProgram)
    ChannelPhase.NothingPlaying ->
        ChannelMessage(R.string.tv_player_nothingPlaying_title, R.string.tv_player_nothingPlaying_body)
    ChannelPhase.BetweenPrograms ->
        ChannelMessage(R.string.tv_player_nothingPlaying_title, R.string.tv_player_nothingPlaying_between)
    ChannelPhase.ChannelGone ->
        ChannelMessage(R.string.tv_player_channelGone_title, R.string.tv_player_channelGone_body, offerRetry = true)
    ChannelPhase.NotAvailable -> ChannelMessage(R.string.tv_unavailable_title, offerRetry = true)
    ChannelPhase.Tuning, ChannelPhase.Playing -> null
}

@Composable
private fun ChannelNotice(title: String, detail: String? = null) {
    Column(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // The TV app's page stays left to right in every language. Its sentences don't.
        val style = TextStyle(textAlign = TextAlign.Center, textDirection = TextDirection.Content)
        BasicText(title, style = style.copy(Color.White, 16.sp, FontWeight.Bold))
        if (detail != null) BasicText(detail, style = style.copy(Color.LightGray, 14.sp))
    }
}

/** Solid, so it reads over any picture and over the text it may cover. Scrolls where large text outgrows the screen. */
@Composable
private fun ChannelPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    // On a phone held sideways, large text needs the width: the height is taken by the buttons.
    val width = if (LocalDensity.current.fontScale > 1.3f) 560.dp else 440.dp
    Column(
        modifier.padding(8.dp).widthIn(max = width).clip(RoundedCornerShape(16.dp)).background(Color(0xFF101116))
            .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(16.dp)).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

/** What a phone needs to keep a channel in a small window when the viewer leaves Silo. */
class LivePictureInPicture(val coordinator: SiloPictureInPictureCoordinator, val enabled: Boolean)

/** Scheduled channels publish their own picture: their player is the library's. */
@Composable
private fun PublishLivePicture(
    window: LivePictureInPicture,
    viewer: LiveViewer,
    stream: LiveStreamPlayer,
    status: StreamStatus,
    bounds: Rect?,
) {
    val activity = LocalContext.current as? android.app.Activity ?: return
    val size = stream.videoSize
    LaunchedEffect(window.coordinator, window.enabled, status.live, status.paused, size, bounds, viewer.away) {
        // The app left, and its player with it. Asking for the session would make another.
        if (viewer.away) return@LaunchedEffect
        // The small window shows the system's own play and pause for this session.
        stream.connectRemote(activity)
        window.coordinator.updatePlaybackState(
            activity, SiloPictureInPictureSurface.Mobile,
            SiloPictureInPicturePlaybackState(
                enabled = window.enabled,
                videoActive = status.live is LiveSessionState.Playing || status.recovering,
                isPlaying = !status.paused,
                videoWidth = size.width, videoHeight = size.height,
                sourceRectHint = bounds,
                systemControls = true,
            ),
        )
    }
    DisposableEffect(window.coordinator) {
        onDispose { window.coordinator.clearPlaybackState(activity, SiloPictureInPictureSurface.Mobile) }
    }
}

@Composable
fun LiveViewerLayout(
    tv: Boolean,
    viewer: LiveViewer,
    stream: LiveStreamPlayer,
    api: LiveTvV2Api,
    store: LiveTvStore,
    guide: LiveTvGuideViewModel,
    scheduled: LiveTvChannelViewModel,
    owner: LifecycleOwner,
    requestPlay: (() -> Unit) -> Unit,
    onExit: () -> Unit,
    backHandler: @Composable (Boolean, () -> Unit) -> Unit,
    listing: @Composable ((String) -> Unit) -> Unit,
    scheduledVideo: @Composable (LiveTvFormat) -> Unit,
    bindTransport: @Composable ((KeyEvent) -> Boolean) -> Unit = {},
    onClosePlayer: () -> Unit = viewer::close,
    pictureInPicture: LivePictureInPicture? = null,
) {
    val state by guide.state.collectAsState()
    val station = viewer.channel
    val context = LocalContext.current
    val holder = rememberSaveableStateHolder()
    val schedule by scheduled.state.collectAsState()
    val offsets = remember(state.utcOffsets, schedule.utcOffsets) { state.utcOffsets.plus(schedule.utcOffsets) }
    val format = rememberLiveTvFormat(state.chosenTimeZone, offsets)
    val liveStatus by stream.state.collectAsState()
    val captions by stream.captions.collectAsState()
    val live = station?.mode == "live"
    val status = when {
        !live -> viewer.scheduledStatus
        liveStatus.live.channelId == station.id -> liveStatus
        // Picked, and not tuned yet.
        else -> StreamStatus()
    }
    val inWindow = pictureInPicture?.coordinator?.isInPictureInPictureMode?.collectAsState()?.value == true
    val dock = viewer.docked && !inWindow
    val active = station != null && !dock
    val scheduledStop = viewer.scheduledStop
    // The library's player keeps trying by itself and only reports that it waits.
    val waitingForScheduled = station != null && !live && status.loading && !status.tuning
    val scheduledStalled by produceState(false, station?.id, waitingForScheduled) {
        value = false
        if (waitingForScheduled) {
            delay(STALL_SHOWN_MS)
            value = true
        }
    }
    val message = when {
        station == null -> null
        live -> liveMessage(status.live)
        scheduledStop != null -> stopMessage(scheduledStop)
        status.failed -> scheduledMessage(schedule.phase)
        scheduledStalled -> Reconnecting
        else -> null
    }
    val trouble = message != null
    val offerRetry = message?.offerRetry == true
    val link = viewer.linkState
    val showListing = !active && link == null
    val fullscreenFocus = remember { FocusRequester() }
    val channelsFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    var tracks by remember(station?.id) { mutableStateOf(false) }
    var controls by remember(station?.id, dock) { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }
    val accessibility = context.getSystemService(AccessibilityManager::class.java)
    val visible = controls || status.paused || trouble || status.loading || accessibility.isTouchExplorationEnabled
    var now by remember { mutableLongStateOf(scheduled.serverNow()) }
    LaunchedEffect(station?.id) {
        if (station != null) while (true) {
            now = scheduled.serverNow()
            delay(15_000)
        }
    }
    fun pick(channel: TvChannel) {
        viewer.watch(channel, guide.state.value, requestPlay)
        controls = true
        interaction++
    }
    fun watch(id: String) {
        val channel = state.channel(id) ?: state.selection?.channel?.takeIf { it.id == id }
        if (channel != null) pick(channel)
    }
    fun toggle() {
        interaction++
        if (live) stream.toggle() else viewer.scheduledToggle?.invoke()
    }
    // The media session can deliver several presses between frames. Read playback state at dispatch.
    val closePlayer by rememberUpdatedState(onClosePlayer)
    fun playback() = if (live) stream.state.value else viewer.scheduledStatus
    val transport = remember(viewer, stream, guide, station?.id) {
        fun(key: KeyEvent): Boolean {
            if (!tv || viewer.channel == null) return false
            val current = playback()
            when (liveTransportAction(key.keyCode, key.action, key.repeatCount, current.paused)) {
                LiveTransportAction.Stop -> closePlayer()
                LiveTransportAction.Guide -> if (!viewer.docked) {
                    tracks = false
                    viewer.showGuide(guide)
                }
                LiveTransportAction.Toggle -> if (!current.failed && !current.recovering) toggle()
                LiveTransportAction.Consume -> Unit
                null -> return false
            }
            return true
        }
    }
    if (tv && station != null) {
        // A Pause that a display mode switch sends stops here, as in the library player.
        // One that comes through the media session is stopped there.
        bindTransport(
            remember(transport) {
                fun(key: KeyEvent) =
                    DisplayModeSwitchGuard.shouldIgnorePauseKey(key, playWhenReady = !playback().paused) || transport(key)
            },
        )
        DisposableEffect(transport) {
            val buttons = if (live) stream.mediaButtons else LiveMediaButtons.scheduled
            buttons.dispatch = transport
            if (live) stream.connectRemote(context)
            onDispose { if (buttons.dispatch === transport) buttons.dispatch = null }
        }
    }
    fun closeDrawer() {
        viewer.drawer = false
        controls = true
        interaction++
    }
    fun openDrawer() {
        viewer.drawer = true
        controls = true
    }
    fun step(by: Int) {
        controls = true
        interaction++
        viewer.step(by, { guide.state.value }, requestPlay, store::channelBeside)
    }
    fun retry() {
        if (station == null) return
        requestPlay {
            if (viewer.channel?.id == station.id) {
                viewer.retryDirectory()
                if (live) stream.retry(context)
                else if (scheduledStop != null) viewer.retryScheduled()
                else {
                    scheduled.session.close()
                    scheduled.session.open(station.id)
                }
            }
        }
    }
    val view = LocalView.current
    DisposableEffect(view, live, status.paused, status.failed) {
        if (live) view.keepScreenOn = !status.paused && !status.failed
        onDispose { if (live) view.keepScreenOn = false }
    }
    LaunchedEffect(active, visible, status, trouble, viewer.drawer, interaction, tracks) {
        if (!tracks && active && visible && !status.paused && !status.loading && !trouble && !viewer.drawer &&
            !accessibility.isTouchExplorationEnabled
        ) {
            delay(4_000)
            controls = false
        }
    }
    LaunchedEffect(active, viewer.drawer, visible, trouble, offerRetry) {
        if (tv && active && !viewer.drawer) {
            withFrameNanos { }
            when {
                offerRetry -> retryFocus
                !visible -> fullscreenFocus
                status.paused && !trouble -> playFocus
                else -> channelsFocus
            }.requestFocus()
        }
    }
    // Paused with the remote's own key: Select goes on from there, wherever it was before.
    LaunchedEffect(status.paused) {
        if (tv && active && !viewer.drawer && status.paused && !trouble) {
            withFrameNanos { }
            playFocus.requestFocus()
        }
    }
    val refused = viewer.refusedSwitch
    val movedToLive = stream.movedToLive.takeIf { live }
    val lostLink = viewer.lostLink
    val noticeShown = active && message == null && !inWindow && (refused != null || lostLink != null || movedToLive != null)
    LaunchedEffect(refused, lostLink, movedToLive, noticeShown) {
        if (noticeShown) {
            delay(accessibleTimeout(accessibility, NOTICE_SHOWN_MS))
            viewer.dismissRefusal()
            stream.dismissMovedToLive()
        }
    }
    // Everything on the player hears the channel keys: the picture, the panel over it and the controls.
    val remoteKeys = if (!tv || station == null || !active || viewer.drawer) Modifier else Modifier.onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (key.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
        interaction++
        when (liveRemoteAction(key.keyCode, key.repeatCount, visible)) {
            LiveRemoteAction.Next -> step(1)
            LiveRemoteAction.Previous -> step(-1)
            LiveRemoteAction.Channels -> openDrawer()
            LiveRemoteAction.Controls -> controls = true
            null -> return@onPreviewKeyEvent false
        }
        true
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).then(remoteKeys)) {
        val isTall = maxHeight > maxWidth
        val portrait = !tv && isTall && !viewer.expanded
        val inline = active && portrait && !inWindow
        // A rotation into the inline layout replaces the drawer with the same station list.
        LaunchedEffect(inline) { if (inline) viewer.drawer = false }
        val sheetWidth = if (active && !inline && !inWindow && viewer.drawer) channelSheetWidth(maxWidth) else 0.dp
        val showActionLabels = tv || maxWidth >= 680.dp
        val showGuideLabel = showActionLabels || (inline && maxWidth >= 350.dp)
        val showNext = tv || inline || maxHeight >= 500.dp
        val narrowInline = inline && maxWidth < 600.dp
        val controlGap = when {
            tv -> 14.dp
            maxWidth < 360.dp -> 2.dp
            else -> 6.dp
        }
        // A TV stops when the viewer goes Home, and the guide opens on that channel afterwards.
        BindLiveViewer(
            viewer, stream, api, store, scheduled, owner,
            onLeft = if (tv) guide::goTo else null,
            inWindow = pictureInPicture?.coordinator?.isInPictureInPictureMode,
        )
        val top = if (inline) WindowInsets.statusBars.asPaddingValues().calculateTopPadding() else 0.dp
        val keyboard = if (inline) WindowInsets.ime.asPaddingValues().calculateBottomPadding() else 0.dp
        val height = minOf(maxWidth * 9 / 16, (maxHeight - top - keyboard).coerceAtLeast(0.dp) * .45f)
        val dockHeight = if (tv) TvPreviewHeight else 72.dp
        val bottom = if (tv) 0.dp else WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        if (showListing) {
            val safeListing = if (tv) Modifier else Modifier.navigationBarsPadding()
            Box(Modifier.fillMaxSize().then(safeListing).padding(bottom = if (dock && !tv) dockHeight else 0.dp)) {
                holder.SaveableStateProvider("guide") { listing(::watch) }
            }
        }
        if (link != null) {
            Column(
                Modifier.align(Alignment.Center).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (link == ChannelLinkState.Loading) TuningIndicator() else LostLinkNotice(link)
                if (link != ChannelLinkState.Loading) {
                    val focus = remember { FocusRequester() }
                    val canRetry = link is ChannelLinkState.Failed
                    LiveAction(
                        stringResource(if (canRetry) R.string.common_retry else R.string.tv_player_backToGuide),
                        Modifier.focusRequester(focus),
                        tv = tv,
                    ) {
                        if (canRetry) viewer.retryLink(store, guide, requestPlay) else viewer.dismissMissingLink()
                    }
                    LaunchedEffect(link) {
                        if (tv) {
                            withFrameNanos { }
                            focus.requestFocus()
                        }
                    }
                }
            }
            backHandler(true) {
                viewer.close()
                onExit()
            }
        }
        if (station == null) return@BoxWithConstraints
        val at = store.serverNow()
        val program = viewer.currentProgram(station, schedule, at)
        val next = viewer.nextProgram(station, schedule, at)
        val channelName = LiveTvFormat.channelName(station)
        // The panel says what is wrong. The line under it goes on naming the channel and its program.
        val unlisted = program == null && viewer.noListing(station)
        val title = when {
            program != null -> program.heading
            unlisted -> stringResource(R.string.tv_guide_noListings)
            trouble -> null
            status.tuning -> stringResource(R.string.tv_player_tuning)
            else -> stringResource(R.string.tv_player_live)
        }
        val dockTitle = message?.let { stringResource(it.title) } ?: title.orEmpty()
        // SurfaceView can resize before its new position reaches the compositor.
        // Paint the guide over the old full-size surface first, covering its old
        // origin until the smaller preview can be placed beside the controls.
        var previewReady by remember(dock) { mutableStateOf(false) }
        if (tv && dock) LaunchedEffect(Unit) {
            withFrameNanos { }
            previewReady = true
        }
        val screen = when {
            inWindow -> Modifier.fillMaxSize()
            dock && tv && !previewReady -> Modifier.fillMaxSize().zIndex(-1f)
            dock && tv -> Modifier.align(Alignment.TopEnd).padding(end = TvPreviewInset + TvCloseSpace, top = TvPreviewTop)
                .size(TvPreviewWidth, TvPreviewHeight)
            dock -> Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = bottom + 6.dp).size(104.dp, 60.dp)
            inline -> Modifier.padding(top = top).fillMaxWidth().height(height)
            else -> Modifier.align(AbsoluteAlignment.CenterLeft).width(maxWidth - sheetWidth).fillMaxHeight()
                .then(if (!tv && viewer.drawer) Modifier.imePadding() else Modifier)
        }
        var controlsHeight by remember { mutableIntStateOf(0) }
        val density = LocalDensity.current
        val reach = if (active && !inline && visible && !viewer.drawer) {
            controlsHeight + WindowInsets.safeDrawing.getBottom(density) + with(density) { 6.dp.roundToPx() }
        } else 0
        var bounds by remember { mutableStateOf<Rect?>(null) }
        if (pictureInPicture != null && live) PublishLivePicture(pictureInPicture, viewer, stream, status, bounds)
        val panel: @Composable BoxScope.() -> Unit = {
            if (active && message != null) {
                ChannelPanel(Modifier.align(Alignment.Center)) {
                    if (!inline && !inWindow) Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LiveTvChannelTile(station, 26.dp)
                        LiveText(channelName, bold = true)
                    }
                    if (message.busy) BusySpinner(25.dp)
                    // The small window has room for the first line, and no touches of its own.
                    ChannelNotice(stringResource(message.title), message.detail?.takeUnless { inWindow }?.let { stringResource(it) })
                    if (offerRetry && !viewer.drawer && !inWindow) {
                        LiveAction(stringResource(R.string.common_tryAgain), Modifier.focusRequester(retryFocus), tv = tv, onClick = ::retry)
                    }
                }
            } else if (noticeShown) {
                ChannelPanel(Modifier.align(Alignment.TopCenter).then(if (inline) Modifier else Modifier.safeDrawingPadding())) {
                    if (refused != null) {
                        val why = stopMessage(refused.why)
                        ChannelNotice(
                            stringResourceWithNames(R.string.tv_live_switchFailed, LiveTvFormat.channelName(refused.channel)),
                            stringResource(why.detail ?: why.title),
                        )
                    } else if (lostLink != null) {
                        LostLinkNotice(lostLink)
                    } else if (movedToLive != null) {
                        ChannelNotice(stringResource(movedToLive.text))
                    }
                }
            }
        }
        // Keep this exact composition slot and surface alive through every layout transition.
        Box(screen.onGloballyPositioned {
            val at = it.boundsInWindow()
            bounds = Rect(at.left.toInt(), at.top.toInt(), at.right.toInt(), at.bottom.toInt())
        }.clip(RoundedCornerShape(if (dock) 10.dp else 0.dp)).background(Color.Black)) {
            val pane = when {
                inline -> ChannelCaptionPane.Inline
                !tv && sheetWidth > 0.dp -> ChannelCaptionPane.BesideChannels
                else -> ChannelCaptionPane.Standard
            }
            CompositionLocalProvider(LocalLiveControlsReachPx provides reach, LocalChannelCaptionPane provides pane) {
                if (live) StreamVideo(stream, Modifier.fillMaxSize()) else scheduledVideo(format)
            }
            val waiting = status.loading && !trouble
            // Delay only interruptions to a running picture. A new station starts on a blank surface.
            val stalled = rememberPlayerSpinnerVisible(waiting && !status.tuning)
            if (waiting && (status.tuning || stalled)) {
                TuningIndicator(Modifier.align(Alignment.Center), compact = dock || !status.tuning, announced = status.tuning)
            }
            if (active && message != null) Box(Modifier.fillMaxSize().background(Color(0x73000000)))
            if (!inline) panel()
            if (!tv && !dock && !inWindow && !offerRetry) {
                val picture = listOfNotNull(channelName, title).joinToString()
                Box(Modifier.fillMaxSize().pointerInput(inline) {
                    var drag = 0f
                    detectVerticalDragGestures(
                        onDragStart = { drag = 0f },
                        onDragEnd = {
                            if (drag < -48.dp.toPx()) viewer.expanded = true
                            if (drag > 48.dp.toPx()) {
                                if (inline) viewer.minimize(guide) else if (viewer.expanded) viewer.expanded = false
                                else viewer.minimize(guide)
                            }
                        },
                    ) { change, delta -> change.consume(); drag += delta }
                }.clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(if (inline) R.string.downloads_entry_expand else R.string.watchParty_options_playbackControls),
                ) {
                    if (inline) viewer.expanded = true else controls = !controls
                    interaction++
                }.semantics { contentDescription = picture })
            }
        }
        if (inWindow) return@BoxWithConstraints
        if (dock) {
            if (tv) {
                TvDock(
                    station, dockTitle, program.takeUnless { trouble }, next, format, now,
                    showDetails = state.view == GuideView.OnNow && !state.notAvailable,
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = TvPreviewTop, end = TvPreviewInset),
                    onRestore = viewer::restore, onClose = onClosePlayer,
                )
            } else {
                Row(
                    Modifier.align(Alignment.BottomStart).padding(bottom = bottom).fillMaxWidth().height(dockHeight),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val expand = stringResource(R.string.downloads_entry_expand) + ", " + channelName
                    Row(Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button, onClickLabel = expand, onClick = viewer::restore)
                        .padding(start = 128.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column {
                            LiveText(channelName, color = Color.LightGray, size = 12)
                            LiveText(dockTitle, bold = true)
                        }
                    }
                    if (!trouble) PauseAction(status, false, onToggle = ::toggle)
                    LiveAction(stringResource(R.string.player_transport_close), icon = Icons.Rounded.Close, onClick = onClosePlayer)
                }
            }
            // Back belongs to the listing, which may have a search to close before the player returns.
            return@BoxWithConstraints
        }
        backHandler(true) {
            when {
                viewer.drawer -> closeDrawer()
                !tv && viewer.expanded -> viewer.expanded = false
                else -> viewer.minimize(guide)
            }
        }
        Box(Modifier.controlsArea(inline, pictureEnd = height + top)) {
            if (!visible && tv) Box(Modifier.fillMaxSize().focusRequester(fullscreenFocus).focusable())
            if ((visible || inline) && !viewer.drawer) {
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        // The shade starts well above the text, so it is already dark behind the first line. With a
                        // message up there is no text here, and the shade would only dim the message.
                        .then(if (trouble && !inline) Modifier else Modifier.background(ControlsShade))
                        .padding(top = if (inline) 0.dp else if (tv) 76.dp else 44.dp)
                        .onSizeChanged { if (!inline) controlsHeight = it.height }
                        .padding(horizontal = if (tv) 36.dp else 8.dp, vertical = if (tv) 20.dp else 4.dp),
                ) {
                    if (inline || !trouble) {
                        val awayFromLive = !trouble && (status.behind || status.paused)
                        val atLive = !trouble && !awayFromLive && !status.loading
                        Row(Modifier.fillMaxWidth().padding(8.dp).heightIn(min = if (inline) 48.dp else 0.dp).semantics(mergeDescendants = true) {
                            liveRegion = LiveRegionMode.Polite
                        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            LiveTvChannelTile(station, if (tv) 48.dp else 38.dp)
                            Column(Modifier.weight(1f)) {
                                val range = program?.let { format.timeRange(it.startMs, it.endMs) }
                                val zone = if (range != null && format.showsZoneLine) format.zoneName() else null
                                if (narrowInline && range != null) {
                                    // Keep a stable slot for the clock when Go to live replaces Live.
                                    LiveText(channelName, color = Color.LightGray, size = 13)
                                    BasicText(listOfNotNull(range, zone).joinToString(" · "), style = TextStyle(Color.LightGray, 12.sp), maxLines = 2)
                                } else {
                                    LiveText(listOfNotNull(channelName, range, zone).joinToString("  ·  "), color = Color.LightGray, size = if (tv) 14 else 13)
                                }
                                if (title != null) MarkedTitle(
                                    // "Live" at the end of this row says where the viewer is, and there is only one of them.
                                    program?.mark(at)?.takeUnless { it == ProgramMark.Live && atLive }, size = if (tv) 13 else 11,
                                ) {
                                    LiveText(title, it, size = if (tv) 22 else 17, bold = !unlisted, color = if (unlisted) Color.LightGray else Color.White)
                                }
                                if (next != null && showNext) {
                                    LiveText(stringResource(R.string.tv_player_next, next.heading), color = Color.LightGray, size = if (tv) 14 else 13)
                                }
                                if (program != null) StationProgress(station, program, now)
                            }
                            if (awayFromLive) {
                                LiveAction(stringResource(R.string.tv_player_goLive), tv = tv) {
                                    if (live) stream.goLive() else viewer.scheduledLive?.invoke()
                                    interaction++
                                }
                            } else if (atLive) LiveText(stringResource(R.string.tv_player_live), color = Color(0xFFFF6775), bold = true)
                        }
                    }
                    if (inline) Box(Modifier.weight(1f)) {
                        LiveChannels(viewer, store, state.lineup, format, now, false, ::pick, null, backHandler)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(controlGap)) {
                        // The same order as Apple TV: play on the left, channels and the rest on the right.
                        if (tv) {
                            if (!trouble) PauseAction(status, true, Modifier.focusRequester(playFocus), ::toggle)
                            Spacer(Modifier.weight(1f))
                            if (state.lineup.channelCount > 1) {
                                LiveAction(stringResource(R.string.tv_player_channelDown), icon = Icons.Rounded.KeyboardArrowDown, tv = true) {
                                    step(-1)
                                }
                                LiveAction(stringResource(R.string.tv_player_channelUp), icon = Icons.Rounded.KeyboardArrowUp, tv = true) {
                                    step(1)
                                }
                            }
                        }
                        // On a phone these two have all the room the other buttons leave.
                        val labelWidth = if (tv) Modifier.widthIn(max = 190.dp) else Modifier
                        Row(if (tv) Modifier else Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(controlGap)) {
                            LiveAction(
                                stringResource(R.string.tv_view_fullGuide), labelWidth,
                                icon = Icons.Rounded.TableChart, tv = tv, showLabel = showGuideLabel,
                            ) {
                                viewer.showGuide(guide)
                            }
                            if (!inline) LiveAction(
                                stringResource(R.string.tv_player_channels),
                                Modifier.focusRequester(channelsFocus).then(labelWidth),
                                icon = Icons.AutoMirrored.Rounded.List, tv = tv, showLabel = showActionLabels, onClick = ::openDrawer,
                            )
                        }
                        if ((!live || captions.isNotEmpty()) && !trouble && !status.loading) {
                            LiveAction(
                                stringResource(if (live) R.string.player_tracks_subtitles else R.string.player_hud_tracks),
                                modifier = Modifier.widthIn(max = 176.dp),
                                icon = if (live) Icons.Rounded.ClosedCaption else Icons.Rounded.Tune, tv = tv,
                            ) {
                                tracks = true
                            }
                        }
                        if (!tv && !trouble) PauseAction(status, false, onToggle = ::toggle)
                        if (!tv) LiveAction(stringResource(if (inline) R.string.downloads_entry_expand else R.string.cast_remote_minimize),
                            icon = if (inline) Icons.Rounded.Fullscreen else Icons.Rounded.FullscreenExit) {
                            if (inline) viewer.expanded = true else if (viewer.expanded) viewer.expanded = false else viewer.minimize(guide)
                        }
                        LiveAction(stringResource(R.string.player_transport_close), icon = Icons.Rounded.Close, tv = tv, onClick = onClosePlayer)
                    }
                }
            }
        }
        // Long words in large text need more room than this small picture has. They cover the list instead of being cut off.
        if (inline) Box(
            Modifier.padding(top = top, bottom = maxOf(keyboard, bottom + InlineButtonsHeight)).fillMaxWidth().heightIn(min = height),
            content = panel,
        )
        if (tracks) LiveTrackMenu(viewer, tv, captions.takeIf { live }, transport) { tracks = false }
        if (sheetWidth > 0.dp) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { closeDrawer() }
            })
            // Keep taps on the heading and gaps inside the drawer.
            Box(
                Modifier.align(AbsoluteAlignment.CenterRight).fillMaxHeight().width(sheetWidth)
                    .background(Color(0xFF101116)).pointerInput(Unit) { detectTapGestures { } }
                    .safeDrawingPadding().imePadding(),
            ) {
                LiveChannels(viewer, store, state.lineup, format, now, tv, ::pick, ::closeDrawer, backHandler)
            }
        }
    }
}

@Composable
private fun LostLinkNotice(link: ChannelLinkState) {
    val missing = link == ChannelLinkState.Missing
    ChannelNotice(
        stringResource(if (missing) R.string.tv_player_channelGone_title else R.string.tv_detail_loadFailed),
        if (missing) stringResource(R.string.tv_player_channelGone_body) else null,
    )
}

/**
 * Where the controls go: under the picture in the inline layout, else over it.
 * The insets are passed as a value. navigationBarsPadding() and safeDrawingPadding()
 * in the same place both keep the insets of the one that was there first.
 */
@Composable
internal fun Modifier.controlsArea(inline: Boolean, pictureEnd: Dp): Modifier =
    padding(top = if (inline) pictureEnd else 0.dp).fillMaxSize().windowInsetsPadding(
        if (inline) WindowInsets.navigationBars.union(WindowInsets.ime) else WindowInsets.safeDrawing,
    )

@Composable
private fun StationProgress(station: TvChannel, program: OnNowProgram, now: Long) {
    Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp).background(Color.DarkGray)) {
        Box(Modifier.fillMaxWidth(program.progress(now)).fillMaxHeight().background(LiveTvChannelColors.accent(station)))
    }
}

/** Keep the preview tied to the playing station as the guide's focus and filters move. */
@Composable
private fun TvDock(
    station: TvChannel,
    title: String,
    program: OnNowProgram?,
    next: OnNowProgram?,
    format: LiveTvFormat,
    now: Long,
    showDetails: Boolean,
    modifier: Modifier,
    onRestore: () -> Unit,
    onClose: () -> Unit,
) {
    val channel = LiveTvFormat.channelName(station)
    val expand = stringResource(R.string.downloads_entry_expand)
    Column(modifier.width(TvPreviewWidth + TvCloseSpace), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            var focused by remember { mutableStateOf(false) }
            Box(
                Modifier.size(TvPreviewWidth, TvPreviewHeight)
                    .onFocusChanged { focused = it.isFocused }
                    .border(3.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClickLabel = expand, onClick = onRestore)
                    .semantics { contentDescription = "$channel, $title" },
            ) {
                Row(
                    Modifier.padding(6.dp).fillMaxWidth().clearAndSetSemantics { },
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    val badge = Modifier.background(Color(0xDF000000), RoundedCornerShape(12.dp))
                    LiveText(channel, Modifier.weight(1f, fill = false).then(badge).padding(horizontal = 6.dp, vertical = 2.dp),
                        size = 12, bold = true)
                    Image(Icons.Rounded.Fullscreen, null, badge.size(21.dp).padding(2.dp), colorFilter = ColorFilter.tint(Color.White))
                }
            }
            LiveAction(stringResource(R.string.player_transport_close), icon = Icons.Rounded.Close, tv = true, onClick = onClose)
        }
        LiveText(title, size = if (showDetails) 18 else 14, bold = true)
        if (showDetails && program != null) {
            val range = format.timeRange(program.startMs, program.endMs)
            BasicText(
                if (format.showsZoneLine) "$range · ${format.zoneName()}" else range,
                style = TextStyle(Color.LightGray, 14.sp), maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            StationProgress(station, program, now)
            val facts = format.programFacts(program)
            if (facts.isNotBlank()) LiveText(facts, color = Color.LightGray, size = 14)
            val overview = program.summary?.overview?.takeIf(String::isNotBlank) ?: program.program.description
            if (!overview.isNullOrBlank()) BasicText(
                overview, style = TextStyle(Color.LightGray, 14.sp, lineHeight = 18.sp),
                maxLines = 4, overflow = TextOverflow.Ellipsis,
            )
        }
        if (showDetails && next != null) BasicText(
            stringResource(R.string.tv_player_next, format.upNext(next)),
            style = TextStyle(Color.White, 14.sp, lineHeight = 18.sp),
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PauseAction(status: StreamStatus, tv: Boolean, modifier: Modifier = Modifier, onToggle: () -> Unit) {
    LiveAction(
        stringResource(if (status.paused) R.string.player_controls_play else R.string.player_controls_pause),
        modifier,
        icon = if (status.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
        tv = tv, onClick = onToggle,
    )
}
