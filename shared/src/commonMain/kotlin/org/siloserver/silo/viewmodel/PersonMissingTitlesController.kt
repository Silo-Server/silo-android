package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.catalog.showsPersonMissingTitles
import org.siloserver.silo.model.feature.RequestsAccess
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.PersonMissingTitle
import org.siloserver.silo.model.request.PersonMissingTitlesCapability
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.RequestReason
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestUserState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestEvent
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.repository.applyingRequestEvent

/** Which filmography a person page shows. */
enum class PersonFilmographyView { InLibrary, Missing }

data class PersonMissingTitlesState(
    /** The server's answer for the read; the toggle also needs the person's TMDB ID ([showsToggle]). */
    val capability: PersonMissingTitlesCapability? = null,
    val view: PersonFilmographyView = PersonFilmographyView.InLibrary,
    /** The missing list's own filter: `movie`, `series`, or null for both ([PersonMissingTitlesController.select]). */
    val mediaType: String? = null,
    /** The first page is loading. */
    val isLoading: Boolean = false,
    /** The first page failed; the page offers a retry in place of the list. */
    val failed: Boolean = false,
    /** The server has another page, read as the grid nears its end. */
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    /**
     * A later page failed, or pages kept adding nothing new: the titles so far
     * stay, and the grid's tail offers a retry.
     */
    val pagingFailed: Boolean = false,
    /**
     * Bumped by every page that lands, including one whose titles were all
     * shown already: grids key their next-page request on it, since the
     * title count alone doesn't change then.
     */
    val pagesRead: Int = 0,
    /** Null until a read lands. False: the person has no TMDB ID, so nothing can be listed. */
    val tmdbLinked: Boolean? = null,
    val items: List<PersonMissingTitle> = emptyList(),
    /** Titles whose Request is in flight, by [key]. */
    val requesting: Set<String> = emptySet(),
    /**
     * Titles whose Request got no usable answer, here or on another surface,
     * by [key]: held, never resent, while [RequestsRepository.submissionHolds]
     * holds them.
     */
    val unconfirmed: Set<String> = emptySet(),
    /** The outcome of the last Request that needs saying (a failure or an unconfirmed send). */
    val actionMessage: RequestActionMessage? = null,
    /**
     * Whether requests are on for this profile, from `/api/v2/requests/status`
     * ([RequestsFeatureStore]); null until a probe answers.
     */
    val requestsAvailable: Boolean? = null,
    /** Requests are turned off for the whole server, not only for this account. */
    val requestsSwitchedOff: Boolean = false,
    /**
     * The list was opened and the requests status is being read again: the
     * titles can be browsed, but not opened or requested until it answers.
     */
    val requestsChecking: Boolean = false,
    /**
     * That read failed: actions stay off, and the note above the cards offers
     * its own retry ([PersonMissingTitlesController.retryRequestsCheck]).
     * A change in requests access, or the list being dropped, clears it.
     */
    val requestsCheckFailed: Boolean = false,
) {
    /**
     * Requests are known to be on: cards offer Request and open the request
     * page. Until the status is known they do neither, since the request page
     * answers `409` while requests are off.
     */
    val requestsOn: Boolean get() = requestsAvailable == true && !requestsChecking && !requestsCheckFailed

    /**
     * Requests are turned off on the server. The page says so once and the
     * titles stay browsable. The cards can't tell: only those without an
     * active request read `requests_disabled`. An account denied requests on a
     * server that has them on gets inert cards and no such note.
     */
    val requestsOff: Boolean get() = requestsSwitchedOff

    fun showsToggle(person: Person?): Boolean = showsPersonMissingTitles(capability, person)

    /** The title's Request is out or unconfirmed: the card shows it as requesting and takes no second tap. */
    fun isRequesting(item: PersonMissingTitle): Boolean = key(item).let { it in requesting || it in unconfirmed }

    companion object {
        fun key(item: PersonMissingTitle): String = key(item.result.mediaType, item.result.tmdbId)

        /** One title's key, whatever names it: a card or a request record. */
        fun key(mediaType: String, tmdbId: Int): String = "$mediaType-$tmdbId"
    }
}

/**
 * The Not in library half of a person page, shared by the phone and TV view
 * models: the capability probe, the list read page by page for the active
 * media filter, and one-tap requests through [RequestsRepository], so every other request
 * surface hears about them and this list hears about theirs. Whether requests
 * are on comes from [requestsFeature], the app's requests-status probe;
 * without one, requests stay unknown and the cards inert.
 */
