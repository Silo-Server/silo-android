package org.siloserver.silo.android.ui.screens.people

import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.catalog.isReadingMediaType
import org.siloserver.silo.model.catalog.personWorksFiltersForMobile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.PersonMissingTitle
import org.siloserver.silo.viewmodel.PersonFilmographyView
import org.siloserver.silo.viewmodel.PersonMissingTitlesController
import org.siloserver.silo.viewmodel.PersonMissingTitlesState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR

private const val PersonWorksPageSize = 60

enum class PersonMediaFilter(
    val key: String,
    @StringRes val title: Int,
    val mediaType: String?,
    val clientPredicate: (BrowseItem) -> Boolean = { true },
) {
    All("all", CommonR.string.person_filter_all, null),
    Movies("movie", CommonR.string.person_filter_movies, "movie"),
    Series("series", CommonR.string.person_filter_tv, "series"),
    Audiobooks("audiobook", CommonR.string.person_filter_audiobooks, "audiobook"),
    Music("music", CommonR.string.person_filter_music, "music"),
    Reading("reading", CommonR.string.person_filter_reading, null, { isReadingMediaType(it.type) });

    companion object {
        fun fromKey(key: String): PersonMediaFilter? =
            values().firstOrNull { it.key == key }
    }
}

private val MobilePersonMediaFilters: List<PersonMediaFilter> =
    personWorksFiltersForMobile().mapNotNull { PersonMediaFilter.fromKey(it.key) }

/** The filters the Not in library list offers: it holds only movies and series. */
val PersonMissingFilters: List<PersonMediaFilter> =
    listOf(PersonMediaFilter.All, PersonMediaFilter.Movies, PersonMediaFilter.Series)

/** The chip for the missing list's own filter, which the shared controller keeps. */
val PersonMissingTitlesState.selectedFilter: PersonMediaFilter
    get() = PersonMissingFilters.firstOrNull { PersonMissingTitlesController.mediaTypeFor(it.key) == mediaType } ?: PersonMediaFilter.All

data class PersonDetailUiState(
    val isLoading: Boolean = true,
    val person: Person? = null,
    val items: List<BrowseItem> = emptyList(),
    val isLoadingItems: Boolean = false,
    val selectedFilter: PersonMediaFilter = PersonMediaFilter.All,
    val availableFilters: List<PersonMediaFilter> = MobilePersonMediaFilters,
    val totalItems: Int = 0,
    val hasMore: Boolean = false,
    val pagingError: UiText? = null,
    val error: UiText? = null,
    /** True while the server-side metadata refresh poll is running (iOS
     *  isRefreshingMetadata — drives the "Loading metadata" pill). */
    val isRefreshingMetadata: Boolean = false,
)

/**
 * Loads viewer person detail and their paginated works.
 */
