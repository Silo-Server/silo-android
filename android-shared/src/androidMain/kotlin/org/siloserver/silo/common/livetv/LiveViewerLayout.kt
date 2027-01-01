package org.siloserver.silo.common.livetv

import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.annotation.StringRes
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.pip.SiloPictureInPictureCoordinator
import org.siloserver.silo.common.pip.SiloPictureInPicturePlaybackState
import org.siloserver.silo.common.pip.SiloPictureInPictureSurface
import org.siloserver.silo.common.player.DisplayModeSwitchGuard
import org.siloserver.silo.common.player.rememberPlayerSpinnerVisible
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.livetv.ChannelPhase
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
private fun TuningIndicator(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    announced: Boolean = true,
    /** The spinner over the word, as on Apple TV. */
    stacked: Boolean = false,
) {
    val label = stringResource(R.string.tv_player_tuning)
    val card = modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xDC101116))
        .padding(horizontal = if (compact) 7.dp else 14.dp, vertical = 9.dp)
        .semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            if (compact && announced) contentDescription = label
        }
    if (stacked && !compact) {
        Column(card, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            BusySpinner(25.dp)
            LiveText(label, size = 16)
        }
    } else {
        Row(card, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            BusySpinner(if (compact) 18.dp else 25.dp)
            if (!compact) LiveText(label, size = 16)
        }
    }
}

