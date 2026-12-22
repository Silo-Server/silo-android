package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeGaps
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.UnavailableSeason
import org.siloserver.silo.network.apiv2.UnavailableEpisodesSupport
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.SeasonRequestOffer
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository

/**
 * What a missing episode's card offers. Requests name seasons, so it asks for
 * the whole season. Someone else's request for it can be followed: Notify me,
 * then Notifying.
 */
enum class GapRequestState { None, Requestable, Pending, Requested, NotifyMe, Notifying }

/**
 * The one button a TV header shows for a focused gap: the upcoming air date,
 * or the season's request state. Request and the follow toggle (Notify me /
 * Notifying) act; the others are shown dimmed. A missing episode whose
 * season can't be requested gets no button.
 */
enum class GapHeaderButton(val acts: Boolean = false) {
    Request(acts = true),
    Requesting,
    Requested,
    NotifyMe(acts = true),
    Notifying(acts = true),
    Airs,
    ;

    /** Notify me and Notifying toggle following someone else's request. */
    val follows: Boolean get() = this == NotifyMe || this == Notifying

    companion object {
        fun of(kind: EpisodeGapKind, state: GapRequestState): GapHeaderButton? = when {
            kind == EpisodeGapKind.Upcoming -> Airs
            state == GapRequestState.Requestable -> Request
            state == GapRequestState.Pending -> Requesting
            state == GapRequestState.Requested -> Requested
            state == GapRequestState.NotifyMe -> NotifyMe
            state == GapRequestState.Notifying -> Notifying
            else -> null
        }
    }
}

data class EpisodeGapsState(
    /** Season content id → that season's fileless episodes, once read. */
    val unavailable: Map<String, List<EpisodeListItem>> = emptyMap(),
    /** The series' seasons the library has none of, for its season picker; empty until read or when the server has no list. */
    val unavailableSeasons: List<UnavailableSeason> = emptyList(),
    /**
     * This page's read of [unavailableSeasons] has answered, with the list or a
     * failure (none then). Until it has, a selected season missing from the
     * list may still be on it.
     */
    val unavailableSeasonsSettled: Boolean = false,
    /** Season number → what it offers for requesting it, read only for seasons with a missing card. */
    val seasonRequests: Map<Int, SeasonRequestOffer> = emptyMap(),
    /** Requests are on and allowed with missing seasons requestable, as the requests feature last said. */
    val requestsOffered: Boolean = false,
    /** Only servers advertising follow support accept notification changes. */
    val followSupported: Boolean = false,
    /** The season being requested, held through the initial batch of refreshes. */
    val requestingSeason: Int? = null,
    /**
     * No season has answered since the request. If the whole batch fails,
     * the next successful read can release the title.
     */
    val awaitingReRead: Boolean = false,
    /**
     * Seasons whose read after a request failed: their cached answer predates
     * it, so they offer no Request until their own read answers.
     */
    val staleSeasons: Set<Int> = emptySet(),
    /** A lost notification reply needs a fresh read before the next toggle. */
    val uncertainFollows: Set<Int> = emptySet(),
    /** Seasons whose request the server refused (4xx): not offered again on this page. */
    val refusedSeasons: Set<Int> = emptySet(),
    /**
     * A follow or unfollow of the title's request is in flight, or its
     * re-read is: every Notify me / Notifying chip waits, untappable.
     */
    val followPending: Boolean = false,
    /** Why the last season request (or follow) failed, until it is dismissed or tried again. */
    val requestError: RequestActionMessage? = null,
    /** Season content ids whose gaps could not be read: the read failed, or the server has no list. */
    val gapReadFailures: Set<String> = emptySet(),
) {
    /** Whether [seasonContentId]'s gap read has answered, with its gaps or a failure. */
    fun gapsAnswered(seasonContentId: String): Boolean =
        seasonContentId in unavailable || seasonContentId in gapReadFailures

    /**
     * The server's answer for the season ([seasonRequests]; nothing when it
     * could not be read), while the requests feature offers missing seasons.
     * While a request for the title is in flight or uncertain, every season
     * it could request is held, as the request page holds its one button.
     */
    fun requestState(seasonNumber: Int): GapRequestState {
        if (!requestsOffered) return GapRequestState.None
        val offer = seasonRequests[seasonNumber]
        return when (offer?.state) {
            SeasonRequestOffer.State.Requested -> when {
                !followSupported || offer.follow == null -> GapRequestState.Requested
                seasonNumber in uncertainFollows -> GapRequestState.Pending
                offer.follow.following -> GapRequestState.Notifying
                else -> GapRequestState.NotifyMe
            }
            SeasonRequestOffer.State.Requestable ->
                if (seasonNumber in refusedSeasons) GapRequestState.None
                else if (requestingSeason != null || awaitingReRead || seasonNumber in staleSeasons) GapRequestState.Pending
                else GapRequestState.Requestable
            else -> GapRequestState.None
        }
    }
}

