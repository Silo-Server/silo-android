package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.PersonMissingTitles
import org.siloserver.silo.model.request.PersonMissingTitlesCapability
import org.siloserver.silo.model.request.RequestDiscoverySection
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaPage
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestsDiscoverResponse
import org.siloserver.silo.model.request.RequestsFeatureStatus
import org.siloserver.silo.model.request.RequestsListResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.RequestsApi
import org.siloserver.silo.network.apiv2.PageInfo
import org.siloserver.silo.repository.RequestsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PersonMissingTitlesControllerTest {

    /** A strict rating limit can empty a page with more behind it: the list must not end there. */
    @Test
    fun anEmptyPageReadsOnToTheNextTitles() = runTest(UnconfinedTestDispatcher()) {
        val api = PersonApi(page(next = "2"), page(1, next = "3"), page(1, next = "4"), page(2))
        val controller = openList(api)
        assertEquals(listOf("movie-1"), controller.titles())

        // A page of titles already shown is no end either.
        controller.loadMore()
        assertEquals(listOf("movie-1", "movie-2"), controller.titles())
        assertFalse(controller.state.value.hasMore)
        assertEquals(listOf(null, "2", "3", "4"), api.cursors)
    }

    /** A refused cursor must neither loop back to the start by itself nor be sent again. */
    @Test
    fun aRefusedCursorWaitsForARetryFromTheTop() = runTest(UnconfinedTestDispatcher()) {
        val api = PersonApi(page(1, next = "2"), ApiResult.Error(400, "invalid_cursor", ""), page(1, 2))
        val controller = openList(api)

        controller.loadMore()
        assertTrue(controller.state.value.failed)
        assertEquals(listOf("movie-1"), controller.titles())

        controller.loadMore()
        assertEquals(listOf("movie-1", "movie-2"), controller.titles())
        assertEquals(listOf(null, "2", null), api.cursors)
    }

    /** Requests turned off, or another profile or server, must leave no titles and no switch behind. */
    @Test
    fun theListClosesWhenRequestsGoAway() = runTest(UnconfinedTestDispatcher()) {
        val refused = PersonApi(page(1, next = "2"), ApiResult.Error(409, "capability_disabled", ""))
        val controller = openList(refused)
        refused.capability = PersonMissingTitlesCapability("disabled", allowed = false)
        controller.loadMore()
        assertEquals(PersonMissingTitlesState(), controller.state.value)

        val api = PersonApi(page(1))
        val feature = RequestsFeatureStore(RequestsRepository(api)).apply { refresh() }
        val switched = openList(api, feature)
        feature.reset()
        assertEquals(PersonMissingTitlesState(), switched.state.value)
    }

    /** The server refuses a title someone already requested: the card must stop offering Request. */
    @Test
    fun aRefusedDuplicateShowsTheServersState() = runTest(UnconfinedTestDispatcher()) {
        val api = PersonApi(page(1)).apply { requested = true }
        val controller = openList(api)

        controller.request(controller.state.value.items.single())
        api.created.complete(ApiResult.Error(409, "conflict", ""))
        assertTrue(controller.state.value.requesting.isEmpty())
        assertFalse(controller.state.value.items.single().request.requestable)
    }

    /** A Request whose answer was lost must not be sent twice, nor stay offered once the server has it. */
    @Test
    fun aRequestWithALostAnswerIsHeldAndThenShowsTheServersState() = runTest(UnconfinedTestDispatcher()) {
        val api = PersonApi(page(1))
        val controller = openList(api)
        val item = controller.state.value.items.single()

        controller.request(item)
        controller.request(item)
        api.created.complete(ApiResult.NetworkError(IllegalStateException("timed out")))
        controller.request(item)
        assertEquals(1, api.creates)
        assertEquals(setOf("movie-1"), controller.state.value.requesting)

        api.requested = true
        advanceTimeBy(61_000)
        assertTrue(controller.state.value.requesting.isEmpty())
        assertFalse(controller.state.value.items.single().request.requestable)
    }

    /** The server built the new filter's page before it had the requests: they must still show as requested. */
    @Test
    fun requestsThatLandWhileTheFilterChangesStayRequested() = runTest(UnconfinedTestDispatcher()) {
        val api = PersonApi(page(1, 2), page(1, 2))
        val controller = openList(api)
        controller.state.value.items.forEach(controller::request)
        api.pageHold = CompletableDeferred()

        controller.select("movie")
        api.created.complete(ApiResult.Success(record(0)))
        api.pageHold?.complete(Unit)

        assertEquals(listOf("movie-1", "movie-2"), controller.titles())
        assertTrue(controller.state.value.items.none { it.request.requestable })
    }

    private fun TestScope.openList(
        api: PersonApi,
        feature: RequestsFeatureStore? = null,
    ): PersonMissingTitlesController {
        val repository = RequestsRepository(api)
        return PersonMissingTitlesController(backgroundScope, repository, feature ?: RequestsFeatureStore(repository), 7).apply {
            refresh()
            assertTrue(state.value.offered)
            show(PersonFilmographyView.Missing)
        }
    }

    private fun PersonMissingTitlesController.titles() = state.value.items.map { it.key }

    private fun page(vararg ids: Int, next: String? = null) =
        ApiResult.Success(PersonMissingTitles(ids.map { RequestMediaResult("movie", it, "Title $it", request = RequestState(requestable = true)) }, PageInfo(next != null, next)))

    private fun record(tmdbId: Int) =
        MediaRequest("$tmdbId", mediaType = "movie", tmdbId = tmdbId, title = "", status = "pending", outcome = "active", createdAt = "", updatedAt = "")

    private class PersonApi(vararg pages: ApiResult<PersonMissingTitles>) : RequestsApi {
        private val pages = ArrayDeque(pages.toList())
        var capability = PersonMissingTitlesCapability("available", allowed = true)
        val cursors = mutableListOf<String?>()
        val created = CompletableDeferred<ApiResult<MediaRequest>>()
        var pageHold: CompletableDeferred<Unit>? = null
        var creates = 0
        var requested = false

        override suspend fun status() =
            ApiResult.Success(RequestsFeatureStatus(requestsEnabled = true, allowed = true, state = "available"))
        override suspend fun personMissingTitlesCapability() = ApiResult.Success(capability)
        override suspend fun personMissingTitles(personId: Long, mediaType: String?, cursor: String?): ApiResult<PersonMissingTitles> {
            cursors += cursor
            pageHold?.await()
            return pages.removeFirst()
        }
        override suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest> {
            creates++
            val answer = created.await()
            return if (answer is ApiResult.Success) ApiResult.Success(answer.data.copy(id = "${request.tmdbId}", tmdbId = request.tmdbId)) else answer
        }
        override suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> =
            ApiResult.Success(RequestMediaDetail(mediaType, tmdbId, title = "", request = RequestState(requestable = !requested)))

        override suspend fun discover(): ApiResult<RequestsDiscoverResponse> = unused()
        override suspend fun discoverRow(rowKey: String, page: Int): ApiResult<RequestDiscoverySection> = unused()
        override suspend fun search(query: String, mediaType: String?, page: Int): ApiResult<RequestMediaPage> = unused()
        override suspend fun mine(status: String?, outcome: String?, limit: Int?, offset: Int?): ApiResult<RequestsListResponse> = unused()
        override suspend fun get(id: String): ApiResult<MediaRequest> = unused()
        override suspend fun cancel(id: String): ApiResult<MediaRequest> = unused()
        private fun unused(): Nothing = error("not used")
    }
}
