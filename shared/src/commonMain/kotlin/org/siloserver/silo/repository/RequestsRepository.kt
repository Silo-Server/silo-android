package org.siloserver.silo.repository

import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.RequestOffer
import org.siloserver.silo.model.request.PendingRequestSettings
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestFollowEvent
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaPage
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestsDiscoverResponse
import org.siloserver.silo.model.request.RequestsFeatureStatus
import org.siloserver.silo.model.request.applyingFollow
import org.siloserver.silo.model.request.applyingFollowUpdate
import org.siloserver.silo.model.request.applyingRemoval
import org.siloserver.silo.model.request.applyingTitleState
import org.siloserver.silo.model.request.isOpenToFirstRequest
import org.siloserver.silo.model.request.isUnread
import org.siloserver.silo.model.request.RequestTitleEvent
import org.siloserver.silo.model.request.toRequestState
import org.siloserver.silo.model.request.UnreadRequestState
import org.siloserver.silo.model.request.without
import org.siloserver.silo.model.request.RequestDiscoverySection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.RequestsApi
import org.siloserver.silo.network.map
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One request mutation, broadcast so every mounted request surface can patch
 * its own items in place. [sequence] makes a repeat of the same record a new event.
 * [removed] means the server deleted [record]: it leaves every list. What the
 * title shows afterwards comes from [RequestsRepository.titleStates].
 */
data class RequestEvent(
    val record: MediaRequest,
    val sequence: Long,
    val removed: Boolean = false,
)

/** These results after [event]: a removed request leaves its title requestable again. */
fun List<RequestMediaResult>.applyingRequestEvent(event: RequestEvent): List<RequestMediaResult> =
    if (event.removed) applyingRemoval(event.record) else this

/**
 * Profile-scoped request state: the user's own list, the mutation broadcasts,
 * and [cache]. [reset] starts a new session; a read or mutation that began
 * before it answers without writing anything back, so the previous profile's
 * records never seed the next one's pages.
 *
 * Main-thread confined, like [RequestDetailCache].
 */
