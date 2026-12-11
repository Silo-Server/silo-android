package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch

/**
 * Keeps one item of a lazy list where it is on screen while the items above
 * it change height. A lazy list holds its first visible item in place, so
 * when that item is a hero that grows or shrinks (a season with nothing to
 * play drops Play and the version card), everything below it moves; holding
 * the row the user just tapped moves the content above it instead.
 *
 * The hold lasts until the list next scrolls, by the user or by code.
 */
@Stable
class HeldListPosition internal constructor(private val listState: LazyListState) {
    private class Held(val key: Any, val index: Int, val offset: Int)

    private var held: Held? = null

    /** Holds the visible item with [key] at its current place; does nothing if it is off screen. */
    fun hold(key: Any) {
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        held = Held(key, item.index, item.offset)
    }

    internal fun release() {
        held = null
    }

    /** How far the held item has moved since [hold]; null when that can't be told. */
    internal fun drift(info: LazyListLayoutInfo): Int? {
        val held = held ?: return null
        val visible = info.visibleItemsInfo
        visible.firstOrNull { it.key == held.key }?.let { return it.offset - held.offset }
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
