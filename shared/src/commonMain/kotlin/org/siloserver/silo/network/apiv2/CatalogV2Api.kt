package org.siloserver.silo.network.apiv2

import org.siloserver.silo.model.book.inListOf
import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.http.encodeURLPathPart
import io.ktor.client.request.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.model.catalog.BookGroup
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogBoxSet
import org.siloserver.silo.model.catalog.CatalogBoxSetDetail
import org.siloserver.silo.model.catalog.ItemCollections
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonsResponse
import org.siloserver.silo.model.catalog.EpisodesResponse
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.catalog.UnavailableSeason
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.SeasonRequestOffer
import org.siloserver.silo.network.*

/** Bounded native browse reads. A refused cursor never falls back to page one. */
class CatalogV2Api(
    private val client: HttpClient,
    private val gate: ApiV2Gate,
    private val tokenManager: TokenManager? = null,
    private val nonReplayingClient: HttpClient = client,
) {
    suspend fun browse(
        query: CatalogQueryV2,
        continuation: CatalogContinuationV2? = null,
        imageSize: String? = null,
        widths: ArtworkWidths? = null,
        /**
         * Zero-based list position to read from instead of the first title.
         * Never sent with [continuation]: the cursor already carries its
         * position, and resending the seek would read the same page again.
         */
        seek: Int? = null,
        /**
         * A first page's `window_cursor`, sent with a nonzero [seek] so the
         * server reuses the ordering boundaries it recorded for the list
         * instead of scanning its sorted prefix on every seek.
         */
        windowCursor: String? = null,
    ): ApiResult<CatalogPageV2<BrowseItem>> {
        if (query.limit !in 1..100) return invalid("Page size must be between 1 and 100.")
        if (seek != null && (seek < 0 || continuation != null)) return invalid("A seek starts a listing; it never continues one.")
        val seekParam = seek?.takeIf { it > 0 }
        val window = windowCursor?.takeIf { seekParam != null }
        val usePost = query.groups.isNotEmpty()
        // A listing keeps the widths it started with: the server binds its cursors to them.
        val artwork = if (continuation != null) continuation.widths else widths
        val key = "${if (usePost) "POST" else "GET"}/catalog:$imageSize:${artwork?.key.orEmpty()}:${SiloJson.encodeToString(query)}"
        val scope = continuation?.scope ?: tokenManager?.snapshotCurrentScope()
        if (continuation != null && continuation.requestKey != key) return invalid("The query changed. Reload from the first page.")
        val result = ownedV2Call<CatalogPageWireV2, CatalogPageWireV2>(gate, tokenManager, scope, OwnerPolicy.IDENTITY, null, { _ ->
            if (usePost) client.post("/api/v2/catalog/query") {
                scope?.let { authScope(it) }
                imageSize?.let { parameter("image_size", it) }
                artworkWidths(artwork, scope)
                contentType(ContentType.Application.Json)
                val body = SiloJson.encodeToJsonElement(CatalogQueryV2.serializer(), query).jsonObject.toMutableMap()
                continuation?.let { body["cursor"] = JsonPrimitive(it.cursor) }
                seekParam?.let { body["seek"] = JsonPrimitive(it) }
                window?.let { body["cursor"] = JsonPrimitive(it) }
                setBody(JsonObject(body))
            } else client.get("/api/v2/catalog") {
                scope?.let { authScope(it) }
                parameter("source", query.source)
                parameter("scope", query.scope)
                parameter("library_id", query.libraryId)
                parameter("collection_id", query.collectionId)
                parameter("person_id", query.personId)
                parameter("section_id", query.sectionId)
                parameter("type", query.type)
                parameter("q", query.q)
                parameter("name_prefix", query.namePrefix)
                parameter("match", query.match)
                parameter("query_limit", query.queryLimit)
                parameter("skip_total", query.skipTotal)
                parameter("limit", query.limit)
                imageSize?.let { parameter("image_size", it) }
                artworkWidths(artwork, scope)
                query.sort?.let { parameter("sort", if (query.order == "desc") "-$it" else it) }
                continuation?.let { parameter("cursor", it.cursor) }
                seekParam?.let { parameter("seek", it) }
                window?.let { parameter("cursor", it) }
            }
        }) { it }
        return when (result) {
            is ApiResult.Success -> {
                val body = result.data
                val next = next(key, body.page, continuation, scope, artwork)
                when (next) {
                    is ApiResult.Success -> ApiResult.Success(CatalogPageV2(body.items.inListOf(query.type), body.total, body.totalExact,
                        next.data, body.effectiveSort, body.searchDiagnostics, body.windowCursor))
                    is ApiResult.Error -> next
                    is ApiResult.NetworkError -> next
                }
            }
            is ApiResult.Error -> result.restartMessage()
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * Where each letter starts in the title-ordered list [browse] pages for
     * the same scope and rules, or null from a server that has no letter
     * index (it answers the route with 404 or 405, or 501 when its store
     * cannot count by letter).
     */
    suspend fun letters(query: CatalogLettersQueryV2): ApiResult<CatalogLettersV2?> {
        val result = read<CatalogLettersV2, CatalogLettersV2>({ scope ->
            client.post("/api/v2/catalog/letters") {
                scope?.let { authScope(it) }
                contentType(ContentType.Application.Json)
                setBody(SiloJson.encodeToJsonElement(CatalogLettersQueryV2.serializer(), query))
            }
        }) { it }
        return if (result is ApiResult.Error && result.code in LETTERS_UNSUPPORTED_STATUSES) ApiResult.Success(null) else result
    }

    /**
     * The groups of a books library, counting its books in the format [type]
     * names. Without one, those of an older server's library of audiobooks,
     * which has a listing of its own.
     */
    suspend fun bookGroups(
        libraryId: String, type: String?, groupBy: String, sort: String = "name", q: String? = null,
        limit: Int = 50, skipTotal: Boolean = false, continuation: CatalogContinuationV2? = null,
    ): ApiResult<CatalogPageV2<BookGroup>> {
        if (limit !in 1..100) return invalid("Page size must be between 1 and 100.")
        val params = linkedMapOf("library_id" to libraryId, "type" to type, "group_by" to groupBy, "sort" to sort,
            "q" to q, "limit" to limit.toString(), "skip_total" to skipTotal.toString())
        val path = if (type == null) "catalog/audiobook-groups" else "catalog/book-groups"
        val key = "GET/$path:${SiloJson.encodeToString(params)}"
        val scope = continuation?.scope ?: tokenManager?.snapshotCurrentScope()
        if (continuation != null && continuation.requestKey != key) return invalid("The query changed. Reload from the first page.")
        val result = ownedV2Call<BookGroupsWireV2, BookGroupsWireV2>(gate, tokenManager, scope, OwnerPolicy.IDENTITY, null, { _ ->
            client.get("/api/v2/$path") {
                scope?.let { authScope(it) }
                params.forEach { (name, value) -> parameter(name, value) }
                continuation?.let { parameter("cursor", it.cursor) }
            }
        }) { it }
        return when (result) {
            is ApiResult.Success -> next(key, result.data.page, continuation, scope).map {
                CatalogPageV2(result.data.items, result.data.total, result.data.totalExact, it)
            }
            is ApiResult.Error -> result.restartMessage()
            is ApiResult.NetworkError -> result
        }
    }

    suspend fun filters(libraryId: String? = null, source: String? = null, collectionId: String? = null,
        skipTechnical: Boolean = false): ApiResult<CatalogFiltersV2> = read<CatalogFiltersV2, CatalogFiltersV2>({ scope ->
        client.get("/api/v2/catalog/filters") {
            scope?.let { authScope(it) }
            parameter("library_id", libraryId)
            parameter("source", source)
            parameter("collection_id", collectionId)
            parameter("skip_technical", skipTechnical)
        }
    }) { it }

    suspend fun searchFacet(scope: CatalogFacetScopeV2, facet: String, prefix: String): ApiResult<CatalogFacetMatchesV2> = read<CatalogFacetMatchesV2, CatalogFacetMatchesV2>({ viewer ->
        client.get("/api/v2/catalog/filters/search") {
            viewer?.let { authScope(it) }
            parameter("library_id", scope.libraryId)
            parameter("source", scope.source)
            parameter("collection_id", scope.collectionId)
            parameter("facet", facet)
            parameter("q", prefix)
            parameter("limit", 100)
        }
    }) { it }

    suspend fun searchCapabilities(): ApiResult<CatalogSearchCapabilitiesV2> = read<CatalogSearchCapabilitiesV2, CatalogSearchCapabilitiesV2>({ scope ->
        client.get("/api/v2/catalog/search/capabilities") { scope?.let { authScope(it) } }
    }) { it }

    suspend fun libraryCollections(libraryId: String): ApiResult<LibraryCollectionTabV2> = read<LibraryCollectionTabV2, LibraryCollectionTabV2>({ scope ->
        client.get("/api/v2/library/$libraryId/collections") { scope?.let { authScope(it) } }
    }) { it }

    suspend fun itemDetail(
        id: String, libraryId: Int? = null, widths: ArtworkWidths? = null, owner: AuthScopeSnapshot? = null,
    ): ApiResult<ItemDetail> = ownedV2Call<ItemDetailReadV2, ItemDetail>(
        gate, tokenManager, owner ?: tokenManager?.snapshotCurrentScope(),
        if (owner == null) OwnerPolicy.IDENTITY else OwnerPolicy.FULL,
        expected = if (owner == null) null else HttpStatusCode.OK,
        block = { scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}") {
                scope?.let { authScope(it) }
                if (owner != null) requireSiloAuth()
                libraryId?.let { parameter("library_id", it) }
                artworkWidths(widths, scope)
            }
        },
    ) {
        if (owner != null) require(it.contentId == id)
        it.toDomain()
    }

    suspend fun canRefreshTrailers(type: String, owner: AuthScopeSnapshot): ApiResult<Boolean> =
        ownedV2Call<TrailersCapabilityV2, Boolean>(gate, tokenManager, owner, OwnerPolicy.FULL, HttpStatusCode.OK, {
            client.get("/api/v2/capabilities/trailers") {
                authScope(owner)
                requireSiloAuth()
            }
        }) { it.state == "available" && it.allowed && type in it.supportedTypes }

    suspend fun refreshTrailers(id: String, owner: AuthScopeSnapshot): ApiResult<TrailerRefresh> {
        if (owner.profileId.isNullOrBlank()) return identityChanged()
        var status: HttpStatusCode? = null
        return ownedV2Call<JsonObject, TrailerRefresh>(gate, tokenManager, owner, OwnerPolicy.FULL, block = {
            nonReplayingClient.post("/api/v2/catalog/items/${id.encodeURLPathPart()}/trailers/refresh") {
                authScope(owner)
                requireSiloAuth()
                singleAttempt()
            }.also { status = it.status }
        }) { body ->
            when (status to body["status"]) {
                HttpStatusCode.Accepted to JsonPrimitive("queued") -> TrailerRefresh.Queued
                HttpStatusCode.OK to JsonPrimitive("cooldown") -> TrailerRefresh.Cooldown
                HttpStatusCode.OK to JsonPrimitive("disabled") -> TrailerRefresh.Disabled
                else -> error("Invalid trailer refresh receipt")
            }
        }
    }

    suspend fun seriesSeasons(id: String, libraryId: Int? = null): ApiResult<SeasonsResponse> =
        read<DetailCollectionReadV2<Season>, SeasonsResponse>({ scope ->
            client.get("/api/v2/catalog/series/${id.encodeURLPathPart()}/seasons") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
            }
        }) { it.requireComplete(); SeasonsResponse(it.items) }

    suspend fun seasonEpisodes(id: String, number: Int, libraryId: Int? = null, widths: ArtworkWidths? = null): ApiResult<EpisodesResponse> =
        read<DetailCollectionReadV2<EpisodeListItemReadV2>, EpisodesResponse>({ scope ->
            client.get("/api/v2/catalog/series/${id.encodeURLPathPart()}/seasons/$number/episodes") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
                artworkWidths(widths, scope)
            }
        }) { it.requireComplete(); EpisodesResponse(it.items.map { row -> row.toDomain() }) }

    suspend fun itemVersions(id: String, libraryId: Int? = null): ApiResult<List<FileVersion>> =
        read<DetailCollectionReadV2<FileVersionReadV2>, List<FileVersion>>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/versions") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
            }
        }) { it.requireComplete(); it.items.map { row -> row.toDomain() } }

    suspend fun itemEpisodes(id: String, libraryId: Int? = null): ApiResult<EpisodesResponse> =
        read<DetailCollectionReadV2<EpisodeListItemReadV2>, EpisodesResponse>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/episodes") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
            }
        }) { it.requireComplete(); EpisodesResponse(it.items.map { row -> row.toDomain() }) }

    /**
     * Whether the server lists a season's fileless episodes
     * (`GET /api/v2/capabilities/unavailable-episodes` answers `available`),
     * and a series' fileless seasons (`unavailable_seasons`).
     */
    suspend fun unavailableEpisodesSupport(): ApiResult<UnavailableEpisodesSupport> =
        read<UnavailableEpisodesCapabilityV2, UnavailableEpisodesSupport>({ scope ->
            client.get("/api/v2/capabilities/unavailable-episodes") { scope?.let { authScope(it) } }
        }) {
            val episodes = it.state == "available" && it.allowed != false
            UnavailableEpisodesSupport(episodes = episodes, seasons = episodes && it.unavailableSeasons == true)
        }

    /**
     * Series [id]'s seasons no library has a file for, missing or upcoming as
     * of the viewer's local date [today] (`YYYY-MM-DD`), in season order
     * (`listCatalogItemUnavailableSeasons`). Only a server whose capability
     * reports `unavailable_seasons` has it.
     */
    suspend fun itemUnavailableSeasons(
        id: String,
        today: String,
        libraryId: Int? = null,
        widths: ArtworkWidths? = null,
    ): ApiResult<List<UnavailableSeason>> =
        read<DetailCollectionReadV2<UnavailableSeason>, List<UnavailableSeason>>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/unavailable-seasons") {
                scope?.let { authScope(it) }
                parameter("today", today)
                libraryId?.let { parameter("library_id", it) }
                artworkWidths(widths, scope)
            }
        }) { it.requireComplete(); it.items }

    /**
     * Every listed, dated episode of season [id] the library has no file for,
     * aired or not (`listCatalogItemUnavailableEpisodes`), in the episode
     * list's shape. Only a server whose capability is available has it.
     */
    suspend fun itemUnavailableEpisodes(id: String, libraryId: Int? = null, widths: ArtworkWidths? = null): ApiResult<EpisodesResponse> =
        read<DetailCollectionReadV2<EpisodeListItemReadV2>, EpisodesResponse>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/unavailable-episodes") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
                artworkWidths(widths, scope)
            }
        }) { it.requireComplete(); EpisodesResponse(it.items.map { row -> row.toDomain() }) }

    /**
     * Whether the viewer can request season [id] now, has it requested, or
     * neither (`getCatalogItemRequestState`), read from the server's own data
     * only. Covered by the unavailable-episodes capability.
     */
    suspend fun itemRequestState(id: String, libraryId: Int? = null): ApiResult<SeasonRequestOffer> =
        read<CatalogItemRequestStateV2, SeasonRequestOffer>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/request-state") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
            }
        }) { it.toDomain() }

    /** A box set's movies in [libraryId] that the viewer can see, in collection order. */
    suspend fun boxSet(id: String, libraryId: String, widths: ArtworkWidths? = null): ApiResult<CatalogBoxSetDetail> =
        read<CatalogBoxSetDetailWireV2, CatalogBoxSetDetail>({ scope ->
            client.get("/api/v2/catalog/box-sets/${id.encodeURLPathPart()}") {
                scope?.let { authScope(it) }
                parameter("library_id", libraryId)
                artworkWidths(widths, scope)
            }
        }) { it.toDomain() }

    /**
     * The box set a movie belongs to, as [boxSet] reads it, or null when the
     * movie is in no box set the viewer sees (the server answers `{}`).
     */
    suspend fun itemBoxSet(id: String, libraryId: Int? = null, widths: ArtworkWidths? = null): ApiResult<CatalogBoxSetDetail?> =
        read<CatalogItemBoxSetWireV2, CatalogBoxSetDetail?>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/box-set") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
                artworkWidths(widths, scope)
            }
        }) { it.boxSet?.toDomain() }

    /**
     * The collections holding a movie or series, and, when only one does, some
     * of its other titles (`listCatalogItemCollections`). Only a server whose
     * search capabilities advertise `item_collections` has this read.
     */
    suspend fun itemCollections(id: String, libraryId: Int? = null, widths: ArtworkWidths? = null): ApiResult<ItemCollections> =
        read<JsonObject, ItemCollections>({ scope ->
            client.get("/api/v2/catalog/items/${id.encodeURLPathPart()}/collections") {
                scope?.let { authScope(it) }
                libraryId?.let { parameter("library_id", it) }
                artworkWidths(widths, scope)
            }
        }) { decodeItemCollectionsV2(it) }

    /** Box sets whose name, or two or more of whose movies' titles, match [query]; best match first. */
    suspend fun searchBoxSets(query: String, limit: Int = 5): ApiResult<List<CatalogBoxSet>> {
        val q = query.trim()
        if (q.isEmpty() || q.length > 200) return ApiResult.Error(0, "validation_failed", "Box set search needs 1 to 200 characters.")
        if (limit !in 1..20) return ApiResult.Error(0, "validation_failed", "Box set search limit must be between 1 and 20.")
        return read<CatalogBoxSetListWireV2, List<CatalogBoxSet>>({ scope ->
            client.get("/api/v2/catalog/box-sets") {
                scope?.let { authScope(it) }
                parameter("q", q)
                parameter("limit", limit)
            }
        }) { it.items }
    }

    suspend fun person(id: Long): ApiResult<Person> =
        read<PersonReadV2, Person>({ scope ->
            client.get("/api/v2/catalog/people/$id") { scope?.let { authScope(it) } }
        }) { it.toDomain() }

    suspend fun people(query: String?, limit: Int = 20, mediaScope: String? = null): ApiResult<List<Person>> {
        if (limit !in 1..100) return ApiResult.Error(0, "validation_failed", "People search limit must be between 1 and 100.")
        return read<DetailCollectionReadV2<PersonReadV2>, List<Person>>({ scope ->
            client.get("/api/v2/catalog/people") {
                scope?.let { authScope(it) }
                parameter("q", query)
                parameter("limit", limit)
                parameter("media_scope", mediaScope)
            }
        }) { it.requireComplete(); it.items.map { person -> person.toDomain() } }
    }

    // These operations currently accept no cursor. Refuse an unexpected partial
    // envelope so callers cannot mistake an incomplete hierarchy for the full one.
    private fun DetailCollectionReadV2<*>.requireComplete() {
        require(page?.hasMore != true && page?.nextCursor.isNullOrBlank()) { "The server returned an unsupported continuation." }
    }

    private suspend inline fun <reified T, R> read(
        crossinline block: suspend (AuthScopeSnapshot?) -> HttpResponse, crossinline convert: (T) -> R,
    ): ApiResult<R> = ownedV2Call<T, R>(gate, tokenManager, tokenManager?.snapshotCurrentScope(), OwnerPolicy.IDENTITY, null, block, convert)

    private fun next(key: String, page: PageInfo, previous: CatalogContinuationV2?, scope: AuthScopeSnapshot?,
        widths: ArtworkWidths? = null): ApiResult<CatalogContinuationV2?> {
        if (!page.hasMore) return ApiResult.Success(null)
        val cursor = page.nextCursor
        if (cursor.isNullOrBlank() || cursor in previous?.seen.orEmpty()) return invalid("The server returned invalid pagination. Reload from the first page.")
        return ApiResult.Success(CatalogContinuationV2(key, cursor, scope, previous?.seen.orEmpty() + cursor, widths))
    }

    private companion object {
        val LETTERS_UNSUPPORTED_STATUSES = setOf(404, 405, 501)
    }

    private fun invalid(message: String) = ApiResult.Error(0, "invalid_cursor", message)
    private fun ApiResult.Error.restartMessage() = if (error == "invalid_cursor")
        copy(message = "This result expired or changed. Reload from the first page.") else this
}