class PersonDetailViewModel(
    private val catalogRepository: CatalogRepository,
    savedStateHandle: SavedStateHandle,
    private val tokenManager: TokenManager? = null,
    requestsRepository: RequestsRepository? = null,
    requestsFeature: RequestsFeatureStore? = null,
) : ViewModel() {

    private val personId: Long =
        when (val raw = savedStateHandle.get<Any?>("personId")) {
            is Long -> raw
            is Int -> raw.toLong()
            is String -> raw.toLongOrNull() ?: 0L
            else -> 0L
        }

    private val _uiState = MutableStateFlow(PersonDetailUiState())
    val uiState: StateFlow<PersonDetailUiState> = _uiState.asStateFlow()

    /** The Not in library list; absent without a requests repository (tests). */
    private val missing: PersonMissingTitlesController? = requestsRepository
        ?.takeIf { personId > 0L }
        ?.let { PersonMissingTitlesController(viewModelScope, it, personId, requestsFeature) }
    val missingState: StateFlow<PersonMissingTitlesState> = missing?.state ?: MutableStateFlow(PersonMissingTitlesState())

    /**
     * Switches between the library filmography and the titles the library
     * lacks. Each view keeps its own filter; the missing list knows only
     * movies and series.
     */
    fun showView(view: PersonFilmographyView) {
        missing?.show(view)
    }

    fun retryMissing() { missing?.retry() }
    fun retryMissingRequests() { missing?.retryRequestsCheck() }

    fun loadMoreMissing() { missing?.loadMore() }

    fun requestMissing(item: PersonMissingTitle) { missing?.request(item) }

    fun dismissMissingMessage() { missing?.dismissMessage() }

    private var metadataRefreshJob: kotlinx.coroutines.Job? = null
    private var detailJob: kotlinx.coroutines.Job? = null
    private var detailGeneration = 0L
    private var refreshRequestedForPerson = false

    // The Not in library controller asks its own first questions as it starts.
    init { if (personId > 0L) reload(refreshMissing = false) }

    private suspend fun current(run: Long, owner: AuthScopeSnapshot?): Boolean {
        val now = tokenManager?.snapshotCurrentScope()
        // Check the run after the suspendable authority lookup, immediately before publication.
        return run == detailGeneration && currentCoroutineContext().isActive &&
            (if (tokenManager == null) owner == null else owner != null && owner.isSameIdentityAs(now) &&
                owner.serverUrl == now?.serverUrl && owner.profileId == now?.profileId &&
                owner.profileToken == now?.profileToken && owner.credentialGenerationId == now?.credentialGenerationId)
    }

    /**
     * Reads the person again, with the filmography and, with [refreshMissing]
     * (pull to refresh, Retry), the Not in library list and its status.
     */
    fun reload(refreshMissing: Boolean = true) {
        if (refreshMissing) missing?.refresh()
        val run = ++detailGeneration
        detailJob?.cancel()
        metadataRefreshJob?.cancel()
        _uiState.update { it.copy(isLoading = true, isRefreshingMetadata = false, error = null) }
        detailJob = viewModelScope.launch {
            val owner = tokenManager?.snapshotCurrentScope()
            if (!current(run, owner)) return@launch
            val result = if (owner != null) catalogRepository.getPerson(personId, owner) else catalogRepository.getPerson(personId)
            if (!current(run, owner)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            person = result.data,
                            error = null,
                        )
                    }
                    loadItems(_uiState.value.selectedFilter, reset = true)
                    scheduleMetadataRefreshIfNeeded(result.data, run, owner)
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = result.errorText(CommonR.string.person_error_loadFailed),
                        )
                    }
                }
                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = UiText.Res(CommonR.string.catalog_error_network),
                        )
                    }
                }
            }
        }
    }

    /** A filter chip press: it filters the list in view and leaves the other alone. */
    fun applyFilter(filter: PersonMediaFilter) {
        // The missing list takes the chip only while it shows: a person who
        // lost the TMDB link falls back to the library, whatever view was picked.
        val missingState = missing?.state?.value
        if (missing != null && missingState?.view == PersonFilmographyView.Missing && missingState.showsToggle(_uiState.value.person)) {
            missing.select(PersonMissingTitlesController.mediaTypeFor(filter.key))
            return
        }
        if (filter == _uiState.value.selectedFilter) return
        _uiState.update { it.copy(selectedFilter = filter, items = emptyList()) }
        loadItems(filter, reset = true)
    }

    private var itemsGeneration = 0
    private var continuation: CatalogContinuationV2? = null

    fun retryItems() = loadItems(_uiState.value.selectedFilter, reset = true)

    fun loadMoreIfNeeded() {
        val state = _uiState.value
        if (state.pagingError != null || !state.hasMore || state.isLoadingItems) return
        loadItems(state.selectedFilter, reset = false)
    }

    private fun resetPaging() {
        continuation = null
    }

    private fun loadItems(filter: PersonMediaFilter, reset: Boolean) {
        val gen = if (reset) ++itemsGeneration else itemsGeneration
        if (reset) resetPaging()
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingItems = true,
                    pagingError = null,
                    items = if (reset) emptyList() else it.items,
                    totalItems = if (reset) 0 else it.totalItems,
                    hasMore = if (reset) false else it.hasMore,
                )
            }
            val result = catalogRepository.getPersonItems(
                personId = personId,
                mediaType = filter.mediaType,
                continuation = continuation,
                limit = PersonWorksPageSize,
            )
            // Drop a stale response from a superseded filter selection so a
            // slower earlier load can't overwrite the newer one's results.
            if (gen != itemsGeneration) return@launch
            when (result) {
                is ApiResult.Success -> {
                    continuation = result.data.continuation
                    val visibleItems = result.data.items.filter(filter.clientPredicate)
                    _uiState.update {
                        it.copy(
                            isLoadingItems = false,
                            items = if (reset) visibleItems else it.items + visibleItems,
                            totalItems = result.data.total,
                            hasMore = result.data.hasMore,
                            pagingError = null,
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isLoadingItems = false,
                            pagingError = result.errorText(CommonR.string.person_error_worksFailed),
                        )
                    }
                }
                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isLoadingItems = false,
                            pagingError = UiText.Res(CommonR.string.catalog_error_network),
                        )
                    }
                }
            }
        }
    }

    /** One POST decision per view, followed only by bounded authorized detail reads. */
    private fun scheduleMetadataRefreshIfNeeded(person: Person, run: Long, owner: AuthScopeSnapshot?) {
        if (owner == null || !person.isMetadataIncomplete() || refreshRequestedForPerson) return
        refreshRequestedForPerson = true // Consumed even if dispatch/receipt is cancelled or uncertain.
        _uiState.update { it.copy(isRefreshingMetadata = true) }
        metadataRefreshJob = viewModelScope.launch {
            try {
                if (!current(run, owner)) return@launch
                if (catalogRepository.refreshPerson(personId, owner) !is ApiResult.Success) return@launch
                if (!current(run, owner)) return@launch
                var unchangedPolls = 0
                var previous = person
                val deadline = kotlin.time.TimeSource.Monotonic.markNow() + kotlin.time.Duration.parse("120s")
                // Keep both the elapsed window and a finite read count; HTTP has its own timeout.
                repeat(40) {
                    if (deadline.hasPassedNow()) return@launch
                    kotlinx.coroutines.delay(3_000)
                    if (deadline.hasPassedNow() || !current(run, owner)) return@launch
                    val result = catalogRepository.getPerson(personId, owner)
                    if (!current(run, owner)) return@launch
                    val updated = (result as? ApiResult.Success)?.data ?: return@launch
                    if (updated == previous) {
                        if (++unchangedPolls >= 5) return@launch // UI bound, not proof of queue completion.
                    } else {
                        unchangedPolls = 0
                        previous = updated
                        _uiState.update { it.copy(person = updated) }
                        if (!updated.isMetadataIncomplete()) return@launch
                    }
                }
            } finally {
                if (current(run, owner)) _uiState.update { it.copy(isRefreshingMetadata = false) }
            }
        }
    }

    private fun Person.isMetadataIncomplete(): Boolean =
        bio.isNullOrBlank() || photoUrl.isNullOrBlank() || birthDate.isNullOrBlank()
}
