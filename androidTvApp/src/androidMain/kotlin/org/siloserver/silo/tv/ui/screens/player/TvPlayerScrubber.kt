package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import android.os.SystemClock
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LiveSpan
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.isRightToLeftText
import org.siloserver.silo.domain.player.MarkerKind
import org.siloserver.silo.domain.player.MarkerTimeline

/**
 * Glass-capsule scrubber matching `iosApp/.../tvOS/TVPlayerScrubber.swift`.
 *
 * The Compose remote-key model differs from tvOS's `MoveCommand` /
 * `PressCapture` split: ACTION_DOWN repeats fire while a key is held, so we
 * derive "tap" vs "hold" from press duration (a single short press without
 * a long-press timer firing = tap; a held press triggers timeline auto-seek).
 *
 * - **Tap left/right** (idle): ±10 s quick skip via [onSkipBack] / [onSkipForward].
 * - **Tap left/right** (timeline scrub): ±10 s nudge of the in-flight preview.
 * - **Hold left/right**: enter timeline auto-seek at 1x on the shared
 *   [TvSeekRateLadder]; tap again to step the rate, as on tvOS.
 * - **OK / Select**: hold the picture and pick a place; again, jump to it.
 *   Playback goes on if it was playing when the picking began.
 * - **Back**: cancel the preview. **Down**: back to the buttons, except while
 *   a place is being picked.
 *
 * Visual layout is tvOS's at half scale: a bar of 3.5, 6 and 8 dp at rest, with
 * focus and while a place is picked, a puck of 11, 18 and 21 dp, and chapter
 * ticks as white verticals over the played fill.
 */
/**
 * Lightweight chapter marker. Mirrors `PlayerCore.ChapterInfo` on tvOS — name
 * + start time in seconds. Defined locally so the scrubber stays decoupled
 * from any specific ExoPlayer/Media3 chapter representation.
 */
data class ChapterInfo(
    val timeSec: Double,
    val title: String? = null,
)

/**
 * What a channel's timeline has besides: it covers a program, and only the part between [earliestSec] and [liveSec]
 * can be reached. All its places are on the player's own time line, which stands still while the bar's start moves.
 */
class TvChannelBar(
    /** Where the bar begins. */
    val startSec: Double,
    val earliestSec: Double,
    /** A red mark. Null on a channel that can't be rewound. */
    val liveSec: Double?,
    /** A live channel's own look. A scheduled one is a file, and looks like a film. */
    val isLive: Boolean,
    /** Under the bar: the moment shown at its start or picked, a note or what can be rewound to, and what is left. */
    val leading: String,
    val middle: String?,
    val trailing: String?,
    /** [middle] says why a press went no further, or how far behind live a picked place is: as plain as the time. */
    val isMiddleNote: Boolean = false,
    /** The speed of a run over the bare picture, which the timeline shows but does not drive. */
    val runRate: Int = 0,
)

internal fun playerScrubberLabelPosition(
    positionSec: Double,
    scrubPreviewSec: Double,
    isScrubbing: Boolean,
): Double = if (isScrubbing) scrubPreviewSec else positionSec