enum class TrailerRefresh { Queued, Cooldown, Disabled }

@kotlinx.serialization.Serializable
private data class TrailersCapabilityV2(
    val state: String,
    val allowed: Boolean,
    @kotlinx.serialization.SerialName("supported_types") val supportedTypes: List<String>,
)

@kotlinx.serialization.Serializable
internal data class UnavailableEpisodesCapabilityV2(
    val state: String = "",
    val allowed: Boolean? = null,
    /** Absent on servers before the unavailable-seasons list. */
    @kotlinx.serialization.SerialName("unavailable_seasons") val unavailableSeasons: Boolean? = null,
)

/** What the unavailable-episodes capability offers: season gaps, and a series' fileless seasons. */
data class UnavailableEpisodesSupport(val episodes: Boolean, val seasons: Boolean)

@kotlinx.serialization.Serializable
internal data class CatalogItemRequestStateV2(
    val state: String = "",
    @kotlinx.serialization.SerialName("season_number") val seasonNumber: Int = 0,
    val request: CreateMediaRequest? = null,
    /** Older servers omit this, so the viewer cannot confirm ownership or follow. */
    @kotlinx.serialization.SerialName("requested_by_viewer") val requestedByViewer: Boolean? = null,
    val following: Boolean = false,
    @kotlinx.serialization.SerialName("tmdb_id") val tmdbId: Int? = null,
) {
    /**
     * An unknown state, or a requestable one whose body is not a series
     * request for exactly this season, offers nothing: sent as given, a
     * broader body would ask for more than the viewer chose. Someone else's
     * request can be followed only with the title's TMDB id (a positive one)
     * to follow it by.
     */
    fun toDomain(): SeasonRequestOffer = when {
        state == "requestable" && request?.mediaType == "series" && request.seasons == listOf(seasonNumber) ->
            SeasonRequestOffer(seasonNumber, SeasonRequestOffer.State.Requestable, request)
        state == "requested" -> SeasonRequestOffer(
            seasonNumber,
            SeasonRequestOffer.State.Requested,
            requestedByViewer = requestedByViewer,
            follow = tmdbId?.takeIf { it > 0 && requestedByViewer == false }?.let { SeasonRequestOffer.Follow(it, following) },
        )
        else -> SeasonRequestOffer(seasonNumber, SeasonRequestOffer.State.None)
    }
}
