package org.siloserver.silo.android.ui.screens.browse

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.layout.PrefetchRequest
import androidx.compose.foundation.lazy.layout.PrefetchRequestScope
import androidx.compose.foundation.lazy.layout.PrefetchScheduler
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Robolectric gives lazy layouts a scheduler that never runs a prefetch, so
 * these run each one on the main looper as soon as it is asked for.
 */
@OptIn(ExperimentalFoundationApi::class)
private object ImmediatePrefetchScheduler : PrefetchScheduler {
    private val unlimited = object : PrefetchRequestScope {
        override fun availableTimeNanos() = Long.MAX_VALUE
    }

    override fun schedulePrefetch(prefetchRequest: PrefetchRequest) {
        Handler(Looper.getMainLooper()).post {
            while (with(prefetchRequest) { unlimited.execute() }) Unit
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CatalogGridPrefetchTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val composed = mutableSetOf<Int>()
    private val compositions = mutableMapOf<Int, Int>()
    private val compositionOrder = mutableListOf<Int>()
    private lateinit var state: LazyGridState

    /** Three columns of 100dp cells in a 250dp viewport, under a spanning header, as the library grid has. */
    private fun setGrid(count: Int) {
        val strategy = LinesAheadPrefetchStrategy(2, ImmediatePrefetchScheduler)
        composeRule.setContent {
            state = rememberLazyGridState(prefetchStrategy = strategy)
            LazyVerticalGrid(columns = GridCells.Fixed(3), state = state, modifier = Modifier.size(300.dp, 250.dp)) {
                item(key = "header", span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.height(40.dp)) }
                items(count, key = { it }) { index ->
                    DisposableEffect(index) {
                        composed += index
                        compositions[index] = (compositions[index] ?: 0) + 1
                        compositionOrder += index
                        onDispose { composed -= index }
                    }
                    Box(Modifier.size(100.dp))
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun scrollBy(px: Float) {
        composeRule.runOnIdle { runBlocking { state.scrollBy(px) } }
        composeRule.waitForIdle()
    }

    /** Scrolling down composes the two rows below the last one on screen before they scroll in. */
    @Test
    fun keepsTwoRowsComposedAheadOfAForwardScroll() {
        setGrid(count = 60)
        scrollBy(10f)
        scrollBy(10f)
        val lastVisibleRow = composeRule.runOnIdle { state.layoutInfo.visibleItemsInfo.last().row }
        // Row 0 is the header; card rows start at 1, three cards each.
        val firstAhead = lastVisibleRow * 3
        assertTrue(
            (firstAhead until firstAhead + 6).all { it in composed },
            "rows ${lastVisibleRow + 1} and ${lastVisibleRow + 2} composed: $composed",
        )
    }

    /**
     * Crossing a row keeps the row still ahead: its cards are composed once,
     * not thrown away and composed again at every row boundary.
     */
    @Test
    fun keepsTheRowStillAheadWhenARowScrollsIn() {
        setGrid(count = 60)
        repeat(40) { scrollBy(10f) }
        val again = compositions.filterValues { it > 1 }
        assertTrue(again.isEmpty(), "cards composed more than once: $again")
    }

    /** Scrolling up prefetches the row next to the top edge before the one beyond it. */
    @Test
    fun prefetchesTheNearestRowFirstWhenScrollingBack() {
        setGrid(count = 60)
        // Down to card row 10, past everything a scroll back up would prefetch.
        repeat(100) { scrollBy(10f) }
        val firstVisibleRow = composeRule.runOnIdle { state.layoutInfo.visibleItemsInfo.first().row }
        compositionOrder.clear()
        scrollBy(-1f)
        // Grid row r holds cards (r - 1) * 3 until r * 3, after the header's row 0.
        val nearest = (firstVisibleRow - 2) * 3
        val beyond = (firstVisibleRow - 3) * 3
        assertTrue(nearest in compositionOrder && beyond in compositionOrder, "both rows prefetched: $compositionOrder")
        assertTrue(
            compositionOrder.indexOf(nearest) < compositionOrder.indexOf(beyond),
            "row ${firstVisibleRow - 1} composed before row ${firstVisibleRow - 2}: $compositionOrder",
        )
    }

    /** Lines past the end, and a turn back toward the top, schedule nothing that breaks the grid. */
    @Test
    fun scrollsToTheEndAndBackWithoutFailing() {
        setGrid(count = 20)
        repeat(40) { scrollBy(25f) }
        val lastIndex = composeRule.runOnIdle { state.layoutInfo.visibleItemsInfo.last().index }
        assertEquals(20, lastIndex, "the last card (index 20, after the header) is on screen")
        repeat(40) { scrollBy(-25f) }
        assertEquals(0, composeRule.runOnIdle { state.firstVisibleItemIndex })
    }
}