@Composable
fun TvPlayerScrubber(
    positionSec: Double,
    durationSec: Double,
    bufferedAheadSec: Double,
    isScrubbing: Boolean,
    scrubPreviewSec: Double,
    chapters: List<ChapterInfo>,
    cancelOnBlur: Boolean,
    /** The server's preview of [scrubPreviewSec], shown above the puck while scrubbing; null keeps the bar alone. */
    previewThumbnail: ImageBitmap? = null,
    // Detected markers: every occurrence of each kind gets a band on the
    // track. Mirrors tvOS TVPlayerScrubber.markerRegions.
    markers: MarkerTimeline = MarkerTimeline.EMPTY,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    // Resolved video intervals; a tap while scrubbing nudges the preview by
    // the same step the idle skip would take.
    skipBackSeconds: Int = 10,
    skipForwardSeconds: Int = 30,
    /** Whether a place can be picked now. */
    onBeginScrub: () -> Boolean,
    onUpdateScrub: (Double) -> Unit,
    onCommitScrub: () -> Unit,
    onCancelScrub: () -> Unit,
    onRequestFocus: FocusRequester,
    /**
     * Pauses for a place to be picked, and plays on afterwards. The controls
     * open on Pause, so a remote without a Play/Pause key has it one press away
     * and Center on the bar is free for this.
     */
    onPlayPause: () -> Unit,
    isPaused: Boolean,
    /** False in a Watch Party, where the picture goes on for the others while one member picks. */
    pausesToPick: Boolean = true,
    /** Tells a pause made for picking from one somebody asked for meanwhile, which stays. */
    playIntent: () -> Long = { 0L },
    /** The chapter under the playhead, named beside the time. */
    chapterTitle: String? = null,
    onMoveDownToTransport: (pressedAt: Long) -> Unit,
    onExitWhenIdle: () -> Unit,
    modifier: Modifier = Modifier,
    /** False while a player menu above the timeline owns focus (tvOS `.focusable(!isHUDPresented)`). */
    focusEnabled: Boolean = true,
    /** A channel's timeline: how much of it can be reached, and what stands under it. */
    channel: TvChannelBar? = null,
    /** By itself over the picture, where a bright one would swallow the line and the times. */
    overPicture: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    // Live preview value. The auto-seek loop below runs across recompositions, so
    // it must read the CURRENT preview (which onBeginScrub seeds from the playback
    // position and each tick advances) instead of the closure-captured parameter
    // value frozen at launch — otherwise continuous scanning never advances and a
    // commit seeks to ~0.
    val currentPreviewSec by rememberUpdatedState(scrubPreviewSec)

    val currentReachSec by rememberUpdatedState(channel?.liveSec)
    val currentEarliestSec by rememberUpdatedState(channel?.earliestSec ?: 0.0)

    // Trailing-edge auto-seek state. tvOS owns this in the scrubber view too.
    var isTimelineScrubbing by remember { mutableStateOf(false) }
    var autoSeekRate by remember { mutableStateOf(0) }
    // The picking paused the picture, so its end plays on.
    var pausedToPick by remember { mutableStateOf(false) }
    var intentOfPause by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()
    var autoSeekJob by remember { mutableStateOf<Job?>(null) }
    // Direction of a Left/Right press whose tap action is waiting for KeyUp.
    // tvOS classifies tap versus hold from the release (TVPressCaptureView),
    // so a hold never fires the ±10/30s skip on its way into auto-seek. The
    // first repeat clears this and starts the hold instead.
    var pendingTapDirection by remember { mutableStateOf(0) }

    val currentlyPaused by rememberUpdatedState(isPaused)
    val latestOnPlayPause by rememberUpdatedState(onPlayPause)
    // A channel's timeline moves under a run: the place is read against the one shown now.
    val latestOnUpdateScrub by rememberUpdatedState(onUpdateScrub)

    fun setRate(rate: Int) {
        autoSeekRate = rate
    }

    fun stopAutoSeek() {
        autoSeekJob?.cancel()
        autoSeekJob = null
        setRate(0)
    }

    fun beginAutoSeek(direction: Int) {
        if (!isScrubbing && !onBeginScrub()) return
        isTimelineScrubbing = true
        val sign = if (direction < 0) -1 else 1
        setRate(TvSeekRateLadder.BASE_RATE * sign)
        autoSeekJob?.cancel()
        autoSeekJob = scope.launch {
            // Delay first so onBeginScrub's position seed lands in
            // currentPreviewSec before the loop reads it (otherwise the first
            // update would overwrite the seed and scanning starts at ~0).
            delay(TvSeekRateLadder.TICK_MILLIS)
            // The loop owns the running position. Pulling the preview back
            // through recomposition each tick meant every tick advanced from
            // whatever the UI had last managed to draw — under 4K decode load
            // that lagged several ticks, so a chip reading 128× travelled at a
            // fraction of it. Mirrors the hidden-controls path, which keeps
            // its own counter for the same reason.
            var previewSec = currentPreviewSec
            var lastTickAt = SystemClock.elapsedRealtime()
            while (isActive) {
                val rate = autoSeekRate
                if (rate == 0) break
                val now = SystemClock.elapsedRealtime()
                val next = previewSec + TvSeekRateLadder.elapsedSeconds(rate, now - lastTickAt)
                val reach = currentReachSec
                previewSec = if (reach == null) clampTvScrubPreview(next, durationSec) else {
                    next.coerceIn(currentEarliestSec.coerceAtMost(reach), reach)
                }
                lastTickAt = now
                latestOnUpdateScrub(previewSec)
                delay(TvSeekRateLadder.TICK_MILLIS)
            }
        }
        // No sustained ramp on the focused bar: tvOS `beginTimelineAutoSeek`
        // holds the rate the press started at and leaves speed to taps.
    }

    fun bumpRate(delta: Int) {
        val next = TvSeekRateLadder.bumped(autoSeekRate, delta)
        if (next != autoSeekRate) setRate(next)
    }

    // Cancel any in-flight scrub on focus loss when the shell asks us to
    // (HUD opens, screen exit). Otherwise treat blur as commit.
    LaunchedEffect(isFocused) {
        if (!isFocused && (isScrubbing || isTimelineScrubbing)) {
            isTimelineScrubbing = false
            stopAutoSeek()
            if (cancelOnBlur) onCancelScrub() else onCommitScrub()
        }
    }

    fun playOn() {
        if (!pausedToPick) return
        pausedToPick = false
        if (currentlyPaused && playIntent() == intentOfPause) latestOnPlayPause()
    }

    // An external cancel (remote-key bridge Back, setControlsVisible(false))
    // clears the VM's isScrubbing without any key event or blur reaching this
    // composable — resync the local timeline state and kill the auto-seek loop
    // so it can't keep advancing a preview the VM already dropped.
    LaunchedEffect(isScrubbing) {
        if (!isScrubbing && isTimelineScrubbing) {
            isTimelineScrubbing = false
            stopAutoSeek()
        }
        // Cancelled, or the controls went.
        if (!isScrubbing) playOn()
    }

    val startSec = channel?.startSec ?: 0.0
    fun fraction(sec: Double): Float = if (durationSec > 0) ((sec - startSec) / durationSec).toFloat().coerceIn(0f, 1f) else 0f
    val labelPositionSec = playerScrubberLabelPosition(positionSec, scrubPreviewSec, isScrubbing)
    val totalProgress = fraction(labelPositionSec)
    val bufferedFrac = fraction(channel?.liveSec ?: (positionSec + bufferedAheadSec))
    val earliestFrac = if (channel?.liveSec != null) fraction(channel.earliestSec) else 0f
    // A run over the picture looks as it does on the timeline with focus.
    val isRunning = channel != null && channel.runRate != 0

    val trackHeight by animateDpAsState(
        targetValue = when {
            channel?.isLive == true -> if (isTimelineScrubbing || isFocused || isRunning) 7.dp else 4.dp
            isTimelineScrubbing -> 8.dp
            isFocused -> 6.dp
            else -> 3.5.dp
        },
        animationSpec = tween(120),
        label = "scrubberTrackHeight",
    )
    val puckSize by animateDpAsState(
        targetValue = when {
            channel?.isLive == true && (isTimelineScrubbing || isFocused || isRunning) -> 18.dp
            isTimelineScrubbing -> 21.dp
            isFocused -> 18.dp
            // White on gray alone is hard to read from the couch.
            else -> 11.dp
        },
        animationSpec = tween(120),
        label = "scrubberPuckSize",
    )

    val positionLabel = stringResource(CommonR.string.player_progress_position)
    val positionState = channel?.let { bar ->
        val behind = (bar.liveSec ?: labelPositionSec) - labelPositionSec
        if (behind > LiveSpan.AT_LIVE) stringResource(CommonR.string.tv_live_atPosition, formatScrubberTime(behind))
        else stringResource(CommonR.string.tv_player_live)
    } ?: stringResource(
        CommonR.string.player_progress_positionState,
        formatScrubberTime(labelPositionSec), formatScrubberTime(durationSec),
    )
    val skipBackLabel = pluralStringResource(CommonR.plurals.player_controls_skipBack, skipBackSeconds, skipBackSeconds)
    val skipForwardLabel = pluralStringResource(CommonR.plurals.player_controls_skipForward, skipForwardSeconds, skipForwardSeconds)

    // The bar sits above its clock row, as on tvOS: elapsed and the chapter on
    // the left, time left on the right.
    Column(modifier = modifier) {
        Box(modifier = Modifier.fillMaxWidth().height(28.dp)) {

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.Center)
                .requiredHeight(28.dp)
                .focusRequester(onRequestFocus)
                .semantics {
                    contentDescription = positionLabel
                    stateDescription = positionState
                    // TalkBack moves the timeline with its own gestures and actions.
                    progressBarRangeInfo = ProgressBarRangeInfo(totalProgress, 0f..1f)
                    setProgress { fraction ->
                        val forward = fraction > totalProgress
                        if (fraction != totalProgress) if (forward) onSkipForward() else onSkipBack()
                        true
                    }
                    customActions = listOf(
                        CustomAccessibilityAction(skipBackLabel) { onSkipBack(); true },
                        CustomAccessibilityAction(skipForwardLabel) { onSkipForward(); true },
                    )
                }
                .focusable(enabled = focusEnabled, interactionSource = interactionSource)
                .onPreviewKeyEvent { event ->
                    val isDown = event.type == KeyEventType.KeyDown
                    val isUp = event.type == KeyEventType.KeyUp
                    val nativeRepeat = event.nativeKeyEvent.repeatCount
                    when (event.key) {
                        Key.DirectionLeft, Key.DirectionRight -> {
                            val direction = if (event.key == Key.DirectionLeft) -1 else 1
                            if (isUp) {
                                // Release before the first repeat: this was a
                                // tap. An interval skip in idle, a nudge of the
                                // in-flight preview, or a rate bump in auto-seek.
                                if (pendingTapDirection == direction) {
                                    pendingTapDirection = 0
                                    when {
                                        autoSeekRate != 0 -> bumpRate(direction)
                                        // Nudges match the transport skips,
                                        // mirroring tvOS scrubForwardStep /
                                        // scrubBackwardStep.
                                        isTimelineScrubbing -> onUpdateScrub(
                                            scrubPreviewSec + if (direction < 0) {
                                                -skipBackSeconds.toDouble()
                                            } else {
                                                skipForwardSeconds.toDouble()
                                            },
                                        )
                                        direction < 0 -> onSkipBack()
                                        else -> onSkipForward()
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                return@onPreviewKeyEvent false
                            }
                            if (!isDown) return@onPreviewKeyEvent false
                            // First repeat (count==1) marks "long-press": engage
                            // timeline auto-seek and forget the pending tap so
                            // the hold does not also skip on the way in.
                            if (nativeRepeat == 1) {
                                pendingTapDirection = 0
                                if (autoSeekRate == 0) beginAutoSeek(direction)
                                return@onPreviewKeyEvent true
                            }
                            if (nativeRepeat > 1) return@onPreviewKeyEvent true
                            pendingTapDirection = direction
                            true
                        }
                        Key.DirectionDown -> {
                            if (isTimelineScrubbing || isScrubbing) {
                                true
                            } else if (isDown) {
                                onMoveDownToTransport(event.nativeKeyEvent.downTime)
                                true
                            } else false
                        }
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                            if (isUp) {
                                stopAutoSeek()
                                if (isTimelineScrubbing || isScrubbing) {
                                    isTimelineScrubbing = false
                                    // First: a pick that restarts the stream keeps it as it was, playing or paused.
                                    playOn()
                                    onCommitScrub()
                                } else if (onBeginScrub()) {
                                    if (pausesToPick && !isPaused) {
                                        pausedToPick = true
                                        onPlayPause()
                                        intentOfPause = playIntent()
                                    }
                                    isTimelineScrubbing = true
                                }
                                true
                            } else if (isDown) true else false
                        }
                        // On a channel the screen itself takes Back, one level at a time.
                        Key.Back, Key.Escape -> if (channel != null) false else {
                            if (isDown) {
                                if (isTimelineScrubbing || isScrubbing) {
                                    isTimelineScrubbing = false
                                    stopAutoSeek()
                                    onCancelScrub()
                                    true
                                } else {
                                    onExitWhenIdle()
                                    true
                                }
                            } else false
                        }
                        else -> false
                    }
                },
        ) {
            val barWidthDp = maxWidth
            val density = LocalDensity.current
            val barWidthPx = with(density) { barWidthDp.toPx() }
            val puckSizePx = with(density) { puckSize.toPx() }

            // Track, buffered-ahead and played fill, then marker bands and a
            // tick for each chapter over them. The values are tvOS's
            // `TVPlayerTimelineTrack` and `LiveTVTimeline`.
            val isLive = channel?.isLive == true
            val reachAlpha = when {
                isLive -> 0.30f
                isTimelineScrubbing -> 0.48f
                isFocused -> 0.35f
                else -> 0.24f
            }
            // Full white only with focus, so the bar reads as lit or not from across a room.
            val playedAlpha = if (isLive || isFocused || isTimelineScrubbing || overPicture) 1f else 0.7f
            val bandAlpha = if (isTimelineScrubbing || isFocused) 0.45f else 0.34f
            val markerBands = if (durationSec > 0 && !overPicture) {
                MarkerKind.entries.flatMap { kind ->
                    markers.ranges(kind).map { range ->
                        Triple(
                            (range.start / durationSec).toFloat().coerceIn(0f, 1f),
                            (range.end / durationSec).toFloat().coerceIn(0f, 1f),
                            markerBandColor(kind).copy(alpha = bandAlpha),
                        )
                    }
                }
            } else {
                emptyList()
            }
            val ticks = if (durationSec > 0 && !overPicture) {
                val reach = channel?.liveSec
                chapters.map {
                    TvTimelineTick(((it.timeSec - startSec) / durationSec).toFloat(), hasAired = reach == null || it.timeSec <= reach)
                }
            } else {
                emptyList()
            }
            val tickWidth = if (isTimelineScrubbing) 2.dp else 1.5.dp
            val reachFrac = channel?.liveSec?.takeIf { !isLive && durationSec > 0 }?.let(::fraction)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .align(Alignment.Center),
            ) {
                if (overPicture) {
                    val edge = 1.5.dp.toPx()
                    drawRoundRect(
                        Color.Black.copy(alpha = 0.45f),
                        topLeft = Offset(-edge, -edge),
                        size = Size(size.width + 2 * edge, size.height + 2 * edge),
                        cornerRadius = CornerRadius(size.height),
                    )
                }
                drawTvTrack(
                    // What has yet to air on a scheduled channel is barely there.
                    track = Color.White.copy(alpha = if (reachFrac != null) 0.12f else reachAlpha),
                    reach = reachFrac?.let { it to Color.White.copy(alpha = reachAlpha) },
                    buffered = Color.White.copy(alpha = if (isLive) 0.42f else 0.28f)
                        .takeIf { isLive || channel == null },
                    bufferedFraction = bufferedFrac.coerceAtLeast(totalProgress),
                    played = Color.White.copy(alpha = playedAlpha),
                    playedFraction = totalProgress,
                    fromFraction = if (isLive) earliestFrac else 0f,
                    bands = markerBands,
                    ticks = ticks,
                    tickWidth = tickWidth.toPx(),
                    tickRise = 3.5.dp.toPx(),
                )
            }

            channel?.liveSec?.takeIf { durationSec > 0 }?.let { live ->
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset { IntOffset((barWidthPx * fraction(live) - 1.5.dp.toPx()).roundToInt(), 0) }
                        // By itself over the picture, a scheduled channel's mark is short.
                        .size(width = 3.dp, height = if (overPicture && !isLive) 10.dp else 28.dp)
                        .background(LiveRed, CircleShape),
                )
            }

            // The playhead always shows, small until the bar has focus. A
            // ring sets it apart from the played part while it can be moved.
            val halo = when {
                isLive && (isTimelineScrubbing || isFocused || isRunning) -> 3.5.dp to 0.28f
                !isLive && isTimelineScrubbing -> 4.dp to 0.55f
                else -> null
            }
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset {
                        IntOffset(
                            x = (barWidthPx * totalProgress - puckSizePx / 2f).roundToInt(),
                            y = 0,
                        )
                    }
                    .size(puckSize)
                    .drawBehind {
                        if (halo == null) return@drawBehind
                        val (width, alpha) = halo
                        // tvOS strokes the edge of a film's puck and stands clear of a live one's.
                        val radius = size.minDimension / 2 + if (isLive) width.toPx() / 2 else 0f
                        drawCircle(Color.White.copy(alpha = alpha), radius = radius, style = Stroke(width.toPx()))
                    }
                    .background(Color.White, CircleShape),
            )

            // The server's preview of the target in a card with its time,
            // above the puck, after tvOS
            // `TVScrubPreviewLayer`. It overlays the overlay's text rather
            // than taking layout space, so it comes and goes without moving it.
            if (isScrubbing && previewThumbnail != null) {
                var cardSize by remember { mutableStateOf(IntSize.Zero) }
                val liftPx = with(density) { 22.dp.toPx() }
                val cardShape = RoundedCornerShape(10.dp)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .wrapContentSize(unbounded = true)
                        .onSizeChanged { cardSize = it }
                        .offset {
                            val maxX = (barWidthPx - cardSize.width).roundToInt().coerceAtLeast(0)
                            val x = (barWidthPx * totalProgress - cardSize.width / 2f).roundToInt().coerceIn(0, maxX)
                            // Centred on the bar before the offset: lift the
                            // bottom edge [liftPx] above the bar's middle.
                            IntOffset(x, -(liftPx + cardSize.height / 2f).roundToInt())
                        }
                        .shadow(9.dp, cardShape, clip = false)
                        .clip(cardShape)
                        .background(TvPlayerChrome.PanelGlass)
                        .border(1.dp, TvPlayerChrome.GlassStroke, cardShape)
                        .padding(5.dp),
                ) {
                    Image(
                        bitmap = previewThumbnail,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(160.dp, 90.dp)
                            .clip(RoundedCornerShape(7.dp)),
                    )
                    Text(
                        text = formatScrubberTime(scrubPreviewSec),
                        style = TvPlayerType.TimeRow,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            // The speed of a run, after tvOS `timelineAutoSeekChip`: at the
            // end of the timeline, clear of the preview. A live channel says it
            // beside the time.
            if (autoSeekRate != 0 && !isLive) {
                TvScrubberAutoSeekChip(rate = autoSeekRate, modifier = Modifier.align(Alignment.TopEnd).offset(y = (-17).dp))
            }
        }
        }

        val timeStyle = TvPlayerType.TimeRow.copy(color = Color.White, shadow = TvPlayerChrome.TextShadow.takeIf { overPicture })
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val liveRate = if (channel?.isLive != true) 0 else if (autoSeekRate != 0) autoSeekRate else channel.runRate
            if (liveRate != 0) {
                Icon(
                    imageVector = if (liveRate < 0) Icons.Filled.FastRewind else Icons.Filled.FastForward,
                    contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp),
                )
                Text(text = "${abs(liveRate)}x", style = timeStyle, modifier = Modifier.padding(start = 6.dp, end = 11.dp)) // i18n-ignore
            }
            Text(text = channel?.leading ?: formatScrubberTime(labelPositionSec), style = timeStyle)
            val beside = if (channel != null) channel.middle else chapterTitle
            if (beside != null) {
                Text(
                    text = beside,
                    style = if (channel?.isMiddleNote == true) timeStyle else {
                        timeStyle.copy(fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.76f))
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 11.dp).weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            // In an Arabic sentence the "−" would move to the far end of the
            // time, so right-to-left text keeps the time in its own run.
            val remaining = if (channel != null) channel.trailing.orEmpty() else {
                formatRemainingTime((durationSec - labelPositionSec).coerceAtLeast(0.0))
                    .let { if (isRightToLeftText()) "\u2066$it\u2069" else it } // i18n-ignore: isolate marks
            }
            Text(text = remaining, style = timeStyle, modifier = Modifier.padding(start = 11.dp))
        }
    }
}

