package org.siloserver.silo.repository

import org.siloserver.silo.catalog.CatalogRules
import org.siloserver.silo.domain.settings.CatalogLanguageRevision
import org.siloserver.silo.repository.port.CatalogCacheScope
import org.siloserver.silo.model.request.SeasonRequestOffer
import org.siloserver.silo.model.catalog.UnavailableSeason
import org.siloserver.silo.network.apiv2.UnavailableEpisodesSupport
import org.siloserver.silo.model.catalog.CatalogBoxSet
import org.siloserver.silo.model.catalog.CatalogBoxSetDetail
import org.siloserver.silo.model.catalog.CatalogFiltersResponse
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.catalog.BookGroupsResponse
import org.siloserver.silo.model.catalog.EpisodesResponse
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.catalog.SeasonsResponse
import org.siloserver.silo.model.catalog.WatchDetail
import org.siloserver.silo.model.book.isBook
import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.network.apiv2.CatalogLettersV2
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.repository.port.CatalogCacheWriteLease
import org.siloserver.silo.repository.port.NoOpCatalogCachePort
import org.siloserver.silo.repository.port.canServeCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * How long search holds its first page of titles for the box sets asked for
 * beside it, once the titles are in. Past it the query shows no box sets.
 */
const val BOX_SET_SEARCH_GRACE_MILLIS = 1_500L

/** Letter indexes kept for the session, one per library and filter set. */
private const val LETTERS_CACHE_ENTRIES = 32

