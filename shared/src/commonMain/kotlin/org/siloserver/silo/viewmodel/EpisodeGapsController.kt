package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeGaps
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.RequestActionHold
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.SeasonRequestOffer
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import kotlin.time.Duration

/** What a missing episode's card offers. Requests name seasons, so it asks for the whole season. */
enum class GapRequestState { None, Requestable, Pending, Requested }

/**
 * The one button a TV header shows for a focused gap: the upcoming air date,
 * or the season's request state. Only Request acts; the others are shown
 * dimmed. A missing episode whose season can't be requested gets no button.
 */
enum class GapHeaderButton(val acts: Boolean = false) {
    Request(acts = true),
    Requesting,
    Requested,
    Airs,
    ;

    companion object {
        fun of(kind: EpisodeGapKind, state: GapRequestState): GapHeaderButton? = when {
            kind == EpisodeGapKind.Upcoming -> Airs
            state == GapRequestState.Requestable -> Request
            state == GapRequestState.Pending -> Requesting
            state == GapRequestState.Requested -> Requested
            else -> null
        }
    }
}

data class EpisodeGapsState(
    /** Season content id → that season's fileless episodes, once read. */
    val unavailable: Map<String, List<EpisodeListItem>> = emptyMap(),
    /** Season number → what it offers for requesting it, read only for seasons with a missing card. */
    val seasonRequests: Map<Int, SeasonRequestOffer> = emptyMap(),
    /** Requests are on and allowed with missing seasons requestable, as the requests feature last said. */
    val requestsOffered: Boolean = false,
    /** The season whose request is being sent. */
    val requestingSeason: Int? = null,
    /** A sent request whose outcome is unknown, until a read settles it or the hold lapses. */
    val requestUncertain: Boolean = false,
    /** Seasons whose request the server refused (4xx): not offered again on this page. */
    val refusedSeasons: Set<Int> = emptySet(),
    /** Why the last season request failed, until it is dismissed or tried again. */
    val requestError: RequestActionMessage? = null,
) {
    /**
     * The server's answer for the season ([seasonRequests]; nothing when it
     * could not be read), while the requests feature offers missing seasons.
     * While a request for the title is in flight or uncertain, every season
     * it could request is held, as the request page holds its one button.
     */
    fun requestState(seasonNumber: Int): GapRequestState {
        if (!requestsOffered) return GapRequestState.None
        return when (seasonRequests[seasonNumber]?.state) {
            SeasonRequestOffer.State.Requested -> GapRequestState.Requested
            SeasonRequestOffer.State.Requestable ->
                if (seasonNumber in refusedSeasons) GapRequestState.None
                else if (requestingSeason != null || requestUncertain) GapRequestState.Pending else GapRequestState.Requestable
            else -> GapRequestState.None
        }
    }
}

