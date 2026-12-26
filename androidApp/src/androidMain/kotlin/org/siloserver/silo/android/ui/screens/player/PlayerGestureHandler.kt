package org.siloserver.silo.android.ui.screens.player

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import org.siloserver.silo.android.ui.components.SeekIntervalIcon
import org.siloserver.silo.common.R as CommonR
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Gesture handler overlay for the video player.
 *
 * Supported gestures:
 * - Single tap center: toggle controls visibility
 * - Double-tap left 35% zone: skip back by the video interval (with a flash badge)
 * - Double-tap right 35% zone: skip forward by the video interval (with a flash badge)
 * - Hold: temporary 2x playback while held
 * - Two-finger pinch: step video gravity — pinch-out steps Fit -> Fill ->
 *   Stretch, pinch-in steps back, clamped at both ends (iOS parity)
 * - Vertical swipe in the left edge zone: screen brightness, for this window only,
 *   with the same HUD and travel as volume. The system level never changes and
 *   returns when the player closes
 * - Vertical swipe in the right edge zone: volume adjustment, anchored to the
 *   level at touch-down, shown in a level HUD at the top (clear of the thumb)
 *   and ticked on every volume step
 * - Vertical swipe down in the center: dismiss the player (iOS
 *   MobilePlayerGestureLayer parity — evaluated on release, mostly-vertical
 *   drags over 140dp only; no velocity check). A "Pull down to close" hint
 *   turns into "Release to close" once releasing would dismiss.
 * Hold, drag and pinch share one owner per touch (see [PlayerGestureOwnership]),
 * so a thumb that slips while it holds 2x keeps 2x.
 * Each gesture also answers with a haptic when it takes effect.
 * Large seeks are intentionally handled only by the visible timeline. This
 * matches Silo Apple and avoids an invisible full-screen gesture committing a
 * surprising seek while the user intended to dismiss or adjust an edge.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerGestureHandler(
    onToggleControls: () -> Unit,
    onSkipForward: () -> Unit,
    onSkipBackward: () -> Unit,
    // When false (a Watch Party guest without seek authority), the outer
    // double-tap skip bands fall through to a controls toggle rather than
    // firing a gated no-op skip and flashing a "+10s" badge that lies about a
    // position that never moves. Mirrors PlayerControls' seekEnabled gating.
    seekEnabled: Boolean = true,
    // Resolved video intervals, shown in the double-tap flash badge.
    skipBackSeconds: Int = PlayerViewModel.LEGACY_VIDEO_SEEK_INTERVALS.backSeconds,
    skipForwardSeconds: Int = PlayerViewModel.LEGACY_VIDEO_SEEK_INTERVALS.forwardSeconds,
    // Null while 2x can't play (a Watch Party, a Remote group, or paused): a hold then leaves the touch free.
    onFastForwardHold: ((Boolean) -> Unit)? = null,
    // Called once per completed pinch: true = pinch-out (step toward
    // fill/stretch), false = pinch-in (step back toward fit).
    onPinchVideoGravity: (Boolean) -> Unit = {},
    // The level on screen now, read as a left-edge drag starts.
    currentBrightness: () -> Float = { 0.5f },
    onSetBrightness: (Float) -> Unit = {},
    onDismiss: () -> Unit = {},
    // Swipe-down-to-dismiss is suppressed until playback is actually established.
    // During the initial open the media is still loading, and a downward edge
    // swipe that drifts inward would otherwise be read as "close the
    // player" — which then strands the user (Jim, Fold).
    dismissEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    val currentSeekEnabled by rememberUpdatedState(seekEnabled)
    val currentFastForwardHold by rememberUpdatedState(onFastForwardHold)
    val latestBrightness by rememberUpdatedState(currentBrightness)
    val latestSetBrightness by rememberUpdatedState(onSetBrightness)
    val currentSkipBackSeconds by rememberUpdatedState(skipBackSeconds)
    val currentSkipForwardSeconds by rememberUpdatedState(skipForwardSeconds)
    // The tap detector is created once (keyed on Unit): read the latest skip
    // actions, or a double-tap runs one built from an old composition.
    val currentOnSkipForward by rememberUpdatedState(onSkipForward)
    val currentOnSkipBackward by rememberUpdatedState(onSkipBackward)
    // Same reason as seekEnabled: the vertical-drag coroutine is created once
    // (keyed on Unit), so read the latest dismiss gate through rememberUpdatedState
    // — otherwise a value captured while buffering would stick after playback.
    val currentDismissEnabled by rememberUpdatedState(dismissEnabled)

    var suppressTapAfterFastForwardHold by remember { mutableStateOf(false) }
    val ownership = remember { PlayerGestureOwnership() }
    val density = LocalDensity.current
    val systemBars by rememberUpdatedState(WindowInsets.systemBarsIgnoringVisibility)

    // Double-tap skip feedback (iOS MobilePlayerGestureLayer skipFlash parity):
    // the badge appears instantly, holds 700ms, then fades out. The nonce makes
    // rapid re-taps restart the hold timer; the retained copy keeps content
    // rendered through the exit fade (same pattern as the Up Next card).
    var skipFlash by remember { mutableStateOf<SkipFlash?>(null) }
    var retainedSkipFlash by remember { mutableStateOf<SkipFlash?>(null) }
    var skipFlashNonce by remember { mutableLongStateOf(0L) }
    LaunchedEffect(skipFlash) {
        if (skipFlash != null) {
            retainedSkipFlash = skipFlash
            delay(SkipFlashHoldMs)
            skipFlash = null
        } else {
            delay(220)
            retainedSkipFlash = null
        }
    }

    // Level HUD: shown while an edge drag changes brightness or volume,
    // lingering briefly after release so the final level can be read.
    var levelDragActive by remember { mutableStateOf(false) }
    var levelHudVisible by remember { mutableStateOf(false) }
    var levelHudMode by remember { mutableStateOf(VerticalDragMode.Volume) }
    var levelHudLevel by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(levelDragActive) {
        if (!levelDragActive) {
            delay(LevelHudLingerMs)
            levelHudVisible = false
        }
    }

    // Swipe-down-to-dismiss hint: drag progress toward the threshold (0 = no
    // hint) and whether releasing now would close the player.
    var dismissProgress by remember { mutableFloatStateOf(0f) }
    var dismissArmed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                // iOS videoGravityPinchGesture parity: accumulate the scale
                // over the whole gesture and evaluate ONCE on release — one
                // directional step per pinch, with a dead zone between the
                // pinch-in and pinch-out thresholds.
                awaitEachGesture {
                    // The outermost handler's Initial pass comes before the
                    // other gestures see the touch, so each one starts clean.
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    ownership.reset()
                    suppressTapAfterFastForwardHold = false
                    var zoomAccumulator = 1f
                    var isPinch = false
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2 && ownership.claim(PlayerGestureOwnership.Gesture.Pinch)) {
                            isPinch = true
                            val first = pressed[0]
                            val second = pressed[1]
                            val previousDistance = pointerDistance(first.previousPosition, second.previousPosition)
                            val currentDistance = pointerDistance(first.position, second.position)
                            if (previousDistance > 0f && currentDistance > 0f) {
                                zoomAccumulator *= currentDistance / previousDistance
                            }
                            // Keep two-finger events away from the seek /
                            // brightness drag detectors below.
                            pressed.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (isPinch) {
                        when {
                            zoomAccumulator > PinchGravityThreshold -> {
                                view.performGestureHaptic(GestureHaptic.PinchStep)
                                onPinchVideoGravity(true)
                            }
                            zoomAccumulator < 1f / PinchGravityThreshold -> {
                                view.performGestureHaptic(GestureHaptic.PinchStep)
                                onPinchVideoGravity(false)
                            }
                        }
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        var hold: ((Boolean) -> Unit)? = null
                        coroutineScope {
                            val holdJob = launch {
                                delay(500)
                                // Moves arrive with the next frame. After a stall the
                                // timer can beat them, and would take a swipe for a hold.
                                withFrameNanos { }
                                val start = currentFastForwardHold ?: return@launch
                                if (!ownership.claim(PlayerGestureOwnership.Gesture.Hold)) return@launch
                                hold = start
                                view.performGestureHaptic(GestureHaptic.HoldStart)
                                start(true)
                            }
                            try {
                                tryAwaitRelease()
                            } finally {
                                holdJob.cancel()
                                hold?.let { release ->
                                    suppressTapAfterFastForwardHold = true
                                    release(false)
                                }
                            }
                        }
                    },
                    onTap = {
                        if (suppressTapAfterFastForwardHold) {
                            suppressTapAfterFastForwardHold = false
                        } else {
                            onToggleControls()
                        }
                    },
                    onDoubleTap = { offset ->
                        suppressTapAfterFastForwardHold = false
                        // iOS skipZoneFraction (0.35): outer bands skip by the interval
                        // with a flash badge; the middle band keeps the
                        // controls toggle.
                        val skipZoneWidth = size.width * SkipZoneFraction
                        when {
                            // Guest without seek authority: no gated no-op skip,
                            // no lying flash — behave like the center band.
                            !currentSeekEnabled -> onToggleControls()
                            offset.x < skipZoneWidth -> {
                                currentOnSkipBackward()
                                view.performGestureHaptic(GestureHaptic.Skip)
                                skipFlash = SkipFlash(forward = false, seconds = currentSkipBackSeconds, nonce = ++skipFlashNonce)
                            }
                            offset.x > size.width - skipZoneWidth -> {
                                currentOnSkipForward()
                                view.performGestureHaptic(GestureHaptic.Skip)
                                skipFlash = SkipFlash(forward = true, seconds = currentSkipForwardSeconds, nonce = ++skipFlashNonce)
                            }
                            else -> onToggleControls()
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                // The start x picks the mode once: the left 88dp edge
                // controls brightness, the right edge volume, and the center
                // is a dismiss candidate judged on release.
                var mode = VerticalDragMode.None
                var totalDrag = Offset.Zero
                var volumeStartIndex = 0
                var volumeIndex = 0
                var brightnessStart = 0f
                var brightnessStep = 0
                val edgeZonePx = EdgeZoneWidthDp.dp.toPx()
                val dismissThresholdPx = DismissDragThresholdDp.dp.toPx()
                fun showLevel(level: Float) {
                    levelHudMode = mode
                    levelHudLevel = level
                    levelDragActive = true
                    levelHudVisible = true
                }
                // The whole drag (not each event) maps onto the level's range,
                // so slow drags still move it and fast ones cannot jump.
                fun fullRangePx() = minOf(size.height * LevelFullRangeHeightFraction, LevelFullRangeMaxDp.dp.toPx())
                fun endDrag() {
                    mode = VerticalDragMode.None
                    levelDragActive = false
                    dismissProgress = 0f
                    dismissArmed = false
                }
                detectOwnedVerticalDrag(
                    ownership = ownership,
                    onDragStart = { start ->
                        totalDrag = Offset.Zero
                        mode = verticalDragMode(
                            startX = start.x,
                            width = size.width.toFloat(),
                            edgeZonePx = edgeZonePx,
                        )
                        if (mode == VerticalDragMode.Volume) {
                            volumeStartIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                            volumeIndex = volumeStartIndex
                        }
                        // A swipe that pulls in the hidden system bars reaches the
                        // player too, and must not change brightness on its way.
                        if (mode == VerticalDragMode.Brightness &&
                            (start.y < systemBars.getTop(density) || start.y > size.height - systemBars.getBottom(density))
                        ) {
                            mode = VerticalDragMode.None
                        }
                        if (mode == VerticalDragMode.Brightness) {
                            brightnessStart = latestBrightness()
                            brightnessStep = brightnessHapticStep(brightnessStart)
                        }
                    },
                    onDragEnd = {
                        if (currentDismissEnabled && mode == VerticalDragMode.DismissCandidate &&
                            isDismissDrag(totalDrag.x, totalDrag.y, dismissThresholdPx)
                        ) {
                            onDismiss()
                        }
                        endDrag()
                    },
                    onDragCancel = { endDrag() },
                    onVerticalDrag = { change, _ ->
                        change.consume()
                        totalDrag += change.position - change.previousPosition
                        when (mode) {
                            VerticalDragMode.Brightness -> {
                                val level = brightnessForDrag(brightnessStart, -totalDrag.y, fullRangePx())
                                latestSetBrightness(level)
                                val step = brightnessHapticStep(level)
                                if (step != brightnessStep) {
                                    view.performGestureHaptic(
                                        if (step == 0 || step == BrightnessHapticSteps) GestureHaptic.LevelLimit else GestureHaptic.LevelStep,
                                    )
                                    brightnessStep = step
                                }
                                showLevel(level)
                            }
                            VerticalDragMode.Volume -> {
                                val maxIndex = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                val newIndex = setVolumeForDrag(
                                    audioManager = audioManager,
                                    startIndex = volumeStartIndex,
                                    maxIndex = maxIndex,
                                    dragUpPx = -totalDrag.y,
                                    fullRangePx = fullRangePx(),
                                )
                                if (newIndex != volumeIndex) {
                                    view.performGestureHaptic(
                                        if (newIndex == 0 || newIndex == maxIndex) GestureHaptic.LevelLimit else GestureHaptic.LevelStep,
                                    )
                                    volumeIndex = newIndex
                                }
                                showLevel(if (maxIndex > 0) newIndex.toFloat() / maxIndex else 0f)
                            }
                            VerticalDragMode.DismissCandidate -> if (currentDismissEnabled) {
                                val dy = totalDrag.y
                                val mostlyVertical = abs(totalDrag.x) < dy * DismissMaxHorizontalRatio
                                dismissProgress = if (dy > 0f && mostlyVertical) dy / dismissThresholdPx else 0f
                                val armed = isDismissDrag(totalDrag.x, dy, dismissThresholdPx)
                                if (armed != dismissArmed) {
                                    view.performGestureHaptic(
                                        if (armed) GestureHaptic.ThresholdActivate else GestureHaptic.ThresholdDeactivate,
                                    )
                                }
                                dismissArmed = armed
                            }
                            else -> Unit
                        }
                    },
                )
            },
    ) {
        AnimatedVisibility(
            visible = levelHudVisible,
            enter = fadeIn(animationSpec = tween(durationMillis = 120)),
            exit = fadeOut(animationSpec = tween(durationMillis = 200)),
            modifier = Modifier
                // Top center: an edge drag puts a thumb over anything drawn on
                // that side. Shares the slot with the dismiss hint, which never
                // shows during an edge drag.
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 24.dp),
        ) {
            LevelHud(brightness = levelHudMode == VerticalDragMode.Brightness, level = levelHudLevel)
        }

        // Fades in over the first part of the drag so a short, stray swipe
        // stays quiet while a deliberate one shows what it is about to do.
        if (dismissProgress > DismissHintStartProgress) {
            DismissHint(
                armed = dismissArmed,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 24.dp)
                    .graphicsLayer {
                        alpha = ((dismissProgress - DismissHintStartProgress) / DismissHintFadeProgress).coerceIn(0f, 1f)
                    },
            )
        }

        // Double-tap skip flash badge — vertically centered in the tapped
        // side, which is physical (the tap zones read x from the left) —
        // half (iOS positions it at 18% / 82% of the width; the edge padding
        // approximates that). Non-interactive: it sits under no pointer
        // handlers of its own and gestures keep flowing to this Box.
        val flash = retainedSkipFlash
        if (flash != null) {
            AnimatedVisibility(
                visible = skipFlash != null,
                enter = fadeIn(),
                exit = fadeOut(animationSpec = tween(durationMillis = 200)),
                modifier = Modifier
                    .align(if (flash.forward) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft)
                    .padding(horizontal = 56.dp),
            ) {
                SkipFlashBadge(forward = flash.forward, seconds = flash.seconds)
            }
        }
    }
}

