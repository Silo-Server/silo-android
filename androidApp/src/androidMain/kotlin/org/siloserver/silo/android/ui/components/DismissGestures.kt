package org.siloserver.silo.android.ui.components

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion

@Composable
internal fun Modifier.pullDownToDismiss(
    onDismiss: () -> Boolean,
    atTop: () -> Boolean,
    onPullingChanged: (Boolean) -> Unit = {},
): Modifier {
    var size by remember { mutableStateOf(IntSize.Zero) }
    return onSizeChanged { size = it }.dismissGestures(size, onDismiss, atTop, onPullingChanged)
}

/** The remote allows both axes. Detail pages reserve horizontal gestures for rails and system Back. */
@Composable
internal fun Modifier.dismissGestures(
    size: IntSize,
    onDismiss: () -> Boolean,
    detailAtTop: (() -> Boolean)? = null,
    onPullingChanged: (Boolean) -> Unit = {},
): Modifier {
    if (size.width == 0 || size.height == 0) return this
    val isDetail = detailAtTop != null
    val latestAtTop by rememberUpdatedState(detailAtTop)
    val latestPullingChanged by rememberUpdatedState(onPullingChanged)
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
                minFlingDistance = with(density) { (if (isDetail) 35.dp else 40.dp).toPx() },
                minVelocity = with(density) { 800.dp.toPx() },
                reverseVelocity = with(density) { (if (isDetail) 300.dp else 800.dp).toPx() },
                reduceMotion = reduceMotion,
                scope = scope,
                onPullingChanged = { latestPullingChanged(it) },
                onDismiss = { latestDismiss() },
            )
        }
        DisposableEffect(drag) {
            onDispose { drag.dispose() }
        }
        val surface = if (isDetail) {
            // Sample in the fixed parent before the child can start edge stretch.
            // Leave taps, upward scrolls and horizontal rails to their own handlers.
            pointerInput(drag) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (latestAtTop?.invoke() != true) return@awaitEachGesture
                    val slop = viewConfiguration.touchSlop
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    var dragging = false
                    var previousY = down.position.y + slop
                    drag.pullThreshold = minOf(
                        size.height * 0.25f,
                        128.dp.toPx(),
                        ((size.height - down.position.y) / 2f).coerceAtLeast(56.dp.toPx()),
                    )
                    drag.released = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        tracker.addPosition(change.uptimeMillis, change.position)
                        if (!change.pressed) {
                            drag.released = change.changedToUp()
                            if (dragging) change.consume()
                            break
                        }
                        if (!dragging) {
                            val delta = change.position - down.position
                            if (abs(delta.x) <= slop && abs(delta.y) <= slop) continue
                            if (delta.y <= abs(delta.x) || latestAtTop?.invoke() != true) break
                            dragging = true
                            latestPullingChanged(true)
                        }
                        change.consume()
                        drag.move(Orientation.Vertical, change.position.y - previousY)
                        previousY = change.position.y
                    }
                    if (dragging) drag.settle(Orientation.Vertical, tracker.calculateVelocity().y)
                }
            }
        } else {
            // Draggable reports zero velocity for both a stationary release and cancellation.
            pointerInput(drag) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        drag.pressed = event.changes.any { it.pressed }
                        drag.released = !drag.pressed && event.changes.any { it.changedToUp() }
                    }
                }
            }.nestedScroll(drag)
                .draggable(
                    state = rememberDraggableState { drag.move(Orientation.Horizontal, it) },
                    orientation = Orientation.Horizontal,
                    reverseDirection = rtl,
                    onDragStopped = { drag.settle(Orientation.Horizontal, it) },
                )
                .draggable(
                    state = rememberDraggableState { drag.move(Orientation.Vertical, it) },
                    orientation = Orientation.Vertical,
                    onDragStopped = { drag.settle(Orientation.Vertical, it) },
                )
        }
        surface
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
    private val reverseVelocity: Float,
    private val reduceMotion: Boolean,
    private val scope: CoroutineScope,
    private val onPullingChanged: (Boolean) -> Unit,
    private val onDismiss: () -> Boolean,
) : NestedScrollConnection {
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
        if (isDetail && !dismissed) onPullingChanged(false)
    }

    // Return the page to the top before scrolling the pane. On the way
    // down, take only what the pane could not consume at its top edge.
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (pressed && source == NestedScrollSource.UserInput && available.y < 0f && distance > 0f) {
            Offset(0f, move(Orientation.Vertical, available.y))
        } else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (!pressed || source != NestedScrollSource.UserInput) return Offset.Zero
        return if (available.y > 0f) Offset(0f, move(Orientation.Vertical, available.y)) else Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (axis != Orientation.Vertical || distance == 0f) return Velocity.Zero
        settle(Orientation.Vertical, available.y)
        return Velocity(0f, available.y)
    }

    fun move(orientation: Orientation, delta: Float): Float {
        if (committed || (axis != orientation && distance > 0f)) return 0f
        settling?.cancel()
        settling = null
        axis = orientation
        val previous = distance
        distance = (distance + delta).coerceIn(0f, extent)
        return distance - previous
    }

    fun settle(orientation: Orientation, velocity: Float) {
        if (axis != orientation || committed || settling != null) return
        if (distance == 0f) {
            if (isDetail) onPullingChanged(false)
            return
        }
        val farEnough = distance >= (if (isDetail) pullThreshold else extent * 0.35f)
        val fastEnough = distance >= minFlingDistance && velocity >= minVelocity
        committed = released && velocity > -reverseVelocity && (farEnough || fastEnough)
        val target = if (committed) extent else 0f
        settling = scope.launch {
            if (!reduceMotion && distance != target) {
                AnimationState(distance, velocity).animateTo(
                    target,
                    if (isDetail) {
                        // Carry release velocity into the settle. Stop on first arrival.
                        spring(stiffness = 750f, dampingRatio = 0.85f, visibilityThreshold = 1f)
                    } else {
                        spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 1f)
                    },
                ) {
                    distance = value.coerceIn(0f, extent)
                    if (distance == target) cancelAnimation()
                }
            }
            distance = target
            if (committed) {
                dismissed = onDismiss()
                if (!dismissed) {
                    // Another destination took ownership during the spring.
                    committed = false
                    distance = 0f
                }
            }
            if (isDetail && !dismissed) onPullingChanged(false)
        }
    }
}
