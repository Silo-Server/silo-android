package org.siloserver.silo.network.api

import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.RequestOffer
import org.siloserver.silo.model.request.PendingRequestSettings
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaPage
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestsDiscoverResponse
import org.siloserver.silo.model.request.RequestsFeatureStatus
import org.siloserver.silo.model.request.RequestsListResponse
import org.siloserver.silo.model.request.RequestDiscoverySection
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.OwnerPolicy
import org.siloserver.silo.network.apiv2.ownedV2Call
import org.siloserver.silo.network.apiv2.safeApiV2Call
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.ApiResult
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart

/**
 * User-facing media request endpoints. Kept behind an interface so repository
 * tests can fake the transport, matching the DeviceLogin API shape.
 */
interface RequestsApi {

    suspend fun status(): ApiResult<RequestsFeatureStatus>

    suspend fun discover(): ApiResult<RequestsDiscoverResponse>

    /** One page of a row of the server's Discover layout, for its See all page. */
    suspend fun discoverRow(rowKey: String, page: Int = 1): ApiResult<RequestDiscoverySection>

    suspend fun search(
        query: String,
        mediaType: String? = null,
        page: Int = 1,
    ): ApiResult<RequestMediaPage>

    suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail>

    suspend fun options(mediaType: String, tmdbId: Int, seasons: List<Int> = emptyList()): ApiResult<RequestOffer> =
        ApiResult.Error(0, "capability_unsupported", "Request options are not supported.")

    suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest>

    suspend fun mine(
        status: String? = null,
        outcome: String? = null,
        limit: Int? = null,
        offset: Int? = null,
    ): ApiResult<RequestsListResponse>

    suspend fun get(id: String): ApiResult<MediaRequest>

    suspend fun pendingOptions(id: String): ApiResult<RequestOffer> =
        ApiResult.Error(0, "capability_unsupported", "Pending settings are not supported.")

    suspend fun updateOptions(id: String, settings: PendingRequestSettings): ApiResult<MediaRequest> =
        ApiResult.Error(0, "capability_unsupported", "Pending settings are not supported.")

    suspend fun selectionFollow(id: String, follow: Boolean): ApiResult<Unit> =
        ApiResult.Error(0, "capability_unsupported", "Selection follows are not supported.")

    suspend fun cancelSelection(id: String): ApiResult<MediaRequest> =
        ApiResult.Error(0, "capability_unsupported", "Selections are not supported.")

    suspend fun cancel(id: String): ApiResult<MediaRequest>

    /**
     * `DELETE /api/v2/requests/{id}`: delete one of the viewer's failed
     * requests that delivered nothing. Answers 204, or 409 once the request was
     * retried, completed, or delivered a copy. Offered only when the server
     * reports `remove_failed_supported`; fakes that don't exercise it inherit this refusal.
     */
    suspend fun removeFailed(id: String): ApiResult<Unit> =
        ApiResult.Error(0, "capability_unsupported", "Removing failed requests is not supported.")

    /**
     * `PUT /api/v2/requests/follows/{media_type}/{tmdb_id}`: notify the viewer
     * when a title someone else requested becomes available. Answers with the
     * title's request state. Idempotent. Fakes that don't exercise following
     * inherit these refusals.
     */
    suspend fun follow(mediaType: String, tmdbId: Int, catalogSeasonId: String? = null): ApiResult<RequestState> =
        ApiResult.Error(0, "capability_unsupported", "Following is not supported.")

    /** `DELETE` of the same path: stop the notification. Answers 204 whether or not the viewer followed. */
    suspend fun unfollow(mediaType: String, tmdbId: Int, catalogSeasonId: String? = null): ApiResult<Unit> =
        ApiResult.Error(0, "capability_unsupported", "Following is not supported.")
}

/**
 * Creates, settings saves, cancels and removals go out on [nonReplayingClient],
 * whose engine never resends a request after its connection drops: the server
 * may already have acted, and would refuse the copy. Reads and the idempotent
 * follow calls use [client].
 */