internal val LiveRed = Color(0xFFFF4A4F)

/** TheIntroDB's segment palette (Tailwind v4 400 shades), shared by every Silo client. */
private fun markerBandColor(kind: MarkerKind): Color = when (kind) {
    MarkerKind.Intro -> Color(0xFF51A2FF)
    MarkerKind.Recap -> Color(0xFFFF8904)
    MarkerKind.Credits -> Color(0xFFC27AFF)
    MarkerKind.Preview -> Color(0xFF00D3F2)
}

private class TvTimelineTick(val fraction: Float, val hasAired: Boolean)

/** One capsule for each layer, then the bands, and a tick at each chapter that stands a little taller than the bar. */
private fun DrawScope.drawTvTrack(
    track: Color,
    /** On a scheduled channel, how far it has come. */
    reach: Pair<Float, Color>?,
    buffered: Color?,
    bufferedFraction: Float,
    played: Color,
    playedFraction: Float,
    /** What lies before it is gone. */
    fromFraction: Float,
    bands: List<Triple<Float, Float, Color>>,
    ticks: List<TvTimelineTick>,
    tickWidth: Float,
    tickRise: Float,
) {
    val radius = CornerRadius(size.height / 2f)
    fun fill(color: Color, from: Float, to: Float) {
        if (to <= from) return
        clipRect(left = from * size.width, top = 0f, right = to * size.width, bottom = size.height) {
            drawRoundRect(color = color, cornerRadius = radius)
        }
    }
    drawRoundRect(color = track, cornerRadius = radius)
    reach?.let { (fraction, color) -> fill(color, 0f, fraction) }
    // Beside the played part, not under it: at rest that lets the picture through.
    buffered?.let { fill(it, maxOf(playedFraction, fromFraction), bufferedFraction) }
    fill(played, fromFraction, playedFraction)
    bands.forEach { (from, to, color) -> fill(color, from, to) }
    ticks.forEach { tick ->
        if (tick.fraction <= 0.001f || tick.fraction > 1f) return@forEach
        drawRect(
            color = Color.White.copy(alpha = if (tick.hasAired) 0.85f else 0.28f),
            topLeft = Offset(tick.fraction * size.width - 0.5.dp.toPx(), -tickRise),
            size = Size(tickWidth, size.height + 2 * tickRise),
        )
    }
}

@Composable
private fun TvScrubberAutoSeekChip(rate: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .shadow(8.dp, RoundedCornerShape(percent = 50), clip = false)
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.White)
            .padding(horizontal = 9.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = if (rate < 0) Icons.Filled.FastRewind else Icons.Filled.FastForward,
            contentDescription = null,
            tint = Color.Black,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = "${abs(rate)}x", // i18n-ignore
            color = Color.Black,
            maxLines = 1,
            softWrap = false,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
        )
    }
}

internal fun formatScrubberTime(seconds: Double): String = formatTimelineClock(seconds)

private fun formatRemainingTime(secondsRemaining: Double): String =
    "−${formatTimelineClock(secondsRemaining.coerceAtLeast(0.0))}"

internal fun formatTimelineClock(seconds: Double): String {
    if (seconds <= 0 || seconds.isNaN()) return LocaleFormat.clock(0, 0, 0)
    val total = seconds.toInt()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return LocaleFormat.clock(h, m, s)
}
