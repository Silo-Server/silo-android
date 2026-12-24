package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.RequestActionHold
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.model.request.applyingFollowUpdate
import org.siloserver.silo.model.request.toCreateMediaRequest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.RequestEvent
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.repository.applyingRequestEvent

/** Which filmography a person page shows. */
enum class PersonFilmographyView { InLibrary, Missing }

data class PersonMissingTitlesState(
    /** The server lists a person's missing titles for this profile. */
    val offered: Boolean = false,
    val view: PersonFilmographyView = PersonFilmographyView.InLibrary,
    /** `movie`, `series`, or null for both. */
    val mediaType: String? = null,
    val items: List<RequestMediaResult> = emptyList(),
    val isLoading: Boolean = false,
    val hasMore: Boolean = false,
    /** The last page read failed; what loaded before it stays. */
    val failed: Boolean = false,
    /** Titles whose Request is out or unconfirmed, by [RequestMediaResult.key]. */
    val requesting: Set<String> = emptySet(),
    val actionMessage: RequestActionMessage? = null,
) {
    /** The switch needs a person the server can look up on TMDB. */
    fun showsSwitch(person: Person): Boolean = offered && !person.tmdbId.isNullOrBlank()

    fun showsList(person: Person): Boolean = showsSwitch(person) && view == PersonFilmographyView.Missing
}

/**
 * The Not in library half of a person page, on phone and TV: the person's
 * titles the library lacks, read page by page. It exists only while this
 * profile can use requests, so it closes as soon as the server says otherwise.
 * The page calls [refresh] when it opens; nothing is read before that.
 */
class PersonMissingTitlesController(
    private val scope: CoroutineScope,
    private val repository: RequestsRepository,
    private val requestsFeature: RequestsFeatureStore,
    private val personId: Long,
) {
    private val _state = MutableStateFlow(PersonMissingTitlesState())
    val state: StateFlow<PersonMissingTitlesState> = _state.asStateFlow()

    private var capabilityJob: Job? = null
    private var pageJob: Job? = null
    private var cursor: String? = null
    /** Requests that landed while the current page read is out, which its page may not know about. */
    private val landed = mutableListOf<RequestEvent>()

    init {
        // Requests turned on or off, for the server or this profile, or a
        // switch of profile or server, which resets the feature.
        scope.launch {
            requestsFeature.isEnabled.drop(1).collect { enabled ->
                if (enabled) checkCapability() else close()
            }
        }
        scope.launch {
            repository.lastUpdate.drop(1).filterNotNull().collect { event ->
                landed += event
                _state.update { it.copy(items = it.items.applyingRequestEvent(event)) }
            }
        }
        scope.launch {
            repository.lastFollow.drop(1).filterNotNull().collect { event ->
                _state.update { it.copy(items = it.items.applyingFollowUpdate(event)) }
            }
        }
    }

    /** Reads the capability, and the list again now if it shows or when it next does. */
    fun refresh() {
        checkCapability()
        clear()
        if (_state.value.view == PersonFilmographyView.Missing) readPages()
    }

    fun show(view: PersonFilmographyView) {
        if (view == _state.value.view) return
        _state.update { it.copy(view = view) }
        if (view == PersonFilmographyView.Missing && _state.value.items.isEmpty()) restart()
    }

    fun select(mediaType: String?) {
        if (mediaType == _state.value.mediaType) return
        _state.update { it.copy(mediaType = mediaType) }
        restart()
    }

    /** Reads the next page, or tries a failed one again. */
    fun loadMore() {
        val state = _state.value
        if (state.isLoading || !(state.hasMore || state.failed)) return
        if (cursor == null) restart() else readPages()
    }

    /**
     * One tap, no confirmation. As on the request page, a lost answer holds the
     * title until a read shows the request or [RequestActionHold.Lifetime] ends.
     */
    fun request(item: RequestMediaResult) {
        if (item.key in _state.value.requesting) return
        _state.update { it.copy(requesting = it.requesting + item.key, actionMessage = null) }
        scope.launch {
            // A success reaches the card through the repository's broadcast.
            val result = repository.create(item.toCreateMediaRequest())
            if (result !is ApiResult.Success) {
                val uncertain = RequestMutationFailure.isUncertain(result)
                val message = if (uncertain) {
                    RequestActionMessage.UnconfirmedSubmit
                } else {
                    RequestActionMessage.failure(result, SharedString.RequestSubmitFailed)
                }
                _state.update { it.copy(actionMessage = message) }
                // The title's own page says whether it is requested after all.
                if (readRequestState(item) && uncertain) {
                    delay(RequestActionHold.Lifetime)
                    readRequestState(item)
                }
            }
            _state.update { it.copy(requesting = it.requesting - item.key) }
        }
    }

    fun dismissMessage() = _state.update { it.copy(actionMessage = null) }

    /** Puts the server's current request state on [item]'s card; true while it can still be requested. */
    private suspend fun readRequestState(item: RequestMediaResult): Boolean {
        val detail = (repository.detail(item.mediaType, item.tmdbId) as? ApiResult.Success)?.data ?: return true
        _state.update { state ->
            state.copy(
                items = state.items.map {
                    if (it.key != item.key) it else it.copy(
                        availability = detail.availability,
                        libraryContentId = detail.libraryContentId,
                        request = detail.request,
                    )
                },
            )
        }
        return detail.request.requestable
    }

    /** A failed read keeps the last answer. */
    private fun checkCapability() {
        capabilityJob?.cancel()
        capabilityJob = scope.launch {
            val capability = (repository.personMissingTitlesCapability() as? ApiResult.Success)?.data ?: return@launch
            // Request pages close while the app still thinks requests are off.
            if (capability.offered && requestsFeature.isKnownUnavailable.value) requestsFeature.refresh()
            if (capability.offered && !requestsFeature.isKnownUnavailable.value) _state.update { it.copy(offered = true) } else close()
        }
    }

    /** Back to the library view with nothing kept, and no switch until the server offers the list again. */
    private fun close() {
        capabilityJob?.cancel()
        pageJob?.cancel()
        cursor = null
        _state.value = PersonMissingTitlesState()
    }

    private fun clear() {
        pageJob?.cancel()
        cursor = null
        _state.update { it.copy(items = emptyList(), isLoading = false, hasMore = false, failed = false) }
    }

    private fun restart() {
        clear()
        readPages()
    }

    /** Reads on until a page adds a title or the list ends: a page can be empty, or repeat titles already shown. */
    private fun readPages() {
        _state.update { it.copy(isLoading = true, failed = false) }
        val mediaType = _state.value.mediaType
        pageJob = scope.launch {
            do {
                landed.clear()
                val result = repository.personMissingTitles(personId, mediaType, cursor)
                if (result !is ApiResult.Success) {
                    onRefused(result)
                    return@launch
                }
                val before = _state.value.items
                val page = landed.fold(result.data.items) { items, event -> items.applyingRequestEvent(event) }
                val items = (before + page).distinctBy { it.key }
                cursor = result.data.page.nextCursor
                _state.update { it.copy(items = items, hasMore = cursor != null) }
            } while (items.size == before.size && cursor != null)
            _state.update { it.copy(isLoading = false) }
        }
    }

    private fun onRefused(result: ApiResult<*>) {
        if (RequestsRepository.isRefusedAsRequestsOff(result)) {
            close()
            checkCapability()
            return
        }
        // A refused cursor never reads again: trying again starts from the top.
        if (result is ApiResult.Error && result.error == "invalid_cursor") cursor = null
        _state.update { it.copy(isLoading = false, failed = true) }
    }
}