class PersonMissingTitlesController(
    private val scope: CoroutineScope,
    private val repository: RequestsRepository,
    private val personId: Long,
    private val requestsFeature: RequestsFeatureStore? = null,
) {
    private val _state = MutableStateFlow(PersonMissingTitlesState())
    val state: StateFlow<PersonMissingTitlesState> = _state.asStateFlow()

    /** The media type the list was last read for; [PersonMissingTitlesState.mediaType] is the one picked. */
    private var mediaType: String? = null
    /** The next page's cursor; bound to [mediaType], so a filter change drops it. */
    private var nextCursor: String? = null
    private var loadJob: Job? = null
    private var generation = 0
    /** The list restarted because the server refused a cursor, and no later page has read since. */
    private var restartedAfterRefusedCursor = false
    /**
     * The latest request event heard for each title, by [PersonMissingTitlesState.key].
     * A read that was out when one landed answers with the state from before it.
     */
    private val heard = mutableMapOf<String, RequestEvent>()
    private var lastHeardSequence = 0L
    /** The list may be out of date (requests turned on, or a refresh while hidden): showing it reads it again. */
    private var listStale = false
    /** The failed page's cursor was refused after that restart: [retry] reads from the top, not with it. */
    private var cursorRefusedForGood = false
    /** Later pages in a row that added no new title; at [MaxEmptyPages] the grid offers the retry. */
    private var emptyPages = 0
    /** The capability probe got the server's answer; until then [refresh] asks again. */
    private var capabilityResolved = false
    private var capabilityProbe: Job? = null
    /** The requests-status collector has seen a known status. */
    private var statusSeen = false
    /** The newest [org.siloserver.silo.repository.SubmissionSettlement] this page has applied. */
    private var settlementsSeen = 0L
    /** The requests access the collector last saw; null before its first value. */
    private var heardAccess: RequestsAccess? = null
    /** This page's requests-status read still out; asks while one is out share it. */
    private var statusProbe: Job? = null

    init {
        probeCapability()
        if (requestsFeature != null) {
            scope.launch {
                // One value, so a change never arrives half-applied (a turn
                // back on read for a moment as this profile denied).
                requestsFeature.access.collect { access ->
                    val available = when (access) {
                        RequestsAccess.On -> true
                        RequestsAccess.SwitchedOff, RequestsAccess.Denied -> false
                        RequestsAccess.Unknown -> null
                    }
                    val switchedOff = access == RequestsAccess.SwitchedOff
                    // A change in access, heard from any read, settles a
                    // status check this page is waiting on or that failed.
                    if (heardAccess != null && access != heardAccess && access != RequestsAccess.Unknown) endRequestsCheck()
                    heardAccess = access
                    // The first known status (as the page opened, or the
                    // first answer after it) is no change: the first
                    // capability probe is already out for it.
                    val first = !statusSeen && access != RequestsAccess.Unknown
                    if (access != RequestsAccess.Unknown) statusSeen = true
                    val previous = _state.value
                    val wasOff = previous.requestsAvailable == false
                    // Off for this profile, not only by the server switch.
                    val wasDenied = wasOff && !previous.requestsSwitchedOff
                    val denied = available == false && !switchedOff
                    _state.update { it.copy(requestsAvailable = available, requestsSwitchedOff = switchedOff) }
                    // Titles read while requests were off all say they can't be
                    // requested: read them again now that they can be.
                    if (wasOff && available == true) {
                        // A capability that refused this profile may allow it
                        // again: ask, with the toggle hidden until it answers.
                        if (capabilityRefused()) {
                            capabilityProbe?.cancel()
                            capabilityResolved = false
                            _state.update { it.copy(capability = null) }
                        }
                        reload()
                    }
                    // Access changed: the profile may have lost the list too,
                    // which its own capability says, so it is asked again
                    // until the server answers. The server switch alone
                    // doesn't take the list away, so browsing stays then;
                    // a profile denied requests, even straight after the
                    // switch, has the list hidden until the answer.
                    if (!first && denied && !wasDenied) {
                        // An answer already out predates the change.
                        capabilityProbe?.cancel()
                        capabilityResolved = false
                        _state.update { it.copy(capability = null) }
                        dropList()
                    } else if (!first && !wasOff && available == false) {
                        capabilityProbe?.cancel()
                        capabilityResolved = false
                    } else if (!first && wasDenied && switchedOff && capabilityRefused()) {
                        // No longer denied, only switched off: a capability
                        // that refused this profile may allow browsing again.
                        capabilityProbe?.cancel()
                        capabilityResolved = false
                    }
                    if (!capabilityResolved) probeCapability()
                }
            }
            // Back from the background: the profile may have been blocked or
            // unblocked meanwhile without the status showing it. The status
            // did answer, so a failed check of this page's is settled too;
            // a check this page sent and still waits on keeps waiting.
            scope.launch {
                requestsFeature.foregroundReturns.collect {
                    if (statusProbe?.isActive != true) endRequestsCheck()
                    recheckCapability()
                }
            }
            // The shell probes at start; a page opened before it answered, or
            // after it failed, asks again rather than staying inert.
            probeRequestsIfUnknown()
        }
        scope.launch {
            // The repository holds unconfirmed sends, this page's or another
            // surface's, and checks them. A released hold comes with what its
            // check read, applied to the card in the same update.
            repository.submissionHolds.collect { holds ->
                val fresh = holds.settled.filterValues { it.sequence > settlementsSeen && it.request != null }
                holds.settled.values.maxOfOrNull { it.sequence }?.let { settlementsSeen = maxOf(settlementsSeen, it) }
                _state.update { state ->
                    state.copy(
                        items = if (fresh.isEmpty()) state.items else state.items.map { item ->
                            val request = fresh[RequestDetailCache.Key(item.result.mediaType, item.result.tmdbId)]?.request
                            if (request == null) item else item.copy(result = item.result.copy(request = request))
                        },
                        unconfirmed = holds.held.mapTo(mutableSetOf()) { PersonMissingTitlesState.key(it.mediaType, it.tmdbId) },
                    )
                }
            }
        }
        scope.launch {
            repository.lastUpdate.drop(1).filterNotNull().collect { event ->
                val key = PersonMissingTitlesState.key(event.record.mediaType, event.record.tmdbId)
                heard[key] = event
                lastHeardSequence = event.sequence
                _state.update { state ->
                    state.copy(items = state.items.map { it.copy(result = it.result.applyingRequestEvent(event)) })
                }
            }
        }
    }

    /**
     * Shows [view]; the missing list reads for its own filter ([select]).
     * Opening the list asks for the requests status too: the app may still
     * hold an "on" from before requests were turned off, and cards would
     * then link to a request page that refuses.
     */
    fun show(view: PersonFilmographyView) {
        val opening = _state.value.view != view
        _state.update { it.copy(view = view, actionMessage = null) }
        val current = _state.value
        val stale = listStale || current.failed || (current.tmdbLinked == null && !current.isLoading) || current.mediaType != mediaType
        if (view != PersonFilmographyView.Missing) return
        // Opening the list, fresh or read earlier, holds its cards' actions
        // until a requests-status read sent now answers.
        if (opening) revalidateRequests()
        if (stale) {
            load(current.mediaType)
        } else if (opening) {
            // A list read earlier shows again: check it is still this
            // profile's to see (a fresh read would answer 403 instead).
            recheckCapability()
        }
    }

    /**
     * Reads the requests status again with the cards' actions off until it
     * answers; a failed read keeps them off and offers the retry.
     */
    private fun revalidateRequests() {
        val feature = requestsFeature ?: return
        statusProbe?.cancel()
        _state.update { it.copy(requestsChecking = true, requestsCheckFailed = false) }
        statusProbe = scope.launch {
            val answered = feature.refresh()
            _state.update { it.copy(requestsChecking = false, requestsCheckFailed = !answered) }
        }
    }

    /** Retries a failed requests-status check; the list's own retry is [retry]. */
    fun retryRequestsCheck() {
        if (_state.value.requestsCheckFailed) revalidateRequests()
    }

    /** Stops waiting on this page's status check and forgets that one failed. */
    private fun endRequestsCheck() {
        statusProbe?.cancel()
        _state.update { it.copy(requestsChecking = false, requestsCheckFailed = false) }
    }

    /** Asks for the capability again now, whatever an earlier probe said; a refusal drops the list. */
    private fun recheckCapability() {
        capabilityProbe?.cancel()
        probeCapability()
    }

    /**
     * Asks whether the server has the read, unless a probe is out. Only an
     * answer (200) or `404` (a server without the read) settles it; any other
     * failure (offline, a 5xx or 429, a reply this client couldn't read)
     * leaves it unresolved, so [refresh] asks again. The toggle stays hidden
     * meanwhile.
     */
    private fun probeCapability() {
        if (capabilityProbe?.isActive == true) return
        capabilityProbe = scope.launch {
            val result = repository.personMissingTitlesCapability()
            val answered = result is ApiResult.Success || (result is ApiResult.Error && result.code == 404)
            if (!answered) return@launch
            capabilityResolved = true
            _state.update { it.copy(capability = (result as? ApiResult.Success)?.data) }
            if (!_state.value.capability.offersList()) dropList()
        }
    }

    /** The server has the read but refused it to this profile (`allowed: false`, or a list `403`). */
    private fun capabilityRefused(): Boolean = _state.value.capability?.allowed == false

    private fun PersonMissingTitlesCapability?.offersList(): Boolean =
        this != null && state == "available" && allowed == true

    /**
     * The profile can no longer read the list (a `403`, or a capability that
     * now says so): drop what was read and go back to the library view, which
     * hides the toggle with it.
     */
    private fun dropList() {
        generation += 1
        loadJob?.cancel()
        endRequestsCheck()
        nextCursor = null
        listStale = true
        _state.update {
            it.copy(
                view = PersonFilmographyView.InLibrary,
                items = emptyList(),
                tmdbLinked = null,
                isLoading = false,
                failed = false,
                hasMore = false,
                isLoadingMore = false,
                pagingFailed = false,
            )
        }
    }

    private fun ApiResult<*>.isForbidden(): Boolean = this is ApiResult.Error && code == 403

    /** A list read answered `403`: this profile lost access to it since the capability said otherwise. */
    private fun loseAccess() {
        capabilityResolved = true
        _state.update { it.copy(capability = it.capability?.copy(allowed = false)) }
        dropList()
    }

    /** Asks for the requests status while no probe has answered it, so cards don't stay inert. */
    private fun probeRequestsIfUnknown() {
        val feature = requestsFeature ?: return
        if (feature.access.value == RequestsAccess.Unknown) probeRequests()
    }

    /** Asks for the requests status, unless this page's ask is still out. */
    private fun probeRequests() {
        val feature = requestsFeature ?: return
        if (statusProbe?.isActive == true) return
        statusProbe = scope.launch {
            // An answer also clears a failed check of a reopened list.
            if (feature.refresh()) _state.update { it.copy(requestsCheckFailed = false) }
        }
    }

    /**
     * Pull to refresh: reads the list again now if it shows, otherwise the
     * next time it does, asks again for the capability when no probe has
     * answered it or it refused this profile, and reads the requests status
     * again, which may have changed since the app last asked.
     */
    fun refresh() {
        probeRequests()
        reload()
    }

    /** Reads the list again now if it shows, otherwise the next time it does. */
    private fun reload() {
        if (!capabilityResolved || capabilityRefused()) probeCapability()
        val current = _state.value
        if (current.view == PersonFilmographyView.Missing) load(current.mediaType) else listStale = true
    }

    /**
     * Picks the missing list's filter (`movie`, `series`, or null for both).
     * Picking the one in force does nothing; a new one reads from the first
     * page while the list shows, otherwise when it next does.
     */
    fun select(mediaType: String?) {
        if (mediaType == _state.value.mediaType) return
        _state.update { it.copy(mediaType = mediaType) }
        if (_state.value.view == PersonFilmographyView.Missing) load(mediaType)
    }

    /**
     * Retries what failed in the list: the later page when one did, otherwise
     * the whole list. A page whose cursor the server keeps refusing restarts
     * the list. A failed requests-status check has its own retry.
     */
    fun retry() {
        if (_state.value.pagingFailed && !cursorRefusedForGood) {
            emptyPages = 0
            _state.update { it.copy(pagingFailed = false) }
            loadMore()
        } else {
            load(mediaType)
        }
    }

    /**
     * Reads the next page as the grid nears its end. A failed page waits for
     * [retry]. A cursor the server refuses (`invalid_cursor`: access or the
     * person's TMDB link changed) restarts the list from the first page once;
     * refused again before a later page reads, it waits for [retry], which
     * then reads from the first page.
     */
    fun loadMore() {
        val current = _state.value
        val cursor = nextCursor
        if (current.view != PersonFilmographyView.Missing || cursor == null || !current.hasMore ||
            current.isLoading || current.isLoadingMore || current.pagingFailed
        ) {
            return
        }
        val run = generation
        val since = lastHeardSequence
        val settledSince = latestSettlement()
        _state.update { it.copy(isLoadingMore = true) }
        loadJob = scope.launch {
            val result = repository.personMissingTitles(personId, mediaType, cursor, PageSize)
            if (run != generation) return@launch
            if (result.isForbidden()) {
                loseAccess()
                return@launch
            }
            if (result is ApiResult.Error && result.error == "invalid_cursor") {
                if (!restartedAfterRefusedCursor) {
                    load(mediaType, afterRefusedCursor = true)
                    return@launch
                }
                cursorRefusedForGood = true
            }
            if (result is ApiResult.Success) {
                nextCursor = result.data.page.nextCursor
                restartedAfterRefusedCursor = false
            }
            _state.update {
                when (result) {
                    is ApiResult.Success -> {
                        val items = (it.items + result.data.items.withChangesAfter(since, settledSince)).distinctBy(PersonMissingTitlesState::key)
                        emptyPages = if (items.size == it.items.size) emptyPages + 1 else 0
                        val hasMore = result.data.page.hasMore && nextCursor != null
                        // A cursor that names itself, or page after page of
                        // titles already shown, would page forever: stop at the
                        // retry. A last page with nothing new just ends the list.
                        val stalled = hasMore && (nextCursor == cursor || emptyPages >= MaxEmptyPages)
                        it.copy(
                            isLoadingMore = false,
                            items = items,
                            hasMore = hasMore,
                            pagingFailed = stalled,
                            pagesRead = it.pagesRead + 1,
                        )
                    }
                    else -> it.copy(isLoadingMore = false, pagingFailed = true)
                }
            }
        }
    }

    private fun load(mediaType: String?, afterRefusedCursor: Boolean = false) {
        this.mediaType = mediaType
        nextCursor = null
        restartedAfterRefusedCursor = afterRefusedCursor
        cursorRefusedForGood = false
        emptyPages = 0
        listStale = false
        val run = ++generation
        val since = lastHeardSequence
        val settledSince = latestSettlement()
        loadJob?.cancel()
        _state.update {
            it.copy(
                isLoading = true,
                failed = false,
                items = emptyList(),
                tmdbLinked = null,
                hasMore = false,
                isLoadingMore = false,
                pagingFailed = false,
            )
        }
        loadJob = scope.launch {
            val result = repository.personMissingTitles(personId, mediaType, cursor = null, limit = PageSize)
            if (run != generation) return@launch
            if (result.isForbidden()) {
                loseAccess()
                return@launch
            }
            if (result is ApiResult.Success) nextCursor = result.data.page.nextCursor
            _state.update {
                when (result) {
                    is ApiResult.Success -> it.copy(
                        isLoading = false,
                        tmdbLinked = result.data.tmdbLinked,
                        items = result.data.items.withChangesAfter(since, settledSince).distinctBy(PersonMissingTitlesState::key),
                        hasMore = result.data.page.hasMore && nextCursor != null,
                        pagesRead = it.pagesRead + 1,
                    )
                    else -> it.copy(isLoading = false, failed = true)
                }
            }
        }
    }

    /** The page has shown [PersonMissingTitlesState.actionMessage]. */
    fun dismissMessage() {
        _state.update { it.copy(actionMessage = null) }
    }

    /** The newest hold settlement so far, read from the repository so it never lags its collector here. */
    private fun latestSettlement(): Long =
        repository.submissionHolds.value.settled.values.maxOfOrNull { it.sequence } ?: 0L

    /**
     * These titles with what landed after the read began, which it could not
     * include: request events heard after [since], and hold settlements newer
     * than [settledSince] that read a request. A settlement can carry no
     * record (someone else's request), so no event replays it; without this
     * a read that was out when it landed would offer Request again.
     */
    private fun List<PersonMissingTitle>.withChangesAfter(since: Long, settledSince: Long): List<PersonMissingTitle> {
        val settled = repository.submissionHolds.value.settled
        return map { title ->
            val event = heard[PersonMissingTitlesState.key(title)]?.takeIf { it.sequence > since }
            val settlement = settled[RequestDetailCache.Key(title.result.mediaType, title.result.tmdbId)]
                ?.takeIf { it.sequence > settledSince }
            val settledRequest = settlement?.request
            when {
                settledRequest != null && (event == null || settlement.sequence > event.sequence) ->
                    title.copy(result = title.result.copy(request = settledRequest))
                event != null -> title.copy(result = title.result.applyingRequestEvent(event))
                else -> title
            }
        }
    }

    /**
     * One tap, no confirmation, as on the request page. The server's
     * duplicate check decides whether the title can be requested.
     */
    fun request(item: PersonMissingTitle) {
        val key = PersonMissingTitlesState.key(item)
        val state = _state.value
        // The card as the page has it now, which may know more than the tapped copy.
        val current = state.items.firstOrNull { PersonMissingTitlesState.key(it) == key } ?: item
        if (!state.requestsOn || state.isRequesting(current) || !current.result.request.requestable) return
        _state.update { it.copy(requesting = it.requesting + key, actionMessage = null) }
        scope.launch {
            val card = item.result
            val result = repository.create(
                CreateMediaRequest(
                    mediaType = card.mediaType,
                    tmdbId = card.tmdbId,
                    title = card.title,
                    year = card.year,
                    overview = card.overview,
                    posterPath = card.posterPath,
                    backdropPath = card.backdropPath,
                ),
            )
            val uncertain = RequestMutationFailure.isUncertain(result)
            // Never resend after an uncertain outcome: the repository holds the
            // title on every surface until its check shows the request or the
            // hold lapses.
            if (uncertain) repository.holdSubmission(RequestDetailCache.Key(card.mediaType, card.tmdbId))
            val conflict = result is ApiResult.Error && result.code == 409 && result.error == "conflict"
            // A success patches the card through the repository's broadcast.
            // A conflict keeps the title busy until its detail read lands.
            _state.update { current ->
                current.copy(
                    requesting = if (conflict) current.requesting else current.requesting - key,
                    actionMessage = when {
                        result is ApiResult.Success -> null
                        uncertain -> RequestActionMessage.UnconfirmedSubmit
                        else -> RequestActionMessage.failure(result, SharedString.RequestSubmitFailed)
                    },
                )
            }
            if (conflict) settleConflict(key, card)
        }
    }

    /**
     * The server refused the create as already requested or in the library:
     * one read of the title's detail shows which on the card. A detail that
     * still offers Request shows the title as in the library (a series the
     * library holds under the same TVDB ID but another TMDB ID reads as
     * missing, and every create is refused). Without a detail the card only
     * stops offering Request: the refusal alone doesn't say which it is.
     * A request event for the title while the read was out is newer than
     * the read, so the card keeps what the event showed.
     */
    private suspend fun settleConflict(key: String, card: RequestMediaResult) {
        val since = lastHeardSequence
        val detail = repository.detail(card.mediaType, card.tmdbId)
        val superseded = (heard[key]?.sequence ?: 0L) > since
        _state.update { current ->
            val state = current.copy(requesting = current.requesting - key)
            if (superseded) return@update state
            state.withCard(key) { result ->
                when {
                    detail !is ApiResult.Success -> result.copy(request = RequestState(requestable = false))
                    detail.data.request.requestable -> result.copy(
                        request = RequestState(
                            state = RequestUserState.Available,
                            requestable = false,
                            reason = RequestReason.AlreadyAvailable,
                        ),
                    )
                    else -> result.copy(
                        availability = detail.data.availability,
                        libraryContentId = detail.data.libraryContentId,
                        request = detail.data.request,
                    )
                }
            }
        }
    }

    /** This state with [key]'s card changed by [change]. */
    private fun PersonMissingTitlesState.withCard(
        key: String,
        change: (RequestMediaResult) -> RequestMediaResult,
    ): PersonMissingTitlesState = copy(
        items = items.map { if (PersonMissingTitlesState.key(it) == key) it.copy(result = change(it.result)) else it },
    )

    companion object {
        /** Titles per page; the server's default. */
        const val PageSize = 50

        /** Later pages in a row with nothing new before paging stops at the retry. */
        private const val MaxEmptyPages = 3

        /** The missing list's filter for a filmography filter key; only movies and series exist there. */
        fun mediaTypeFor(filterKey: String): String? = when (filterKey) {
            RequestMediaType.Movie -> RequestMediaType.Movie
            RequestMediaType.Series -> RequestMediaType.Series
            else -> null
        }
    }
}
