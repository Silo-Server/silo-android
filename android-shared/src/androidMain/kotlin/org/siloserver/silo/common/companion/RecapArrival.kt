package org.siloserver.silo.common.companion

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.delay
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion

/** A read that answers within this never shows its wait. */
const val RECAP_WAIT_DELAY_MS = 300
private const val WAIT_IN_MS = 240
private const val WAIT_OUT_MS = 200
private const val ROW_IN_MS = 420
private const val ROW_DELAY_MS = 160
private const val ROW_STAGGER_MS = 50
private const val LAST_STAGGERED = 4
private const val PULSE_MS = 1_800

/** How long what stands below an arriving recap glides. */
const val RECAP_GROW_MS = 320

/** How long the arrival stays in the live region: long enough for a screen reader to pick it up. */
private const val SPOKEN_MS = 2_000L
private val RowRise = 8.dp
private val Grow = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

/** What a [RecapArrival] shows. */
internal sealed interface Shown {
    /** Nothing yet: the wait fades in from here. */
    data object Nothing : Shown
    data object Wait : Shown
    data class Text(val version: Any?) : Shown
}

/** Where the rows of a [RecapArrival] learn how far in they are. */
@Stable
class RecapArrivalScope internal constructor(
    column: ColumnScope,
    private val transition: Transition<Shown>,
    private val shown: Shown,
) : ColumnScope by column {

    /** The row at [index] fades in after the ones before it. It can be focused and read out from the start. */
    @Composable
    fun Modifier.arrives(index: Int = 0): Modifier {
        val alpha = transition.arrival(shown, ROW_IN_MS, ROW_DELAY_MS + index.coerceIn(0, LAST_STAGGERED) * ROW_STAGGER_MS, LinearOutSlowInEasing)
        return graphicsLayer {
            this.alpha = alpha.value
            translationY = (1f - alpha.value) * RowRise.toPx()
        }
    }
}

/** 0 until [shown] is what the transition goes to, then up to 1. What was there from the start is at 1. */
@Composable
private fun Transition<Shown>.arrival(shown: Shown, durationMs: Int, delayMs: Int, easing: Easing): State<Float> = key(shown) {
    animateFloat({ tween(durationMs, delayMs, easing) }, label = "arrival") { if (it == shown) 1f else 0f }
}

/**
 * The wait for a recap, and what comes of it: the recap, or why there is none.
 *
 * [wait] fades out where the rows of [content] fade in one after another, and
 * the height eases from the one to the other, so what stands below glides
 * instead of jumping. What was there when this was first drawn just shows, and
 * so does a recap that came before its wait could be seen. The system's
 * animation setting holds for all of it.
 */
@Composable
fun RecapArrival(
    /** The wait, or why there is no recap; null once it is there. */
    notice: CompanionNotice?,
    /** What a screen reader says once the recap is there; null when what came is not here. */
    arrived: String?,
    modifier: Modifier = Modifier,
    /** Names the text on screen. Another one, such as So far for a later point, arrives like the first. */
    version: Any? = null,
    spacing: Dp = 0.dp,
    wait: @Composable (CompanionNotice) -> Unit,
    /** The recap, or a [notice] that waits for nothing. That one is said here, so it needs no semantics of its own. */
    content: @Composable RecapArrivalScope.() -> Unit,
) {
    val waiting = notice?.waiting == true
    val target = if (waiting) Shown.Wait else Shown.Text(notice?.text ?: version)
    val seen = remember { Seen() }
    if (waiting) seen.wait = notice
    var state by remember { mutableStateOf(MutableTransitionState(if (waiting) Shown.Nothing else target)) }
    if (state.targetState != target) {
        if (state.targetState == Shown.Wait && !seen.waitWasDrawn) state = MutableTransitionState(target) else state.targetState = target
        seen.waitWasDrawn = false
    }
    key(state) {
        val transition = rememberTransition(state, label = "recap")
        val waitAlpha = transition.animateFloat(
            transitionSpec = {
                if (targetState == Shown.Wait) tween(WAIT_IN_MS, RECAP_WAIT_DELAY_MS, FastOutSlowInEasing) else tween(WAIT_OUT_MS)
            },
            label = "wait",
        ) { if (it == Shown.Wait) 1f else 0f }
        val waitShows by remember(waitAlpha) { derivedStateOf { waitAlpha.value > 0f } }
        val grown = transition.arrival(target, RECAP_GROW_MS, delayMs = 0, Grow)
        val from = remember(target) { seen.height }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .graphicsLayer { clip = from > 0 && grown.value < 1f }
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    seen.height = if (from == 0) placeable.height else lerp(from, placeable.height, grown.value)
                    layout(placeable.width, seen.height) { placeable.place(0, 0) }
                },
        ) {
            SpokenStatus(notice, arrived, Modifier.matchParentSize())
            if (waiting || waitShows) {
                Box(
                    modifier = Modifier
                        // Over the recap while it leaves, and no part of the height any more.
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints)
                            layout(placeable.width, if (waiting) placeable.height else 0) { placeable.place(0, 0) }
                        }
                        .graphicsLayer {
                            alpha = waitAlpha.value
                            if (alpha > 0f) seen.waitWasDrawn = true
                        }
                        .clearAndSetSemantics { },
                ) { seen.wait?.let { wait(it) } }
            }
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing)) {
                RecapArrivalScope(this, transition, target).content()
            }
        }
    }
}

