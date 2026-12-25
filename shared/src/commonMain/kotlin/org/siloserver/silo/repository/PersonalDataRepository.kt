package org.siloserver.silo.repository

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.audiobook.newestAgainst
import org.siloserver.silo.audiobook.newestAgainstStored
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.personal.SyncProgressItem
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.apiv2.HistoryContinuationV2
import org.siloserver.silo.network.apiv2.HistoryPageV2
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.identityChanged
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.repository.port.CatalogCacheWriteLease
import org.siloserver.silo.repository.port.NoOpCatalogCachePort
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.PersonalWriteIntent
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.canServeCache

/** A Mark as Watched ([watched]) or Mark as Unwatched that the server didn't take. */
data class WatchedChangeFailure(val watched: Boolean, val result: ApiResult<Unit>)

open class PersonalDataRepository(
    private val personalDataApi: PersonalDataApi,
    /**
     * Local-first side-channel (Track B). Defaults to the no-op port so
     * commonMain/tests stay network-only; the Android platform module binds a
     * Room-backed [UserItemStatePort] that records an optimistic projection +
     * outbox op around each content-level mutation below.
     */
    private val userItemStatePort: UserItemStatePort = NoOpUserItemStatePort,
    /** Offline read cache for the library list (Track B). No-op by default. */
    private val catalogCache: CatalogCachePort = NoOpCatalogCachePort,
    private val identityTransitions: IdentityTransitionBarrier = DefaultIdentityTransitionBarrier(),
    membershipPort: org.siloserver.silo.repository.port.MembershipPort? = null,
    /** The profile's hidden libraries, left out of every library list below. Null lists all. */
    private val hiddenLibraries: HiddenLibrariesStore? = null,
) {
    val memberships = MembershipActions(membershipPort, identityTransitions)

    // -- Libraries --

    /**
     * Changes when the profile hides or shows a library on another device
     * (picked up on foreground and reconnect). Screens holding a library list
     * re-load it then.
     */
    val hiddenLibrariesRevision: StateFlow<Int> = hiddenLibraries?.revision ?: MutableStateFlow(0)

    /**
     * Lists the libraries visible to the current user, minus the ones the
     * profile hid (offline: last cached list).
     */
    suspend fun listUserLibraries(): ApiResult<List<UserLibrary>> {
        val requestIdentityGeneration = identityTransitions.generation.value
        val result = fetchUserLibraries(requestIdentityGeneration) { personalDataApi.listUserLibraries() }
        if (result is ApiResult.Success) return publishLibraries(result.data, requestIdentityGeneration)
        if (result.canServeCache()) {
            catalogCache.getCachedLibraries()?.let { return ApiResult.Success(withoutHidden(it)) }
        }
        return result
    }

    /**
     * The library list the screens last loaded, minus the ones the profile
     * hid, or [listUserLibraries] when nothing is cached yet. For a check that
     * runs on every page, such as whether a movie page asks for its box set,
     * where the list from the last library load or foreground re-check is
     * recent enough and a request per page is not worth it.
     */
    suspend fun knownUserLibraries(): ApiResult<List<UserLibrary>> {
        val requestIdentityGeneration = identityTransitions.generation.value
        hiddenLibraries?.ensureLoaded()
        val cached = catalogCache.getCachedLibraries() ?: return listUserLibraries()
        // A switch while the cache was read answers for the old profile.
        if (requestIdentityGeneration != identityTransitions.generation.value) return identityChanged()
        return ApiResult.Success(withoutHidden(cached))
    }

    /**
     * Re-checks the library list after the app returns to the foreground and
     * says whether the set of visible libraries differs from the cached list,
     * which is the one the screens last loaded. Goes through
     * [recheckUserLibraries], so a short response is confirmed before it is
     * trusted and the cache keeps only the visible libraries. False when there
     * is no cached list, the request fails, or the identity changed while it ran.
     */
    suspend fun libraryListChangedSinceCached(): Boolean {
        val cachedIds = catalogCache.getCachedLibraries()?.mapTo(HashSet()) { it.id } ?: return false
        val result = recheckUserLibraries(cachedIds)
        return result is ApiResult.Success && result.data.mapTo(HashSet()) { it.id } != cachedIds
    }

    /**
     * Background re-check of a library list already on screen ([knownIds]).
     * A list missing any known library is read again before it is trusted,
     * and only the accepted list is cached, so one transient short response
     * can't replace the full list on screen or in the offline cache. A failed
     * read returns the failure rather than the cache — even with nothing on
     * screen, where the cache may hold a list whose access was since denied —
     * so the caller keeps what it shows.
     */
    suspend fun recheckUserLibraries(knownIds: Set<Int>): ApiResult<List<UserLibrary>> {
        val requestIdentityGeneration = identityTransitions.generation.value
        // Known ids are checked against the full list: a library the profile
        // just hid is a deliberate removal, not a short response.
        val result = fetchUserLibraries(requestIdentityGeneration) {
            val first = personalDataApi.listUserLibraries()
            if (first is ApiResult.Success && !first.data.map { it.id }.containsAll(knownIds)) {
                personalDataApi.listUserLibraries()
            } else {
                first
            }
        }
        if (result is ApiResult.Success) return publishLibraries(result.data, requestIdentityGeneration)
        return result
    }

    /**
     * Runs [fetch] while the profile's hidden libraries load beside it, the
     * first time only. A switch while either is in flight answers
     * `identity_changed`, so the old profile's list never comes back.
     */
    private suspend fun fetchUserLibraries(
        requestIdentityGeneration: Long,
        fetch: suspend () -> ApiResult<List<UserLibrary>>,
    ): ApiResult<List<UserLibrary>> = coroutineScope {
        val hiddenRead = launch { hiddenLibraries?.ensureLoaded() }
        val result = fetch()
        hiddenRead.join()
        if (requestIdentityGeneration != identityTransitions.generation.value) identityChanged() else result
    }

    /** Drops hidden libraries and caches what is shown, unless the profile changed meanwhile. */
    private suspend fun publishLibraries(
        libraries: List<UserLibrary>,
        requestIdentityGeneration: Long,
    ): ApiResult<List<UserLibrary>> {
        val visible = withoutHidden(libraries)
        writeIfIdentityUnchanged(requestIdentityGeneration) { cacheWriteLease ->
            catalogCache.cacheLibraries(visible, cacheWriteLease)
        }
        if (requestIdentityGeneration != identityTransitions.generation.value) return identityChanged()
        return ApiResult.Success(visible)
    }

    /** [libraries] minus the ones the profile hid, for a list a screen already holds. */
    fun withoutHidden(libraries: List<UserLibrary>): List<UserLibrary> =
        libraries.withoutHidden(hiddenLibraries?.current().orEmpty())

    // -- Favorites --

    suspend fun isFavorite(itemId: String): ApiResult<Boolean> =
        memberships.read(itemId, org.siloserver.silo.repository.port.MembershipPort.Kind.FAVORITE)

    suspend fun isInWatchlist(itemId: String): ApiResult<Boolean> =
        memberships.read(itemId, org.siloserver.silo.repository.port.MembershipPort.Kind.WATCHLIST)

    /**
     * Reads a Not interested mark again when this session already changed it,
     * so its retained baseline follows a change made elsewhere instead of
     * outranking the page's fresh `user_state`. A title the session never
     * changed has no baseline to correct and costs no request.
     */
    suspend fun refreshNotInterested(itemId: String) {
        val kind = org.siloserver.silo.repository.port.MembershipPort.Kind.NOT_INTERESTED
        if (memberships.actions.value[MembershipActions.Key(itemId, kind)]?.baseline == null) return
        memberships.read(itemId, kind)
    }

    // -- History --

    /** Lists the user's watch history with pagination. */
    suspend fun listHistory(continuation: HistoryContinuationV2? = null, limit: Int = 40): ApiResult<HistoryPageV2> =
        personalDataApi.listHistory(continuation, limit)

    // -- Progress --

    /**
     * The user data of the audiobook [contentId] with its newest place: this
     * device's last one, or the server's. [detail] is what its live detail just
     * gave. The player and the detail pages both ask here, so Resume and where
     * it starts agree.
     *
     * [live] false: [detail] is a stored answer, so ask nothing more.
     */
    suspend fun audiobookUserData(
        contentId: String,
        detail: LeafItemUserData?,
        live: Boolean = true,
    ): LeafItemUserData? {
        val local = userItemStatePort.localPositionForContent(contentId) ?: return detail
        if (!live) return local.newestAgainstStored(detail)
        val newest = local.newestAgainst(detail) {
            (personalDataApi.progressSince(contentId, local.sampledAtMs) as? ApiResult.Success)?.data
        }
        if (newest.detailHasIt && local.acknowledged && !local.seenOnServer) {
            userItemStatePort.markSeenOnServer(contentId, local)
        }
        return newest.userData
    }

    /** Legacy sessionless convenience path: admitted playback uses sequenced v2 progress. */
    open suspend fun syncProgress(items: List<SyncProgressItem>): ApiResult<Unit> =
        ApiResult.Error(0, "playback_unavailable", "Progress needs an admitted v2 playback session. Start playback again.")

    // -- Ratings --

    /** Sets the profile's rating of an item, 1 to 10 (stars times two). */
    suspend fun setRating(itemId: String, rating: Int): ApiResult<Unit> =
        writePersonal(org.siloserver.silo.repository.port.PersonalWrite.Rating(itemId, rating))

    suspend fun deleteRating(itemId: String): ApiResult<Unit> =
        writePersonal(org.siloserver.silo.repository.port.PersonalWrite.Rating(itemId, null))

    open suspend fun setWatched(itemId: String, watched: Boolean): ApiResult<Unit> =
        writePersonal(org.siloserver.silo.repository.port.PersonalWrite.Watched(itemId, watched))

    private val _watchedFailures = MutableSharedFlow<WatchedChangeFailure>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The viewer's own watched changes that failed, from any screen; the app
     * says so once. The screen that made the change puts its state back. A
     * change a newer one replaced isn't reported, as that one now decides.
     */
    val watchedFailures: SharedFlow<WatchedChangeFailure> = _watchedFailures.asSharedFlow()

    private val personalDispatchMutex = Mutex()
    private val consumedPersonalIntents = mutableSetOf<Long>()

    /** One value, because watched actions begin on the UI thread and ratings in their store's own scope. */
    private data class PersonalIntents(
        val sequence: Long = 0,
        val latest: Map<Pair<String, String>, PersonalWriteIntent> = emptyMap(),
    )
    private val personalIntents = MutableStateFlow(PersonalIntents())

    private fun personalIntentKey(command: org.siloserver.silo.repository.port.PersonalWrite) = command.itemId to command.kind

    /** [bookLibraryId] as in [org.siloserver.silo.repository.port.PersonalWrite.Watched]. */
    fun beginWatched(itemId: String, watched: Boolean, bookLibraryId: Int? = null) =
        beginPersonal(org.siloserver.silo.repository.port.PersonalWrite.Watched(itemId, watched, bookLibraryId))

    /** [identityGeneration] is the one the viewer rated under; the write is refused once it is no longer active. */
    fun beginRating(itemId: String, rating: Int?, identityGeneration: Long) =
        beginPersonal(org.siloserver.silo.repository.port.PersonalWrite.Rating(itemId, rating), identityGeneration)
    private fun beginPersonal(
        command: org.siloserver.silo.repository.port.PersonalWrite,
        identityGeneration: Long = identityTransitions.generation.value,
    ): PersonalWriteIntent {
        val key = personalIntentKey(command)
        return personalIntents.updateAndGet { intents ->
            val sequence = intents.sequence + 1
            PersonalIntents(sequence, intents.latest + (key to PersonalWriteIntent(command, identityGeneration, sequence)))
        }.latest.getValue(key)
    }

    fun isCurrent(intent: PersonalWriteIntent) =
        intent.identityGeneration == identityTransitions.generation.value && personalIntents.value.latest[personalIntentKey(intent.command)] == intent

    private suspend fun writePersonal(command: org.siloserver.silo.repository.port.PersonalWrite): ApiResult<Unit> =
        performPersonalWrite(beginPersonal(command))

    suspend fun performPersonalWrite(intent: org.siloserver.silo.repository.port.PersonalWriteIntent): ApiResult<Unit> {
        if (intent.identityGeneration != identityTransitions.generation.value)
            return identityChanged()
        val admitted = personalDispatchMutex.withLock { consumedPersonalIntents.add(intent.sequence) }
        if (!admitted) return ApiResult.Error(0, "personal_write_consumed", "This action was already submitted. Its outcome will not be replayed.")
        val result = dispatchPersonalWrite(intent)
        val command = intent.command
        if (result !is ApiResult.Success && command is org.siloserver.silo.repository.port.PersonalWrite.Watched && isCurrent(intent)) {
            _watchedFailures.tryEmit(WatchedChangeFailure(command.watched, result))
        }
        return result
    }

    private suspend fun dispatchPersonalWrite(intent: org.siloserver.silo.repository.port.PersonalWriteIntent): ApiResult<Unit> {
        val command = intent.command
        if (!command.valid()) return ApiResult.Error(422, "validation_failed", "Invalid personal-data command.")
        val handle = userItemStatePort.beginPersonalWrite(command)
            ?: return ApiResult.Error(0, "personal_write_pending", "This item needs an active saved account with no unresolved personal-data writes.")
        if (intent.identityGeneration != identityTransitions.generation.value)
            return identityChanged()
        val result = personalDataApi.writePersonal(handle)
        if (intent.identityGeneration != identityTransitions.generation.value)
            return identityChanged()
        if (result is ApiResult.Success) userItemStatePort.completePersonalWrite(handle)
        else userItemStatePort.abandonPersonalWrite(handle)
        return result
    }

    private suspend fun writeIfIdentityUnchanged(
        requestGeneration: Long,
        write: suspend (CatalogCacheWriteLease) -> Unit,
    ) {
        if (requestGeneration == identityTransitions.generation.value) {
            write(CatalogCacheWriteLease(requestGeneration))
        }
    }
}
