package org.siloserver.silo.android.ui.screens.people

import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.catalog.isReadingMediaType
import org.siloserver.silo.model.catalog.personWorksFiltersForMobile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.viewmodel.PersonMissingTitlesController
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
    /** The server types that prove the person has something under this filter; empty for one that always shows. */
    val checkedTypes: List<String> = listOfNotNull(mediaType),
    val clientPredicate: (BrowseItem) -> Boolean = { true },
) {
    All("all", CommonR.string.person_filter_all, null),
    Movies("movie", CommonR.string.person_filter_movies, "movie"),
    Series("series", CommonR.string.person_filter_series, "series"),
    Audiobooks("audiobook", CommonR.string.person_filter_audiobooks, "audiobook"),
    Music("music", CommonR.string.person_filter_music, "music"),
    Reading("reading", CommonR.string.person_filter_reading, null, listOf("ebook", "manga"), { isReadingMediaType(it.type) });

    companion object {
        fun fromKey(key: String): PersonMediaFilter? =
            values().firstOrNull { it.key == key }
    }
}

private val MobilePersonMediaFilters: List<PersonMediaFilter> =
    personWorksFiltersForMobile().mapNotNull { PersonMediaFilter.fromKey(it.key) }

/** The chips of the Not in library list, which holds only movies and series. */
val PersonMissingFilters: List<PersonMediaFilter> =
    listOf(PersonMediaFilter.All, PersonMediaFilter.Movies, PersonMediaFilter.Series)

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
    requestsRepository: RequestsRepository,
    requestsFeature: RequestsFeatureStore,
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

    /** The person's titles the library lacks. */
    val missingTitles = PersonMissingTitlesController(viewModelScope, requestsRepository, requestsFeature, personId)

    private var metadataRefreshJob: kotlinx.coroutines.Job? = null
    private var detailJob: kotlinx.coroutines.Job? = null
    private var detailGeneration = 0L
    private var refreshRequestedForPerson = false

    init { if (personId > 0L) reload() }

    private suspend fun current(run: Long, owner: AuthScopeSnapshot?): Boolean {
        val now = tokenManager?.snapshotCurrentScope()
        // Check the run after the suspendable authority lookup, immediately before publication.
        return run == detailGeneration && currentCoroutineContext().isActive &&
            (if (tokenManager == null) owner == null else owner != null && owner.isSameIdentityAs(now) &&
                owner.serverUrl == now?.serverUrl && owner.profileId == now?.profileId &&
                owner.profileToken == now?.profileToken && owner.credentialGenerationId == now?.credentialGenerationId)
    }

    fun reload() {
        missingTitles.refresh()
        val run = ++detailGeneration
        detailJob?.cancel()
        metadataRefreshJob?.cancel()
        _uiState.update { it.copy(isLoading = true, isRefreshingMetadata = false, error = null) }
        detailJob = viewModelScope.launch {
            val owner = tokenManager?.snapshotCurrentScope()
            if (!current(run, owner)) return@launch
            launch { checkFilters(run, owner) }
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

    fun applyFilter(filter: PersonMediaFilter) {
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
            var result: ApiResult<CatalogResponse>
            do {
                result = catalogRepository.getPersonItems(
                    personId = personId,
                    mediaType = filter.mediaType,
                    continuation = continuation,
                    limit = PersonWorksPageSize,
                )
                // Drop a stale response from a superseded filter selection so a
                // slower earlier load can't overwrite the newer one's results.
                if (gen != itemsGeneration) return@launch
                // Reading is picked out here, so a page can hold none of it:
                // read on until one does or the list ends.
                val page = (result as? ApiResult.Success)?.data
                continuation = page?.continuation ?: continuation
            } while (page != null && page.hasMore && page.items.none(filter.clientPredicate))
            when (result) {
                is ApiResult.Success -> {
                    continuation = result.data.continuation
                    val visibleItems = result.data.items.filter(filter.clientPredicate)
                    _uiState.update {
                        it.copy(
                            isLoadingItems = false,
                            items = if (reset) visibleItems else it.items + visibleItems,
                            // The server's total counts every type, not the ones picked out here.
                            totalItems = if (filter == PersonMediaFilter.Reading) 0 else result.data.total,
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

    /** Drops the chips of types the person has nothing in. A check that fails keeps its chip. */
    private suspend fun checkFilters(run: Long, owner: AuthScopeSnapshot?) {
        val checks = coroutineScope {
            MobilePersonMediaFilters.map { filter -> async { hasTitles(filter) } }.awaitAll()
        }
        if (!current(run, owner)) return
        val shown = MobilePersonMediaFilters.filterIndexed { index, _ -> checks[index] != false }
        _uiState.update { it.copy(availableFilters = shown) }
        if (_uiState.value.selectedFilter !in shown) applyFilter(PersonMediaFilter.All)
    }

    /** Null when the server didn't answer. */
    private suspend fun hasTitles(filter: PersonMediaFilter): Boolean? {
        if (filter.checkedTypes.isEmpty()) return true
        var answered = true
        for (type in filter.checkedTypes) {
            when (val result = catalogRepository.getPersonItems(personId = personId, mediaType = type, limit = 1)) {
                // The server ignores a type it doesn't know (music) and answers with every title.
                is ApiResult.Success -> if (result.data.items.any { it.type == type }) return true
                else -> answered = false
            }
        }
        return if (answered) false else null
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
