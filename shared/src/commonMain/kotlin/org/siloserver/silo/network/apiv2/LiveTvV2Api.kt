package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvChannelList
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvCollectionList
import org.siloserver.silo.model.livetv.TvGroupList
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.authScope
import org.siloserver.silo.network.requireSiloAuth
import org.siloserver.silo.network.singleAttempt
import org.siloserver.silo.util.formatEpochMillisRfc3339

/** What the Live TV logic needs from the server; [LiveTvV2Api] is the transport. */
interface LiveTvApi {
    suspend fun capabilities(): ApiResult<TvCapabilities>
    suspend fun homeRows(): ApiResult<TvHomeRows>
    /** One page of the lineup. Nothing reads all of it: a lineup can hold tens of thousands of channels. */
    suspend fun channels(query: TvChannelQuery): ApiResult<TvChannelList>
    /** Every group the profile lists, however many pages they take. [TvGroupList.cutShort] when only the first could be read. */
    suspend fun groups(): ApiResult<TvGroupList>
    suspend fun channel(channelId: String): ApiResult<TvChannel>
    suspend fun collections(includeHidden: Boolean): ApiResult<TvCollectionList>
    suspend fun guide(query: TvGuideQuery): ApiResult<TvGuidePage>
    suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage>
    /** [backdropWidth] only for a server with [TvCapabilities.programDetails]. */
    suspend fun program(programId: String, backdropWidth: Int? = null): ApiResult<TvProgram>
    suspend fun tune(channelId: String): ApiResult<TvTune>
    suspend fun setFavorite(channelId: String, favorite: Boolean): ApiResult<Unit>
    suspend fun setCollectionHidden(collectionId: String, hidden: Boolean): ApiResult<Unit>
}

/**
 * `/api/v2/tv`: the acting profile's channels, collections, guide and tune,
 * and its own favorite and hidden-collection marks. Every call is pinned to
 * the profile captured before it, so an answer for one profile never reaches
 * the next. While TV channels are off every route but the capability document
 * answers `409 capability_disabled`; an id outside the profile's lineup
 * answers `404`, the same as one that never existed.
 */