/**
 * Loads a series page's upcoming and missing episodes ("gaps") per season,
 * reads the series' seasons the library has none of for its season picker,
 * and sends the season request a missing card offers. Every failure is silent
 * except a failed request: the season's normal episode list never depends on it.
 */
class EpisodeGapsController(
    private val catalog: CatalogRepository,
    private val requests: RequestsRepository,
    requestsFeature: RequestsFeatureStore,
    private val scope: CoroutineScope,
    private val libraryId: Int? = null,
    /** Today's date, `YYYY-MM-DD`: what has aired by then is missing. */
    private val today: () -> String,
) {
    private val _state = MutableStateFlow(EpisodeGapsState())
    val state: StateFlow<EpisodeGapsState> = _state.asStateFlow()

    private var support: UnavailableEpisodesSupport? = null
    /** The capability read in flight, shared by every season asking meanwhile. */
    private var capabilityRead: Deferred<UnavailableEpisodesSupport?>? = null
    /** The series whose seasons were read, or are being read. */
    private var seasonsSeries: String? = null
    /**
     * Bumped when a request or follow is sent and when it settles: a
     * request-state read that began before then answers for a title that has
     * since changed.
     */
    private var requestGeneration = 0
    /** Bumped only when a request or follow starts: numbers each action in order. */
    private var actionsStarted = 0
    /** The latest request's number. A request holds the whole title. */
    private var latestRequest = 0
    /** Season number → the latest action started on it. */
    private val latestActionOn = mutableMapOf<Int, Int>()
    /** Season content id → its request-state read in flight, with the generation it began in. */
    private val stateReads = mutableMapOf<String, Pair<Int, Deferred<SeasonRequestOffer?>>>()
    private val loading = mutableSetOf<String>()
    /** Season number → its content id, for re-reading after a request. */
    private val seasonIds = mutableMapOf<Int, String>()
    /** Seasons with an aired gap: the only ones whose request state is read. */
    private val missingSeasons = mutableSetOf<String>()
    private val reads = Semaphore(MaxConcurrentReads)

    init {
        // A cold launch into a title can reset the requests feature, before or
        // after this page opens, and cancel Home's probe before it answers;
        // nothing else asks again until Home or the foreground does. Ask
        // whenever it is unresolved, so the page's chips still appear. Only an
        // answer a later reset discarded leaves it unresolved, so ask again
        // then; a failed probe resolves the store, so this ends.
        scope.launch {
            requestsFeature.isResolved.collect { resolved ->
                if (!resolved) {
                    scope.launch {
                        while (!requestsFeature.isResolved.value) requestsFeature.refresh()
                    }
                }
            }
        }
        scope.launch {
            requestsFeature.followSupported.collect { supported ->
                _state.update { it.copy(followSupported = supported) }
            }
        }
        // An admin turning requests or missing-season requests off (or on)
        // updates the chips without a reload.
        scope.launch {
            combine(requestsFeature.isEnabled, requestsFeature.missingSeasonsRequestable) { on, missing -> on && missing }
                .collect { offered ->
                    val wasOffered = _state.value.requestsOffered
                    _state.update { it.copy(requestsOffered = offered) }
                    // Nothing is read while requests are off; read what is shown once they're on.
                    if (offered && !wasOffered) scope.launch { readRequestStates(missingSeasons.toSet()) }
                }
        }
    }

    /**
     * Reads [seasonContentId]'s gaps once, then, when one of them has aired
     * and requests are offered, what the season offers for requesting it.
     * A read that failed, or a season whose answer went stale with a request,
     * is read again the next time the season is shown or focused.
     */
    fun load(seasonContentId: String) {
        if (seasonContentId.isBlank() || !loading.add(seasonContentId)) return
        scope.launch {
            try {
                val episodes = _state.value.unavailable[seasonContentId] ?: readGaps(seasonContentId) ?: return@launch
                val missing = EpisodeGaps.split(episodes, emptyList(), today()).any { it.kind == EpisodeGapKind.Missing }
                if (!missing) return@launch
                missingSeasons += seasonContentId
                val current = _state.value
                if (!current.requestsOffered) return@launch
                val number = seasonIds.entries.firstOrNull { it.value == seasonContentId }?.key
                // Unread, stale or held: ask again for this season (sharing a
                // read in flight), and never re-POST.
                if (number == null || number in current.staleSeasons || number in current.uncertainFollows || current.awaitingReRead) {
                    reads.withPermit { readRequestState(seasonContentId) }
                }
            } finally {
                loading.remove(seasonContentId)
            }
        }
    }

    /**
     * Reads [seriesContentId]'s seasons the library has none of once per
     * page, for its season picker. Nothing is added when the server has no
     * such list or the read fails. The page calls this once per controller,
     * so only a new page (navigation, rotation or a library switch) tries a
     * failed read again or picks up a season another library gained since.
     */
    fun loadSeasons(seriesContentId: String) {
        if (seriesContentId.isBlank() || seasonsSeries == seriesContentId) return
        seasonsSeries = seriesContentId
        scope.launch {
            val seasons = if (support()?.seasons == true) {
                (catalog.getUnavailableSeasons(seriesContentId, today(), libraryId) as? ApiResult.Success)?.data
            } else null
            if (seasonsSeries != seriesContentId) return@launch
            if (seasons == null) {
                seasonsSeries = null
                _state.update { it.copy(unavailableSeasonsSettled = true) }
                return@launch
            }
            _state.update { it.copy(unavailableSeasons = seasons, unavailableSeasonsSettled = true) }
        }
    }

    /** The capability, read once per page and shared by every caller meanwhile; null after a failed read. */
    private suspend fun support(): UnavailableEpisodesSupport? {
        support?.let { return it }
        val read = capabilityRead ?: scope.async { capability() }.also { capabilityRead = it }
        val answer = read.await()
        // A failed read is forgotten, so a later caller asks again.
        if (capabilityRead === read) capabilityRead = null
        if (answer != null) support = answer
        return answer
    }

    private suspend fun readGaps(seasonContentId: String): List<EpisodeListItem>? {
        val episodes = if (support()?.episodes == true) {
            (catalog.getUnavailableEpisodes(seasonContentId, libraryId) as? ApiResult.Success)?.data?.episodes
        } else null
        if (episodes == null) {
            _state.update { it.copy(gapReadFailures = it.gapReadFailures + seasonContentId) }
            return null
        }
        _state.update {
            it.copy(unavailable = it.unavailable + (seasonContentId to episodes), gapReadFailures = it.gapReadFailures - seasonContentId)
        }
        return episodes
    }

    /**
     * What the server offers once it has answered; null after a failed read,
     * so the next caller asks again rather than hiding gaps for the page's life.
     */
    private suspend fun capability(): UnavailableEpisodesSupport? = when (val read = catalog.unavailableEpisodesSupport()) {
        is ApiResult.Success -> read.data
        is ApiResult.Error -> if (read.code == 404) UnavailableEpisodesSupport(episodes = false, seasons = false) else null
        is ApiResult.NetworkError -> null
    }

    /**
     * The season's request state, sharing a read of it already in flight
     * since the last request. An answer is authoritative: it freshens the
     * season, even while other reads hold the title. A failed read leaves an unread
     * season offering nothing and marks a known one stale, unless [holdOnFailure]
     * is off: a follow can't change what another season offers, so its failed
     * re-read leaves the season's answer as it was. A read that began before
     * the latest request changed the title counts for nothing.
     */
    private suspend fun readRequestState(seasonContentId: String, holdOnFailure: Boolean = true): SeasonRequestOffer? {
        val generation = requestGeneration
        stateReads[seasonContentId]?.takeIf { it.first == generation }?.let { return it.second.await() }
        val read = scope.async { fetchRequestState(seasonContentId, generation, holdOnFailure) }
        stateReads[seasonContentId] = generation to read
        try {
            return read.await()
        } finally {
            if (stateReads[seasonContentId]?.second === read) stateReads.remove(seasonContentId)
        }
    }

    private suspend fun fetchRequestState(seasonContentId: String, generation: Int, holdOnFailure: Boolean): SeasonRequestOffer? {
        val result = catalog.getSeasonRequestState(seasonContentId, libraryId)
        if (generation != requestGeneration) return null
        val offer = (result as? ApiResult.Success)?.data
        if (offer == null) {
            if (!holdOnFailure) return null
            val number = seasonIds.entries.firstOrNull { it.value == seasonContentId }?.key
            if (number != null) _state.update { it.copy(staleSeasons = it.staleSeasons + number) }
            return null
        }
        seasonIds[offer.seasonNumber] = seasonContentId
        _state.update {
            it.copy(
                seasonRequests = it.seasonRequests + (offer.seasonNumber to offer),
                staleSeasons = it.staleSeasons - offer.seasonNumber,
                uncertainFollows = it.uncertainFollows - offer.seasonNumber,
                awaitingReRead = false,
            )
        }
        return offer
    }

    /** Reads [seasonContentIds] a few at a time. */
    private suspend fun readRequestStates(
        seasonContentIds: Collection<String>,
        holdOnFailure: Boolean = true,
    ): Map<String, SeasonRequestOffer?> =
        coroutineScope {
            seasonContentIds.map { id -> async { id to reads.withPermit { readRequestState(id, holdOnFailure) } } }.awaitAll().toMap()
        }

    fun dismissRequestError() = _state.update { it.copy(requestError = null) }

    /** Sends the request [seasonNumber]'s state offers, then reads the season's state again. */
    fun request(seasonNumber: Int) {
        val current = _state.value
        if (current.requestState(seasonNumber) != GapRequestState.Requestable) return
        val body = current.seasonRequests[seasonNumber]?.request ?: return
        val seasonId = seasonIds[seasonNumber] ?: return
        _state.update { it.copy(requestingSeason = seasonNumber, requestError = null) }
        requestGeneration++
        val action = startAction(seasonNumber, request = true)
        scope.launch {
            val created = requests.create(body)
            requestGeneration++
            // As on the request page: say why, and leave the season
            // requestable so it can be tried again.
            val uncertain = RequestMutationFailure.isUncertain(created)
            val error = when {
                created is ApiResult.Success -> null
                uncertain -> RequestActionMessage.UnconfirmedSubmit
                else -> RequestActionMessage.failure(created, SharedString.RequestSubmitFailed)
            }
            // A refusal (a season TMDB doesn't list, say) won't change by
            // asking again, though the state still reads requestable. A lapsed
            // sign-in, policy denial, timeout, conflict or rate limit is temporary: the
            // re-read decides, as it does after a 5xx or a network failure.
            val refused = created is ApiResult.Error && created.code in 400..499 && created.code !in NotRefusals
            if (refused) _state.update { it.copy(refusedSeasons = it.refusedSeasons + seasonNumber) }
            if (created is ApiResult.Success) markRequested(seasonNumber)
            // The title's cards elsewhere follow a request that landed or may have.
            if (created is ApiResult.Success || uncertain) launch { requests.detail(body.mediaType, body.tmdbId) }
            // Whatever the outcome, the server's answer decides what each
            // loaded season offers now: one season's request changes what the
            // title's others offer, and an unknown outcome is settled by it.
            // Hold the title until the whole batch settles. After that each
            // failed season still waits for its own successful read.
            _state.update { it.copy(awaitingReRead = true, staleSeasons = it.staleSeasons + seasonIds.keys) }
            val offer = readRequestStates(seasonIds.values.toSet() + missingSeasons)[seasonId]
            _state.update { it.copy(requestingSeason = null) }
            // It landed after all, perhaps after the title was read.
            if (uncertain && offer?.requestedByViewer == true) {
                launch { requests.refreshTitle(RequestDetailCache.Key(body.mediaType, body.tmdbId)) }
            }
            showError(error.takeUnless { offer?.requestedByViewer == true }, action, seasonNumber)
        }
    }

    /**
     * Follows someone else's request for [seasonNumber] (Notify me), or stops
     * following it (Notifying). A follow covers the title's request, not one
     * season, so every loaded season is read again whatever the outcome. A
     * failure says why, unless the re-read finds the change was saved.
     */
    fun toggleFollow(seasonNumber: Int) {
        val current = _state.value
        if (current.followPending) return
        if (current.requestState(seasonNumber) !in FollowStates) return
        val follow = current.seasonRequests[seasonNumber]?.follow ?: return
        val seasonId = seasonIds[seasonNumber] ?: return
        val on = !follow.following
        _state.update { it.copy(followPending = true, requestError = null) }
        requestGeneration++
        val action = startAction(seasonNumber, request = false)
        scope.launch {
            val result: ApiResult<*> = if (on) {
                requests.follow(RequestMediaType.Series, follow.tmdbId, seasonId)
            } else {
                requests.unfollow(RequestMediaType.Series, follow.tmdbId, seasonId)
            }
            requestGeneration++
            val error = if (result is ApiResult.Success) {
                // Every season the request covers shows the answer at once;
                // the re-read replaces it where it answers.
                _state.update { s ->
                    s.copy(
                        seasonRequests = s.seasonRequests.mapValues { (_, offer) ->
                            if (offer.follow?.tmdbId == follow.tmdbId) offer.copy(follow = offer.follow.copy(following = on)) else offer
                        },
                    )
                }
                null
            } else {
                if (result is ApiResult.Error && result.code == 409) {
                    // A rematch can invalidate this target. A failed refresh
                    // must leave it unavailable until the season is revisited.
                    _state.update {
                        it.copy(
                            seasonRequests = it.seasonRequests - seasonNumber,
                            staleSeasons = it.staleSeasons + seasonNumber,
                        )
                    }
                }
                // A lost reply may hide a committed title-wide toggle. Only
                // the affected notification offers need confirmation.
                _state.update { s ->
                    val affected = s.seasonRequests.filterValues { it.follow?.tmdbId == follow.tmdbId }.keys
                    s.copy(uncertainFollows = s.uncertainFollows + affected)
                }
                RequestActionMessage.failure(result, SharedString.RequestFollowFailed)
            }
            // As after a request: whatever the outcome, the server's answer
            // decides what each loaded season offers now, and a first read the
            // follow overtook is asked again.
            val offer = readRequestStates(seasonIds.values.toSet() + missingSeasons, holdOnFailure = false)[seasonId]
            _state.update { it.copy(followPending = false) }
            // A rematch can yield the desired setting on a different title.
            val confirmed = offer?.follow == follow.copy(following = on)
            showError(error.takeUnless { confirmed }, action, seasonNumber)
        }
    }

    private fun startAction(seasonNumber: Int, request: Boolean): Int {
        val action = ++actionsStarted
        if (request) latestRequest = action
        latestActionOn[seasonNumber] = action
        return action
    }

    /**
     * Surfaces [action]'s failure, unless an action started since supersedes
     * it: a newer request (it holds the whole title) or a newer action on
     * [seasonNumber]. An action on another season leaves an older one's error
     * standing, and an action that ends without one doesn't clear another's.
     */
    private fun showError(error: RequestActionMessage?, action: Int, seasonNumber: Int) {
        if (error == null || latestRequest > action || (latestActionOn[seasonNumber] ?: 0) > action) return
        _state.update { it.copy(requestError = error) }
    }

    /** Shows the season requested at once; the re-read replaces it when it answers. */
    private fun markRequested(seasonNumber: Int) = _state.update {
        val offer = it.seasonRequests[seasonNumber] ?: return@update it
        it.copy(seasonRequests = it.seasonRequests + (seasonNumber to offer.copy(state = SeasonRequestOffer.State.Requested, request = null)))
    }

    private companion object {
        const val MaxConcurrentReads = 4

        /** A fresh request-state read can resolve these temporary failures. */
        val NotRefusals = setOf(401, 403, 408, 409, 429)

        val FollowStates = setOf(GapRequestState.NotifyMe, GapRequestState.Notifying)
    }
}
