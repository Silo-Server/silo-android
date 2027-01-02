package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.requireSiloAuth

@Serializable
internal data class WatchProgressEntryV2(
    @SerialName("media_item_id") val mediaItemId: String,
    @SerialName("position_seconds") val positionSeconds: Double,
    @SerialName("duration_seconds") val durationSeconds: Double,
    val completed: Boolean,
) {
    fun toUserData() = LeafItemUserData(
        played = completed,
        isInProgress = positionSeconds > 0,
        positionSeconds = positionSeconds,
        durationSeconds = durationSeconds.takeIf { it > 0 },
    )
}

@Serializable
internal data class WatchProgressPageV2(val items: List<WatchProgressEntryV2>, val page: PageInfo)

/** What a profile has watched: movies, episodes and audiobooks. Ebooks are not in it. */
class WatchProgressV2Api(private val client: HttpClient, private val tokens: TokenManager, private val gate: ApiV2Gate) {
    suspend fun capture(): AuthScopeSnapshot? = tokens.captureProfileScope()
    suspend fun current(owner: AuthScopeSnapshot): Boolean = owner.stillOwns(tokens, OwnerPolicy.FULL)

    /**
     * Everything the profile has progress on, by item. All or nothing: a
     * missing item means it has no progress, so a caller must never see a part.
     */
    suspend fun list(owner: AuthScopeSnapshot): ApiResult<Map<String, LeafItemUserData>> {
        val entries = mutableMapOf<String, LeafItemUserData>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val page = when (val result = page(owner, cursor)) {
                is ApiResult.Success -> result.data
                is ApiResult.Error -> return result
                is ApiResult.NetworkError -> return result
            }
            for (entry in page.items) {
                if (entry.mediaItemId.isBlank() || entries.put(entry.mediaItemId, entry.toUserData()) != null) return invalidResponse()
            }
            if (!page.page.hasMore) return ApiResult.Success(entries)
            val next = page.page.nextCursor
            if (next.isNullOrBlank() || page.items.isEmpty() || !cursors.add(next)) return invalidResponse()
            cursor = next
        }
        return invalidResponse()
    }

    private suspend fun page(owner: AuthScopeSnapshot, cursor: String?): ApiResult<WatchProgressPageV2> =
        ownedV2Call<WatchProgressPageV2, WatchProgressPageV2>(gate, tokens, owner, OwnerPolicy.FULL, HttpStatusCode.OK, { scope ->
            client.get("/api/v2/progress") {
                authScope(scope!!)
                requireSiloAuth()
                parameter("limit", PAGE_SIZE)
                cursor?.let { parameter("cursor", it) }
            }
        }) { it }

    private companion object {
        /** The most the server gives at once. */
        const val PAGE_SIZE = 200
        const val MAX_PAGES = 100
    }
}