/**
 * Loads a series page's upcoming and missing episodes ("gaps") per season and
 * sends the season request a missing card offers. Every failure is silent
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
    private val holdLifetime: Duration = RequestActionHold.Lifetime,
) {
    private val _state = MutableStateFlow(EpisodeGapsState())
    val state: StateFlow<EpisodeGapsState> = _state.asStateFlow()

    private var available: Boolean? = null
    private val loading = mutableSetOf<String>()
    /** Season number → its content id, for re-reading after a request. */
    private val seasonIds = mutableMapOf<Int, String>()
    private var uncertainHold: Job? = null

    init {
        // An admin turning requests or missing-season requests off (or on)
        // updates the chips without a reload.
        scope.launch {
            combine(requestsFeature.isEnabled, requestsFeature.missingSeasonsRequestable) { on, missing -> on && missing }
                .collect { offered -> _state.update { it.copy(requestsOffered = offered) } }
        }
    }

    /**
     * Reads [seasonContentId]'s gaps once, then, when one of them has aired,
     * what the season offers for requesting it. A read that failed is tried
     * again the next time the season is shown.
     */
    fun load(seasonContentId: String) {
        if (seasonContentId.isBlank() || !loading.add(seasonContentId)) return
        scope.launch {
            try {
                val episodes = _state.value.unavailable[seasonContentId] ?: readGaps(seasonContentId) ?: return@launch
                val missing = EpisodeGaps.split(episodes, emptyList(), today()).any { it.kind == EpisodeGapKind.Missing }
                if (missing && seasonContentId !in seasonIds.values) readRequestState(seasonContentId)
            } finally {
                loading.remove(seasonContentId)
            }
        }
    }

    private suspend fun readGaps(seasonContentId: String): List<EpisodeListItem>? {
        if (available == null) available = capability()
        if (available != true) return null
        val episodes = (catalog.getUnavailableEpisodes(seasonContentId, libraryId) as? ApiResult.Success)
            ?.data?.episodes ?: return null
        _state.update { it.copy(unavailable = it.unavailable + (seasonContentId to episodes)) }
        return episodes
    }

    /**
     * True or false once the server has answered; null after a failed read,
     * so the next season asks again rather than hiding gaps for the page's life.
     */
    private suspend fun capability(): Boolean? = when (val read = catalog.unavailableEpisodesAvailable()) {
        is ApiResult.Success -> read.data
        is ApiResult.Error -> if (read.code == 404) false else null
        is ApiResult.NetworkError -> null
    }

    /** The season's request state; a failed read leaves it offering nothing. */
    private suspend fun readRequestState(seasonContentId: String): SeasonRequestOffer? {
        val offer = (catalog.getSeasonRequestState(seasonContentId, libraryId) as? ApiResult.Success)?.data ?: return null
        seasonIds[offer.seasonNumber] = seasonContentId
        _state.update { it.copy(seasonRequests = it.seasonRequests + (offer.seasonNumber to offer)) }
        return offer
    }

    fun dismissRequestError() = _state.update { it.copy(requestError = null) }

    /** Sends the request [seasonNumber]'s state offers, then reads the season's state again. */
    fun request(seasonNumber: Int) {
        val current = _state.value
        if (current.requestState(seasonNumber) != GapRequestState.Requestable) return
        val body = current.seasonRequests[seasonNumber]?.request ?: return
        val seasonId = seasonIds[seasonNumber] ?: return
        _state.update { it.copy(requestingSeason = seasonNumber, requestError = null) }
        scope.launch {
            val created = requests.create(body)
            // As on the request page: say why, and leave the season
            // requestable so it can be tried again. An answer that may have
            // reached the server holds the title until a read settles it.
            val uncertain = RequestMutationFailure.isUncertain(created)
            val error = when {
                created is ApiResult.Success -> null
                uncertain -> RequestActionMessage.UnconfirmedSubmit
                else -> RequestActionMessage.failure(created, SharedString.RequestSubmitFailed)
            }
            if (uncertain) holdUncertain(seasonId)
            // A refusal (a season TMDB doesn't list, say) won't change by
            // asking again, though the state still reads requestable. A
            // timeout or rate limit is not a refusal.
            val refused = created is ApiResult.Error && created.code in 400..499 && created.code != 408 && created.code != 429
            if (refused) _state.update { it.copy(refusedSeasons = it.refusedSeasons + seasonNumber) }
            if (created is ApiResult.Success) markRequested(seasonNumber)
            val offer = readRequestState(seasonId)
            // A request for one season changes what the title's others offer.
            readOtherRequestStates(except = seasonId)
            val settled = offer != null && offer.state != SeasonRequestOffer.State.Requestable
            if (settled) releaseUncertainHold()
            _state.update {
                it.copy(
                    requestingSeason = null,
                    requestError = error.takeUnless { offer?.state == SeasonRequestOffer.State.Requested },
                )
            }
        }
    }

    /** Shows the season requested at once; the re-read replaces it when it answers. */
    private fun markRequested(seasonNumber: Int) = _state.update {
        val offer = it.seasonRequests[seasonNumber] ?: return@update it
        it.copy(seasonRequests = it.seasonRequests + (seasonNumber to offer.copy(state = SeasonRequestOffer.State.Requested, request = null)))
    }

    private fun holdUncertain(seasonId: String) {
        uncertainHold?.cancel()
        _state.update { it.copy(requestUncertain = true) }
        uncertainHold = scope.launch {
            delay(holdLifetime)
            uncertainHold = null
            _state.update { it.copy(requestUncertain = false) }
            readRequestState(seasonId)
            readOtherRequestStates(except = seasonId)
        }
    }

    private suspend fun readOtherRequestStates(except: String) {
        seasonIds.values.filter { it != except }.toSet().forEach { readRequestState(it) }
    }

    private fun releaseUncertainHold() {
        uncertainHold?.cancel()
        uncertainHold = null
        _state.update { it.copy(requestUncertain = false) }
    }
}