/**
 * iOS `skipFlashView` parity: a 74dp circle with the circular-arrow skip
 * glyph above a "+10s"/"−10s" caption.
 */
@Composable
private fun SkipFlashBadge(forward: Boolean, seconds: Int) {
    Column(
        modifier = Modifier
            .size(74.dp)
            .background(color = Color.Black.copy(alpha = 0.55f), shape = CircleShape),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        SeekIntervalIcon(
            forward = forward,
            seconds = seconds,
            contentDescription = pluralStringResource(
                if (forward) CommonR.plurals.player_gestures_skippedForward else CommonR.plurals.player_gestures_skippedBack,
                seconds,
                seconds,
            ),
            tint = Color.White,
            modifier = Modifier.size(26.dp),
        )
        Text(
            text = if (forward) "+${seconds}s" else "−${seconds}s",
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Horizontal level pill for the brightness and volume edge drags. */
@Composable
private fun LevelHud(brightness: Boolean, level: Float) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier = Modifier
            .playerGlass(shape, dimmed = false)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = when {
                brightness -> Icons.Rounded.Brightness6
                level <= 0f -> Icons.AutoMirrored.Filled.VolumeOff
                level < 0.5f -> Icons.AutoMirrored.Filled.VolumeDown
                else -> Icons.AutoMirrored.Filled.VolumeUp
            },
            contentDescription = null,
            tint = PlayerChrome.Paper,
            modifier = Modifier.size(18.dp),
        )
        val barWidth = 140.dp
        Box(
            modifier = Modifier
                .width(barWidth)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(PlayerChrome.Faint),
        ) {
            Box(
                modifier = Modifier
                    .width(barWidth * level.coerceIn(0f, 1f))
                    .height(4.dp)
                    .background(PlayerChrome.Paper),
            )
        }
        Text(
            text = "${(level * 100).roundToInt()}", // i18n-ignore: a percentage number
            style = PlayerType.Time,
            modifier = Modifier.width(26.dp),
        )
    }
}

