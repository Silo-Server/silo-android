package org.siloserver.silo.android.ui.components

import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round

private class MenuPresses(val window: View) {
    var tap: IntOffset? = null
    var time = 0L

    fun take(): IntOffset? = tap.also { tap = null }
        ?.takeIf { SystemClock.uptimeMillis() - time in 0..500 }
}

private val LocalMenuPresses = staticCompositionLocalOf<MenuPresses?> { null }

@Composable
internal fun MenuPressHost(content: @Composable () -> Unit) {
    val window = LocalView.current.rootView
    val presses = remember(window) { MenuPresses(window) }
    CompositionLocalProvider(LocalMenuPresses provides presses) {
        Box(Modifier.trackMenuPress(), propagateMinConstraints = true) { content() }
    }
}

/** Consume the opening tap once. Later recompositions keep the same anchor. */
@Composable
internal fun rememberMenuPress(): IntOffset? {
    val presses = LocalMenuPresses.current
    return remember(presses) { presses?.take() }
}

private class MenuCoordinates(var layout: LayoutCoordinates? = null)

/** Observe without consuming the gesture. Popup and dialog windows have their own origins. */
@Composable
internal fun Modifier.trackMenuPress(): Modifier {
    val presses = LocalMenuPresses.current ?: return this
    val coordinates = remember { MenuCoordinates() }
    return onPlaced { coordinates.layout = it }
        .onPreviewKeyEvent {
            presses.tap = null
            false
        }
        .pointerInput(presses) {
            val origin = IntArray(2)
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                presses.tap = null
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    if (change.pressed) continue
                    val layout = coordinates.layout?.takeIf { it.isAttached } ?: break
                    val point = layout.localToScreen(change.position)
                    if (point.isSpecified) {
                        presses.window.getLocationOnScreen(origin)
                        presses.tap = point.round() - IntOffset(origin[0], origin[1])
                        presses.time = change.uptimeMillis
                    }
                    break
                }
            }
        }
}
