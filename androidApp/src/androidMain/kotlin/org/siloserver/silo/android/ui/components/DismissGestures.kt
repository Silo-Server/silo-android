package org.siloserver.silo.android.ui.components

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion

@Composable
internal fun Modifier.pullDownToDismiss(
    onDismiss: (() -> Boolean)?,
    atTop: () -> Boolean,
    onPullProgress: (Float) -> Unit = {},
): Modifier {
    if (onDismiss == null) return this
    var size by remember { mutableStateOf(IntSize.Zero) }
    return onSizeChanged { size = it }.dismissGestures(size, onDismiss, atTop, onPullProgress)
}

/** The remote allows both axes. Detail pages reserve horizontal gestures for rails and system Back. */
@Composable
internal fun Modifier.dismissGestures(
    size: IntSize,
    onDismiss: () -> Boolean,
    detailAtTop: (() -> Boolean)? = null,
    onPullProgress: (Float) -> Unit = {},
): Modifier {
    if (size.width == 0 || size.height == 0) return this
    val isDetail = detailAtTop != null
    val latestAtTop by rememberUpdatedState(detailAtTop)
    val latestProgress by rememberUpdatedState(onPullProgress)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    val reduceMotion = rememberReduceMotion()
    val latestDismiss by rememberUpdatedState(onDismiss)
    return key(size, isDetail, density, reduceMotion, rtl) {
        val scope = rememberCoroutineScope()
        val drag = remember {
            DismissDrag(
                size.width.toFloat(),
                size.height.toFloat(),
                isDetail = isDetail,
                minFlingDistance = with(density) { 40.dp.toPx() },
                minVelocity = with(density) { 800.dp.toPx() },
                reduceMotion = reduceMotion,
                scope = scope,
                onPullProgress = { latestProgress(it) },
                onDismiss = { latestDismiss() },
            )
        }
        DisposableEffect(drag) {
            onDispose { drag.dispose() }
        }
        // Draggable reports zero velocity both for a stationary release and a
        // cancellation. Observe the actual release before children consume it.
        val gestures = pointerInput(drag) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressed = event.changes.any { it.pressed }
                    if (isDetail && pressed && !drag.pressed) {
                        // A scroll back to the top belongs to the list until the next touch.
                        drag.canPull = latestAtTop?.invoke() == true
                        // A low touch has less room to travel before reaching the screen edge.
                        val remaining = size.height - event.changes.first { it.pressed }.position.y
                        drag.pullThreshold = (remaining / 2f).coerceAtLeast(56.dp.toPx())
                    }
                    drag.pressed = pressed
                    drag.released = !drag.pressed && event.changes.any { it.changedToUp() }
                }
            }
        }.nestedScroll(drag)
        // Children get first refusal. Draggable also covers controls and margins outside a list.
        val surface = if (isDetail) gestures else gestures.draggable(
            state = rememberDraggableState { drag.move(Orientation.Horizontal, it) },
            orientation = Orientation.Horizontal,
            reverseDirection = rtl,
            onDragStopped = { drag.settle(Orientation.Horizontal, it) },
        )
        surface
            .draggable(
                state = rememberDraggableState { drag.move(Orientation.Vertical, it) },
                orientation = Orientation.Vertical,
                onDragStopped = { drag.settle(Orientation.Vertical, it) },
            )
            .graphicsLayer {
                clip = true
                translationX = if (drag.axis == Orientation.Horizontal) drag.distance * (if (rtl) -1f else 1f) else 0f
                translationY = if (drag.axis == Orientation.Vertical) drag.distance else 0f
            }
    }
}

private class DismissDrag(
    private val width: Float,
    private val height: Float,
    private val isDetail: Boolean,
    private val minFlingDistance: Float,
    private val minVelocity: Float,
    private val reduceMotion: Boolean,
    private val scope: CoroutineScope,
    private val onPullProgress: (Float) -> Unit,
    private val onDismiss: () -> Boolean,
) : NestedScrollConnection {
    var canPull = true
    var pullThreshold = Float.POSITIVE_INFINITY
    var pressed = false
    var released = false
    var axis by mutableStateOf(Orientation.Vertical)
        private set
    var distance by mutableFloatStateOf(0f)
        private set
    private val extent get() = if (axis == Orientation.Vertical) height else width
    private var settling: Job? = null
    private var committed = false
    private var dismissed = false

    fun dispose() {
        settling?.cancel()
        if (!dismissed && distance > 0f) onPullProgress(0f)
    }

    private fun updateDistance(value: Float) {
        val next = value.coerceIn(0f, extent)
        if (next == distance) return
        distance = next
        if (axis == Orientation.Vertical) onPullProgress(next / height)
    }

    // Return the page to the top before scrolling the pane. On the way
    // down, take only what the pane could not consume at its top edge.
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (pressed && source == NestedScrollSource.UserInput && available.y < 0f && distance > 0f) {
            Offset(0f, move(Orientation.Vertical, available.y))
        } else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (!pressed || source != NestedScrollSource.UserInput) return Offset.Zero
        // Once a detail list or rail moves, reversing that scroll cannot dismiss the page.
        // Lazy lists report signed zero at the top. Compare components, since Offset equality includes the sign bit.
        if (isDetail && distance == 0f && (consumed.x != 0f || consumed.y != 0f)) canPull = false
        return if (available.y > 0f) Offset(0f, move(Orientation.Vertical, available.y)) else Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (axis != Orientation.Vertical || distance == 0f) return Velocity.Zero
        settle(Orientation.Vertical, available.y)
        return Velocity(0f, available.y)
    }

    fun move(orientation: Orientation, delta: Float): Float {
        if (!canPull || committed || (axis != orientation && distance > 0f)) return 0f
        settling?.cancel()
        settling = null
        axis = orientation
        val previous = distance
        updateDistance(distance + delta)
        return distance - previous
    }

    fun settle(orientation: Orientation, velocity: Float) {
        if (axis != orientation || distance == 0f || committed || settling != null) return
        val farEnough = distance >= minOf(extent * 0.35f, pullThreshold)
        val fastEnough = distance >= minFlingDistance && velocity >= minVelocity
        committed = released && velocity > -minVelocity && (farEnough || fastEnough)
        val target = if (committed) extent else 0f
        settling = scope.launch {
            if (!reduceMotion && distance != target) {
                AnimationState(distance, velocity).animateTo(
                    target,
                    spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 1f),
                ) {
                    updateDistance(value)
                    if (distance == target) cancelAnimation()
                }
            }
            updateDistance(target)
            if (committed) {
                dismissed = onDismiss()
                if (!dismissed) {
                    // Another destination took ownership during the spring.
                    committed = false
                    updateDistance(0f)
                }
            }
        }
    }
}
