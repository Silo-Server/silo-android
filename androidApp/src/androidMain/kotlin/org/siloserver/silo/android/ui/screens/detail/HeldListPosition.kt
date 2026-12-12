package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Keeps one item of a lazy list where it is on screen while the items above
 * it change height. A lazy list holds its first visible item in place, so
 * when that item is a hero that grows or shrinks (a season with nothing to
 * play drops Play and the version card), everything below it moves; holding
 * the row the user just tapped moves the content above it instead.
 *
 * The hold lasts until the list next scrolls, by the user or by code, and
 * absorbs every height change above the row until then, not only the one the
 * tap caused. Resizing the list (rotating or unfolding the device, which can
 * also switch the page's layout) ends it too. Code that scrolls the list itself should [release] the hold
 * first: a programmatic scroll that ends within one frame may never be seen
 * as a scroll in progress.
 */
@Stable
class HeldListPosition internal constructor(private val listState: LazyListState) {
    private class Held(val key: Any, val index: Int, val offset: Int, val anchorTop: Float?, val viewport: IntSize)

    private var held: Held? = null

    /** Where the [holdAnchor] row is laid out; read when needed, so always current. */
    internal var anchor: LayoutCoordinates? = null

    /**
     * Holds the visible item with [key] at its current place, or the
     * [holdAnchor] row inside it when there is one; does nothing if the item
     * is off screen.
     */
    fun hold(key: Any) {
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        held = Held(key, item.index, item.offset, anchorTop(), listState.layoutInfo.viewportSize)
    }

    /** Lets the held row move with the content again. */
    fun release() {
        held = null
    }

    private fun anchorTop(): Float? = anchor?.takeIf { it.isAttached }?.positionInRoot()?.y

    /** How far the held row has moved since [hold]; null when that can't be told. */
    internal fun drift(info: LazyListLayoutInfo): Int? {
        val held = held ?: return null
        if (info.viewportSize != held.viewport) {
            release()
            return null
        }
        val visible = info.visibleItemsInfo
        visible.firstOrNull { it.key == held.key }?.let { item ->
            val anchorDrift = held.anchorTop?.let { heldTop -> anchorTop()?.minus(heldTop)?.roundToInt() }
            return anchorDrift ?: (item.offset - held.offset)
        }
        // Pushed below the screen by the item above it growing: it starts
        // where that item ends.
        val above = visible.lastOrNull()?.takeIf { it.index == held.index - 1 } ?: return null
        return above.offset + above.size + info.mainAxisItemSpacing - held.offset
    }
}

@Composable
fun rememberHeldListPosition(listState: LazyListState): HeldListPosition {
    val held = remember(listState) { HeldListPosition(listState) }
    LaunchedEffect(held) {
        launch {
            snapshotFlow { listState.isScrollInProgress }.collect { scrolling -> if (scrolling) held.release() }
        }
        // A raw delta is not a scroll in progress, so it doesn't release the hold.
        snapshotFlow { listState.layoutInfo }.collect { info ->
            val drift = held.drift(info)
            if (drift != null && drift != 0) listState.dispatchRawDelta(drift.toFloat())
        }
    }
    return held
}

/**
 * Marks the row a [HeldListPosition] holds when it sits inside a list item
 * rather than being one, such as the season row inside a wide screen's hero:
 * the hold then keeps this row in place, not its item's top.
 */
fun Modifier.holdAnchor(position: HeldListPosition): Modifier = onGloballyPositioned { position.anchor = it }