class LiveTvV2Api(
    private val client: HttpClient,
    private val tokens: TokenManager,
    private val gate: ApiV2Gate,
    /**
     * Where guide and On Now pages are read and decoded. One can be hundreds
     * of kilobytes, which holds up drawing and remote keys for a while on a
     * low-end TV when it is decoded on the caller's (the main) thread.
     */
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : LiveTvApi {
    override suspend fun capabilities(): ApiResult<TvCapabilities> =
        exchange(HttpMethod.Get, "/api/v2/tv/capabilities", HttpStatusCode.OK)

    override suspend fun homeRows(): ApiResult<TvHomeRows> =
        exchange(HttpMethod.Get, "/api/v2/tv/home-rows", HttpStatusCode.OK)

    override suspend fun channels(query: TvChannelQuery): ApiResult<TvChannelList> =
        exchange(HttpMethod.Get, "/api/v2/tv/channels", HttpStatusCode.OK) {
            parameter("limit", query.limit)
            place(query.offset, query.around)
        }

    override suspend fun groups(): ApiResult<TvGroupList> {
        var held: TvGroupList? = null
        var restarts = 0
        while (true) {
            val cursor = held?.page?.nextCursor
            val answer = exchange<TvGroupList>(HttpMethod.Get, "/api/v2/tv/groups", HttpStatusCode.OK) {
                parameter("limit", 1000)
                if (cursor != null) parameter("cursor", cursor)
            }
            if (answer !is ApiResult.Success) {
                val problem = (answer as? ApiResult.Error)?.error
                // The groups read so far are nobody's to show now.
                if (held == null || answer.isTvDisabled() || problem == "identity_changed") return answer
                // The rest cannot be read. What was read is still worth choosing from.
                if (problem != "invalid_cursor" || restarts++ == MAX_GROUP_RESTARTS) return ApiResult.Success(held)
                // The lineup changed between two pages: the groups read so far are not of this one.
                held = null
                continue
            }
            val read = answer.data.copy(items = held?.items.orEmpty() + answer.data.items)
            val next = read.page?.nextCursor
            if (!read.cutShort || next == null || next == cursor) return ApiResult.Success(read)
            held = read
        }
    }

    suspend fun streamClient(): TvStreamClient? =
        tokens.captureProfileScope()?.let { TvStreamClient(client, gate, tokens, it) }

    override suspend fun channel(channelId: String): ApiResult<TvChannel> =
        exchange(HttpMethod.Get, "/api/v2/tv/channels/${channelId.encodeURLPathPart()}", HttpStatusCode.OK)

    override suspend fun collections(includeHidden: Boolean): ApiResult<TvCollectionList> =
        exchange(HttpMethod.Get, "/api/v2/tv/collections", HttpStatusCode.OK) {
            if (includeHidden) parameter("include_hidden", "true")
        }

    override suspend fun guide(query: TvGuideQuery): ApiResult<TvGuidePage> = withContext(decodeDispatcher) {
        exchange(HttpMethod.Get, "/api/v2/tv/guide", HttpStatusCode.OK) {
            parameter("start", formatEpochMillisRfc3339(query.startMs))
            parameter("end", formatEpochMillisRfc3339(query.endMs))
            parameter("limit", query.limit)
            if (query.channelId != null) {
                // The server rejects lineup filters alongside a channel ID.
                parameter("channel_id", query.channelId)
            } else {
                place(query.offset, query.around)
                if (query.search.isNotBlank()) parameter("q", query.search)
                query.group?.let { parameter("group", it) }
                query.collectionId?.let { parameter("collection_id", it) }
                if (query.favoritesOnly) parameter("favorites_only", "true")
            }
            if (query.includeSummary) {
                parameter("include", "summary")
                query.backdropWidth?.let { parameter("backdrop_width", it) }
            }
        }
    }

    override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> = withContext(decodeDispatcher) {
        exchange(HttpMethod.Get, "/api/v2/tv/on-now", HttpStatusCode.OK) {
            parameter("limit", query.limit)
            if (query.channelId != null) {
                parameter("channel_id", query.channelId)
            } else {
                if (query.search.isNotBlank()) parameter("q", query.search)
                query.group?.let { parameter("group", it) }
                query.programKind?.let { parameter("program_kind", it.wire) }
                place(query.offset, query.around)
                query.collectionId?.let { parameter("collection_id", it) }
                if (query.favoritesOnly) parameter("favorites_only", "true")
            }
            query.upcoming?.let { parameter("upcoming", it) }
            query.backdropWidth?.let { parameter("backdrop_width", it) }
        }
    }

    override suspend fun program(programId: String, backdropWidth: Int?): ApiResult<TvProgram> =
        exchange(HttpMethod.Get, "/api/v2/tv/programs/${programId.encodeURLPathPart()}", HttpStatusCode.OK) {
            backdropWidth?.let { parameter("backdrop_width", it) }
        }

    /** Starts nothing and changes nothing, so asking twice is safe. */
    override suspend fun tune(channelId: String): ApiResult<TvTune> =
        exchange(HttpMethod.Post, "/api/v2/tv/channels/${channelId.encodeURLPathPart()}/tune", HttpStatusCode.OK)

    override suspend fun setFavorite(channelId: String, favorite: Boolean): ApiResult<Unit> = exchange(
        if (favorite) HttpMethod.Put else HttpMethod.Delete,
        "/api/v2/tv/favorites/${channelId.encodeURLPathPart()}",
        HttpStatusCode.NoContent,
    )

    override suspend fun setCollectionHidden(collectionId: String, hidden: Boolean): ApiResult<Unit> = exchange(
        if (hidden) HttpMethod.Put else HttpMethod.Delete,
        "/api/v2/tv/hidden-collections/${collectionId.encodeURLPathPart()}",
        HttpStatusCode.NoContent,
    )

    private fun HttpRequestBuilder.place(offset: Int, around: String?) {
        if (around != null) parameter("around", around) else if (offset > 0) parameter("offset", offset)
    }

    private suspend inline fun <reified T> exchange(
        method: HttpMethod,
        path: String,
        expected: HttpStatusCode,
        noinline configure: HttpRequestBuilder.() -> Unit = {},
    ): ApiResult<T> {
        val owner = tokens.captureProfileScope() ?: return identityChanged()
        return ownedV2Call<T, T>(gate, tokens, owner, OwnerPolicy.PROFILE, expected, { scope ->
            client.request(path) {
                this.method = method
                authScope(scope!!); requireSiloAuth()
                // The four writes are idempotent desired-state marks and tune
                // changes nothing, so every call may be sent again; only a
                // write keeps to one attempt, as the other v2 writes do.
                if (method == HttpMethod.Put || method == HttpMethod.Delete) singleAttempt()
                configure()
            }
        }) { it }
    }
}

/** How often the groups are read again from the first page in a lineup that keeps changing. */
private const val MAX_GROUP_RESTARTS = 2

/** The answer that means TV channels were turned off (or are off for this server). */
fun ApiResult<*>.isTvDisabled(): Boolean =
    this is ApiResult.Error && code == 409 && error == "capability_disabled"

/** The answer for an id outside the profile's lineup: withheld and missing read the same. */
fun ApiResult<*>.isTvNotFound(): Boolean = this is ApiResult.Error && code == 404
