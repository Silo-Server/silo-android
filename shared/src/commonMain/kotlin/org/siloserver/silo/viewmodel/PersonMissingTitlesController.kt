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
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.PersonMissingTitle
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.RequestReason
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.repository.applyingRequestEvent

/** Which filmography a person page shows. */
enum class PersonFilmographyView { InLibrary, Missing }

data class PersonMissingTitlesState(
    /** The server serves the read; the toggle also needs the person's TMDB ID ([showsToggle]). */
    val capabilityState: String? = null,
    val view: PersonFilmographyView = PersonFilmographyView.InLibrary,
    val isLoading: Boolean = false,
    /** The read failed; the page offers a retry. */
    val failed: Boolean = false,
    /** Null until a read lands. False: the person has no TMDB ID, so nothing can be listed. */
    val tmdbLinked: Boolean? = null,
    val items: List<PersonMissingTitle> = emptyList(),
    /** Titles whose Request is in flight, by [key]. */
    val requesting: Set<String> = emptySet(),
    /** The outcome of the last Request that needs saying (a failure or an unconfirmed send). */
    val actionMessage: RequestActionMessage? = null,
) {
    /**
     * Requests are off on the server: every card reads `requests_disabled`.
     * The page says so once, and the cards carry no badge for it.
     */
    val requestsOff: Boolean
        get() = items.any { it.result.request.reason == RequestReason.RequestsDisabled }

    fun showsToggle(person: Person?): Boolean = showsPersonMissingTitles(capabilityState, person)

    companion object {
        fun key(item: PersonMissingTitle): String = "${item.result.mediaType}-${item.result.tmdbId}"
    }
}

/**
 * The Not in library half of a person page, shared by the phone and TV view
 * models: the capability probe, the list read for the active media filter,
 * and one-tap requests through [RequestsRepository], so every other request
 * surface hears about them and this list hears about theirs.
 */
class PersonMissingTitlesController(
    private val scope: CoroutineScope,
    private val repository: RequestsRepository,
    private val personId: Long,
) {
    private val _state = MutableStateFlow(PersonMissingTitlesState())
    val state: StateFlow<PersonMissingTitlesState> = _state.asStateFlow()

    private var mediaType: String? = null
    private var loadJob: Job? = null
    private var generation = 0

    init {
        scope.launch {
            val capability = repository.personMissingTitlesCapability()
            _state.update { it.copy(capabilityState = (capability as? ApiResult.Success)?.data?.state) }
        }
        scope.launch {
            repository.lastUpdate.drop(1).filterNotNull().collect { event ->
                _state.update { state ->
                    val patched = state.items.map { it.copy(result = listOf(it.result).applyingRequestEvent(event).single()) }
                    state.copy(items = patched)
                }
            }
        }
    }

    /** Shows [view]; the missing list reads for [mediaType] (`movie`, `series`, or null for both). */
    fun show(view: PersonFilmographyView, mediaType: String?) {
        _state.update { it.copy(view = view, actionMessage = null) }
        val current = _state.value
        val stale = current.failed || (current.tmdbLinked == null && !current.isLoading) || mediaType != this.mediaType
        if (view == PersonFilmographyView.Missing && stale) load(mediaType)
    }

    /** The media filter changed; re-reads only while the missing list shows. */
    fun setMediaType(mediaType: String?) {
        if (_state.value.view == PersonFilmographyView.Missing) load(mediaType)
    }

    fun retry() = load(mediaType)

    private fun load(mediaType: String?) {
        this.mediaType = mediaType
        val run = ++generation
        loadJob?.cancel()
        _state.update { it.copy(isLoading = true, failed = false, items = emptyList(), tmdbLinked = null) }
        loadJob = scope.launch {
            val result = repository.personMissingTitles(personId, mediaType)
            if (run != generation) return@launch
            _state.update {
                when (result) {
                    is ApiResult.Success -> it.copy(isLoading = false, tmdbLinked = result.data.tmdbLinked, items = result.data.items)
                    else -> it.copy(isLoading = false, failed = true)
                }
            }
        }
    }

    /** One tap, no confirmation, as on the request page. */
    fun request(item: PersonMissingTitle) {
        val key = PersonMissingTitlesState.key(item)
        val state = _state.value
        if (key in state.requesting || !item.result.request.requestable) return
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
            // A success patches the card through the repository's broadcast.
            _state.update { current ->
                current.copy(
                    requesting = current.requesting - key,
                    actionMessage = when {
                        result is ApiResult.Success -> null
                        RequestMutationFailure.isUncertain(result) -> RequestActionMessage.UnconfirmedSubmit
                        else -> RequestActionMessage.failure(result, SharedString.RequestSubmitFailed)
                    },
                )
            }
            // Never resend after an uncertain outcome: read the list again to see what happened.
            if (result !is ApiResult.Success && RequestMutationFailure.isUncertain(result)) load(mediaType)
        }
    }

    companion object {
        /** The missing list's filter for a filmography filter key; only movies and series exist there. */
        fun mediaTypeFor(filterKey: String): String? = when (filterKey) {
            RequestMediaType.Movie -> RequestMediaType.Movie
            RequestMediaType.Series -> RequestMediaType.Series
            else -> null
        }
    }
}
