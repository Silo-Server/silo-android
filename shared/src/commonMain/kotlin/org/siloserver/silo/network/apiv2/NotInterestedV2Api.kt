package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.requireSiloAuth

/** One page of the profile's Not interested titles, newest mark first. */
data class NotInterestedPageV2(val items: List<BrowseItem>, val nextCursor: String?)

@Serializable private data class NotInterestedCollectionWireV2(val items: List<BrowseItem>, val page: PageInfo)

/**
 * The `GET /api/v2/not-interested` list. The capability, marks and clears go
 * through [MembershipV2Api] and the membership outbox.
 */
class NotInterestedV2Api(private val client: HttpClient, private val tokens: TokenManager, private val gate: ApiV2Gate) {
    suspend fun capture(): AuthScopeSnapshot? = tokens.captureProfileScope()

    /** A page of marked titles after [cursor] (null starts at the newest). */
    suspend fun list(owner: AuthScopeSnapshot, cursor: String?, limit: Int): ApiResult<NotInterestedPageV2> {
        if (limit !in 1..100) return ApiResult.Error(422, "validation_failed", "Invalid Not interested page size.")
        return ownedV2Call<NotInterestedCollectionWireV2, NotInterestedPageV2>(gate, tokens, owner, OwnerPolicy.PROFILE, HttpStatusCode.OK, { scope ->
            client.get("/api/v2/not-interested") {
                authScope(scope!!); requireSiloAuth()
                parameter("limit", limit)
                cursor?.let { parameter("cursor", it) }
            }
        }) { body ->
            require(body.page.hasMore == (body.page.nextCursor != null) && body.items.none { it.contentId.isBlank() }) {
                "The server returned an incomplete Not interested page."
            }
            NotInterestedPageV2(body.items, body.page.nextCursor)
        }
    }
}
