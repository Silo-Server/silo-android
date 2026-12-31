package org.siloserver.silo.viewmodel

import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.io.IOException
import org.siloserver.silo.common.i18n.english
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.network.ApiResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A page fetched at `offset = N` describes a list that a refresh has since
 * thrown away. Gating the TRIGGERS cannot prevent this on its own — the page is
 * already in flight when the refresh starts, and nothing cancels it — so the
 * check that matters happens when the page lands.
 *
 * These lists refresh on every resume, which is exactly when a viewer comes
 * back from a detail page, so the interleaving is ordinary rather than exotic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PersonalListViewModelGenerationTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun item(id: String) = BrowseItem(contentId = id, type = "movie", title = id)

    private fun page(vararg ids: String, hasMore: Boolean = false) = ApiResult.Success(
        CatalogResponse(items = ids.map(::item), hasMore = hasMore, total = ids.size),
    )

    private class TestList : PersonalListViewModel(pageSize = 2) {
        val pending = ArrayDeque<CompletableDeferred<ApiResult<CatalogResponse>>>()
        val offsets = mutableListOf<Int>()

        override suspend fun fetchPage(
            offset: Int,
            limit: Int,
            query: PersonalListQuery,
            continuation: org.siloserver.silo.network.apiv2.CatalogContinuationV2?,
        ): ApiResult<CatalogResponse> {
            offsets += offset
            val deferred = CompletableDeferred<ApiResult<CatalogResponse>>()
            pending.addLast(deferred)
            return deferred.await()
        }

        fun start() = loadInitial()
    }

    /** The exceptions' messages name the server's address, port and request URL. */
    @Test
    fun aRequestWithoutAnAnswerIsReportedWithoutTheServersAddress() = runTest {
        for ((exception, shown) in listOf(
            IOException("Failed to connect to /203.0.113.7:8080") to "Network error. Check your connection.",
            HttpRequestTimeoutException("http://203.0.113.7:8080/api/v2/watchlist", 60_000) to
                "The server took too long to respond. Try again.",
        )) {
            val vm = TestList()
            vm.start()
            vm.pending.removeFirst().complete(ApiResult.NetworkError(exception))
            assertEquals(shown, vm.uiState.value.error?.english())
        }
    }

    @Test
    fun refreshDiscardsAPageThatWasAlreadyInFlight() = runTest {
        val vm = TestList()
        vm.start()
        vm.pending.removeFirst().complete(page("a", "b", hasMore = true))
        assertEquals(listOf("a", "b"), vm.uiState.value.items.map { it.contentId })

        // Page two goes out, then a resume refresh replaces the whole list.
        vm.loadMore()
        val pageTwo = vm.pending.removeFirst()
        vm.refresh()
        val refreshed = vm.pending.removeFirst()
        assertEquals(listOf(0, 2, 0), vm.offsets)

        // The refresh lands first and publishes a coherent page one.
        refreshed.complete(page("x", "y", hasMore = true))
        assertEquals(listOf("x", "y"), vm.uiState.value.items.map { it.contentId })

        // The superseded page must not append: items fetched at offset 2 of the
        // OLD list would land after "y" and leave a hole where the middle was.
        pageTwo.complete(page("c", "d"))
        assertEquals(listOf("x", "y"), vm.uiState.value.items.map { it.contentId })
        assertFalse(vm.uiState.value.isLoadingMore)
    }

    /**
     * A reset and a refresh claim DIFFERENT flags, so neither can be trusted to
     * clear the other's on its way past. These two cover both orderings; before
     * each request released the flag it actually owned, one of them left the
     * surface spinning forever.
     */
    @Test
    fun aResetSupersededByARefreshDoesNotStrandIsLoading() = runTest {
        val vm = TestList()
        vm.start()
        vm.pending.removeFirst().complete(page("a", "b", hasMore = true))

        vm.retry()
        val staleReset = vm.pending.removeFirst()
        assertTrue(vm.uiState.value.isLoading, "the reset should have claimed isLoading")

        vm.refresh()
        vm.pending.removeFirst().complete(page("x", "y"))
        staleReset.complete(page("stale"))

        assertFalse(vm.uiState.value.isLoading, "isLoading must not outlive the reset that claimed it")
        assertFalse(vm.uiState.value.isRefreshing)
        assertEquals(listOf("x", "y"), vm.uiState.value.items.map { it.contentId })
    }
}
