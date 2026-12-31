package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

/** The state of a page of rows, which gets its next rows ready between frames. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberTvPageState(): LazyListState {
    val state = rememberLazyListState(cacheWindow = TvPageWindow)
    // Until its first scroll, Compose (1.13) asks for rows at low priority, and
    // loses the first one it asks for at high priority. That row was then built
    // in the frame of the press that brought it in. This makes all of them high.
    return remember(state) { state.also { it.dispatchRawDelta(0f) } }
}

/**
 * How far past the screen rows are composed in advance, and kept once left:
 * about four rows, so going back and forth between a few of them builds none
 * again. The same both ways: after a turn Compose fills the side now behind at
 * once, in the frame that turns.
 */
@OptIn(ExperimentalFoundationApi::class)
private val TvPageWindow = LazyLayoutCacheWindow(ahead = 1200.dp, behind = 1200.dp)

/**
 * The state of a row of cards inside a page of rows.
 *
 * The page prepares its next row between frames. Left to itself it composes
 * the cards one by one but then measures the whole row at once, which takes
 * longer than a frame lasts. This row measures each card along with composing
 * it, so all of it fits in the gaps.
 */
@Suppress("DEPRECATION") // The replacement, a cache window, can't measure cards ahead.
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberTvRowState(): LazyListState =
    rememberLazyListState(prefetchStrategy = remember { TvRowPrefetchStrategy() })

@Suppress("DEPRECATION")
@OptIn(ExperimentalFoundationApi::class)
private class TvRowPrefetchStrategy(
    private val scrolling: LazyListPrefetchStrategy = LazyListPrefetchStrategy(),
) : LazyListPrefetchStrategy by scrolling {
    override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) {
        // Unknown until the page has measured a row like this one.
        val cards = nestedPrefetchItemCount.takeIf { it > 0 } ?: FirstRowCards
        // A row in a page that scrolls down leaves its cards free to choose either size.
        repeat(cards) { schedulePrecompositionAndPremeasure(firstVisibleItemIndex + it, Constraints()) }
    }
}

private const val FirstRowCards = 2
