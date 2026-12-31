package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.components.rememberNoticeCountdownFill
import org.siloserver.silo.domain.player.IntroAutoSkipController
import org.siloserver.silo.domain.player.IntroAutoSkipState
import org.siloserver.silo.tv.ui.focus.rememberTvContentInitialFocus

/**
 * TV variant of the phone's `IntroAutoSkipBanner` — a skip pill. It draws the
 * intro pill and, with [skipLabel], the recap and credits pill.
 *
 * Two copies, one treatment: [skipLabel] while the `ask` offer is up, and a
 * small "Intro skipped" caption over a "Watch Intro" button while `always`'s
 * undo is — the confirmation and the action are separate lines so neither
 * has to read as the other. The fill tracks the
 * time left and lands full exactly as the timer ends. The offer that returns
 * with the controls after its timer ran out ([IntroAutoSkipState.Returned])
 * has no fill and never takes focus; Up from the scrubber reaches it. Select, Back and D-pad
 * are handled by the player screen's root key handler, not here, because the
 * pill is not reliably in the focus tree.
 *
 * The component itself never positions itself; the parent should anchor it
 * (typically bottom-end above the transport cluster).
 */
@Composable
fun TvIntroAutoSkipBanner(
    state: IntroAutoSkipState,
    onSelect: () -> Unit,
    /**
     * Left/Right on the focused pill: [direction] -1 is back, 1 forward; [hold]
     * is false for a tap (skip by the seek interval) and true once the press
     * repeats (hold to seek).
     */
    onSeek: (direction: Int, hold: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    totalSeconds: Int = IntroAutoSkipController.DEFAULT_COUNTDOWN_SECONDS,
    /**
     * Bumped by the controller whenever the timer (re)starts — a fresh offer,
     * or a resume after a pause froze it. The fill re-anchors its frame clock
     * on it, since [state] alone cannot tell a tick from a restart.
     */
    countdownRun: Int = 0,
    /**
     * False while the pill is up but the timer is frozen by a pause. The fill
     * holds where it is rather than continuing to creep — it is a promise about
     * when something happens, and while paused nothing is going to.
     */
    timerRunning: Boolean = true,
    /**
     * False while something else owns focus for a reason the viewer would not
     * want interrupted — a timeline scrub in particular.
     *
     * The scrubber treats losing focus as COMMIT, not cancel, so a prompt that
     * appears mid-scrub and claims focus commits a seek the viewer never
     * confirmed. The pill still appears and is still reachable; it simply
     * does not take focus out from under them.
     */
    mayTakeFocus: Boolean = true,
    /** Drawn lit without focus: with the controls hidden the player's key handler sends OK here. */
    isLit: Boolean = false,
    /** The `ask` action's label: "Skip Intro" unless the pill skips a recap or credits. */
    skipLabel: String = stringResource(CommonR.string.introSkip_pill_skip),
) {
    // Keyed on the state kind so the per-second ticks recompose this slot rather
    // than recreating the subtree, which would restart the fill.
    val slot = when (state) {
        IntroAutoSkipState.Hidden -> 0
        is IntroAutoSkipState.Asking -> 1
        is IntroAutoSkipState.Skipped -> 2
        IntroAutoSkipState.Returned -> 3
    }
    val fill = rememberNoticeCountdownFill(state.secondsRemainingOrNull, totalSeconds, countdownRun, timerRunning)

    AnimatedContent(
        targetState = slot,
        transitionSpec = {
            // Instant exit, no SizeTransform: the default shrink reads as the
            // button minimizing away after a skip press.
            fadeIn(animationSpec = tween(durationMillis = 200)) togetherWith
                ExitTransition.None using null
        },
        label = "tvIntroAutoSkipBanner",
        modifier = modifier,
    ) { currentSlot ->
        when (currentSlot) {
            0 -> {
                // Render nothing but stay in the layout slot so AnimatedContent can fade in/out.
                Spacer(Modifier.size(0.dp))
            }
            1 -> {
                TvIntroPromptPill(
                    label = skipLabel,
                    progress = fill.floatValue,
                    onSelect = onSelect,
                    onSeek = onSeek,
                    isLit = isLit,
                    autoFocus = mayTakeFocus,
                )
            }
            // Its own slot: the pill captures autoFocus once, and the timed
            // pill's focus must not carry over to the untimed one.
            3 -> {
                TvIntroPromptPill(
                    label = skipLabel,
                    progress = 0f,
                    onSelect = onSelect,
                    onSeek = onSeek,
                    isLit = isLit,
                    autoFocus = false,
                )
            }
            else -> {
                TvIntroPromptPill(
                    label = stringResource(CommonR.string.introSkip_pill_undo),
                    caption = stringResource(CommonR.string.introSkip_pill_undoCaption),
                    progress = fill.floatValue,
                    onSelect = onSelect,
                    onSeek = onSeek,
                    isLit = isLit,
                    autoFocus = mayTakeFocus,
                )
            }
        }
    }
}

/**
 * The pill both copies share: black capsule, white focus ring, and a fill that
 * creeps left-to-right as the timer runs out. [progress] is driven by the
 * banner so it tracks the live timer even if this pill composes late. Dimmed
 * when unfocused, lit when focused. An optional [caption] sits above the
 * capsule, end-aligned and outside the focusable, so it never competes with
 * the action for the viewer's read.
 *
 * Select and Back live in the player screen's root key handler, because this
 * pill is not reliably in the focus tree.
 */
@Composable
private fun TvIntroPromptPill(
    label: String,
    progress: Float,
    onSelect: () -> Unit,
    onSeek: (direction: Int, hold: Boolean) -> Unit,
    autoFocus: Boolean,
    isLit: Boolean,
    caption: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hasFocus by interactionSource.collectIsFocusedAsState()
    val isFocused = hasFocus || isLit
    val scale by animateFloatAsState(if (isFocused) 1.06f else 1f, tween(180), label = "skipPillScale")
    val focusRequester = remember { FocusRequester() }
    // The direction of a Left/Right press that went down on this pill: a tap
    // when it is released before it repeats, a hold once it does.
    var pendingSeekDirection by remember { mutableIntStateOf(0) }
    // Captured once: a later recomposition must not re-claim focus the viewer
    // has since moved elsewhere.
    val shouldFocus = remember { autoFocus }
    val initialFocusModifier = rememberTvContentInitialFocus(
        target = focusRequester,
        contentKey = if (shouldFocus) Unit else null,
    )

    val shape = RoundedCornerShape(percent = 50)
    val borderColor = if (isFocused) Color.White else Color.White.copy(alpha = 0.25f)
    Column(horizontalAlignment = Alignment.End) {
        if (caption != null) {
            Text(
                text = caption,
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 12.8.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(end = 12.dp, bottom = 5.dp),
            )
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .then(initialFocusModifier)
                // As tall as tvOS's; larger text makes it taller.
                .heightIn(min = 36.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    // From the corner it stands in.
                    transformOrigin = TransformOrigin(1f, 0.5f)
                }
                .shadow(if (isFocused) 9.dp else 5.dp, shape, clip = false)
                .clip(shape)
                .background(Color.Black.copy(alpha = 0.65f), shape)
                .border(BorderStroke(if (isFocused) 1.5.dp else 1.dp, borderColor), shape)
                .focusRequester(focusRequester)
                // With the controls up, Left/Right reach the focused pill rather
                // than the player's remote bridge. Seek as they do with the
                // controls hidden instead of searching for focus away from the
                // pill: a skip control must not block seeking (silo-android#926).
                .onPreviewKeyEvent { event ->
                    val direction = when (event.key) {
                        Key.DirectionLeft -> -1
                        Key.DirectionRight -> 1
                        else -> return@onPreviewKeyEvent false
                    }
                    val repeatCount = event.nativeKeyEvent.repeatCount
                    when {
                        event.type == KeyEventType.KeyDown && repeatCount == 0 -> pendingSeekDirection = direction
                        event.type == KeyEventType.KeyDown && repeatCount == 1 && pendingSeekDirection == direction -> {
                            pendingSeekDirection = 0
                            onSeek(direction, true)
                        }
                        event.type == KeyEventType.KeyUp && pendingSeekDirection == direction -> {
                            pendingSeekDirection = 0
                            onSeek(direction, false)
                        }
                    }
                    true
                }
                .clickable(interactionSource = interactionSource, indication = null) { onSelect() },
        ) {
            // Sized to the pill via matchParentSize; plain fillMaxWidth/Height would
            // take the screen's constraints instead.
            Box(Modifier.matchParentSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(
                            if (isFocused) {
                                Color.White.copy(alpha = 0.40f)
                            } else {
                                Color.White.copy(alpha = 0.14f)
                            },
                        ),
                )
            }
            Text(
                text = label,
                color = if (isFocused) Color.White else Color.White.copy(alpha = 0.62f),
                fontSize = 16.3.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
    }
}
