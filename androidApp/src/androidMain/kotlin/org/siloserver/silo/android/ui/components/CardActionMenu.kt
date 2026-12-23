package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round

internal class CardMenuState {
    var coordinates: LayoutCoordinates? = null
    var pointer: Offset? = null

    var expanded by mutableStateOf(false)
        private set
    var pressPosition by mutableStateOf<IntOffset?>(null)
        private set

    fun open() {
        pressPosition = pointer?.let { point ->
            coordinates?.takeIf { it.isAttached }?.localToWindow(point)?.round()
        }
        expanded = true
    }

    fun dismiss() {
        expanded = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.cardMenuClickable(
    menu: CardMenuState,
    hasMenu: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    if (!hasMenu) return combinedClickable(onClick = onClick)
    // Only observe the pointer. combinedClickable owns recognition, cancellation and semantics.
    return this
        .onPlaced { menu.coordinates = it }
        .pointerInput(menu) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                menu.pointer = down.position
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id && it.pressed } ?: break
                        menu.pointer = change.position
                    }
                } finally {
                    menu.pointer = null
                }
            }
        }
        .combinedClickable(onClick = onClick, onLongClick = menu::open)
}

@Composable
internal fun CardActionMenu(menu: CardMenuState, content: @Composable ColumnScope.() -> Unit) {
    // Keyboard and accessibility actions have no pointer. The menu then opens beside the card.
    SiloMenuPopup(
        expanded = menu.expanded,
        onDismissRequest = menu::dismiss,
        modifier = Modifier.widthIn(min = 244.dp),
        press = menu.pressPosition,
        atPress = true,
        content = content,
    )
}
