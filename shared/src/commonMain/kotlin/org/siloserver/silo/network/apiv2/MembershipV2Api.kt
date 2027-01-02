package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLPathPart
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.siloserver.silo.network.*

@Serializable
data class MembershipEntryV2(
    @SerialName("item_id") val itemId: String,
    @SerialName("added_at") val addedAt: String,
)

/** `GET /api/v2/favorites/{item_id}/membership` and its watchlist twin: 200 either way. */
@Serializable
private data class PersonalListMembershipV2(
    @SerialName("item_id") val itemId: String,
    @SerialName("is_member") val isMember: Boolean,
)

@Serializable
private data class PersonalListCapabilityV2(
    @SerialName("membership_supported") val membershipSupported: Boolean,
)

/** `GET /api/v2/not-interested/{item_id}`: one Not interested mark. */
@Serializable
data class NotInterestedEntryV2(
    @SerialName("item_id") val itemId: String,
    @SerialName("marked_at") val markedAt: String,
)

@Serializable
private data class NotInterestedCapabilityV2(val state: String, val allowed: Boolean? = null)

internal const val CATALOG_ITEMS_BATCH_LIMIT = 100

@Serializable
private data class FavoriteCards(
    val items: List<JsonObject>,
    @SerialName("missing_ids") val missingIds: Set<String>,
)

