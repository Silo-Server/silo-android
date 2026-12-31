package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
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
 * Visual layout follows the spec: 7 dp track unfocused → 12 dp during
 * timeline scrub, 30 dp puck unfocused → 42 dp focused/scrubbing, chapter
 * ticks rendered as 3 dp white verticals on top of the played fill.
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

/** What a channel's timeline has besides: it covers a program, and only the part between these can be reached. */
class TvChannelBar(
    val earliestSec: Double,
    /** A red mark. Null on a channel that can't be rewound. */
    val liveSec: Double?,
    /** Under the bar: the moment shown at its start or picked, a note or what can be rewound to, and what is left. */
    val leading: String,
    val middle: String?,
    val trailing: String?,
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
    onBeginScrub: () -> Unit,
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

    fun setRate(rate: Int) {
        autoSeekRate = rate
    }

    fun stopAutoSeek() {
        autoSeekJob?.cancel()
        autoSeekJob = null
        setRate(0)
    }

    fun beginAutoSeek(direction: Int) {
        if (!isScrubbing) onBeginScrub()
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
                previewSec = clampTvScrubPreview(
                    previewSec + TvSeekRateLadder.elapsedSeconds(rate, now - lastTickAt),
                    currentReachSec ?: durationSec,
                ).coerceAtLeast(currentEarliestSec)
                lastTickAt = now
                onUpdateScrub(previewSec)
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

    // An external cancel (remote-key bridge Back, setControlsVisible(false))
    // clears the VM's isScrubbing without any key event or blur reaching this
    // composable — resync the local timeline state and kill the auto-seek loop
    // so it can't keep advancing a preview the VM already dropped.
    LaunchedEffect(isScrubbing) {
        if (!isScrubbing && isTimelineScrubbing) {
            isTimelineScrubbing = false
            stopAutoSeek()
        }
        // However it ended: picked, cancelled, or the controls went.
        if (!isScrubbing && pausedToPick) {
            pausedToPick = false
            if (currentlyPaused && playIntent() == intentOfPause) latestOnPlayPause()
        }
    }

    val totalProgress = if (durationSec > 0) {
        ((if (isScrubbing) scrubPreviewSec else positionSec) / durationSec)
            .toFloat().coerceIn(0f, 1f)
    } else 0f
    val labelPositionSec = playerScrubberLabelPosition(positionSec, scrubPreviewSec, isScrubbing)
    val bufferedFrac = if (durationSec > 0) {
        ((channel?.liveSec ?: (positionSec + bufferedAheadSec)) / durationSec).toFloat().coerceIn(0f, 1f)
    } else 0f
    val earliestFrac = if (channel?.liveSec != null && durationSec > 0) {
        (channel.earliestSec / durationSec).toFloat().coerceIn(0f, 1f)
    } else 0f

    val trackHeight by animateDpAsState(
        targetValue = when {
            isTimelineScrubbing -> 7.dp
            isFocused -> 5.dp
            else -> 4.dp
        },
        animationSpec = tween(120),
        label = "scrubberTrackHeight",
    )
    val puckSize by animateDpAsState(
        targetValue = when {
            isTimelineScrubbing -> 21.dp
            isFocused -> 19.dp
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
                            // A hold that began over the picture arrives here later on.
                            if (nativeRepeat == 1 || (nativeRepeat > 1 && channel != null && autoSeekRate == 0)) {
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
                                    onCommitScrub()
                                } else {
                                    if (pausesToPick && !isPaused) {
                                        pausedToPick = true
                                        onPlayPause()
                                        intentOfPause = playIntent()
                                    }
                                    isTimelineScrubbing = true
                                    onBeginScrub()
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

            // Track, buffered-ahead and played fill, then marker bands over them,
            // drawn as one segmented bar: chapter starts become 2dp gaps rather
            // than ticks.
            val trackAlpha = when {
                isTimelineScrubbing -> 0.45f
                isFocused -> 0.32f
                else -> 0.22f
            }
            val bandAlpha = if (isTimelineScrubbing || isFocused) 0.45f else 0.34f
            val markerBands = if (durationSec > 0) {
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
            val chapterFractions = if (durationSec > 0) {
                chapters.map { (it.timeSec / durationSec).toFloat() }
            } else {
                emptyList()
            }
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
                        topLeft = androidx.compose.ui.geometry.Offset(-edge, -edge),
                        size = androidx.compose.ui.geometry.Size(size.width + 2 * edge, size.height + 2 * edge),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height),
                    )
                }
                drawTvSegmentedTrack(
                    chapterFractions = chapterFractions,
                    trackColor = Color.White.copy(alpha = trackAlpha),
                    bufferedColor = Color.White.copy(alpha = if (channel == null) 0.20f else 0.26f),
                    playedColor = TvPlayerChrome.Paper,
                    playedFraction = totalProgress,
                    fromFraction = earliestFrac,
                    bufferedFraction = bufferedFrac.coerceAtLeast(totalProgress),
                    bands = markerBands,
                )
            }

            channel?.liveSec?.takeIf { durationSec > 0 }?.let { live ->
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset { IntOffset((barWidthPx * (live / durationSec).coerceIn(0.0, 1.0) - 1.5.dp.toPx()).roundToInt(), 0) }
                        .size(width = 3.dp, height = 28.dp)
                        .background(LiveRed, CircleShape),
                )
            }

            // The playhead always shows, small until the bar has focus.
            if (channel == null || channel.liveSec != null) {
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
                        .background(Color.White, CircleShape),
                )
            }

            // Auto-seek chip, after tvOS `timelineAutoSeekChip`: a small white
            // pill with the direction glyph and rate, riding above the puck so
            // the eye stays on the playhead. Kept inside the bar's width so it
            // never hangs off either end. The bar's puck and clocks already
            // show where the preview is, so the full [TvHoldSeekIndicator]
            // overlay stays reserved for the hidden-controls session where
            // nothing else is on screen.
            // The server's preview of the target in a card with its time,
            // above the puck (and the auto-seek chip), after tvOS
            // `TVScrubPreviewLayer`. It overlays the overlay's text rather
            // than taking layout space, so it comes and goes without moving it.
            if (isScrubbing && previewThumbnail != null) {
                var cardSize by remember { mutableStateOf(IntSize.Zero) }
                val liftPx = with(density) { (if (autoSeekRate != 0) 52.dp else 22.dp).toPx() }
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
                        style = TvPlayerType.Time,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            if (autoSeekRate != 0) {
                var chipWidthPx by remember { mutableStateOf(0) }
                val chipLiftPx = with(density) { 40.dp.roundToPx() }
                TvScrubberAutoSeekChip(
                    rate = autoSeekRate,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .onSizeChanged { chipWidthPx = it.width }
                        .offset {
                            val maxX = (barWidthPx - chipWidthPx).roundToInt().coerceAtLeast(0)
                            val x = (barWidthPx * totalProgress - chipWidthPx / 2f)
                                .roundToInt()
                                .coerceIn(0, maxX)
                            IntOffset(x, -chipLiftPx)
                        },
                )
            }
        }
        }

        val timeStyle = if (overPicture) TvPlayerType.Time.copy(shadow = TvPlayerChrome.TextShadow) else TvPlayerType.Time
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = channel?.leading ?: formatScrubberTime(labelPositionSec), style = timeStyle)
            val beside = if (channel != null) channel.middle else chapterTitle
            if (beside != null) {
                Text(
                    text = beside,
                    style = timeStyle.copy(fontWeight = FontWeight.Medium, color = TvPlayerChrome.Paper.copy(alpha = 0.76f)),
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

/**
 * The bar as segments split at chapter starts. A start too close to the one
 * before it, or to the end of the bar, gets no gap of its own.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTvSegmentedTrack(
    chapterFractions: List<Float>,
    trackColor: Color,
    bufferedColor: Color,
    playedColor: Color,
    playedFraction: Float,
    bufferedFraction: Float,
    /** What lies before it is gone. */
    fromFraction: Float,
    bands: List<Triple<Float, Float, Color>>,
) {
    val width = size.width
    val height = size.height
    val radius = androidx.compose.ui.geometry.CornerRadius(height / 2f)
    val gap = 2.dp.toPx()
    // Not taken from the bar's height: that grows on focus and during a seek,
    // and the marks on show must not change with it.
    val minSegment = gap * 2f
    val edges = buildList {
        add(0f)
        chapterFractions.sorted().map { it * width }.forEach { start ->
            if (start - last() >= minSegment && width - start >= minSegment) add(start)
        }
        add(width)
    }
    val segments = edges.zipWithNext()
    segments.forEachIndexed { index, (rawStart, rawEnd) ->
        val start = if (index == 0) rawStart else rawStart + gap / 2f
        val end = if (index == segments.lastIndex) rawEnd else rawEnd - gap / 2f
        val topLeft = androidx.compose.ui.geometry.Offset(start, 0f)
        val segmentSize = androidx.compose.ui.geometry.Size(end - start, height)
        fun fill(color: Color, untilX: Float, fromX: Float = start) {
            if (untilX <= fromX) return
            clipRect(left = fromX, top = 0f, right = untilX.coerceAtMost(end), bottom = height) {
                drawRoundRect(color = color, topLeft = topLeft, size = segmentSize, cornerRadius = radius)
            }
        }
        drawRoundRect(color = trackColor, topLeft = topLeft, size = segmentSize, cornerRadius = radius)
        val reached = maxOf(start, fromFraction * width)
        fill(bufferedColor, bufferedFraction * width, fromX = reached)
        fill(playedColor, playedFraction * width, fromX = reached)
        bands.forEach { (from, to, color) -> fill(color, untilX = to * width, fromX = maxOf(start, from * width)) }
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