class DefaultRequestsApi(
    private val client: HttpClient,
    private val gate: ApiV2Gate,
    private val tokenManager: TokenManager? = null,
    private val nonReplayingClient: HttpClient = client,
) : RequestsApi {

    override suspend fun status(): ApiResult<RequestsFeatureStatus> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/status")
    }

    override suspend fun discover(): ApiResult<RequestsDiscoverResponse> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/discover")
    }

    override suspend fun discoverRow(rowKey: String, page: Int): ApiResult<RequestDiscoverySection> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/discover/rows/${rowKey.encodeURLPathPart()}") {
            parameter("page", page)
        }
    }

    override suspend fun search(
        query: String,
        mediaType: String?,
        page: Int,
    ): ApiResult<RequestMediaPage> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/search") {
            parameter("q", query)
            parameter("media_type", mediaType)
            parameter("page", page)
        }
    }

    override suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/detail/$mediaType/$tmdbId")
    }

    override suspend fun options(mediaType: String, tmdbId: Int, seasons: List<Int>): ApiResult<RequestOffer> =
        safeApiV2Call(gate) {
            client.get("/api/v2/requests/options/$mediaType/$tmdbId") {
                if (seasons.isNotEmpty()) parameter("seasons", seasons.joinToString(","))
            }
        }

    override suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest> = safeApiV2Call(gate) {
        nonReplayingClient.post("/api/v2/requests") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }
    }

    override suspend fun mine(
        status: String?,
        outcome: String?,
        limit: Int?,
        offset: Int?,
    ): ApiResult<RequestsListResponse> {
        require(offset == null || offset == 0) { "Request paging uses cursors, not offsets." }
        return pagedRequests("/api/v2/requests/mine", OwnerPolicy.IDENTITY, maxPages = 100, limit = limit) {
            parameter("status", status)
            parameter("outcome", outcome)
        }
    }

    /**
     * Follows `page.next_cursor` under one captured owner. A failed page, a
     * missing or repeated cursor, or the page bound fails the whole load
     * instead of returning a partial list.
     */
    private suspend fun pagedRequests(
        path: String,
        policy: OwnerPolicy,
        maxPages: Int,
        limit: Int?,
        filters: io.ktor.client.request.HttpRequestBuilder.() -> Unit,
    ): ApiResult<RequestsListResponse> {
        val size = (limit ?: 50).coerceIn(1, 50)
        val pinned = tokenManager?.snapshotCurrentScope()
        val records = mutableListOf<MediaRequest>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(maxPages) {
            val result = ownedV2Call<RequestsListResponse, RequestsListResponse>(gate, tokenManager, pinned, policy, null, { owner ->
                client.get(path) {
                    owner?.let { authScope(it) }
                    filters()
                    parameter("limit", size)
                    cursor?.let { parameter("cursor", it) }
                }
            }) { it }
            val response = when (result) {
                is ApiResult.Success -> result.data
                is ApiResult.Error -> return result
                is ApiResult.NetworkError -> return result
            }
            records.addAll(response.requests)
            if (!response.page.hasMore) return ApiResult.Success(RequestsListResponse(requests = records))
            val next = response.page.nextCursor
            if (next.isNullOrEmpty() || !seen.add(next)) {
                return ApiResult.Error(0, "requests_incomplete", "The server returned invalid request pagination.")
            }
            cursor = next
        }
        return ApiResult.Error(0, "requests_incomplete", "The request list exceeded the page limit.")
    }

    override suspend fun get(id: String): ApiResult<MediaRequest> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/$id")
    }

    override suspend fun pendingOptions(id: String): ApiResult<RequestOffer> = safeApiV2Call(gate) {
        client.get("/api/v2/requests/${id.encodeURLPathPart()}/options")
    }

    override suspend fun updateOptions(id: String, settings: PendingRequestSettings): ApiResult<MediaRequest> = safeApiV2Call(gate) {
        nonReplayingClient.post("/api/v2/requests/${id.encodeURLPathPart()}/options") {
            contentType(ContentType.Application.Json)
            setBody(settings)
        }
    }

    override suspend fun selectionFollow(id: String, follow: Boolean): ApiResult<Unit> = safeApiV2Call(gate) {
        val path = "/api/v2/requests/selections/${id.encodeURLPathPart()}/follow"
        if (follow) client.put(path) else client.delete(path)
    }

    override suspend fun cancelSelection(id: String): ApiResult<MediaRequest> = safeApiV2Call(gate) {
        nonReplayingClient.post("/api/v2/requests/selections/${id.encodeURLPathPart()}/cancel") {
            contentType(ContentType.Application.Json)
            setBody(kotlinx.serialization.json.JsonObject(emptyMap()))
        }
    }

    override suspend fun cancel(id: String): ApiResult<MediaRequest> = safeApiV2Call(gate) {
        nonReplayingClient.post("/api/v2/requests/$id/cancel") {
            contentType(ContentType.Application.Json)
            setBody(kotlinx.serialization.json.JsonObject(emptyMap()))
        }
    }

    override suspend fun removeFailed(id: String): ApiResult<Unit> = safeApiV2Call(gate) {
        nonReplayingClient.delete("/api/v2/requests/${id.encodeURLPathPart()}")
    }

    override suspend fun follow(mediaType: String, tmdbId: Int, catalogSeasonId: String?): ApiResult<RequestState> = safeApiV2Call(gate) {
        client.put("/api/v2/requests/follows/$mediaType/$tmdbId") {
            catalogSeasonId?.let { parameter("catalog_season_id", it) }
        }
    }

    override suspend fun unfollow(mediaType: String, tmdbId: Int, catalogSeasonId: String?): ApiResult<Unit> = safeApiV2Call(gate) {
        client.delete("/api/v2/requests/follows/$mediaType/$tmdbId") {
            catalogSeasonId?.let { parameter("catalog_season_id", it) }
        }
    }
}
