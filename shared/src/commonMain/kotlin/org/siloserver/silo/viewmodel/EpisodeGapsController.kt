package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository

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
    /** The series' request detail, read only while missing seasons can be requested. */
    val requestDetail: RequestMediaDetail? = null,
    val pendingSeasons: Set<Int> = emptySet(),
    val requestedSeasons: Set<Int> = emptySet(),
    /** Why the last season request failed, until it is dismissed or tried again. */
    val requestError: RequestActionMessage? = null,
) {
    /**
     * Offered exactly when the series' request page would offer the season:
     * requests on and allowed with missing seasons requestable (else there is
     * no [requestDetail]), the title requestable, and the season neither
     * complete in the library nor already requested.
     */
    fun requestState(seasonNumber: Int): GapRequestState {
        val detail = requestDetail ?: return GapRequestState.None
        if (seasonNumber in pendingSeasons) return GapRequestState.Pending
        val season = detail.seasons.firstOrNull { it.seasonNumber == seasonNumber }
        if (seasonNumber in requestedSeasons || season?.requested == true) return GapRequestState.Requested
        return if (detail.request.requestable && season?.isRequestable == true) {
            GapRequestState.Requestable
        } else {
            GapRequestState.None
        }
    }
}

/**
 * Loads a series page's upcoming and missing episodes ("gaps") per season and
 * sends the season request a missing card offers. Every failure is silent:
 * the season's normal episode list never depends on it.
 */
class EpisodeGapsController(
    private val catalog: CatalogRepository,
    private val requests: RequestsRepository,
    private val requestsFeature: RequestsFeatureStore,
    private val scope: CoroutineScope,
    private val libraryId: Int? = null,
) {
    private val _state = MutableStateFlow(EpisodeGapsState())
    val state: StateFlow<EpisodeGapsState> = _state.asStateFlow()

    private var available: Boolean? = null
    private val loading = mutableSetOf<String>()
    private var requestTmdbId: Int? = null

    /** Reads [seasonContentId]'s gaps once, then the series' request detail when a request could be offered. */
    fun load(seasonContentId: String, seriesTmdbId: Int?) {
        if (seasonContentId.isBlank() || seasonContentId in _state.value.unavailable || !loading.add(seasonContentId)) return
        scope.launch {
            try {
                if (available == null) {
                    available = (catalog.unavailableEpisodesAvailable() as? ApiResult.Success)?.data == true
                }
                if (available != true) return@launch
                val episodes = (catalog.getUnavailableEpisodes(seasonContentId, libraryId) as? ApiResult.Success)
                    ?.data?.episodes ?: return@launch
                _state.update { it.copy(unavailable = it.unavailable + (seasonContentId to episodes)) }
                if (episodes.isNotEmpty()) loadRequestDetail(seriesTmdbId)
            } finally {
                loading.remove(seasonContentId)
            }
        }
    }

    private suspend fun loadRequestDetail(seriesTmdbId: Int?) {
        val tmdb = seriesTmdbId?.takeIf { it > 0 } ?: return
        if (requestTmdbId == tmdb) return
        requestTmdbId = tmdb
        requestsFeature.isResolved.first { it }
        if (!requestsFeature.isEnabled.value || !requestsFeature.missingSeasonsRequestable.value) return
        val detail = (requests.detail(RequestMediaType.Series, tmdb) as? ApiResult.Success)?.data ?: return
        _state.update { it.copy(requestDetail = detail) }
    }

    fun dismissRequestError() = _state.update { it.copy(requestError = null) }

    /** Requests [seasonNumber] when its missing cards offer it, then re-reads the request detail. */
    fun request(seasonNumber: Int) {
        val current = _state.value
        val detail = current.requestDetail ?: return
        if (current.requestState(seasonNumber) != GapRequestState.Requestable) return
        _state.update { it.copy(pendingSeasons = it.pendingSeasons + seasonNumber, requestError = null) }
        scope.launch {
            val created = requests.create(
                CreateMediaRequest(
                    mediaType = detail.mediaType,
                    tmdbId = detail.tmdbId,
                    tvdbId = detail.tvdbId,
                    imdbId = detail.imdbId,
                    title = detail.title,
                    year = detail.year,
                    overview = detail.overview,
                    posterPath = detail.posterPath,
                    backdropPath = detail.backdropPath,
                    seasons = listOf(seasonNumber),
                ),
            )
            // As on the request page: say why, and leave the season
            // requestable so it can be tried again. The re-read settles a
            // create that may have reached the server without an answer.
            val error = when {
                created is ApiResult.Success -> null
                RequestMutationFailure.isUncertain(created) -> RequestActionMessage.UnconfirmedSubmit
                else -> RequestActionMessage.failure(created, SharedString.RequestSubmitFailed)
            }
            val refreshed = (requests.detail(detail.mediaType, detail.tmdbId) as? ApiResult.Success)?.data
            val settled = refreshed?.seasons?.any { it.seasonNumber == seasonNumber && it.requested } == true
            _state.update {
                it.copy(
                    pendingSeasons = it.pendingSeasons - seasonNumber,
                    requestedSeasons = if (created is ApiResult.Success) it.requestedSeasons + seasonNumber else it.requestedSeasons,
                    requestDetail = refreshed ?: it.requestDetail,
                    requestError = error.takeUnless { settled },
                )
            }
        }
    }
}