@Composable
private fun DismissHint(armed: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier = modifier
            .then(if (armed) Modifier.clip(shape).background(PlayerChrome.Paper) else Modifier.playerGlass(shape, dimmed = false))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val tint = if (armed) PlayerChrome.Ink else PlayerChrome.Paper
        Icon(
            imageVector = if (armed) Icons.Filled.Close else Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = stringResource(
                if (armed) CommonR.string.player_gestures_releaseToClose else CommonR.string.player_gestures_pullToClose,
            ),
            style = PlayerType.PillLabel.copy(color = tint),
        )
    }
}

/**
 * Which gesture owns the current touch. Hold for 2x, vertical drags and pinch
 * run side by side; without one owner, a thumb slipping while it held 2x ended
 * it and moved the volume or began closing the player. The first gesture to
 * claim the touch keeps it until every finger lifts (iOS `PlayerGestureOwnership`).
 */
internal class PlayerGestureOwnership {
    enum class Gesture { Hold, Drag, Pinch }

    private var owner: Gesture? = null

    /** Gives the touch to [gesture] if none owns it, and returns whether [gesture] owns it now. */
    fun claim(gesture: Gesture): Boolean {
        if (owner == null) owner = gesture
        return owner == gesture
    }

    /** A new touch: nothing owns it yet. */
    fun reset() {
        owner = null
    }
}

