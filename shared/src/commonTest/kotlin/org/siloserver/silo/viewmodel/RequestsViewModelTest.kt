package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestDiscoverySection
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaPage
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestOutcome
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestStatus
import org.siloserver.silo.model.request.RequestsDiscoverResponse
import org.siloserver.silo.model.request.RequestsFeatureStatus
import org.siloserver.silo.model.request.RequestsListResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.RequestsApi
import org.siloserver.silo.repository.RequestsRepository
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RequestsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `detail view model loads detail and refreshes after submit`() = runTest(dispatcher) {
        val detail = RequestMediaDetail(
            mediaType = RequestMediaType.Movie,
            tmdbId = 33,
            imdbId = "tt33",
            title = "Deep Archive",
            year = 2025,
            overview = "Buried media returns.",
            posterPath = "/poster.jpg",
            backdropPath = "/backdrop.jpg",
            request = RequestState(requestable = true),
        )
        val created = stubRequest(id = "request-33", tmdbId = 33, title = "Deep Archive")
        val refreshedDetail = detail.copy(
            request = RequestState(
                status = RequestStatus.Pending,
                requestable = false,
                requestId = "request-33",
            ),
        )
        val api = FakeRequestsApi(
            detailResults = ArrayDeque(
                listOf(
                    ApiResult.Success(detail),
                    ApiResult.Success(refreshedDetail),
                ),
            ),
            createResult = ApiResult.Success(created),
        )
        val viewModel = RequestDetailViewModel(
            repository = RequestsRepository(api),
            mediaType = RequestMediaType.Movie,
            tmdbId = 33,
        )
        assertEquals(RequestPrimaryAction.Request, viewModel.uiState.value.primaryAction)

        viewModel.submitRequest()
        val state = viewModel.uiState.value

        assertFalse(state.isLoading)
        assertFalse(state.isSubmitting)
        assertEquals(refreshedDetail, state.detail)
        assertEquals(1, state.submittedCount)
        assertEquals(RequestPrimaryAction.Status(RequestDisplayState.Pending), state.primaryAction)
        assertNull(state.actionErrorMessage)
        assertEquals(
            CreateMediaRequest(
                mediaType = RequestMediaType.Movie,
                tmdbId = 33,
                imdbId = "tt33",
                title = "Deep Archive",
                year = 2025,
                overview = "Buried media returns.",
                posterPath = "/poster.jpg",
                backdropPath = "/backdrop.jpg",
            ),
            api.createRequests.single(),
        )
        // The create patched the user's list, so the re-read reuses it.
        assertEquals(
            listOf("detail:movie:33", "mine", "detail:movie:33"),
            api.calls,
        )
    }

    @Test
    fun `an unconfirmed create stays held until a read shows the request`() = runTest(dispatcher) {
        val requestable = RequestMediaDetail(
            mediaType = RequestMediaType.Movie,
            tmdbId = 33,
            title = "Deep Archive",
            request = RequestState(requestable = true),
        )
        val api = FakeRequestsApi(
            // The first read, then the one right after the timeout: the server
            // hasn't committed the create yet.
            detailResults = ArrayDeque(listOf(ApiResult.Success(requestable), ApiResult.Success(requestable))),
            createResult = ApiResult.NetworkError(IllegalStateException("timed out")),
        )
        val viewModel = RequestDetailViewModel(RequestsRepository(api), RequestMediaType.Movie, 33)

        viewModel.submitRequest()
        assertTrue(viewModel.uiState.value.isSubmissionUnconfirmed)
        assertTrue(viewModel.uiState.value.primaryAction != RequestPrimaryAction.Request)
        viewModel.submitRequest()
        assertEquals(1, api.createRequests.size)

        // The hold lapses on its own.
        dispatcher.scheduler.advanceTimeBy(61_000)
        assertFalse(viewModel.uiState.value.isSubmissionUnconfirmed)
    }
}

private class FakeRequestsApi(
    private val detailResults: ArrayDeque<ApiResult<RequestMediaDetail>>,
    private val createResult: ApiResult<MediaRequest>,
) : RequestsApi {

    val calls = mutableListOf<String>()
    val createRequests = mutableListOf<CreateMediaRequest>()

    override suspend fun status(): ApiResult<RequestsFeatureStatus> {
        calls += "status"
        return ApiResult.Success(RequestsFeatureStatus(requestsEnabled = true))
    }

    override suspend fun discover(): ApiResult<RequestsDiscoverResponse> {
        calls += "discover"
        return ApiResult.Success(RequestsDiscoverResponse())
    }

    override suspend fun discoverRow(rowKey: String, page: Int): ApiResult<RequestDiscoverySection> =
        ApiResult.Success(RequestDiscoverySection(key = rowKey, title = rowKey, page = page))

    override suspend fun search(
        query: String,
        mediaType: String?,
        page: Int,
    ): ApiResult<RequestMediaPage> = ApiResult.Success(RequestMediaPage())

    override suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> {
        calls += "detail:$mediaType:$tmdbId"
        return detailResults.removeFirstOrNull()
            ?: ApiResult.NetworkError(IllegalStateException("no detail fake"))
    }

    override suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest> {
        createRequests += request
        return createResult
    }

    override suspend fun mine(
        status: String?,
        outcome: String?,
        limit: Int?,
        offset: Int?,
    ): ApiResult<RequestsListResponse> {
        calls += "mine"
        return ApiResult.Success(RequestsListResponse())
    }

    override suspend fun get(id: String): ApiResult<MediaRequest> =
        ApiResult.NetworkError(IllegalStateException("no get fake"))

    override suspend fun cancel(id: String): ApiResult<MediaRequest> =
        ApiResult.NetworkError(IllegalStateException("no cancel fake"))

    override suspend fun removeFailed(id: String): ApiResult<Unit> = ApiResult.Success(Unit)
}

private fun stubRequest(
    id: String,
    tmdbId: Int,
    title: String,
): MediaRequest = MediaRequest(
    id = id,
    mediaType = RequestMediaType.Movie,
    tmdbId = tmdbId,
    title = title,
    year = 2026,
    status = RequestStatus.Pending,
    outcome = RequestOutcome.Active,
    createdAt = "2026-06-01T00:00:00Z",
    updatedAt = "2026-06-01T00:00:00Z",
)