class MembershipV2Api(
    private val client: HttpClient,
    private val gate: ApiV2Gate,
    private val tokenManager: TokenManager? = null,
) {
    private val discovery = Mutex()

    /** Whether each server, by ID, answers the membership reads. Holds only answers a server gave. */
    private val membershipReads = mutableMapOf<String, Boolean>()

    suspend fun isFavorite(itemId: String, scope: AuthScopeSnapshot) = isMember("favorites", itemId, scope)
    suspend fun isOnWatchlist(itemId: String, scope: AuthScopeSnapshot) = isMember("watchlist", itemId, scope)

    suspend fun favorite(itemId: String, scope: AuthScopeSnapshot? = null) =
        read<MembershipEntryV2>("favorites", itemId, scope) { it.itemId }

    /** Only an explicit flag on a requested card answers the membership question. */
    suspend fun favorites(itemIds: List<String>, owner: AuthScopeSnapshot): ApiResult<Map<String, Boolean>> {
        if (owner.profileId.isNullOrBlank()) return identityChanged()
        require(itemIds.size in 1..CATALOG_ITEMS_BATCH_LIMIT)
        return ownedV2Call<FavoriteCards, Map<String, Boolean>>(
            gate, tokenManager, owner, OwnerPolicy.FULL, HttpStatusCode.OK, {
                client.post("/api/v2/catalog/items/batch") {
                    authScope(owner)
                    requireSiloAuth()
                    contentType(ContentType.Application.Json)
                    setBody(mapOf("ids" to itemIds))
                }
            },
        ) { cards ->
            // MediaItemUserState defaults a missing is_favorite to false. Here
            // an absent, malformed or ambiguous answer must remain retryable.
            val remaining = itemIds.toMutableSet().apply { removeAll(cards.missingIds) }
            buildMap {
                for (card in cards.items) {
                    val id = (card["content_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                    if (!remaining.remove(id)) {
                        remove(id)
                        continue
                    }
                    val flag = (card["user_state"] as? JsonObject)?.get("is_favorite") as? JsonPrimitive
                    flag?.takeUnless { it.isString }?.booleanOrNull?.let { put(id, it) }
                }
            }
        }
    }

    suspend fun watchlist(itemId: String, scope: AuthScopeSnapshot? = null) =
        read<MembershipEntryV2>("watchlist", itemId, scope) { it.itemId }
    suspend fun addFavorite(itemId: String, scope: AuthScopeSnapshot? = null) = write("favorites", itemId, true, scope)
    suspend fun removeFavorite(itemId: String, scope: AuthScopeSnapshot? = null) = write("favorites", itemId, false, scope)
    suspend fun addToWatchlist(itemId: String, scope: AuthScopeSnapshot? = null) = write("watchlist", itemId, true, scope)
    suspend fun removeFromWatchlist(itemId: String, scope: AuthScopeSnapshot? = null) = write("watchlist", itemId, false, scope)

    suspend fun notInterestedAvailable(owner: AuthScopeSnapshot): ApiResult<Boolean> {
        if (owner.profileId.isNullOrBlank()) return identityChanged()
        val result = ownedV2Call<NotInterestedCapabilityV2, Boolean>(
            gate, tokenManager, owner, OwnerPolicy.PROFILE, HttpStatusCode.OK, {
                client.get("/api/v2/capabilities/$NOT_INTERESTED") {
                    authScope(owner)
                    requireSiloAuth()
                }
            },
        ) { it.state == "available" && it.allowed != false }
        return if (result is ApiResult.Error && result.code == 404) ApiResult.Success(false) else result
    }

    /** The profile's Not interested mark on a movie or series; null when it has none. */
    suspend fun notInterested(itemId: String, scope: AuthScopeSnapshot) =
        read<NotInterestedEntryV2>(NOT_INTERESTED, itemId, scope) { it.itemId }
    suspend fun markNotInterested(itemId: String, scope: AuthScopeSnapshot) = write(NOT_INTERESTED, itemId, true, scope)
    suspend fun clearNotInterested(itemId: String, scope: AuthScopeSnapshot) = write(NOT_INTERESTED, itemId, false, scope)

    /**
     * Whether the item is in favorites or on the watchlist, for a page that shows it.
     *
     * The entry read answers 404 for "not on the list". Security tools in
     * front of a server can take a few of those for probing and ban the
     * viewer's address, so it is only for servers without the membership read.
     */
    private suspend fun isMember(list: String, itemId: String, scope: AuthScopeSnapshot): ApiResult<Boolean> {
        val support = servesMembershipReads(scope)
        if (support !is ApiResult.Success) return support
        if (!support.data) {
            return read<MembershipEntryV2>(list, itemId, scope) { it.itemId }.map { it != null }
        }
        return ownedV2Call<PersonalListMembershipV2, Boolean>(
            gate, tokenManager, scope, OwnerPolicy.IDENTITY, HttpStatusCode.OK, {
                client.get("/api/v2/$list/${itemId.encodeURLPathPart()}/membership") {
                    authScope(scope)
                    requireSiloAuth()
                }
            },
        ) { membership ->
            require(membership.itemId == itemId) { "The membership response names a different item." }
            membership.isMember
        }
    }

    private suspend fun servesMembershipReads(scope: AuthScopeSnapshot): ApiResult<Boolean> = discovery.withLock {
        membershipReads[scope.serverId]?.let { return@withLock ApiResult.Success(it) }
        val answer = ownedV2Call<PersonalListCapabilityV2, Boolean>(
            gate, tokenManager, scope, OwnerPolicy.IDENTITY, HttpStatusCode.OK, {
                client.get("/api/v2/capabilities/personal-lists") {
                    authScope(scope)
                    requireSiloAuth()
                }
            },
        ) { it.membershipSupported }
        val serves = when {
            answer is ApiResult.Success -> answer.data
            answer is ApiResult.Error && answer.code == 404 -> false
            else -> return@withLock answer
        }
        membershipReads[scope.serverId] = serves
        ApiResult.Success(serves)
    }

    /** One entry of [list]; null when the item is not on it. */
    private suspend inline fun <reified T : Any> read(
        list: String,
        itemId: String,
        capturedScope: AuthScopeSnapshot?,
        crossinline entryItemId: (T) -> String,
    ): ApiResult<T?> {
        val scope = capturedScope ?: tokenManager?.snapshotCurrentScope()
        if (list == NOT_INTERESTED && scope?.profileId.isNullOrBlank()) return identityChanged()
        val policy = if (list == NOT_INTERESTED) OwnerPolicy.PROFILE else OwnerPolicy.IDENTITY
        val result = ownedV2Call<T, T?>(gate, tokenManager, scope, policy, null, { owner ->
            client.get("/api/v2/$list/${itemId.encodeURLPathPart()}") { owner?.let { authScope(it) } }
        }) { entry ->
            require(entryItemId(entry) == itemId) { "The membership response names a different item." }
            entry
        }
        return if (result is ApiResult.Error && result.code == 404) ApiResult.Success(null) else result
    }

    private suspend fun write(list: String, itemId: String, present: Boolean,
        capturedScope: AuthScopeSnapshot?): ApiResult<Unit> {
        val scope = capturedScope ?: tokenManager?.snapshotCurrentScope()
        if (list == NOT_INTERESTED && scope?.profileId.isNullOrBlank()) return identityChanged()
        val policy = if (list == NOT_INTERESTED) OwnerPolicy.PROFILE else OwnerPolicy.IDENTITY
        if (scope != null && !scope.stillOwns(tokenManager, policy)) return identityChanged()
        // No post-guard: do not discard a confirmed old-scope acknowledgement. The
        // caller can resolve its exact recorded command without publishing into the new UI.
        return ownedV2Call<Unit, Unit>(gate, tokenManager, null, OwnerPolicy.IDENTITY, HttpStatusCode.NoContent, { _ ->
            client.request("/api/v2/$list/${itemId.encodeURLPathPart()}") {
                method = if (present) HttpMethod.Put else HttpMethod.Delete
                scope?.let { authScope(it) }
                freshSiloAuth()
                singleAttempt()
            }
        }) { }
    }

    private companion object {
        const val NOT_INTERESTED = "not-interested"
    }
}