/**
 * `detectVerticalDragGestures` for a touch no other gesture owns. A drag that
 * can't have the touch leaves its moves unconsumed, so the owner carries on.
 */
private suspend fun PointerInputScope.detectOwnedVerticalDrag(
    ownership: PlayerGestureOwnership,
    onDragStart: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    onVerticalDrag: (PointerInputChange, Float) -> Unit,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    var overSlop = 0f
    val drag = awaitVerticalTouchSlopOrCancellation(down.id) { change, over ->
        if (ownership.claim(PlayerGestureOwnership.Gesture.Drag)) {
            change.consume()
            overSlop = over
        }
    } ?: return@awaitEachGesture
    onDragStart(down.position)
    onVerticalDrag(drag, overSlop)
    if (verticalDrag(drag.id) { onVerticalDrag(it, it.positionChange().y) }) onDragEnd() else onDragCancel()
}

/** iOS pinch dead zone: >1.08 steps out, <1/1.08 steps in, between = no-op. */
private const val PinchGravityThreshold = 1.08f

/** iOS skipZoneFraction: outer double-tap bands (35% each side) skip. */
private const val SkipZoneFraction = 0.35f

/** iOS skip flash hold before the fade-out begins. */
private const val SkipFlashHoldMs = 700L

private data class SkipFlash(val forward: Boolean, val seconds: Int, val nonce: Long)