class CatalogRepository(
    private val catalogApi: CatalogApi,
    /** Offline read cache for a library's default first page (Track B). No-op by default. */
    private val catalogCache: CatalogCachePort = NoOpCatalogCachePort,
    private val identityTransitions: IdentityTransitionBarrier = DefaultIdentityTransitionBarrier(),
    requestDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val catalogLanguage: CatalogLanguageRevision? = null,
    private val artwork: ArtworkSizing = ArtworkSizing.None,
) {
    /**
     * Home may warm a detail immediately before its destination requests the
     * same data. Process-owned, identity-keyed single-flight requests keep that
     * navigation from duplicating calls, and keep useful work alive when Home
     * leaves composition.
     */
    private val detailRequestScope = CoroutineScope(SupervisorJob() + requestDispatcher)

    init {
        // A detail page's card seed belongs to the identity it was tapped under.
        org.siloserver.silo.viewmodel.DetailSeeds.bindIdentity(identityTransitions.generation)
    }
    private val detailRequestMutex = Mutex()
    private data class DetailRequestKey(
        val identityGeneration: Long,
        val languageRevision: Long,
        val contentId: String,
    )
    private val itemDetailInFlight =
        mutableMapOf<DetailRequestKey, Deferred<ApiResult<ItemDetail>>>()
    private val seasonsInFlight =
        mutableMapOf<DetailRequestKey, Deferred<ApiResult<SeasonsResponse>>>()
    private data class EpisodesRequestKey(
        val identityGeneration: Long,
        val languageRevision: Long,
        val seriesId: String,
        val seasonNumber: Int,
        val surface: ArtworkSurface,
    )
    private val episodesInFlight =
        mutableMapOf<EpisodesRequestKey, Deferred<ApiResult<EpisodesResponse>>>()
    private val knownRatings = KnownRatings()

    /**
     * Whether a library holds any item at all, whatever the viewer's filters:
     * one unfiltered item, no total. A screen asks only once its own view came
     * back empty, to tell an empty library from filters that match nothing
     * (#451). Read straight from the API so a one-item page never replaces the
     * cached default page [browse] keeps for offline. Null when the server
     * could not answer.
     */
    suspend fun libraryHasItems(libraryId: Int, mediaType: String? = null): Boolean? =
        when (val result = catalogApi.getCatalog(libraryId = libraryId, mediaType = mediaType, limit = 1, skipTotal = true)) {
            is ApiResult.Success -> result.data.items.isNotEmpty()
            else -> null
        }

    /**
     * The library's exact size under [mediaType] (a mixed library's Movies or
     * Series side), for the phone Libraries header. Null when the server
     * could not answer or can only estimate it. Read straight from the API,
     * like [libraryHasItems], so the one-item page never reaches the cache.
     */
    suspend fun libraryCount(libraryId: Int, mediaType: String? = null): Int? =
        when (val result = catalogApi.getCatalog(libraryId = libraryId, mediaType = mediaType, limit = 1)) {
            is ApiResult.Success -> result.data.total.takeIf { result.data.totalExact != false }
            else -> null
        }

    /** Browse the catalog with optional filters, sorting, and pagination. */
    suspend fun browse(
        source: String? = null,
        query: String? = null,
        mediaType: String? = null,
        libraryId: Int? = null,
        genre: String? = null,
        contentRating: String? = null,
        sort: String? = null,
        order: String? = null,
        continuation: CatalogContinuationV2? = null,
        limit: Int? = null,
        namePrefix: String? = null,
        yearMin: Int? = null,
        yearMax: Int? = null,
        queryGroups: List<CatalogQueryGroup> = emptyList(),
        match: String? = null,
        /** Zero-based list position to read from; see [CatalogApi.getCatalog]. */
        seek: Int? = null,
        /** The list's `window_cursor`, sent with [seek]. */
        windowCursor: String? = null,
        /** True when the caller already knows the list's size (a letter index's total). */
        skipTotal: Boolean = false,
        /** Called when the answer is the library's saved offline page, not the server's. */
        onCached: () -> Unit = {},
    ): ApiResult<CatalogResponse> {
        val requestIdentityGeneration = identityTransitions.generation.value
        val sized = if (continuation == null) artwork.sizedRead(ArtworkSurface.BROWSE) else null
        val artworkFingerprint = artwork.cacheFingerprint(ArtworkSurface.BROWSE)
        val result = catalogApi.getCatalog(
            widths = sized?.widths,
            source = source,
            query = query,
            mediaType = mediaType,
            libraryId = libraryId,
            genre = genre,
            contentRating = contentRating,
            sort = sort,
            order = order,
            continuation = continuation,
            limit = limit,
            namePrefix = namePrefix,
            yearMin = yearMin,
            yearMax = yearMax,
            queryGroups = queryGroups,
            match = match,
            seek = seek,
            windowCursor = windowCursor,
            skipTotal = skipTotal,
        )

        // Only the unfiltered, first-page default browse of a single library is
        // cached for offline (every request-shaping param must be at its default).
        val cacheableLibraryId = libraryId?.takeIf {
            continuation == null && (seek == null || seek == 0) && !skipTotal &&
                query == null && genre == null && contentRating == null &&
                namePrefix == null && yearMin == null && yearMax == null &&
                source == null && mediaType == null &&
                queryGroups.isEmpty() && match == null &&
                (sort == null || sort == "added_at") && (order == null || order == "desc")
        } ?: return result

        if (result is ApiResult.Success) {
            if (sized?.cacheable == true) {
                writeIfIdentityUnchanged(requestIdentityGeneration, artworkFingerprint) { cacheWriteLease ->
                    catalogCache.cacheDefaultLibraryPage(cacheableLibraryId, result.data, cacheWriteLease)
                }
            }
            return result
        }
        if (result.canServeCache()) {
            catalogCache.getCachedDefaultLibraryPage(cacheableLibraryId)?.let {
                onCached()
                return ApiResult.Success(it.copy(hasMore = false, continuation = null))
            }
        }
        return result
    }

    /** The scope and rules a letter index counts; one entry of [lettersCache]. */
    private data class LettersKey(
        val identityGeneration: Long,
        val languageRevision: Long,
        val libraryId: Int?,
        val mediaType: String?,
        val order: String?,
        val queryGroups: List<CatalogQueryGroup>,
        val match: String?,
    )
    private val lettersCacheMutex = Mutex()
    private val lettersCache = LinkedHashMap<LettersKey, CatalogLettersV2>()

    /**
     * Where each letter starts in the title-ordered list [browse] pages for
     * the same library, media type, rules and [order]. Success(null) means the
     * server has no letter index.
     */
    suspend fun catalogLetters(
        libraryId: Int?,
        mediaType: String? = null,
        order: String? = null,
        queryGroups: List<CatalogQueryGroup> = emptyList(),
        match: String? = null,
    ): ApiResult<CatalogLettersV2?> {
        val key = lettersKey(libraryId, mediaType, order, queryGroups, match)
        val result = catalogApi.getCatalogLetters(libraryId, mediaType, order, queryGroups, match)
        if (result is ApiResult.Success) {
            lettersCacheMutex.withLock {
                // Only an answer for the identity and language still current.
                if (key == lettersKey(libraryId, mediaType, order, queryGroups, match)) {
                    val index = result.data
                    if (index == null) lettersCache.remove(key) else lettersCache[key] = index
                    while (lettersCache.size > LETTERS_CACHE_ENTRIES) lettersCache.remove(lettersCache.keys.first())
                }
            }
        }
        return result
    }

    /**
     * The letter index [catalogLetters] last returned for this list in this
     * session, for showing the rail at once while a fresh read runs.
     */
    suspend fun cachedCatalogLetters(
        libraryId: Int?,
        mediaType: String? = null,
        order: String? = null,
        queryGroups: List<CatalogQueryGroup> = emptyList(),
        match: String? = null,
    ): CatalogLettersV2? = lettersCacheMutex.withLock {
        lettersCache[lettersKey(libraryId, mediaType, order, queryGroups, match)]
    }

    private fun lettersKey(
        libraryId: Int?, mediaType: String?, order: String?,
        queryGroups: List<CatalogQueryGroup>, match: String?,
    ) = LettersKey(identityTransitions.generation.value, currentLanguageRevision, libraryId, mediaType, order, queryGroups, match)

    /**
     * A box set's movies in one library, in collection order. Live only: a box
     * set is library-scoped, like the library-scoped item reads.
     */
    suspend fun getBoxSet(id: String, libraryId: String): ApiResult<CatalogBoxSetDetail> {
        val detail = artwork.request(ArtworkSurface.DETAIL)
        // The response sizes the hero and the member cards with one poster
        // width; a compact phone hero draws no poster, so cards set it then.
        val widths = detail?.copy(poster = detail.poster ?: artwork.request(ArtworkSurface.BROWSE)?.poster)
        return catalogApi.getBoxSet(id, libraryId, widths)
    }

    /**
     * The box set [contentId] belongs to, for the box set row on a movie's
     * page, or null when it is in none. Live only, like [getBoxSet]; the
     * member cards are sized as a poster rail.
     */
    suspend fun getItemBoxSet(contentId: String, libraryId: Int? = null): ApiResult<CatalogBoxSetDetail?> =
        catalogApi.getItemBoxSet(contentId, libraryId, artwork.request(ArtworkSurface.SIMILAR))

    /**
     * The collections holding [contentId], for the collections row on a movie
     * or series page. Live only, like [getItemBoxSet]; the cards are sized as
     * a poster rail.
     */
    suspend fun getItemCollections(contentId: String, libraryId: Int? = null): ApiResult<org.siloserver.silo.model.catalog.ItemCollections> =
        catalogApi.getItemCollections(contentId, libraryId, artwork.request(ArtworkSurface.SIMILAR))

    /**
     * Box sets matching a search, best match first. Box sets only come from
     * libraries with box sets in search, and a failed read answers none, so it
     * never fails the search it sits beside.
     */
    suspend fun searchBoxSets(query: String, limit: Int = 5): List<CatalogBoxSet> =
        (catalogApi.searchBoxSets(query, limit) as? ApiResult.Success)?.data.orEmpty()

    suspend fun searchFacet(scope: org.siloserver.silo.network.apiv2.CatalogFacetScopeV2, facet: String, prefix: String) =
        catalogApi.searchFacet(scope, facet, prefix)

    suspend fun searchCapabilities() = catalogApi.searchCapabilities()

    /** Returns available filter options (genres, studios, etc.) for the catalog. */
    suspend fun getFilters(
        libraryId: Int? = null,
        includeTechnical: Boolean = false,
        source: String? = null,
        collectionId: String? = null,
    ): ApiResult<CatalogFiltersResponse> =
        catalogApi.getFilters(
            libraryId = libraryId,
            includeTechnical = includeTechnical,
            source = source,
            collectionId = collectionId,
        )

    /**
     * The authors, narrators or series of a books library, each counting its books in the format
     * [mediaType] names; "book" is any. Null for a library of audiobooks, which an older server has.
     */
    suspend fun getBookGroups(
        libraryId: Int,
        mediaType: String?,
        groupBy: String,
        sort: String = "name",
        continuation: CatalogContinuationV2? = null,
        limit: Int? = null,
        query: String? = null,
        includeTotal: Boolean? = null,
    ): ApiResult<BookGroupsResponse> =
        catalogApi.getBookGroups(
            libraryId = libraryId,
            mediaType = mediaType,
            groupBy = groupBy,
            sort = sort,
            continuation = continuation,
            limit = limit,
            query = query,
            includeTotal = includeTotal,
        )

    // Library-scoped reads cannot use the content-only offline cache or Home warmups.
    // Keeping them live prevents versions from leaking between browse contexts.

    /** Fetches full metadata for a single catalog item (offline: last cached detail). */
    /**
     * Live item detail. By default it joins a Home warm-up already in flight
     * for the same title; [joinWarmup] = false sends a fresh request instead,
     * for a reload whose answer must postdate an access change.
     *
     * [fresh] reads the server only: it neither joins a warm-up nor falls back
     * to the cache, both of which can still hold the state from before a write.
     */
    suspend fun getItemDetail(
        contentId: String,
        libraryId: Int? = null,
        joinWarmup: Boolean = true,
        fresh: Boolean = false,
    ): ApiResult<ItemDetail> {
        val requestIdentityGeneration = identityTransitions.generation.value
        if (libraryId != null) {
            return catalogApi.getItemDetail(contentId, libraryId, artwork.request(ArtworkSurface.DETAIL))
                .also { if (it is ApiResult.Success) rememberBook(it.data, requestIdentityGeneration) }
        }
        val requestLanguageRevision = currentLanguageRevision
        if (fresh) return fetchItemDetail(contentId, requestIdentityGeneration, requestLanguageRevision, serveCacheOnFailure = false)
        val warmRequest = if (!joinWarmup) null else detailRequestMutex.withLock {
            itemDetailInFlight[DetailRequestKey(requestIdentityGeneration, requestLanguageRevision, contentId)]
        }
        return warmRequest?.await() ?: fetchItemDetail(contentId, requestIdentityGeneration, requestLanguageRevision)
    }

    /**
     * Starts a process-owned live detail warm-up. A destination calling
     * [getItemDetail] while it is active joins this exact request.
     */
    suspend fun warmItemDetail(contentId: String): ApiResult<ItemDetail> {
        val requestIdentityGeneration = identityTransitions.generation.value
        val requestLanguageRevision = currentLanguageRevision
        return coalescedDetailRequest(
            requests = itemDetailInFlight,
            key = DetailRequestKey(requestIdentityGeneration, requestLanguageRevision, contentId),
        ) {
            fetchItemDetail(contentId, requestIdentityGeneration, requestLanguageRevision)
        }
    }

    /** Returns the last cached item detail without touching the network. */
    suspend fun getCachedItemDetail(contentId: String, libraryId: Int? = null): ItemDetail? {
        if (libraryId != null) return null
        val identityGeneration = identityTransitions.generation.value
        return readLocalizedCache { catalogCache.getCachedItemDetail(contentId) }
            ?.let { knownRatings.newest(contentId, it, identityGeneration) }
    }

    /** What kind of title [contentId] is, for a play link that names only its ID. Null when nothing can say. */
    suspend fun itemType(contentId: String): String? =
        (getCachedItemDetail(contentId) ?: (getItemDetail(contentId) as? ApiResult.Success)?.data)?.type

    /**
     * The finished download that a book opens as without the server: an
     * audiobook before an ebook. A download knows only its own ID, so this goes
     * by the pages read since; that also finds one from before there were books.
     */
    suspend fun downloadOfBook(bookId: String, downloads: List<DownloadSidecar>): DownloadSidecar? =
        downloads.filter { it.record.statusEnum() == DownloadStatus.Completed && catalogCache.getCachedBookOf(it.record.contentId) == bookId }
            .minByOrNull { it.mediaType != DownloadMediaType.Audiobook.wire }

    private suspend fun rememberBook(page: ItemDetail, requestIdentityGeneration: Long) {
        val bookId = page.stateId
        val editionIds = if (page.isBook) page.book?.editions.orEmpty().map { it.contentId } else listOf(page.contentId)
        writeIfIdentityUnchanged(requestIdentityGeneration) { lease ->
            editionIds.filter { it != bookId }.forEach { catalogCache.cacheBookOf(it, bookId, lease) }
        }
    }

    /**
     * The server just saved a rating for [identityGeneration]. Every offline
     * copy of the title gets it, and no answer already on its way can put the
     * old one back.
     */
    suspend fun recordUserRating(contentId: String, rating: Int?, identityGeneration: Long) {
        knownRatings.saved(contentId, rating, identityGeneration)
        writeLocalizedCache(identityGeneration, currentLanguageRevision) { cacheWriteLease ->
            catalogCache.updateItemDetail(contentId, cacheWriteLease) {
                knownRatings.newest(contentId, it, identityGeneration)
            }
        }
    }

    /**
     * Cache-first detail for speculative UI enrichment. Unlike a detail screen,
     * prefetch must not re-download metadata that is already durable locally.
     * A warm-up still in flight is newer than that copy, so it joins one.
     */
    suspend fun getItemDetailForPrefetch(contentId: String, libraryId: Int? = null): ApiResult<ItemDetail> {
        if (libraryId != null) return catalogApi.getItemDetail(contentId, libraryId, artwork.request(ArtworkSurface.DETAIL))
        inFlight(itemDetailInFlight, DetailRequestKey(identityTransitions.generation.value, currentLanguageRevision, contentId))
            ?.let { return it.await() }
        getCachedItemDetail(contentId)?.let { return ApiResult.Success(it) }
        return getItemDetail(contentId)
    }

    /** [getItemDetail] for one profile only: it fails once another is active, and never answers from the cache. */
    suspend fun getItemDetail(contentId: String, owner: AuthScopeSnapshot): ApiResult<ItemDetail> =
        getTrailerDetail(contentId, libraryId = null, owner)

    suspend fun canRefreshTrailers(type: String, owner: AuthScopeSnapshot) =
        catalogApi.canRefreshTrailers(type, owner)

    suspend fun refreshTrailers(contentId: String, owner: AuthScopeSnapshot) =
        catalogApi.refreshTrailers(contentId, owner)

    /** Poll the live item under the requesting profile without joining warm-ups or serving cached data. */
    suspend fun getTrailerDetail(contentId: String, libraryId: Int?, owner: AuthScopeSnapshot) =
        catalogApi.getTrailerDetail(contentId, libraryId, artwork.request(ArtworkSurface.DETAIL), owner)

    /** Fetches playback-oriented detail (versions, user progress, intro/credits markers). */
    suspend fun captureWatchAuthority() = catalogApi.captureWatchAuthority()
    suspend fun isWatchAuthorityCurrent(owner: org.siloserver.silo.network.AuthScopeSnapshot) = catalogApi.isWatchAuthorityCurrent(owner)
    suspend fun getWatchDetail(contentId: String, owner: org.siloserver.silo.network.AuthScopeSnapshot, libraryId: Int? = null, fileId: Int? = null) = catalogApi.getWatchDetail(contentId, owner, libraryId, fileId)

    suspend fun getWatchDetail(contentId: String, libraryId: Int? = null): ApiResult<WatchDetail> =
        catalogApi.getWatchDetail(contentId, libraryId)

    /**
     * Lists seasons for a series (offline: last cached seasons).
     *
     * [fresh] reads the server only: it neither joins a request already in
     * flight nor falls back to the cache, both of which can still hold the
     * state from before a write the caller just made.
     */
    suspend fun getSeasons(seriesId: String, libraryId: Int? = null, fresh: Boolean = false): ApiResult<SeasonsResponse> {
        if (libraryId != null) return catalogApi.getSeasons(seriesId, libraryId)
        val requestIdentityGeneration = identityTransitions.generation.value
        val requestLanguageRevision = currentLanguageRevision
        if (fresh) return fetchSeasons(seriesId, requestIdentityGeneration, requestLanguageRevision, serveCacheOnFailure = false)
        val warmRequest = detailRequestMutex.withLock {
            seasonsInFlight[DetailRequestKey(requestIdentityGeneration, requestLanguageRevision, seriesId)]
        }
        return warmRequest?.await() ?: fetchSeasons(seriesId, requestIdentityGeneration, requestLanguageRevision)
    }

    /** Starts a process-owned live season-list warm-up for a pending detail route. */
    suspend fun warmSeasons(seriesId: String): ApiResult<SeasonsResponse> {
        val requestIdentityGeneration = identityTransitions.generation.value
        val requestLanguageRevision = currentLanguageRevision
        return coalescedDetailRequest(
            requests = seasonsInFlight,
            key = DetailRequestKey(requestIdentityGeneration, requestLanguageRevision, seriesId),
        ) {
            fetchSeasons(seriesId, requestIdentityGeneration, requestLanguageRevision)
        }
    }

    /** Returns the last cached season list without touching the network. */
    suspend fun getCachedSeasons(seriesId: String, libraryId: Int? = null): SeasonsResponse? =
        if (libraryId != null) null else readLocalizedCache { catalogCache.getCachedSeasons(seriesId) }

    /** Cache-first season list for speculative detail navigation; joins a warm-up still in flight. */
    suspend fun getSeasonsForPrefetch(seriesId: String, libraryId: Int? = null): ApiResult<SeasonsResponse> {
        if (libraryId != null) return catalogApi.getSeasons(seriesId, libraryId)
        inFlight(seasonsInFlight, DetailRequestKey(identityTransitions.generation.value, currentLanguageRevision, seriesId))
            ?.let { return it.await() }
        getCachedSeasons(seriesId)?.let { return ApiResult.Success(it) }
        return getSeasons(seriesId)
    }

    /**
     * Lists episodes for a specific season of a series (offline: last cached
     * episodes). [fresh] behaves as on [getSeasons]. [surface] is the page the
     * episodes are drawn on, which sizes their stills.
     */
    suspend fun getEpisodes(
        seriesId: String,
        seasonNumber: Int,
        libraryId: Int? = null,
        fresh: Boolean = false,
        surface: ArtworkSurface = ArtworkSurface.EPISODES,
    ): ApiResult<EpisodesResponse> {
        if (libraryId != null) return catalogApi.getEpisodes(seriesId, seasonNumber, libraryId, artwork.request(surface))
        val requestIdentityGeneration = identityTransitions.generation.value
        val requestLanguageRevision = currentLanguageRevision
        if (fresh) {
            return fetchEpisodes(seriesId, seasonNumber, surface, requestIdentityGeneration, requestLanguageRevision,
                serveCacheOnFailure = false)
        }
        val requestKey = EpisodesRequestKey(requestIdentityGeneration, requestLanguageRevision, seriesId, seasonNumber, surface)
        val warmRequest = detailRequestMutex.withLock { episodesInFlight[requestKey] }
        return warmRequest?.await()
            ?: fetchEpisodes(seriesId, seasonNumber, surface, requestIdentityGeneration, requestLanguageRevision)
    }

    /** Starts a process-owned live episode-list warm-up for a pending detail route. */
    suspend fun warmEpisodes(
        seriesId: String,
        seasonNumber: Int,
        surface: ArtworkSurface = ArtworkSurface.EPISODES,
    ): ApiResult<EpisodesResponse> {
        val requestIdentityGeneration = identityTransitions.generation.value
        val requestLanguageRevision = currentLanguageRevision
        return coalescedDetailRequest(
            requests = episodesInFlight,
            key = EpisodesRequestKey(requestIdentityGeneration, requestLanguageRevision, seriesId, seasonNumber, surface),
        ) {
            fetchEpisodes(seriesId, seasonNumber, surface, requestIdentityGeneration, requestLanguageRevision)
        }
    }

    /** Returns one cached season's episodes without touching the network. */
    suspend fun getCachedEpisodes(
        seriesId: String,
        seasonNumber: Int,
        libraryId: Int? = null,
        surface: ArtworkSurface = ArtworkSurface.EPISODES,
    ): EpisodesResponse? =
        if (libraryId != null) null else readLocalizedCache { catalogCache.getCachedEpisodes(seriesId, seasonNumber, surface) }

    /** Cache-first episode list for speculative detail navigation; joins a warm-up still in flight. */
    suspend fun getEpisodesForPrefetch(
        seriesId: String,
        seasonNumber: Int,
        libraryId: Int? = null,
        surface: ArtworkSurface = ArtworkSurface.EPISODES,
    ): ApiResult<EpisodesResponse> {
        if (libraryId != null) return catalogApi.getEpisodes(seriesId, seasonNumber, libraryId, artwork.request(surface))
        val key = EpisodesRequestKey(identityTransitions.generation.value, currentLanguageRevision, seriesId, seasonNumber, surface)
        inFlight(episodesInFlight, key)?.let { return it.await() }
        getCachedEpisodes(seriesId, seasonNumber, surface = surface)?.let {
            return ApiResult.Success(it)
        }
        return getEpisodes(seriesId, seasonNumber, surface = surface)
    }

    /** Lists all episodes directly attached to an item (e.g. a season content ID). */
    suspend fun getItemEpisodes(contentId: String, libraryId: Int? = null): ApiResult<EpisodesResponse> =
        catalogApi.getItemEpisodes(contentId, libraryId)

    /** Whether the server lists seasons' fileless episodes ([getUnavailableEpisodes]) and series' fileless seasons ([getUnavailableSeasons]). */
    suspend fun unavailableEpisodesSupport(): ApiResult<UnavailableEpisodesSupport> = catalogApi.unavailableEpisodesSupport()

    /**
     * A series' seasons with no file in any library, as of the viewer's date
     * [today]; uncached. A season with a file in another library is left out
     * too: [libraryId] only picks the series' presentation (its titles and
     * artwork), not which library's files count.
     */
    suspend fun getUnavailableSeasons(seriesContentId: String, today: String, libraryId: Int? = null): ApiResult<List<UnavailableSeason>> =
        catalogApi.getItemUnavailableSeasons(seriesContentId, today, libraryId, artwork.request(ArtworkSurface.EPISODES))

    /** A season's listed episodes the library has no file for, aired or not; uncached. */
    suspend fun getUnavailableEpisodes(seasonContentId: String, libraryId: Int? = null): ApiResult<EpisodesResponse> =
        catalogApi.getItemUnavailableEpisodes(seasonContentId, libraryId, artwork.request(ArtworkSurface.EPISODES))

    /** What a season offers for requesting it; uncached, as a request changes it. */
    suspend fun getSeasonRequestState(seasonContentId: String, libraryId: Int? = null): ApiResult<SeasonRequestOffer> =
        catalogApi.getItemRequestState(seasonContentId, libraryId)

    /** Lists all available file versions for an item. */
    suspend fun getItemVersions(contentId: String, libraryId: Int? = null): ApiResult<List<FileVersion>> =
        catalogApi.getItemVersions(contentId, libraryId)

    /**
     * Searches for people (cast/crew) by name. [mediaScope] limits results to
     * people with accessible credits in that scope; only send it to a server
     * that advertises `people_media_scope`.
     */
    suspend fun searchPeople(query: String, mediaScope: String? = null): ApiResult<List<Person>> =
        catalogApi.searchPeople(query, mediaScope)

    /** Queues a server-side metadata refresh for a person. */
    suspend fun refreshPerson(id: Long, owner: org.siloserver.silo.network.AuthScopeSnapshot): ApiResult<Unit> =
        catalogApi.refreshPerson(id, owner)

    /** Fetches details for a specific person. */
    suspend fun getPerson(id: Long): ApiResult<Person> =
        catalogApi.getPerson(id)

    suspend fun getPerson(id: Long, owner: org.siloserver.silo.network.AuthScopeSnapshot): ApiResult<Person> =
        catalogApi.getPerson(id, owner)

    /** Filmography for a person — movies and series they appear in. */
    suspend fun getPersonItems(
        personId: Long,
        mediaType: String? = null,
        continuation: CatalogContinuationV2? = null,
        limit: Int? = null,
        rules: CatalogRules? = null,
    ): ApiResult<CatalogResponse> =
        catalogApi.getPersonItems(
            personId = personId,
            mediaType = mediaType,
            rules = rules,
            continuation = continuation,
            limit = limit,
            widths = if (continuation == null) artwork.request(ArtworkSurface.BROWSE) else null,
        )

    private suspend fun fetchItemDetail(
        contentId: String,
        requestIdentityGeneration: Long,
        requestLanguageRevision: Long,
        serveCacheOnFailure: Boolean = true,
    ): ApiResult<ItemDetail> {
        val sized = artwork.sizedRead(ArtworkSurface.DETAIL)
        val artworkFingerprint = artwork.cacheFingerprint(ArtworkSurface.DETAIL)
        val askedAt = knownRatings.now()
        val result = catalogApi.getItemDetail(contentId, widths = sized.widths)
        if (result is ApiResult.Success) {
            knownRatings.answered(contentId, result.data.userRating, askedAt, requestIdentityGeneration)
            // Asked for again in the write's turn: a rating may be saved while it waits.
            fun newest() = knownRatings.newest(contentId, result.data, requestIdentityGeneration)
            if (sized.cacheable) {
                writeLocalizedCache(requestIdentityGeneration, requestLanguageRevision, artworkFingerprint) { cacheWriteLease ->
                    catalogCache.cacheItemDetail(contentId, newest(), cacheWriteLease)
                }
            }
            rememberBook(result.data, requestIdentityGeneration)
            return ApiResult.Success(newest())
        }
        if (serveCacheOnFailure && result.canServeCache()) {
            getCachedItemDetail(contentId)?.let { return ApiResult.Success(it) }
        }
        return result
    }

    private suspend fun fetchSeasons(
        seriesId: String,
        requestIdentityGeneration: Long,
        requestLanguageRevision: Long,
        serveCacheOnFailure: Boolean = true,
    ): ApiResult<SeasonsResponse> {
        val result = catalogApi.getSeasons(seriesId)
        if (result is ApiResult.Success) {
            writeLocalizedCache(requestIdentityGeneration, requestLanguageRevision) { cacheWriteLease ->
                catalogCache.cacheSeasons(seriesId, result.data, cacheWriteLease)
            }
            return result
        }
        if (serveCacheOnFailure && result.canServeCache()) {
            getCachedSeasons(seriesId)?.let { return ApiResult.Success(it) }
        }
        return result
    }

    private suspend fun fetchEpisodes(
        seriesId: String,
        seasonNumber: Int,
        surface: ArtworkSurface,
        requestIdentityGeneration: Long,
        requestLanguageRevision: Long,
        serveCacheOnFailure: Boolean = true,
    ): ApiResult<EpisodesResponse> {
        val sized = artwork.sizedRead(surface)
        val artworkFingerprint = artwork.cacheFingerprint(surface)
        val result = catalogApi.getEpisodes(seriesId, seasonNumber, widths = sized.widths)
        if (result is ApiResult.Success) {
            if (sized.cacheable) {
                writeLocalizedCache(requestIdentityGeneration, requestLanguageRevision, artworkFingerprint) { cacheWriteLease ->
                    catalogCache.cacheEpisodes(
                        seriesId,
                        seasonNumber,
                        result.data,
                        cacheWriteLease,
                        surface,
                    )
                }
            }
            return result
        }
        if (serveCacheOnFailure && result.canServeCache()) {
            getCachedEpisodes(seriesId, seasonNumber, surface = surface)?.let {
                return ApiResult.Success(it)
            }
        }
        return result
    }

    private val localizedCacheMutex = Mutex()
    private val invalidatedLanguageRevisions = mutableMapOf<CatalogCacheScope?, Long>()
    private val currentLanguageRevision: Long
        get() = catalogLanguage?.changes?.revision ?: 0L

    /** Purge durable descriptions before a new language can reuse them. */
    suspend fun invalidateLocalizedMetadata() {
        localizedCacheMutex.withLock { synchronizeLocalizedCache() }
    }

    // Called with localizedCacheMutex held, including across Room writes. An
    // old write completes before the purge, or fails its language check after it.
    private suspend fun synchronizeLocalizedCache(): Long {
        val changes = catalogLanguage?.changes ?: return 0L
        // Purge the writer's scope even after a profile/server switch. Track
        // each owner independently, including changes before lazy construction.
        for ((scope, revision) in changes.scopes) {
            if (revision > (invalidatedLanguageRevisions[scope] ?: 0L)) {
                catalogCache.invalidateDetailMetadata(scope)
                invalidatedLanguageRevisions[scope] = revision
            }
        }
        return changes.revision
    }

    private suspend fun <T> readLocalizedCache(read: suspend () -> T?): T? =
        localizedCacheMutex.withLock {
            val revision = synchronizeLocalizedCache()
            read().takeIf { revision == currentLanguageRevision }
        }

    private suspend fun writeLocalizedCache(
        requestIdentityGeneration: Long,
        requestLanguageRevision: Long,
        artworkFingerprint: String? = null,
        write: suspend (CatalogCacheWriteLease) -> Unit,
    ) {
        localizedCacheMutex.withLock {
            val revision = synchronizeLocalizedCache()
            if (requestLanguageRevision == revision &&
                requestIdentityGeneration == identityTransitions.generation.value
            ) {
                write(CatalogCacheWriteLease(requestIdentityGeneration, artworkFingerprint))
            }
        }
    }

    private suspend fun writeIfIdentityUnchanged(
        requestGeneration: Long,
        artworkFingerprint: String? = null,
        write: suspend (CatalogCacheWriteLease) -> Unit,
    ) {
        if (requestGeneration == identityTransitions.generation.value) {
            write(CatalogCacheWriteLease(requestGeneration, artworkFingerprint))
        }
    }

    private suspend fun <K, T> inFlight(requests: MutableMap<K, Deferred<T>>, key: K): Deferred<T>? =
        detailRequestMutex.withLock { requests[key] }

    private suspend fun <K, T> coalescedDetailRequest(
        requests: MutableMap<K, Deferred<T>>,
        key: K,
        request: suspend () -> T,
    ): T {
        val deferred = detailRequestMutex.withLock {
            requests[key] ?: run {
                lateinit var created: Deferred<T>
                created = detailRequestScope.async(start = CoroutineStart.LAZY) {
                    try {
                        request()
                    } finally {
                        detailRequestMutex.withLock {
                            if (requests[key] === created) requests.remove(key)
                        }
                    }
                }
                requests[key] = created
                created.start()
                created
            }
        }
        return deferred.await()
    }
}
