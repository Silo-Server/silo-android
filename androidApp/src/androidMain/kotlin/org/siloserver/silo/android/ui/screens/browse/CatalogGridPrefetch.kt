package org.siloserver.silo.android.ui.screens.browse

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridPrefetchScope
import androidx.compose.foundation.lazy.grid.LazyGridPrefetchStrategy
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState.PrefetchHandle
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope
import androidx.compose.foundation.lazy.layout.PrefetchScheduler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlin.math.abs

/**
 * A [LazyGridState] for a poster grid, which composes the rows about to
 * scroll in while the main thread is idle between frames.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun rememberCatalogGridState(): LazyGridState =
    rememberLazyGridState(prefetchStrategy = remember { LinesAheadPrefetchStrategy(CatalogGridPrefetchLines) })

/**
 * Rows a poster grid keeps composed beyond its edge. The stock strategy keeps
 * one, so a fast fling brings rows in before they are ready and composes them
 * inside the frame; two keeps them ahead of a fling on a phone.
 */
private const val CatalogGridPrefetchLines = 2

/**
 * Compose's default grid prefetch, for [lines] lines instead of one: lines
 * past the edge the grid scrolls toward are composed and measured ahead,
 * the nearest marked urgent once the next scroll delta would reach it.
 */
@OptIn(ExperimentalFoundationApi::class)
internal class LinesAheadPrefetchStrategy(
    private val lines: Int,
    /** Null runs prefetches in the main thread's idle time, as Compose's own grids do. */
    override val prefetchScheduler: PrefetchScheduler? = null,
) : LazyGridPrefetchStrategy {
    private var scrollingForward = false
    private val handles = ArrayList<Pair<Int, List<PrefetchHandle>>>()

    override fun LazyGridPrefetchScope.onScroll(delta: Float, layoutInfo: LazyGridLayoutInfo) {
        val visible = layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) return
        val forward = delta < 0
        val vertical = layoutInfo.orientation == Orientation.Vertical
        val edge = if (forward) visible.last() else visible.first()
        val nextIndex = if (forward) edge.index + 1 else edge.index - 1
        if (nextIndex !in 0 until layoutInfo.totalItemsCount) return
        if (forward != scrollingForward) {
            // Lines the other way won't be reached soon.
            cancelAll()
            scrollingForward = forward
        }
        val first = edge.line(vertical) + if (forward) 1 else -1
        keepOnly(first)
        for (line in window(first)) {
            if (line < 0 || handles.any { it.first == line }) continue
            // A line past the end has nothing to schedule yet; asking again
            // on a later scroll picks up a page loaded since.
            scheduleLinePrefetch(line).takeIf { it.isNotEmpty() }?.let { handles += line to it }
        }
        // As the stock strategy does: the next line is needed by the next
        // frame, so it is composed even past the idle budget.
        val distance = if (forward) {
            edge.offset(vertical) + edge.size(vertical) + layoutInfo.mainAxisItemSpacing - layoutInfo.viewportEndOffset
        } else {
            layoutInfo.viewportStartOffset - edge.offset(vertical) + layoutInfo.mainAxisItemSpacing
        }
        if (distance < abs(delta)) {
            handles.firstOrNull { it.first == first }?.second?.forEach(PrefetchHandle::markAsUrgent)
        }
    }

    /**
     * Compose calls this before [onScroll] when a scroll brings a line in.
     * Lines still ahead are kept; [onScroll] tops the window up.
     */
    override fun LazyGridPrefetchScope.onVisibleItemsUpdated(layoutInfo: LazyGridLayoutInfo) {
        if (handles.isEmpty() || layoutInfo.visibleItemsInfo.isEmpty()) return
        val vertical = layoutInfo.orientation == Orientation.Vertical
        keepOnly(
            if (scrollingForward) {
                layoutInfo.visibleItemsInfo.last().line(vertical) + 1
            } else {
                layoutInfo.visibleItemsInfo.first().line(vertical) - 1
            },
        )
    }

    override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) = Unit

    /**
     * The [lines] lines from [first] in the scroll direction, nearest first,
     * since prefetches run in the order they are scheduled.
     */
    private fun window(first: Int): IntProgression =
        if (scrollingForward) first until first + lines else first downTo first - lines + 1

    /**
     * Cancels the handles for lines outside the window starting at [first].
     * A line that scrolled into view was taken by the layout, so cancelling
     * it changes nothing; one a jump left behind is thrown away.
     */
    private fun keepOnly(first: Int) {
        val window = window(first)
        handles.removeAll { (line, lineHandles) ->
            val outside = line !in window
            if (outside) lineHandles.forEach(PrefetchHandle::cancel)
            outside
        }
    }

    private fun cancelAll() {
        handles.forEach { (_, it) -> it.forEach(PrefetchHandle::cancel) }
        handles.clear()
    }
}

private fun LazyGridItemInfo.line(vertical: Boolean): Int = if (vertical) row else column
private fun LazyGridItemInfo.offset(vertical: Boolean): Int = if (vertical) offset.y else offset.x
private fun LazyGridItemInfo.size(vertical: Boolean): Int = if (vertical) size.height else size.width
