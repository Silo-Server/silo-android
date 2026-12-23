package org.siloserver.silo.repository

import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaPage
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestOutcome
import org.siloserver.silo.model.request.RequestsDiscoverResponse
import org.siloserver.silo.model.request.RequestsFeatureStatus
import org.siloserver.silo.model.request.RequestsListResponse
import org.siloserver.silo.model.request.RequestStatus
import org.siloserver.silo.model.request.RequestDiscoverySection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.RequestsApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun stubRequest(
    id: String,
    tmdbId: Int,
): MediaRequest = MediaRequest(
    id = id,
    mediaType = RequestMediaType.Movie,
    tmdbId = tmdbId,
    title = "Movie $tmdbId",
    year = 2026,
    status = RequestStatus.Pending,
    outcome = RequestOutcome.Active,
    createdAt = "2026-06-01T00:00:00Z",
    updatedAt = "2026-06-01T00:00:00Z",
)

private class FakeRequestsApi(
    private val mineResult: ApiResult<RequestsListResponse>,
    private val mineGate: CompletableDeferred<Unit>,
) : RequestsApi {

    override suspend fun status(): ApiResult<RequestsFeatureStatus> =
        ApiResult.Success(RequestsFeatureStatus(requestsEnabled = true))

    override suspend fun discover(): ApiResult<RequestsDiscoverResponse> =
        ApiResult.Success(RequestsDiscoverResponse())

    override suspend fun discoverRow(rowKey: String, page: Int): ApiResult<RequestDiscoverySection> =
        ApiResult.Success(RequestDiscoverySection(key = rowKey, title = rowKey, page = page))

    override suspend fun search(
        query: String,
        mediaType: String?,
        page: Int,
    ): ApiResult<RequestMediaPage> = ApiResult.Success(RequestMediaPage(page = page))

    override suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> =
        ApiResult.NetworkError(IllegalStateException("no fake"))

    override suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest> =
        ApiResult.NetworkError(IllegalStateException("no fake"))

    override suspend fun mine(
        status: String?,
        outcome: String?,
        limit: Int?,
        offset: Int?,
    ): ApiResult<RequestsListResponse> {
        mineGate.await()
        return mineResult
    }

    override suspend fun get(id: String): ApiResult<MediaRequest> =
        ApiResult.NetworkError(IllegalStateException("no fake"))

    override suspend fun cancel(id: String): ApiResult<MediaRequest> =
        ApiResult.NetworkError(IllegalStateException("no fake"))
}

class RequestsRepositoryTest {

    @Test
    fun `a read that answers after reset stores nothing`() = runTest {
        val previous = stubRequest("a", 1)
        val gate = CompletableDeferred<Unit>()
        val api = FakeRequestsApi(mineResult = ApiResult.Success(RequestsListResponse(listOf(previous))), mineGate = gate)
        val repo = RequestsRepository(api)

        val read = async { repo.refreshMine() }
        runCurrent()
        // The profile switches while the previous profile's list is in flight.
        repo.reset()
        gate.complete(Unit)

        assertTrue(read.await() is ApiResult.Error)
        assertTrue(repo.mine.first().isEmpty())
        assertNull(repo.cache.ownRecord(previous.cacheKey()))
    }
}