/** What the panel over the picture says. */
internal data class ChannelMessage(
    @StringRes val title: Int,
    @StringRes val detail: Int? = null,
    /** Why, above [detail], in the viewer's language or the server's words. */
    val reason: String? = null,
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

/** The title of the message on the TV, for a phone that controls it. Null while the channel plays, or comes back by itself. */
@StringRes
fun LiveViewer.troubleTitle(live: StreamStatus, phase: ChannelPhase): Int? {
    val stop = scheduledStop
    val message = when {
        channel?.mode == "live" -> liveMessage(live.live)
        stop != null -> stopMessage(stop)
        // Nothing is wrong between two programs.
        phase == ChannelPhase.NothingPlaying || phase == ChannelPhase.BetweenPrograms -> null
        else -> scheduledMessage(phase)
    }
    return message?.takeUnless { it.busy }?.title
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
    ChannelPhase.Unreachable -> Reconnecting
    is ChannelPhase.StartFailed -> if (phase.retrying) Reconnecting else
        ChannelMessage(R.string.tv_player_startFailed_title, R.string.tv_player_startFailed_nextProgram, phase.reason)
    ChannelPhase.NothingPlaying ->
        ChannelMessage(R.string.tv_player_nothingPlaying_title, R.string.tv_player_nothingPlaying_body)
    ChannelPhase.BetweenPrograms ->
        ChannelMessage(R.string.tv_player_nothingPlaying_title, R.string.tv_player_nothingPlaying_between)
    ChannelPhase.ChannelGone ->
        ChannelMessage(R.string.tv_player_channelGone_title, R.string.tv_player_channelGone_body, offerRetry = true)
    ChannelPhase.NotAvailable -> ChannelMessage(R.string.tv_unavailable_title, offerRetry = true)
    ChannelPhase.Tuning, ChannelPhase.Playing -> null
}

/** Nothing plays before the next program does. */
private val ChannelPhase.waitsForNextProgram: Boolean
    get() = this == ChannelPhase.NothingPlaying || this == ChannelPhase.BetweenPrograms ||
        (this is ChannelPhase.StartFailed && !retrying)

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
    onOpenGuide: () -> Unit = { viewer.showGuide(guide) },
    /** See [BindLiveViewer], as for [endsOnRebuild]. */
    awaitStopped: suspend () -> Boolean = { true },
    endsOnRebuild: () -> Boolean = { false },
    pictureInPicture: LivePictureInPicture? = null,
    /** Height of the app's own bar at the bottom. The small player rests above it. */
    bottomBar: Dp = 0.dp,
    /** The viewer's other devices, which may play the channel too. */
    rooms: LiveRooms? = null,
    /** The profile's own steps back and forward, in seconds. */
    skipSeconds: () -> Pair<Double, Double> = { 10.0 to 30.0 },
    /** The TV's own controls over a channel that plays. */
    tvControls: @Composable BoxScope.(LiveTvControls) -> Unit = {},
    /** The TV's own channel list, beside the picture. */
    tvList: @Composable BoxScope.(LiveTvList) -> Unit = {},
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
    val opened = viewer.linkState
    val showListing = !active && opened == null
    val fullscreenFocus = remember { FocusRequester() }
    val channelsFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    var tracks by remember(station?.id) { mutableStateOf(false) }
    // A TV shows what it tunes to and leaves the remote with the picture.
    var controls by remember(station?.id, dock) { mutableStateOf(!tv) }
    var banner by remember(station?.id, dock) { mutableStateOf(tv) }
    val link = remember { LiveControlsLink() }
    var interaction by remember { mutableIntStateOf(0) }
    val accessibility = context.getSystemService(AccessibilityManager::class.java)
    // On a TV, Back takes the controls off a paused picture too, and a skip that loads for a moment
    // does not bring them up: the next Left or Right would move focus instead of skipping on.
    val waits = !tv && (status.paused || status.loading)
    // A picture that comes back by itself needs nothing from the viewer, who may still skip on.
    val asks = trouble && !(tv && message?.busy == true)
    val visible = controls || waits || asks || accessibility.isTouchExplorationEnabled
    var now by remember { mutableLongStateOf(scheduled.serverNow()) }
    LaunchedEffect(station?.id) {
        if (station != null) while (true) {
            now = scheduled.serverNow()
            delay(15_000)
        }
    }
    fun pick(channel: TvChannel) {
        viewer.watch(channel, guide.state.value, requestPlay)
        controls = !tv
        interaction++
    }
    fun watch(id: String) {
        val channel = state.channel(id) ?: state.selection?.channel?.takeIf { it.id == id }
        if (channel != null) pick(channel)
    }
    // The media session can deliver several presses between frames. Read playback state at dispatch.
    fun playback() = if (live) stream.state.value else viewer.scheduledStatus
    val controlsShow by rememberUpdatedState(visible)
    fun openControls(at: LiveControlsEntry) {
        // A scheduled channel on its way has no controls yet.
        if (!live && playback().tuning) return
        link.onRunEnds?.invoke(false)
        link.open(at)
        controls = true
        interaction++
    }
    /** Pause comes first, as in the library player. Until a live channel plays there is nothing to pause. */
    fun openControls() = openControls(if (live && !playback().hasPicture) LiveControlsEntry.Channels else LiveControlsEntry.Pause)
    /** A pause brings the controls up. Under the channel list they wait for it to close. */
    fun showPause() {
        if (viewer.drawer) viewer.drawerOverPicture = false else if (!controlsShow) openControls()
    }
    fun isRunning() = link.isRunning?.invoke() == true
    fun toggle() {
        interaction++
        if (rooms?.toggle(playback().paused) == true) {
            if (tv && !isRunning()) showPause()
        } else if (!live) {
            viewer.scheduledToggle?.invoke()
            // Play brings them up too, as in the library player.
            if (tv && !isRunning()) showPause()
        } else if (!tv || playback().let { it.hasPicture || it.paused }) {
            stream.toggle()
        }
    }
    // The sleep timer pauses a live channel as well. OK then plays on.
    LaunchedEffect(station?.id, status.paused) {
        if (tv && live && active && status.paused && !asks) showPause()
    }
    val doublePress = remember(viewer) { LiveDoublePress() }
    /** Pauses at once. A second press right after goes to the last channel instead. */
    fun playPause(atMs: Long) {
        val previous = viewer.previousChannel.takeUnless {
            viewer.drawer || viewer.docked || link.modal || link.picking || isRunning() || !playback().hasPicture
        }
        if (previous == null) {
            doublePress.forget()
            return toggle()
        }
        if (doublePress.press(atMs)) pick(previous) else toggle()
    }
    /** Several rooms stay together at live, so there is nothing to move through. */
    fun span(): LiveSpan? = when {
        rooms?.grouped == true -> null
        live -> stream.span()
        else -> viewer.scheduledSpan?.invoke()
    }
    fun goLive() {
        val roomsPlay = playback().paused && rooms?.setRooms(playing = true) == true
        when {
            roomsPlay -> Unit
            live -> stream.goLive()
            else -> viewer.scheduledLive?.invoke()
        }
        interaction++
    }
    fun seekTo(seconds: Double) {
        interaction++
        if (live) stream.seekTo(seconds) else viewer.scheduledSeek?.invoke(seconds)
    }
    /** Counts the skips, and why the last one went nowhere. */
    var skips by remember(station?.id) { mutableIntStateOf(0) }
    var limit by remember(station?.id) { mutableStateOf<LiveSkipLimit?>(null) }
    fun tell(why: LiveSkipLimit?) {
        limit = why
        skips++
    }
    // Kept apart from the controls, so opening them or Back drops no press that still waits.
    val scope = rememberCoroutineScope()
    val burst = remember(station?.id) { LiveSkipBurst(scope) }
    DisposableEffect(burst) { onDispose(burst::drop) }
    /** They stop at live and at the oldest moment the channel keeps. */
    fun skip(by: Double) {
        interaction++
        burst.press(by) { seconds ->
            val span = span()
            tell(
                when {
                    live && rooms?.grouped != true -> stream.skip(seconds)
                    span == null -> LiveSkipLimit.Unavailable
                    else -> span.limit(seconds).also { if (it == null) seekTo(span.clamped(span.position + seconds)) }
                },
            )
        }
    }
    val closePlayer by rememberUpdatedState(onClosePlayer)
    val openGuide by rememberUpdatedState(onOpenGuide)
    val transport = remember(viewer, stream, guide, station?.id) {
        fun(key: KeyEvent): Boolean {
            if (!tv || viewer.channel == null) return false
            val current = playback()
            when (val action = liveTransportAction(key.keyCode, key.action, key.repeatCount, current.paused)) {
                LiveTransportAction.Stop -> closePlayer()
                LiveTransportAction.Guide -> openGuide()
                LiveTransportAction.Toggle -> if (!current.failed && !current.recovering) {
                    // Only the one key that does both can be pressed twice.
                    if (key.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) playPause(key.eventTime) else toggle()
                }
                LiveTransportAction.SkipBack, LiveTransportAction.SkipForward -> {
                    val (back, forward) = skipSeconds()
                    if (current.hasPicture && !viewer.drawer && !link.modal && !link.picking && !isRunning()) {
                        skip(if (action == LiveTransportAction.SkipBack) -back else forward)
                    }
                }
                LiveTransportAction.Consume -> Unit
                null -> return false
            }
            return true
        }
    }
    fun closeDrawer() {
        viewer.drawer = false
        viewer.listStart = null
        controls = !(tv && viewer.drawerOverPicture)
        interaction++
    }
    fun openDrawer(overPicture: Boolean = false, opener: LiveListOpener = LiveListOpener.Button) {
        viewer.listOpener = opener
        // Back leads to where the viewer was.
        link.onListOpens?.invoke()
        link.open(LiveControlsEntry.WhereLeft)
        viewer.drawerOverPicture = overPicture
        viewer.drawer = true
        controls = true
    }
    val focusManager = LocalFocusManager.current
    val takesVerticalPress by rememberUpdatedState(tv && active && !viewer.drawer && !status.failed && !link.modal)
    val onVerticalTap by rememberUpdatedState { key: Int ->
        interaction++
        val up = key == KeyEvent.KEYCODE_DPAD_UP
        when {
            !visible -> openControls()
            asks -> focusManager.moveFocus(if (up) FocusDirection.Up else FocusDirection.Down)
            !link.picking -> link.onVertical?.invoke(up)
        }
        Unit
    }
    val onVerticalHold by rememberUpdatedState { if (!link.picking) openDrawer(overPicture = !controlsShow, LiveListOpener.Hold) }
    val vertical = remember(viewer, scope) {
        LiveVerticalPress(scope, { takesVerticalPress }, { onVerticalTap(it) }, { onVerticalHold() })
    }
    DisposableEffect(vertical) { onDispose(vertical::drop) }
    val takesSidewaysPress by rememberUpdatedState(tv && active && !visible && !viewer.drawer && !status.failed)
    val onSidewaysTap by rememberUpdatedState { key: Int ->
        val forward = key == KeyEvent.KEYCODE_DPAD_RIGHT
        if (isRunning()) link.onRun?.invoke(forward, false)
        else skipSeconds().let { (back, ahead) -> skip(if (forward) ahead else -back) }
        Unit
    }
    val onSidewaysHold by rememberUpdatedState { key: Int ->
        val forward = key == KeyEvent.KEYCODE_DPAD_RIGHT
        // Skips that still wait would move the picture under the run.
        burst.drop()
        val span = span()
        val why = if (span == null) LiveSkipLimit.Unavailable else span.limit(if (forward) 1.0 else -1.0).takeIf { live }
        if (why != null && !isRunning()) tell(why) else link.onRun?.invoke(forward, true)
        Unit
    }
    val sideways = remember(viewer, scope) {
        LiveSidewaysPress(scope, { takesSidewaysPress }, { onSidewaysTap(it) }, { onSidewaysHold(it) })
    }
    DisposableEffect(sideways) { onDispose(sideways::drop) }
    // A key still held from the last channel must not run along the next.
    DisposableEffect(sideways, station?.id) { onDispose(sideways::spend) }
    val openingPress = remember { longArrayOf(-1L) }
    val earlyPress = remember { longArrayOf(-1L) }
    val takesEarlyPress by rememberUpdatedState(tv && active && visible && !asks && !viewer.drawer && !link.modal && !link.picking)
    /** A run over the bare picture has the remote until OK or Back, but for the keys of the channel itself. */
    fun duringRun(key: KeyEvent): Boolean {
        if (!isRunning()) return false
        when (key.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> Unit
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) {
                    openingPress[0] = key.downTime
                    link.onRunEnds?.invoke(true)
                    if (!live) openControls()
                }
            else -> return false
        }
        return true
    }
    /** A quick second press, after the one that opened the controls and before focus is in them. */
    fun early(key: KeyEvent): Boolean {
        if (key.downTime == earlyPress[0]) return true
        if (!takesEarlyPress || key.action != KeyEvent.ACTION_DOWN || key.repeatCount != 0) return false
        // The rest of the press that opened them is no second one.
        if (key.downTime == openingPress[0] || link.hasFocus?.invoke() != false) return false
        when (key.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (link.onEarlySelect?.invoke() != true) toggle()
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT ->
                link.onEarlySideways?.invoke(key.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
            else -> return false
        }
        earlyPress[0] = key.downTime
        return true
    }
    if (tv && station != null) {
        // A Pause that a display mode switch sends stops here, as in the library player.
        // One that comes through the media session is stopped there.
        bindTransport(
            remember(transport) {
                fun(key: KeyEvent) =
                    DisplayModeSwitchGuard.shouldIgnorePauseKey(key, playWhenReady = !playback().paused) ||
                        duringRun(key) ||
                        vertical.handle(key.keyCode, key.action, key.repeatCount, key.isCanceled, key.eventTime - key.downTime) ||
                        sideways.handle(key.keyCode, key.action, key.repeatCount, key.isCanceled, key.eventTime - key.downTime) ||
                        early(key) || transport(key)
            },
        )
        DisposableEffect(transport) {
            val buttons = if (live) stream.mediaButtons else LiveMediaButtons.scheduled
            buttons.dispatch = transport
            if (live) stream.connectRemote(context)
            onDispose { if (buttons.dispatch === transport) buttons.dispatch = null }
        }
    }
    fun step(by: Int) {
        if (!tv) controls = true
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
    val rests = !tracks && active && !status.loading && !trouble && !viewer.drawer && !link.modal && !link.picking
    LaunchedEffect(rests, visible, banner, status.paused) {
        if (!rests || !(visible || banner) || accessibility.isTouchExplorationEnabled) return@LaunchedEffect
        // What the viewer opened stays while they pause. A TV's banner opened by itself.
        if (status.paused && (!tv || controls)) return@LaunchedEffect
        // Followed here, so that a press costs no new layout.
        snapshotFlow { interaction }.collectLatest {
            delay(if (tv) 5_000 else 4_000)
            controls = false
            banner = false
        }
    }
    LaunchedEffect(active, viewer.drawer, visible, asks, offerRetry) {
        if (tv && active && !viewer.drawer) {
            withFrameNanos { }
            when {
                offerRetry -> retryFocus
                !visible -> fullscreenFocus
                asks -> channelsFocus
                // The controls find their own place.
                else -> null
            }?.requestFocus()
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
        // The rest of the OK press that opened the controls is not a press on Pause.
        if (key.downTime == openingPress[0]) return@onPreviewKeyEvent true
        if (key.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
        interaction++
        when (liveRemoteAction(key.keyCode, key.repeatCount, visible)) {
            LiveRemoteAction.Next -> step(1)
            LiveRemoteAction.Previous -> step(-1)
            LiveRemoteAction.LastChannel -> viewer.previousChannel?.let(::pick)
            LiveRemoteAction.Controls -> {
                openingPress[0] = key.downTime
                openControls()
            }
            LiveRemoteAction.Info -> if (!asks) openControls(LiveControlsEntry.Info)
            LiveRemoteAction.Subtitles -> if (!asks) openControls(LiveControlsEntry.Subtitles)
            LiveRemoteAction.Audio -> if (!asks) openControls(LiveControlsEntry.Audio)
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
        val sheetWidth = if (!tv && active && !inline && !inWindow && viewer.drawer) channelSheetWidth(maxWidth) else 0.dp
        val tvListWidth = if (tv && active && viewer.drawer) LiveTvListMetrics.Width else 0.dp
        val showActionLabels = tv || maxWidth >= 680.dp
        val showGuideLabel = showActionLabels || (inline && maxWidth >= 350.dp)
        val showNext = inline || maxHeight >= 500.dp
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
            awaitStopped = awaitStopped,
            endsOnRebuild = endsOnRebuild,
            releases = rooms?.releases,
            inWindow = pictureInPicture?.coordinator?.isInPictureInPictureMode,
        )
        val top = if (inline) WindowInsets.statusBars.asPaddingValues().calculateTopPadding() else 0.dp
        val keyboard = if (inline) WindowInsets.ime.asPaddingValues().calculateBottomPadding() else 0.dp
        val height = minOf(maxWidth * 9 / 16, (maxHeight - top - keyboard).coerceAtLeast(0.dp) * .45f)
        val dockHeight = 72.dp
        val bottom = if (tv) 0.dp else maxOf(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(), bottomBar)
        if (showListing) {
            val safeListing = if (tv) Modifier else Modifier.navigationBarsPadding()
            Box(Modifier.fillMaxSize().then(safeListing).padding(bottom = if (dock) dockHeight + bottomBar else 0.dp)) {
                holder.SaveableStateProvider("guide") { listing(::watch) }
            }
        }
        if (opened != null) {
            Column(
                Modifier.align(Alignment.Center).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (opened == ChannelLinkState.Loading) TuningIndicator() else LostLinkNotice(opened)
                if (opened != ChannelLinkState.Loading) {
                    val focus = remember { FocusRequester() }
                    val canRetry = opened is ChannelLinkState.Failed
                    LiveAction(
                        stringResource(if (canRetry) R.string.common_retry else R.string.tv_player_backToGuide),
                        Modifier.focusRequester(focus),
                        tv = tv,
                    ) {
                        if (canRetry) viewer.retryLink(store, guide, requestPlay) else viewer.dismissMissingLink()
                    }
                    LaunchedEffect(opened) {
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
            // As on Apple TV, where the number and the state stand above the title.
            tv -> station.name
            trouble -> null
            status.tuning -> stringResource(R.string.tv_player_tuning)
            else -> stringResource(R.string.tv_player_live)
        }
        // A scheduled channel without a picture says what it waits for. The inline layout names it under the picture.
        val awaited = next?.takeIf { !live && !inline && scheduledStop == null && schedule.phase.waitsForNextProgram }
        val dockTitle = message?.let { stringResource(it.title) } ?: title.orEmpty()
        val screen = when {
            inWindow -> Modifier.fillMaxSize()
            dock -> Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = bottom + 6.dp).size(104.dp, 60.dp)
            inline -> Modifier.padding(top = top).fillMaxWidth().height(height)
            tvListWidth > 0.dp -> (maxWidth - tvListWidth).let { width ->
                Modifier.align(AbsoluteAlignment.TopRight).padding(top = LiveTvListMetrics.PictureTop).size(width, width * 9 / 16)
            }
            else -> Modifier.align(AbsoluteAlignment.CenterLeft).width(maxWidth - sheetWidth).fillMaxHeight()
                .then(if (!tv && viewer.drawer) Modifier.imePadding() else Modifier)
        }
        var controlsHeight by remember { mutableIntStateOf(0) }
        val density = LocalDensity.current
        val reach = if (tv && !asks) link.reachPx else if (active && !inline && visible && !viewer.drawer) {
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
                    ChannelNotice(stringResource(message.title), if (inWindow) null else listOfNotNull(
                        message.reason,
                        // The time of the next program says more than "soon".
                        message.detail.takeUnless { awaited != null && schedule.phase == ChannelPhase.BetweenPrograms }?.let { stringResource(it) },
                        awaited?.let { stringResource(R.string.tv_player_next, format.upNext(it)) },
                    ).joinToString("\n").ifEmpty { null })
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
                if (live) StreamVideo(stream, Modifier.fillMaxSize(), if (tv) TV_CAPTION_LIFT else CAPTION_LIFT) else scheduledVideo(format)
            }
            // The first frame can be there seconds before the channel plays.
            if (tv && status.tuning && !trouble) Box(Modifier.fillMaxSize().background(Color.Black))
            val waiting = status.loading && !trouble
            // Delay only interruptions to a running picture. A new station starts on a blank surface.
            val stalled = rememberPlayerSpinnerVisible(waiting && !status.tuning)
            if (waiting && (status.tuning || stalled) && !link.covered) {
                TuningIndicator(
                    // Clear of the timeline, which crosses the middle while the rows are open.
                    Modifier.align(Alignment.Center).offset(y = if (link.rowsOpen) (-96).dp else 0.dp),
                    compact = dock || !status.tuning, announced = status.tuning, stacked = tv,
                )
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
                if (!trouble) PauseAction(status, onToggle = { toggle() })
                LiveAction(stringResource(R.string.player_transport_close), icon = Icons.Rounded.Close, onClick = onClosePlayer)
            }
            // Back belongs to the listing, which may have a search to close before the player returns.
            return@BoxWithConstraints
        }
        backHandler(true) {
            when {
                viewer.drawer -> closeDrawer()
                isRunning() -> link.onRunEnds?.invoke(false)
                !tv && viewer.expanded -> viewer.expanded = false
                tv && visible && !asks && link.onBack?.invoke() == true -> interaction++
                tv && controls && !asks && !accessibility.isTouchExplorationEnabled -> controls = false
                tv -> closePlayer()
                else -> viewer.minimize(guide)
            }
        }
        Box(Modifier.controlsArea(inline, pictureEnd = height + top)) {
            if (!visible && tv) Box(Modifier.fillMaxSize().focusRequester(fullscreenFocus).focusable())
            // On a TV only while a channel can't play: there is always a message above it then.
            if ((if (tv) asks else visible || inline) && !viewer.drawer) {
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
                            LiveTvChannelTile(station, 38.dp)
                            Column(Modifier.weight(1f)) {
                                val range = program?.let { format.timeRange(it.startMs, it.endMs) }
                                val zone = if (range != null && format.showsZoneLine) format.zoneName() else null
                                if (narrowInline && range != null) {
                                    // Keep a stable slot for the clock when Go to live replaces Live.
                                    LiveText(channelName, color = Color.LightGray, size = 13)
                                    BasicText(listOfNotNull(range, zone).joinToString(" · "), style = TextStyle(Color.LightGray, 12.sp), maxLines = 2)
                                } else {
                                    LiveText(listOfNotNull(channelName, range, zone).joinToString("  ·  "), color = Color.LightGray, size = 13)
                                }
                                if (title != null) MarkedTitle(
                                    // "Live" at the end of this row says where the viewer is, and there is only one of them.
                                    program?.mark(at)?.takeUnless { it == ProgramMark.Live && atLive }, size = 11,
                                ) {
                                    LiveText(title, it, size = 17, bold = !unlisted, color = if (unlisted) Color.LightGray else Color.White)
                                }
                                if (next != null && showNext) {
                                    LiveText(stringResource(R.string.tv_player_next, next.heading), color = Color.LightGray, size = 13)
                                }
                                if (program != null) StationProgress(station, program, now)
                            }
                            if (awayFromLive) {
                                LiveAction(stringResource(R.string.tv_player_goLive), onClick = { goLive() })
                            } else if (atLive) LiveText(stringResource(R.string.tv_player_live), color = Color(0xFFFF6775), bold = true)
                        }
                    }
                    if (inline) Box(Modifier.weight(1f)) {
                        LiveChannels(viewer, store, state.lineup, format, now, ::pick, null, backHandler)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(controlGap)) {
                        // The same order as Apple TV: play on the left, channels and the rest on the right.
                        if (tv) {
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
                                onClick = onOpenGuide,
                            )
                            if (!inline) LiveAction(
                                stringResource(R.string.tv_player_channels),
                                Modifier.focusRequester(channelsFocus).then(labelWidth),
                                icon = Icons.AutoMirrored.Rounded.List, tv = tv, showLabel = showActionLabels, onClick = { openDrawer() },
                            )
                        }
                        if ((!live || captions.isNotEmpty()) && !trouble && !status.loading) {
                            LiveAction(
                                stringResource(if (live) R.string.player_tracks_subtitles else R.string.player_hud_tracks),
                                modifier = Modifier.widthIn(max = 176.dp),
                                icon = if (live) Icons.Rounded.ClosedCaption else Icons.Rounded.Tune,
                            ) {
                                tracks = true
                            }
                        }
                        if (!trouble) PauseAction(status, onToggle = { toggle() })
                        rooms?.pick?.takeUnless { tv }?.let {
                            LiveAction(stringResource(R.string.remote_devices_title), icon = RoomsIcon, onClick = it)
                        }
                        if (!tv) LiveAction(stringResource(if (inline) R.string.downloads_entry_expand else R.string.cast_remote_minimize),
                            icon = if (inline) Icons.Rounded.Fullscreen else Icons.Rounded.FullscreenExit) {
                            if (inline) viewer.expanded = true else if (viewer.expanded) viewer.expanded = false else viewer.minimize(guide)
                        }
                        LiveAction(stringResource(R.string.player_transport_close), icon = Icons.Rounded.Close, tv = tv, onClick = onClosePlayer)
                    }
                }
            }
        }
        if (tv && !asks) {
            tvControls(
                LiveTvControls(
                    station, status, program, next, title ?: channelName, now, store::serverNow, format,
                    visible = visible && !viewer.drawer, banner = banner && !visible && !viewer.drawer, listOpen = viewer.drawer,
                    skips = skips, limit = limit, link = link,
                    // Lambdas: two references to a local function are equal whatever they captured, so
                    // Compose would keep the last channel's, of the other kind of player.
                    actions = LiveTvActions(
                        playPause = { toggle() }, skip = { skip(it) }, span = { span() }, seekTo = { seekTo(it) },
                        goLive = { goLive() }, watch = { pick(it) },
                        openList = { choice, at ->
                            if (choice != null) viewer.listChoice = choice
                            viewer.listStart = at
                            if (choice == null) openDrawer() else openDrawer(overPicture = true, LiveListOpener.Card)
                        },
                        hide = { controls = false },
                        interact = { interaction++ },
                    ),
                ),
            )
        }
        // Long words in large text need more room than this small picture has. They cover the list instead of being cut off.
        if (inline) Box(
            Modifier.padding(top = top, bottom = maxOf(keyboard, bottom + InlineButtonsHeight)).fillMaxWidth().heightIn(min = height),
            content = panel,
        )
        if (tracks) LiveTrackMenu(viewer, captions.takeIf { live }) { tracks = false }
        if (tvListWidth > 0.dp) tvList(LiveTvList(station, now, format, { pick(it) }, { closeDrawer() }))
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
                LiveChannels(viewer, store, state.lineup, format, now, ::pick, ::closeDrawer, backHandler)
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

@Composable
private fun PauseAction(status: StreamStatus, onToggle: () -> Unit) {
    LiveAction(
        stringResource(if (status.paused) R.string.player_controls_play else R.string.player_controls_pause),
        icon = if (status.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
        onClick = onToggle,
    )
}
