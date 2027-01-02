package org.siloserver.silo.repository

import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.section.HomeSectionItemsResponse
import org.siloserver.silo.model.section.LibraryCollection
import org.siloserver.silo.model.section.LibraryCollectionsResponse
import org.siloserver.silo.model.section.SectionsResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.network.apiv2.identityChanged
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.map
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.repository.port.NoOpCatalogCachePort
import org.siloserver.silo.repository.port.canServeCache
import org.siloserver.silo.util.wallClockMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SectionRepository(
    private val sectionApi: SectionApi,
    /** Offline read cache for a library's Recommended sections (Track B). No-op by default. */
    private val catalogCache: CatalogCachePort = NoOpCatalogCachePort,
    private val artwork: ArtworkSizing = ArtworkSizing.None,
) {
    suspend fun captureHomeAuthority() = sectionApi.captureHomeAuthority()
    suspend fun isHomeAuthorityCurrent(owner: org.siloserver.silo.network.AuthScopeSnapshot) = sectionApi.isHomeAuthorityCurrent(owner)

    private val homeReadLock = Mutex()
    private var homeRead: HomeRead? = null

    private class HomeRead(val owner: org.siloserver.silo.network.AuthScopeSnapshot) {
        val startedAtMs = wallClockMillis()
        val result = CompletableDeferred<ApiResult<SectionsResponse>>()
    }

    suspend fun getHomeSections(owner: org.siloserver.silo.network.AuthScopeSnapshot): ApiResult<SectionsResponse> {
        val read = HomeRead(owner)
        homeReadLock.withLock { homeRead = read }
        try {
            return sectionApi.getHomeSections(owner, artwork.request(ArtworkSurface.HOME)).also { read.result.complete(it) }
        } catch (e: Throwable) {
            read.result.completeExceptionally(e)
            throw e
        } finally {
            withContext(NonCancellable) { homeReadLock.withLock { if (homeRead === read) homeRead = null } }
        }
    }

    /**
     * Home's first load: joins a read for the same [owner] that is already
     * running instead of starting another. At launch the startup warmup starts
     * one, and with 100-item rows each read downloads and decodes over 1 MB.
     * Refreshes use [getHomeSections], which never joins: they must see changes
     * made after an earlier read started. [onJoined] hears when the joined read
     * started, if its answer is the one returned.
     */
    suspend fun getHomeSectionsJoiningRead(
        owner: org.siloserver.silo.network.AuthScopeSnapshot,
        onJoined: (startedAtMs: Long) -> Unit = {},
    ): ApiResult<SectionsResponse> {
        val running = homeReadLock.withLock { homeRead?.takeIf { it.owner == owner } }
        if (running != null) {
            try {
                return running.result.await().also { onJoined(running.startedAtMs) }
            } catch (e: CancellationException) {
                // The read we joined was cancelled with its caller; read for ourselves.
                currentCoroutineContext().ensureActive()
            }
        }
        return getHomeSections(owner)
    }

    /** Home's rows with artwork sized for the Watch Party picker. Home never joins this read. */
    suspend fun getWatchPartyHomeSections(owner: org.siloserver.silo.network.AuthScopeSnapshot): ApiResult<SectionsResponse> =
        sectionApi.getHomeSections(owner, artwork.request(ArtworkSurface.WATCH_PARTY_HOME))

    /** Home's rows without their cards; see [org.siloserver.silo.network.apiv2.HomeSectionsV2Api.layout]. */
    suspend fun getHomeLayout(owner: org.siloserver.silo.network.AuthScopeSnapshot) = sectionApi.getHomeLayout(owner)

    suspend fun getHomeSectionItems(id: String, owner: org.siloserver.silo.network.AuthScopeSnapshot) =
        sectionApi.getHomeSectionItems(id, owner, artwork.request(ArtworkSurface.HOME))

    private val _dismissalFailures = MutableSharedFlow<ApiResult<Unit>>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Failed removals from Continue Watching or Next Up, for the app to report; the card stays where it is. */
    val dismissalFailures: SharedFlow<ApiResult<Unit>> = _dismissalFailures.asSharedFlow()

    suspend fun dismissHomeItem(surface: String, itemId: String, anchor: String, owner: org.siloserver.silo.network.AuthScopeSnapshot): ApiResult<Unit> {
        val result = sectionApi.dismissHomeItem(surface, itemId, anchor, owner)
        if (result !is ApiResult.Success && isHomeAuthorityCurrent(owner)) _dismissalFailures.tryEmit(result)
        return result
    }

    /** Scoped consumers never share the legacy Home request or its cache. */
    suspend fun loadScopedHomeSections(owner: org.siloserver.silo.network.AuthScopeSnapshot,
        stillCurrent: () -> Boolean, publish: (List<org.siloserver.silo.model.section.ResolvedSection>) -> Unit) {
        if (!currentCoroutineContext().isActive || !stillCurrent()) return
        // getHomeSections guards the owner before and after the exchange.
        val result = sectionApi.getHomeSections(owner, artwork.request(ArtworkSurface.HOME))
        if (!currentCoroutineContext().isActive || !stillCurrent()) return
        if (result is ApiResult.Success) publish(result.data.sections)
    }

    private val libraryCacheLock = Mutex()
    private val _libraryLayoutRevisions = MutableStateFlow<Map<Int, Long>>(emptyMap())
    val libraryLayoutRevisions = _libraryLayoutRevisions.asStateFlow()

    internal suspend fun libraryLayoutChanged(libraryId: Int, owner: AuthScopeSnapshot) {
        libraryCacheLock.withLock {
            try {
                catalogCache.invalidateLibrarySectionsV2(libraryId, owner)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The server already saved the layout. Refresh live readers even if Room is unavailable.
            }
            val revisions = _libraryLayoutRevisions.value
            _libraryLayoutRevisions.value = revisions + (libraryId to ((revisions[libraryId] ?: 0L) + 1))
        }
    }

    internal suspend fun libraryPreviews(libraryId: Int, owner: AuthScopeSnapshot) =
        catalogCache.getCachedLibrarySectionsV2(libraryId, owner)
            ?: getLibrarySections(libraryId, owner).getOrNull()?.sections

    /** Fetches a library's resolved sections (offline: last cached sections). */
    suspend fun getLibrarySections(
        libraryId: Int,
        owner: org.siloserver.silo.network.AuthScopeSnapshot,
        onCached: () -> Unit = {},
    ): ApiResult<SectionsResponse> {
        val revision = libraryLayoutRevisions.value[libraryId]
        val sized = artwork.sizedRead(ArtworkSurface.HOME)
        val artworkFingerprint = artwork.cacheFingerprint(ArtworkSurface.HOME)
        val result = sectionApi.getLibrarySections(libraryId, owner, sized.widths)
        if (result is ApiResult.Success) {
            // A request that started before a save must not refill the invalidated cache.
            if (sized.cacheable) libraryCacheLock.withLock {
                if (revision == libraryLayoutRevisions.value[libraryId]) {
                    catalogCache.cacheLibrarySectionsV2(libraryId, result.data.sections, owner, artworkFingerprint)
                }
            }
            if (!isLibrarySectionAuthorityCurrent(owner)) return identityChanged()
            return result
        }
        if (result.canServeCache()) {
            val cached = catalogCache.getCachedLibrarySectionsV2(libraryId, owner)
            if (!isLibrarySectionAuthorityCurrent(owner)) return identityChanged()
            if (cached != null) {
                onCached()
                return ApiResult.Success(SectionsResponse(cached))
            }
        }
        return result
    }

    suspend fun captureLibrarySectionAuthority() = sectionApi.captureLibrarySectionAuthority()
    suspend fun isLibrarySectionAuthorityCurrent(owner: org.siloserver.silo.network.AuthScopeSnapshot) = sectionApi.isLibrarySectionAuthorityCurrent(owner)

    /** Fetches items within a specific library section. */
    suspend fun getLibrarySectionItems(
        libraryId: Int,
        sectionId: String,
        owner: org.siloserver.silo.network.AuthScopeSnapshot,
    ): ApiResult<HomeSectionItemsResponse> =
        sectionApi.getLibrarySectionItems(libraryId, sectionId, owner, artwork.request(ArtworkSurface.HOME))

    suspend fun getLibrarySectionCatalogItems(libraryId: Int, sectionId: String,
        owner: org.siloserver.silo.network.AuthScopeSnapshot, continuation: CatalogContinuationV2?) =
        // Refills a section's shelf, so its artwork is sized like the section rows.
        sectionApi.getLibrarySectionCatalogItems(libraryId, sectionId, owner, continuation,
            if (continuation == null) artwork.request(ArtworkSurface.HOME) else null)

    /**
     * One page of a row's full list: the Home row when [libraryId] is null,
     * else that library's row. Artwork is sized like the browse grid it fills.
     */
    suspend fun getSectionCatalogItems(libraryId: Int?, sectionId: String,
        owner: org.siloserver.silo.network.AuthScopeSnapshot, continuation: CatalogContinuationV2?): ApiResult<CatalogResponse> =
        sectionApi.getSectionCatalogItems(libraryId, sectionId, owner, continuation,
            widths = if (continuation == null) artwork.request(ArtworkSurface.BROWSE) else null)

    /** Lists collections within a library as a flat list. Callers that need
     *  the grouped layout should use [getLibraryCollectionsGrouped]. */
    suspend fun getLibraryCollections(libraryId: Int): ApiResult<List<LibraryCollection>> =
        sectionApi.getLibraryCollections(libraryId).map { it.collections }

    /** Lists collections within a library, preserving group structure. */
    suspend fun getLibraryCollectionsGrouped(libraryId: Int): ApiResult<LibraryCollectionsResponse> =
        sectionApi.getLibraryCollections(libraryId)

    /** Fetches items within a library collection. */
    /** Pages a library collection's items via the catalog resolver. */
    suspend fun getLibraryCollectionItems(
        collectionId: String,
        continuation: CatalogContinuationV2? = null,
        limit: Int = 60,
        sort: String? = null,
        order: String? = null,
        queryGroups: List<CatalogQueryGroup> = emptyList(),
        match: String? = null,
        mediaType: String? = null,
        libraryId: Int? = null,
        source: String = "library_collection",
    ): ApiResult<CatalogResponse> =
        sectionApi.getLibraryCollectionItems(
            collectionId = collectionId,
            continuation = continuation,
            limit = limit,
            sort = sort,
            order = order,
            queryGroups = queryGroups,
            match = match,
            mediaType = mediaType,
            libraryId = libraryId,
            source = source,
            widths = if (continuation == null) artwork.request(ArtworkSurface.BROWSE) else null,
        )
}
