package org.siloserver.silo.android.ui.screens.browse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.BrowseItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogPositionPagerTest {
    private fun titles(start: Int, count: Int) =
        List(count) { BrowseItem(contentId = "t${start + it}", title = "Title ${start + it}", type = "movie") }

    private fun TestScope.pager(total: Int, read: suspend (Int, Int) -> List<BrowseItem>?): CatalogPositionPager =
        CatalogPositionPager(total, backgroundScope, retryDelayMillis = 2_000L, read = read)

    @Test
    fun capsConcurrentReadsAndCancelsTheOnesTheScrollHasPassed() = runTest {
        val started = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        val pager = pager(10_000) { start, _ ->
            started += start
            try {
                CompletableDeferred<Unit>().await()
                null
            } finally {
                // Only a cancelled read gets here: none of them ever answers.
                cancelled += start
            }
        }

        // Six pages on screen at once (a tall tablet in compact density).
        pager.show(0..599)
        runCurrent()
        assertEquals(CatalogPositionPager.MAX_CONCURRENT_READS, pager.pagesInFlight.size)
        assertEquals(setOf(0, 1, 2, 3), pager.pagesInFlight)

        // A fling far down the list: the reads it left behind give way.
        pager.show(5_000..5_020)
        runCurrent()
        assertEquals(setOf(0, 100, 200, 300), cancelled.toSet())
        assertEquals(setOf(50, 51, 49, 52), pager.pagesInFlight)
    }

    @Test
    fun aFailedPageIsReadAgainAfterTheRetryDelay() = runTest {
        var attempts = 0
        val pager = pager(100) { start, limit ->
            attempts++
            if (attempts == 1) null else titles(start, limit)
        }
        pager.show(0..10)
        runCurrent()
        assertFalse(pager.isLoaded(0..10))
        advanceTimeBy(1_999)
        runCurrent()
        assertFalse(pager.isLoaded(0..10))
        advanceTimeBy(2)
        runCurrent()
        assertTrue(pager.isLoaded(0..10))
        assertEquals(2, attempts)
    }
}
