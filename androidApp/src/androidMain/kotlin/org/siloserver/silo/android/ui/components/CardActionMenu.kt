package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import org.siloserver.silo.android.ui.theme.MenuDimens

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
    val press = menu.pressPosition
    if (press == null) {
        // Keyboard and accessibility actions have no pointer. Keep the card as their anchor.
        MediaActionMenu(menu.expanded, menu::dismiss, content)
        return
    }
    if (!menu.expanded) return

    TouchActionMenu(
        press = press,
        onDismissRequest = menu::dismiss,
        modifier = Modifier.widthIn(min = 244.dp),
        content = content,
    )
}

@Composable
internal fun TouchActionMenu(
    press: IntOffset,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    properties: PopupProperties = PopupProperties(focusable = true),
    content: @Composable ColumnScope.() -> Unit,
) {
    val window = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    val margin = with(density) { 8.dp.roundToPx() }
    val bounds = IntRect(
        left = insets.getLeft(density, direction) + margin,
        top = insets.getTop(density) + margin,
        right = window.width - insets.getRight(density, direction) - margin,
        bottom = window.height - insets.getBottom(density) - margin,
    )
    if (bounds.isEmpty) return
    val position = TouchMenuPosition(press, bounds, margin)
    val maxWidth = with(density) { bounds.width.toDp().coerceAtMost(320.dp) }
    val maxHeight = with(density) { position.availableHeight.toDp() }

    Popup(
        popupPositionProvider = position,
        onDismissRequest = onDismissRequest,
        properties = properties,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = maxWidth)
                .heightIn(max = maxHeight)
                .then(modifier)
                .trackMenuPress(),
            shape = RoundedCornerShape(MenuDimens.cornerRadius),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 12.dp,
            border = BorderStroke(MenuDimens.borderThickness, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier.width(IntrinsicSize.Max)
                    .verticalScroll(scrollState)
                    .padding(vertical = 8.dp),
                content = content,
            )
        }
    }
}

// Keep one edge beside the finger even when the actions need to scroll.
private class TouchMenuPosition(press: IntOffset, private val bounds: IntRect, gap: Int) : PopupPositionProvider {
    private val y = press.y.coerceIn(bounds.top, bounds.bottom)
    private val below = bounds.bottom - y >= y - bounds.top
    private val x = press.x
    private val space = if (below) bounds.bottom - y else y - bounds.top
    val availableHeight = (space - gap).coerceAtLeast(1)

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        // A resize can deliver the previous popup size before the new constraints take effect.
        val maxLeft = (bounds.right - popupContentSize.width).coerceAtLeast(bounds.left)
        val maxTop = (bounds.bottom - popupContentSize.height).coerceAtLeast(bounds.top)
        val top = if (below) bounds.bottom - availableHeight else bounds.top + availableHeight - popupContentSize.height
        return IntOffset(
            x = (x - popupContentSize.width / 2).coerceIn(bounds.left, maxLeft),
            y = top.coerceIn(bounds.top, maxTop),
        )
    }
}
