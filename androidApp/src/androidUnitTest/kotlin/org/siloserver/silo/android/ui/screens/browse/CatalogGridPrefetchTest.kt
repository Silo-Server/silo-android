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

    private lateinit var state: LazyGridState

    /** Three columns of 100dp cells in a 250dp viewport, under a spanning header, as the library grid has. */
    private fun setGrid(count: Int) {
        val strategy = LinesAheadPrefetchStrategy(2, ImmediatePrefetchScheduler)
        composeRule.setContent {
            state = rememberLazyGridState(prefetchStrategy = strategy)
            LazyVerticalGrid(columns = GridCells.Fixed(3), state = state, modifier = Modifier.size(300.dp, 250.dp)) {
                item(key = "header", span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.height(40.dp)) }
                items(count, key = { it }) { Box(Modifier.size(100.dp)) }
            }
        }
        composeRule.waitForIdle()
    }

    private fun scrollBy(px: Float) {
        composeRule.runOnIdle { runBlocking { state.scrollBy(px) } }
        composeRule.waitForIdle()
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