internal enum class VerticalDragMode { None, Brightness, Volume, DismissCandidate }

/** Edge-zone width for the brightness (left) and volume (right) drags. */
private const val EdgeZoneWidthDp = 88

internal fun verticalDragMode(
    startX: Float,
    width: Float,
    edgeZonePx: Float,
): VerticalDragMode = when {
    startX < edgeZonePx -> VerticalDragMode.Brightness
    startX > width - edgeZonePx -> VerticalDragMode.Volume
    else -> VerticalDragMode.DismissCandidate
}

/** iOS dismiss threshold: a mostly-vertical downward drag over 140pt. */
private const val DismissDragThresholdDp = 140

/** Horizontal travel allowed per unit of downward travel for a dismiss. */
private const val DismissMaxHorizontalRatio = 0.6f

/** Fraction of the dismiss threshold travelled before the hint starts to appear. */
private const val DismissHintStartProgress = 0.2f

/** Further fraction of the threshold over which the hint fades fully in. */
private const val DismissHintFadeProgress = 0.3f

internal fun isDismissDrag(dx: Float, dy: Float, thresholdPx: Float): Boolean =
    dy > thresholdPx && abs(dx) < dy * DismissMaxHorizontalRatio

/**
 * A drag of this much of the player height (capped at [LevelFullRangeMaxDp])
 * sweeps the full brightness or volume range.
 */