class RequestsRepository(
    private val api: RequestsApi,
    val cache: RequestDetailCache = RequestDetailCache(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** The profile requests are made as, from the session itself: not every app loads the full profile. */
    private val activeProfileId: suspend () -> String? = { null },
) {

    private val _mine = MutableStateFlow<List<MediaRequest>>(emptyList())
    val mine: StateFlow<List<MediaRequest>> = _mine.asStateFlow()

    private val _viewerProfileId = MutableStateFlow<String?>(null)
    /** The profile [mine] was last read as; null before that. */
    val viewerProfileId: StateFlow<String?> = _viewerProfileId.asStateFlow()

    private var eventSequence = 0L

    /** Orders title reads by when they start, and this client's changes among them. */
    private var titleClock = 0L

    /** A title's newest known state, and the [titleClock] of the read or change it comes from. */
    private class KnownTitle(val asOf: Long, val state: RequestState)
    /** Oldest first; see [know] for what leaves it. */
    private val titles = LinkedHashMap<RequestDetailCache.Key, KnownTitle>()

    /** When each title or list read still out began: it needs every title learned since. */
    private val readsOut = mutableListOf<Long>()

    private val _titleStates = MutableSharedFlow<RequestTitleEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Every newly known title state, so each card showing the title follows it. */
    val titleStates: SharedFlow<RequestTitleEvent> = _titleStates.asSharedFlow()

    /** Bumped by each of this client's own creates, cancels and removals as they land. */
    private var ownMutations = 0L

    /** Bumped by [reset]: anything still running from the previous session drops its result. */
    @kotlin.concurrent.Volatile
    private var generation = 0

    /** When [mine] last held a complete, unfiltered read; null until one lands in this session. */
    private var mineReadAt: TimeMark? = null

    /** Whether [mine] holds a complete read, so a request missing from it doesn't exist. */
    val isMineComplete: Boolean get() = mineReadAt != null

    private val _lastUpdate = MutableStateFlow<RequestEvent?>(null)
    /** The most recent create, cancel or removal of the signed-in user's own request. */
    val lastUpdate: StateFlow<RequestEvent?> = _lastUpdate.asStateFlow()

    private val _lastFollow = MutableStateFlow<RequestFollowEvent?>(null)
    /** The most recent follow or unfollow, so cards and pages showing the title agree. */
    val lastFollow: StateFlow<RequestFollowEvent?> = _lastFollow.asStateFlow()

    /** Each title's latest follow or unfollow this session, for reads that were out when it landed. */
    private val follows = mutableMapOf<RequestDetailCache.Key, RequestFollowEvent>()

    private val _capabilityRefusals = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /**
     * Emits when the server refuses a requests call because requests are off
     * for this profile ([RefusedAsRequestsOff]), so the capability can be read
     * again. Never emitted for [status], the probe itself.
     */
    val capabilityRefusals: SharedFlow<Unit> = _capabilityRefusals.asSharedFlow()

    /** The capability probe. Not watched for refusals: it is what answers them. */
    suspend fun status(): ApiResult<RequestsFeatureStatus> = api.status()

    suspend fun discover(): ApiResult<RequestsDiscoverResponse> =
        listed({ api.discover() }) { data, patch -> data.copy(sections = data.sections.map { it.copy(results = patch(it.results)) }) }

    suspend fun discoverRow(rowKey: String, page: Int = 1): ApiResult<RequestDiscoverySection> =
        listed({ api.discoverRow(rowKey, page) }) { data, patch -> data.copy(results = patch(data.results)) }

    suspend fun search(
        query: String,
        mediaType: String? = null,
        page: Int = 1,
    ): ApiResult<RequestMediaPage> =
        listed({ api.search(query, mediaType, page) }) { data, patch -> data.copy(results = patch(data.results)) }

    /**
     * Reads a title and tells every card its state. When the title's requests
     * changed and this read fails or is abandoned, cards drop the state from
     * before the change.
     */
    suspend fun detail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> {
        val key = RequestDetailCache.Key(mediaType, tmdbId)
        val session = generation
        var answered = false
        try {
            return read({ readTitle(key) }) {
                answered = true
                cache.store(it)
                announceTitle(key, it.request)
            }
        } finally {
            if (!answered && session == generation && titles[key]?.state?.isUnread == true) announceTitle(key, UnreadRequestState)
        }
    }

    /**
     * Reads a title again because something else, such as the user's own list,
     * shows that its requests changed since it was last read. After a write
     * from here [detail] is enough: the write itself marked the title unread.
     */
    suspend fun refreshTitle(title: RequestDetailCache.Key): ApiResult<RequestMediaDetail> {
        know(title, UnreadRequestState)
        return detail(title.mediaType, title.tmdbId)
    }

    /** The newest state known for a title, for a page whose own read failed. */
    fun titleState(key: RequestDetailCache.Key): RequestState? = titles[key]?.state

    suspend fun get(id: String): ApiResult<MediaRequest> = watched { api.get(id) }

    suspend fun refreshMine(
        status: String? = null,
        outcome: String? = null,
        limit: Int? = null,
        offset: Int? = null,
    ): ApiResult<Unit> {
        val mutationsBefore = ownMutations
        var viewer: String? = null
        val result = read({
            viewer = activeProfileId()
            watched { api.mine(status, outcome, limit, offset) }
        }) { response ->
            _viewerProfileId.value = viewer
            // A create or cancel that landed while this read was out isn't in
            // it: keep the patched list, and let the next caller read again.
            if (ownMutations != mutationsBefore) {
                mineReadAt = null
                return@read
            }
            _mine.value = response.requests
            if (status == null && outcome == null) {
                cache.storeOwnRecords(response.requests)
                mineReadAt = timeSource.markNow()
            } else {
                mineReadAt = null
            }
        }
        return when (result) {
            is ApiResult.Success -> ApiResult.Success(Unit)
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * [mine] as of no more than [maxAge] ago, reading only when it's older.
     * This client's own creates and cancels patch [mine] as they land, so a
     * recent read stays current for them; anything that must see another
     * device's change reads with a zero [maxAge].
     */
    suspend fun ensureMine(maxAge: Duration = MineFreshness): ApiResult<Unit> {
        val readAt = mineReadAt
        if (readAt != null && readAt.elapsedNow() < maxAge) return ApiResult.Success(Unit)
        return refreshMine()
    }

    suspend fun options(mediaType: String, tmdbId: Int, seasons: List<Int> = emptyList()): ApiResult<RequestOffer> =
        read({ watched { api.options(mediaType, tmdbId, seasons) } })

    // Every create, edit, cancel and removal below runs through [write]. The
    // caller reads the title afterwards with [detail], which tells the cards.

    suspend fun create(request: CreateMediaRequest): ApiResult<MediaRequest> =
        write(RequestDetailCache.Key(request.mediaType, request.tmdbId), { api.create(request) }) {
            publish(it, mayBeFirst = request.seasons == null)
        }

    suspend fun pendingOptions(id: String): ApiResult<RequestOffer> =
        read({ watched { api.pendingOptions(id) } })

    suspend fun updateOptions(title: RequestDetailCache.Key, id: String, settings: PendingRequestSettings): ApiResult<MediaRequest> =
        write(title, { api.updateOptions(id, settings) }, ::publish)

    suspend fun selectionFollow(id: String, follow: Boolean): ApiResult<Unit> =
        read({ watched { api.selectionFollow(id, follow) } })

    suspend fun cancelSelection(title: RequestDetailCache.Key, id: String): ApiResult<MediaRequest> =
        write(title, { api.cancelSelection(id) }, ::publish)

    suspend fun cancel(title: RequestDetailCache.Key, id: String): ApiResult<MediaRequest> =
        write(title, { api.cancel(id) }, ::publish)

    /**
     * Deletes one of the user's failed requests that delivered nothing
     * ([MediaRequest.isRemovableFailure]). A 404 means it is already gone
     * (removed on another device since the list loaded), so it leaves the lists too.
     */
    suspend fun removeFailed(record: MediaRequest): ApiResult<Unit> {
        val session = generation
        val result = write(record.cacheKey(), { api.removeFailed(record.id) }) { publishRemoval(record) }
        if (session == generation && result is ApiResult.Error && result.code == 404) publishRemoval(record)
        return result
    }

    /** Get notified when a title someone else requested becomes available. */
    suspend fun follow(mediaType: String, tmdbId: Int, catalogSeasonId: String? = null): ApiResult<RequestState> =
        mutate({ watched { api.follow(mediaType, tmdbId, catalogSeasonId) } }) {
            publishFollow(mediaType, tmdbId, following = true, state = it)
        }

    suspend fun unfollow(mediaType: String, tmdbId: Int, catalogSeasonId: String? = null): ApiResult<Unit> =
        mutate({ watched { api.unfollow(mediaType, tmdbId, catalogSeasonId) } }) {
            publishFollow(mediaType, tmdbId, following = false, state = null)
        }

    /** Warms the first rows' details so opening them lands on a finished page. */
    fun prefetch(records: List<MediaRequest>) {
        cache.prefetch(records) { key -> detail(key.mediaType, key.tmdbId) }
    }

    fun reset() {
        generation++
        mineReadAt = null
        _mine.value = emptyList()
        _lastUpdate.value = null
        _lastFollow.value = null
        follows.clear()
        titles.clear()
        _viewerProfileId.value = null
        cache.clear()
    }

    /**
     * A read for the current session. When a [reset] lands while it runs, the
     * answer belongs to the previous profile or server: nothing is stored and
     * the caller gets a failure instead of the stale data.
     */
    private suspend fun <T> read(call: suspend () -> ApiResult<T>, store: (T) -> Unit = {}): ApiResult<T> {
        val session = generation
        val result = call()
        if (session != generation) return SessionChanged
        if (result is ApiResult.Success) store(result.data)
        return result
    }

    /**
     * A mutation for the current session. The server acted either way, so the
     * caller gets the real result, but one that finishes after a [reset] isn't
     * broadcast into the next session.
     */
    private suspend fun <T> mutate(call: suspend () -> ApiResult<T>, publish: (T) -> Unit): ApiResult<T> {
        val session = generation
        val result = call()
        if (session == generation && result is ApiResult.Success) publish(result.data)
        return result
    }

    /**
     * A change to [title]'s requests, for the current session. From here on no
     * read that began earlier speaks for the title: it is unread once the
     * change landed or may have. Leaving before the answer counts as that too,
     * and nobody is left to read the title, so its cards drop their state now.
     */
    private suspend fun <T> write(
        title: RequestDetailCache.Key,
        call: suspend () -> ApiResult<T>,
        publish: (T) -> Unit,
    ): ApiResult<T> {
        val session = generation
        val result = try {
            mutate({ watched { call() } }, publish)
        } catch (e: CancellationException) {
            if (session == generation) {
                know(title, UnreadRequestState)
                announceTitle(title, UnreadRequestState)
            }
            throw e
        }
        if (session == generation && RequestMutationFailure.isUncertain(result)) know(title, UnreadRequestState)
        return result
    }

    private fun publish(request: MediaRequest) = publish(request, mayBeFirst = false)

    /**
     * The answer speaks for the title only when it is the title's first
     * request ([mayBeFirst]: a create for the whole title).
     */
    private fun publish(request: MediaRequest, mayBeFirst: Boolean) {
        ownMutations++
        val key = request.cacheKey()
        val known = titles[key]?.state ?: cache.requestState(key)
        val isFirst = mayBeFirst && request.isActive && known?.isOpenToFirstRequest == true &&
            cache.ownRecords(key).none { it.isActive && it.id != request.id }
        upsertMine(request)
        cache.storeOwnRecord(request)
        know(key, if (isFirst) request.toRequestState() else UnreadRequestState)
        if (isFirst) announceTitle(key, request.toRequestState())
        _lastUpdate.value = RequestEvent(request, ++eventSequence)
    }

    /**
     * Remembers a title's [state], as of now unless it comes from a read that
     * began at [asOf]. Past [TitleLimit] the oldest go, except those marked
     * unread and those a read still out has to be patched with.
     */
    private fun know(key: RequestDetailCache.Key, state: RequestState, asOf: Long = ++titleClock) {
        titles.remove(key)
        titles[key] = KnownTitle(asOf, state)
        if (titles.size <= TitleLimit) return
        val oldestRead = readsOut.minOrNull() ?: titleClock
        val expendable = titles.entries.filter { it.key != key && !it.value.state.isUnread && it.value.asOf <= oldestRead }.map { it.key }
        expendable.take(titles.size - TitleLimit).forEach { titles.remove(it) }
    }

    private fun announceTitle(key: RequestDetailCache.Key, state: RequestState) {
        cache.patchRequestState(key) { state }
        _titleStates.tryEmit(RequestTitleEvent(key.mediaType, key.tmdbId, state))
    }

    private fun publishRemoval(record: MediaRequest) {
        ownMutations++
        _mine.update { list -> list.filterNot { it.id == record.id } }
        cache.removeOwnRecord(record)
        val key = record.cacheKey()
        titles[key]?.let { know(key, it.state.without(record)) }
        _lastUpdate.value = RequestEvent(record, ++eventSequence, removed = true)
    }

    private fun publishFollow(mediaType: String, tmdbId: Int, following: Boolean, state: RequestState?) {
        val key = RequestDetailCache.Key(mediaType, tmdbId)
        val event = RequestFollowEvent(mediaType, tmdbId, following, state, ++eventSequence)
        follows[key] = event
        titles[key]?.let { titles[key] = KnownTitle(it.asOf, it.state.applyingFollow(event)) }
        cache.patchRequestState(key) { it.applyingFollow(event) }
        _lastFollow.value = event
    }

    /**
     * The title's detail with the follows and unfollows that landed while the
     * read was out: one sent before a follow can answer after it, and must not
     * bring back the state the follow replaced.
     */
    private suspend fun fetchDetail(mediaType: String, tmdbId: Int): ApiResult<RequestMediaDetail> {
        val since = eventSequence
        return watched { api.detail(mediaType, tmdbId) }.map { it.withFollowsAfter(since) }
    }

    /**
     * The title's detail, unless a read that started later or a change has
     * spoken since: then its state is the newer one.
     */
    private suspend fun readTitle(key: RequestDetailCache.Key): ApiResult<RequestMediaDetail> {
        val session = generation
        val asOf = ++titleClock
        val result = whileOut(asOf) { fetchDetail(key.mediaType, key.tmdbId) }
        if (session != generation || result !is ApiResult.Success) return result
        val fresh = result.data.copy(recommendations = result.data.recommendations.withTitlesAfter(asOf))
        val newer = titles[key]?.takeIf { it.asOf > asOf }
        if (newer != null) {
            val kept = cache.detail(key).takeUnless { newer.state.isUnread } ?: fresh
            return ApiResult.Success(kept.copy(request = newer.state))
        }
        know(key, fresh.request, asOf)
        return ApiResult.Success(fresh)
    }

    /** A list of titles, with the states that became known while it was being read. */
    private suspend fun <T> listed(
        call: suspend () -> ApiResult<T>,
        patch: (T, (List<RequestMediaResult>) -> List<RequestMediaResult>) -> T,
    ): ApiResult<T> {
        val session = generation
        val asOf = titleClock
        val result = whileOut(asOf) { watched { call() } }
        return if (session == generation) result.map { data -> patch(data) { it.withTitlesAfter(asOf) } } else result
    }

    /** Runs a read that began at [asOf], keeping what [know] learns meanwhile. */
    private inline fun <T> whileOut(asOf: Long, read: () -> T): T {
        readsOut.add(asOf)
        try {
            return read()
        } finally {
            readsOut.remove(asOf)
        }
    }

    private fun List<RequestMediaResult>.withTitlesAfter(asOf: Long): List<RequestMediaResult> =
        titles.entries.filter { it.value.asOf > asOf }
            .fold(this) { list, (key, title) -> list.applyingTitleState(RequestTitleEvent(key.mediaType, key.tmdbId, title.state)) }

    /**
     * Runs one requests call and reports, through [capabilityRefusals], a
     * server refusal that means requests are off for this profile. The caller
     * still gets the result unchanged. A refusal that answers after a [reset]
     * belongs to the previous session and isn't reported.
     */
    private inline fun <T> watched(call: () -> ApiResult<T>): ApiResult<T> {
        val session = generation
        val result = call()
        if (session == generation && isRefusedAsRequestsOff(result)) _capabilityRefusals.tryEmit(Unit)
        return result
    }

    private fun RequestMediaDetail.withFollowsAfter(since: Long): RequestMediaDetail =
        follows.values.filter { it.sequence > since }.fold(this) { detail, event ->
            val own = event.mediaType == detail.mediaType && event.tmdbId == detail.tmdbId
            detail.copy(
                request = if (own) detail.request.applyingFollow(event) else detail.request,
                recommendations = detail.recommendations.applyingFollowUpdate(event),
            )
        }

    private fun upsertMine(request: MediaRequest) {
        _mine.update { list ->
            val replaced = list.map { if (it.id == request.id) request else it }
            if (replaced.any { it.id == request.id }) replaced else replaced + request
        }
    }

    companion object {
        /** How long a complete read of [mine] answers for a page that only needs one title's record. */
        val MineFreshness: Duration = 30.seconds

        /** Titles remembered at once, so a long browsing session can't grow without limit. */
        private const val TitleLimit = 200

        private val SessionChanged = ApiResult.Error(0, "identity_changed", "The acting account or profile changed.")

        /**
         * Problem codes the server answers a requests call with when requests
         * are off for this profile: turned off or not set up on the server, or
         * the account blocked from requesting. Matches the Apple clients.
         */
        internal val RefusedAsRequestsOff = setOf(
            "capability_disabled",
            "capability_not_configured",
            "capability_unsupported",
            "permission_denied",
        )

        /**
         * A server answer only (status 0 is a client-side stand-in, such as the
         * API's default for a call this build can't make, or a session change).
         */
        internal fun isRefusedAsRequestsOff(result: ApiResult<*>): Boolean =
            result is ApiResult.Error && result.code != 0 && result.error in RefusedAsRequestsOff
    }
}
