package org.siloserver.silo.android.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Where a sheet with two resting heights is between them, from 0, at rest, to 1, pulled all the way up.
 * Only layout reads it, so moving the sheet composes nothing.
 */
@Stable
internal class SheetPull(
    val enabled: Boolean,
    startsOpen: Boolean,
    private val scope: CoroutineScope,
    private val density: Density,
    private val onSettle: (open: Boolean) -> Unit,
) : NestedScrollConnection {
    private var fraction by mutableFloatStateOf(if (startsOpen || !enabled) 1f else 0f)
    private var settling: Job? = null

    /** This drag brought the sheet down to rest, where it stops: closing it takes another. */
    private var stopsAtRest = false

    // Set while the sheet is measured, before its own height is worked out from them.
    var titleHeight = 0
    var restHeight = 0
    private var travel = 0

    /** Where it rests or is heading. */
    var isOpen by mutableStateOf(startsOpen || !enabled)
        private set

    fun open() {
        if (!isOpen) settle(open = true)
    }

    fun toggle() = settle(open = !isOpen)

    /** The height to show of a sheet [full] pixels high. */
    fun height(full: Int): Int {
        val rest = titleHeight + restHeight + with(density) { NextPeek.roundToPx() }
        travel = (full - rest).coerceAtLeast(0)
        return full - (travel * (1f - fraction)).roundToInt()
    }

    private fun settle(open: Boolean, velocity: Float = 0f) {
        if (!enabled) return
        isOpen = open
        onSettle(open)
        settling?.cancel()
        settling = scope.launch {
            animate(fraction, if (open) 1f else 0f, if (travel > 0) -velocity / travel else 0f, SettleSpring) { value, _ ->
                fraction = value.coerceIn(0f, 1f)
            }
        }
    }

    /** Moves the sheet by [delta] pixels, down when positive, and returns how much of it that took. */
    private fun drag(delta: Float): Float {
        if (!enabled || travel == 0) return 0f
        val before = fraction
        val after = (before - delta / travel).coerceIn(0f, 1f)
        if (after == before) return 0f
        settling?.cancel()
        fraction = after
        return (before - after) * travel
    }

    // Pulled up, the sheet opens before what is in it scrolls.
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (available.y < 0f && source == NestedScrollSource.UserInput) Offset(0f, drag(available.y)) else Offset.Zero

    // Pulled down, it goes back to rest once what is in it is at its top. From rest, the drag closes it.
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (available.y <= 0f || source != NestedScrollSource.UserInput) return Offset.Zero
        if (drag(available.y) > 0f) stopsAtRest = true
        return if (stopsAtRest) Offset(0f, available.y) else Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val stops = stopsAtRest
        stopsAtRest = false
        val at = fraction
        if (!enabled || travel == 0) return Velocity.Zero
        if (at == 0f || at == 1f) {
            if (isOpen != (at == 1f)) settle(open = at == 1f)
            return if (stops) available else Velocity.Zero
        }
        val open = when {
            available.y < -FlingSpeed -> true
            available.y > FlingSpeed -> false
            else -> at > 0.5f
        }
        settle(open, available.y)
        return available
    }

    private companion object {
        /** Pixels a second that count as a throw rather than a drag. */
        const val FlingSpeed = 600f

        /** What shows of the next part at rest, so it reads as something to pull up. */
        val NextPeek = 68.dp

        val SettleSpring = spring<Float>(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow)
    }
}

@Composable
internal fun rememberSheetPull(enabled: Boolean): SheetPull {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var open by rememberSaveable { mutableStateOf(false) }
    return remember(enabled, density) { SheetPull(enabled, open, scope, density) { open = it } }
}

/** Lays the sheet out at its full height and shows as much of it, from the top, as [pull] says. */
internal fun Modifier.pulledSheet(pull: SheetPull): Modifier =
    if (!pull.enabled) {
        this
    } else {
        nestedScroll(pull).layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            layout(placeable.width, pull.height(placeable.height)) { placeable.place(0, 0) }
        }
    }