private const val LevelFullRangeHeightFraction = 0.6f
private const val LevelFullRangeMaxDp = 280

/** How long the level HUD stays up after the finger lifts. */
private const val LevelHudLingerMs = 700L

/** The player never dims itself to black. A phone already set lower keeps its level. */
internal const val MIN_PLAYER_BRIGHTNESS = 0.02f

/** Haptic ticks across the brightness range, as on iOS. */
private const val BrightnessHapticSteps = 16

private fun brightnessHapticStep(level: Float): Int = (level * BrightnessHapticSteps).roundToInt()

/** The brightness a drag of [dragUpPx] (positive = up) reaches from [start], where [fullRangePx] spans the whole range. */
internal fun brightnessForDrag(start: Float, dragUpPx: Float, fullRangePx: Float): Float =
    if (fullRangePx <= 0f) start else (start + dragUpPx / fullRangePx).coerceIn(minOf(start, MIN_PLAYER_BRIGHTNESS), 1f)

/**
 * The volume index a drag of [dragUpPx] (positive = up) reaches from
 * [startIndex], where [fullRangePx] of travel spans the whole 0..[maxIndex] range.
 */
internal fun volumeIndexForDrag(
    startIndex: Int,
    maxIndex: Int,
    dragUpPx: Float,
    fullRangePx: Float,
): Int {
    if (maxIndex <= 0 || fullRangePx <= 0f) return startIndex
    val steps = (dragUpPx / fullRangePx * maxIndex).roundToInt()
    return (startIndex + steps).coerceIn(0, maxIndex)
}

private fun pointerDistance(first: Offset, second: Offset): Float =
    hypot(first.x - second.x, first.y - second.y)

/**
 * Sets the media volume for a drag anchored at [startIndex] and returns the
 * resulting index. It is read back from the system, so the HUD and haptics
 * stay truthful when the system holds volume back (fixed-volume devices, the
 * headphone safe-volume limit).
 */
private fun setVolumeForDrag(
    audioManager: AudioManager,
    startIndex: Int,
    maxIndex: Int,
    dragUpPx: Float,
    fullRangePx: Float,
): Int {
    val target = volumeIndexForDrag(startIndex, maxIndex, dragUpPx, fullRangePx)
    if (target != audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)) {
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    }
    return audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
}

private enum class GestureHaptic {
    LevelStep,
    LevelLimit,
    Skip,
    HoldStart,
    PinchStep,
    ThresholdActivate,
    ThresholdDeactivate,
}

/**
 * Plays [haptic] through the view, so the system touch-feedback setting
 * applies. Newer gesture constants fall back to the closest older one.
 */
private fun View.performGestureHaptic(haptic: GestureHaptic) {
    val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val constant = when (haptic) {
        GestureHaptic.LevelStep ->
            if (modern) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK
        GestureHaptic.LevelLimit -> HapticFeedbackConstants.CONTEXT_CLICK
        GestureHaptic.Skip -> HapticFeedbackConstants.VIRTUAL_KEY
        GestureHaptic.HoldStart -> HapticFeedbackConstants.LONG_PRESS
        GestureHaptic.PinchStep -> HapticFeedbackConstants.CONTEXT_CLICK
        GestureHaptic.ThresholdActivate ->
            if (modern) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.LONG_PRESS
        GestureHaptic.ThresholdDeactivate ->
            if (modern) HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE else return
    }
    performHapticFeedback(constant)
}