/** What has been on screen, noted as it is drawn. */
private class Seen {
    var wait: CompanionNotice? = null
    var waitWasDrawn = false
    var height = 0
}

/**
 * One node for the wait and what comes of it, so that a screen reader hears it
 * change. It says nothing before the wait shows, and goes once the recap has
 * been announced.
 */
@Composable
private fun SpokenStatus(notice: CompanionNotice?, arrived: String?, modifier: Modifier) {
    var spoken by remember { mutableStateOf("") }
    LaunchedEffect(notice, arrived) {
        if (notice != null) {
            if (notice.waiting) delay(RECAP_WAIT_DELAY_MS.toLong())
            spoken = listOfNotNull(notice.text, notice.help).joinToString(" ")
        } else if (spoken.isNotEmpty()) {
            spoken = arrived.orEmpty()
            delay(SPOKEN_MS)
            spoken = ""
        }
    }
    if (notice == null && spoken.isEmpty()) return
    Box(
        modifier.clearAndSetSemantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = spoken
        },
    )
}

/** Light sweeps along a line of text while what it speaks of is on its way. It holds still with animations off. */
@Composable
fun Modifier.waitSweep(active: Boolean = true): Modifier {
    if (!active || rememberReduceMotion()) return this
    val progress = rememberInfiniteTransition(label = "sweep")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(PULSE_MS, easing = LinearEasing)), label = "sweep")
    return this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val half = size.width * 0.42f
            val band = Brush.linearGradient(SweepColors, start = Offset(-half, 0f), end = Offset(half, size.height))
            onDrawWithContent {
                drawContent()
                val along = if (layoutDirection == LayoutDirection.Rtl) 1f - progress.value else progress.value
                val center = size.width * (along * 2f - 0.5f)
                translate(left = center) { drawRect(band, topLeft = Offset(-center, 0f), blendMode = BlendMode.DstIn) }
            }
        }
}

private val SweepColors = listOf(Color.Black, Color.Black.copy(alpha = 0.35f), Color.Black)

/** Uneven, as sentences are. */
private val PlaceholderWidths = listOf(listOf(1f, 0.6f), listOf(0.92f, 0.8f), listOf(1f, 0.4f))

/** How many placeholder rows hold the place of a recap. */
const val RECAP_PLACEHOLDERS = 3

/** The bars that hold the place of one sentence, in the color of the text to come. Rows pulse one after another. */
@Composable
fun RecapPlaceholder(row: Int, color: Color, modifier: Modifier = Modifier, thickness: Dp = 10.dp) {
    val alpha = placeholderAlpha(row)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(thickness * 0.8f)) {
        PlaceholderWidths[row % PlaceholderWidths.size].forEach { PlaceholderBar(color, alpha, Modifier.fillMaxWidth(it), thickness) }
    }
}

/** A single short bar, where a row starts with a time or a heading. */
@Composable
fun RecapPlaceholderBar(row: Int, color: Color, modifier: Modifier, thickness: Dp = 10.dp) =
    PlaceholderBar(color, placeholderAlpha(row), modifier, thickness)

@Composable
private fun PlaceholderBar(color: Color, alpha: State<Float>?, modifier: Modifier, thickness: Dp) = Box(
    modifier
        .height(thickness)
        .graphicsLayer { this.alpha = alpha?.value ?: PLACEHOLDER_STILL }
        .background(color, RoundedCornerShape(percent = 50)),
)

private const val PLACEHOLDER_STILL = 0.16f

/** Null with animations off, when the bars hold still. */
@Composable
private fun placeholderAlpha(row: Int): State<Float>? {
    if (rememberReduceMotion()) return null
    return rememberInfiniteTransition(label = "placeholder").animateFloat(
        initialValue = 0.12f,
        targetValue = 0.30f,
        animationSpec = infiniteRepeatable(tween(PULSE_MS / 2, easing = FastOutSlowInEasing), RepeatMode.Reverse, StartOffset(row * 180)),
        label = "placeholder",
    )
}
