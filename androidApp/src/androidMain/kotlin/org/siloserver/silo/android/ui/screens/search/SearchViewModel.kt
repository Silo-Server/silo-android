package org.siloserver.silo.android.ui.screens.search

import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogBoxSet
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogQueryRule
import org.siloserver.silo.model.catalog.Person
import org.siloserver.silo.model.navigation.holdsAudiobooks
import org.siloserver.silo.model.navigation.mobileMediaModeCapabilities
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.isExpiredCursor
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.searchPeopleForQuery
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.repository.BOX_SET_SEARCH_GRACE_MILLIS
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import androidx.annotation.StringRes
import org.siloserver.silo.common.R as CommonR

/**
 * What a phone search looks for. The server applies each filter, so its count
 * and its pages are for that filter alone.
 */
enum class MobileSearchMediaType(
    @StringRes val label: Int,
    /**
     * The server's media types this filter covers; empty searches everything.
     * People are searched in the same types.
     */
    val types: List<String> = emptyList(),
) {
    All(CommonR.string.search_filter_all),
    Movies(CommonR.string.search_filter_movies, listOf("movie")),
    Series(CommonR.string.search_filter_series, listOf("series")),
    Audiobooks(CommonR.string.search_filter_audiobooks, listOf("audiobook")),
    Reading(CommonR.string.search_filter_reading, listOf("ebook", "manga"));

    companion object {
        /** Routes keep the names of the older, wider filters. */
        fun fromRouteValue(value: String?): MobileSearchMediaType? =
            when (value?.trim()?.lowercase()) {
                "audio" -> Audiobooks
                "reading" -> Reading
                "all", "video" -> All
                else -> null
            }

        /** The filters that can find something in [libraries]. */
        fun availableIn(libraries: List<UserLibrary>): List<MobileSearchMediaType> {
            val modes = libraries.mobileMediaModeCapabilities()
            return buildList {
                add(All)
                if (modes.hasVideo) {
                    add(Movies)
                    add(Series)
                }
                // Not every audio library: search has no music.
                if (libraries.any { it.holdsAudiobooks }) add(Audiobooks)
                if (modes.hasReading) add(Reading)
            }
        }
    }
}

/**
 * The rules that narrow a search beyond one named type. Several types go as
 * rules, any of which may match. With audiobooks hidden, All leaves out the
 * books that are only audiobooks, so a book that is also an ebook is still
 * found, as are episodes, ebooks and manga.
 */
private fun MobileSearchMediaType.queryGroups(showAudiobooks: Boolean): List<CatalogQueryGroup> = when {
    types.size > 1 -> listOf(CatalogQueryGroup(match = "any", rules = types.map { CatalogQueryRule("type", "is", it) }))
    types.isEmpty() && !showAudiobooks -> listOf(
        CatalogQueryGroup(match = "any", rules = listOf(CatalogQueryRule("type", "is_not", "audiobook"), CatalogQueryRule("type", "is", "ebook"))),
    )
    else -> emptyList()
}

/**
 * People-search scopes for each filter: audiobook people are authors and
 * narrators, so hiding audiobooks searches the other types by name. "video" is
 * movies and series only; "episode" keeps guest stars.
 */
internal fun MobileSearchMediaType.peopleMediaScopes(showAudiobooks: Boolean): List<String?> =
    types.ifEmpty { if (showAudiobooks) listOf(null) else listOf("video", "episode", "ebook", "manga") }

/** Box sets are movies; filters without movies leave them out. */
internal val MobileSearchMediaType.includesBoxSets: Boolean
    get() = this == MobileSearchMediaType.All || this == MobileSearchMediaType.Movies

/**
 * UI state for the search screen.
 */
data class SearchUiState(
    val query: String = "",
    val mediaType: MobileSearchMediaType = MobileSearchMediaType.All,
    /** The filters this profile's libraries can answer; see [offeredMediaTypes]. */
    val availableMediaTypes: List<MobileSearchMediaType> = MobileSearchMediaType.entries.toList(),
    val showAudiobooks: Boolean = true,
    val isSearching: Boolean = false,
    val results: List<BrowseItem> = emptyList(),
    /** Box sets matching the query, shown first, ahead of the movies themselves. */
    val boxSets: List<CatalogBoxSet> = emptyList(),
    /** Cast and crew matching the query, shown above the title results. */
    val people: List<Person> = emptyList(),
    /** True until the current query's people lookup answers. */
    val isLoadingPeople: Boolean = false,
    val hasMore: Boolean = false,
    val total: Int = 0,
    val totalExact: Boolean = false,
    val searchDiagnostics: org.siloserver.silo.network.apiv2.CatalogSearchDiagnosticsV2? = null,
    val error: UiText? = null,
    /** A later page failed; the results stay and paging can be retried. */
    val loadMoreError: UiText? = null,
    val hasSearched: Boolean = false,
) {
    val offeredMediaTypes: List<MobileSearchMediaType>
        get() = if (showAudiobooks) availableMediaTypes else availableMediaTypes - MobileSearchMediaType.Audiobooks
}

/**
 * ViewModel for the search screen.
 *
 * Performs real-time search with 300ms debounce as the user types.
 * Results are loaded in a grid with the same [BrowseItem] model as browse.
 */
@OptIn(FlowPreview::class)
class SearchViewModel(
    private val catalogRepository: CatalogRepository,
    showAudiobooks: Flow<Boolean> = flowOf(true),
) : ViewModel() {
    /** Access changes this ViewModel has applied, kept while its screen is away. */
    val accessChanges = org.siloserver.silo.network.AccessChangeCursor()

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private val _queryFlow = MutableStateFlow("")

    private var continuation: CatalogContinuationV2? = null
    private var peopleJob: Job? = null
    private var searchGeneration = 0L
    private val pageSize = 60

    /**
     * Some library this profile sees has box sets on. Servers without box
     * sets report none, so search never asks them for any.
     */
    private var boxSetsAvailable = false

    /** The query the newest search ran for, so [setBoxSetsAvailable] re-runs only a search already made. */
    private var lastSearchedQuery: String? = null

    /**
     * A voice query that [onVoiceQuery] already searched for immediately. The
     * debounced collector consumes and skips it once so the same query is not
     * requested twice.
     */
    private var pendingVoiceQuery: String? = null

    init {
        viewModelScope.launch { showAudiobooks.distinctUntilChanged().collect(::onShowAudiobooksChanged) }
        // Debounce search queries
        viewModelScope.launch {
            _queryFlow
                .debounce(300)
                .distinctUntilChanged()
                .collectLatest { query ->
                    if (query.isNotBlank() && query == pendingVoiceQuery) {
                        pendingVoiceQuery = null
                        return@collectLatest
                    }
                    if (query.isBlank()) {
                        peopleJob?.cancel()
                        _uiState.update {
                            it.copy(
                                query = query,
                                results = emptyList(),
                                boxSets = emptyList(),
                                people = emptyList(),
                                isLoadingPeople = false,
                                hasMore = false,
                                total = 0,
                                isSearching = false,
                                error = null,
                                loadMoreError = null,
                                hasSearched = false,
                            )
                        }
                    } else {
                        performSearch(query, reset = true)
                    }
                }
        }
    }

    /**
     * Called as the user types in the search field.
     */
    fun onQueryChanged(query: String) {
        // Typing supersedes any voice query still waiting to be skipped by the
        // debounce, so a later identical keystroke run is searched normally.
        pendingVoiceQuery = null
        _uiState.update { it.copy(query = query) }
        _queryFlow.value = query
    }

    /**
     * Accepts a query dictated through speech recognition. Unlike typing, the
     * user has already committed to the phrase, so this searches immediately
     * instead of waiting out the debounce window.
     */
    fun onVoiceQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        pendingVoiceQuery = trimmed
        _uiState.update { it.copy(query = trimmed) }
        _queryFlow.value = trimmed
        viewModelScope.launch { performSearch(trimmed, reset = true) }
    }

    /**
     * Re-runs the current query after a failure.
     */
    fun retry() {
        val query = _uiState.value.query
        if (query.isBlank()) return
        viewModelScope.launch { performSearch(query, reset = true) }
    }

    /**
     * Clears the search query and results.
     */
    fun clearSearch() {
        pendingVoiceQuery = null
        peopleJob?.cancel()
        _uiState.update {
            it.copy(
                query = "",
                isSearching = false,
                results = emptyList(),
                boxSets = emptyList(),
                people = emptyList(),
                isLoadingPeople = false,
                hasMore = false,
                total = 0,
                error = null,
                loadMoreError = null,
                hasSearched = false,
            )
        }
        _queryFlow.value = ""
    }

    /** Whether any library this profile sees has box sets on; see [boxSetsAvailable]. */
    fun setBoxSetsAvailable(available: Boolean) {
        if (available == boxSetsAvailable) return
        boxSetsAvailable = available
        // A query still waiting out the debounce gets box sets when it runs.
        val query = _uiState.value.query
        if (query.isNotBlank() && query == lastSearchedQuery) viewModelScope.launch { performSearch(query, reset = true) }
    }

    fun setAvailableMediaTypes(types: List<MobileSearchMediaType>) {
        val previous = _uiState.value.mediaType
        _uiState.update { it.copy(availableMediaTypes = types).withOfferedMediaType() }
        if (_uiState.value.mediaType != previous) searchAgain()
    }

    /** Show Audiobooks changes what every search but a narrower one may find. */
    private fun onShowAudiobooksChanged(show: Boolean) {
        val previous = _uiState.value
        if (show == previous.showAudiobooks) return
        _uiState.update { it.copy(showAudiobooks = show).withOfferedMediaType() }
        if (previous.mediaType in setOf(MobileSearchMediaType.All, MobileSearchMediaType.Audiobooks)) searchAgain()
    }

    private fun SearchUiState.withOfferedMediaType() =
        if (mediaType in offeredMediaTypes) this else copy(mediaType = MobileSearchMediaType.All)

    private fun searchAgain() {
        val query = _uiState.value.query
        if (query.isNotBlank()) viewModelScope.launch { performSearch(query, reset = true) }
    }

    fun onMediaTypeChanged(mediaType: MobileSearchMediaType) {
        val current = _uiState.value
        if (mediaType == current.mediaType || mediaType !in current.offeredMediaTypes) return
        _uiState.update { it.copy(mediaType = mediaType) }
        if (current.query.isNotBlank()) {
            viewModelScope.launch { performSearch(current.query, reset = true) }
        }
    }

    fun selectInitialMediaType(mediaType: MobileSearchMediaType?) {
        if (mediaType == null) return
        val current = _uiState.value
        if (current.query.isNotBlank()) return
        if (mediaType !in current.offeredMediaTypes) return
        _uiState.update { it.copy(mediaType = mediaType) }
    }

    /**
     * Loads more results for the current query.
     */
    fun loadMore() {
        val current = _uiState.value
        if (current.error != null || current.isSearching || !current.hasMore || current.query.isBlank()) return
        viewModelScope.launch {
            performSearch(current.query, reset = continuation == null)
        }
    }

    /**
     * Looks up people alongside the title search. It runs on its own so a slow
     * or failed people lookup never holds back or fails the title results.
     * The previous query's people are cleared first so they never sit beside
     * the new query's titles.
     */
    private fun searchPeople(query: String, mediaType: MobileSearchMediaType) {
        peopleJob?.cancel()
        _uiState.update { it.copy(people = emptyList(), isLoadingPeople = true) }
        peopleJob = viewModelScope.launch {
            val people = catalogRepository.searchPeopleForQuery(query, mediaType.peopleMediaScopes(_uiState.value.showAudiobooks))
            // Cancellation surfaces as an empty answer, not an exception.
            if (!isActive) return@launch
            val latest = _uiState.value
            if (latest.query != query || latest.mediaType != mediaType) return@launch
            _uiState.update { it.copy(people = people, isLoadingPeople = false) }
        }
    }

    private suspend fun performSearch(query: String, reset: Boolean) {
        // A new search makes every earlier one's answer obsolete, even for the
        // same query: a re-run after an access change must not be overwritten
        // by the older request's results. Loading more continues the newest.
        val generation = if (reset) ++searchGeneration else searchGeneration
        if (reset) lastSearchedQuery = query
        val requestedMediaType = _uiState.value.mediaType
        val showAudiobooks = _uiState.value.showAudiobooks

        _uiState.update { it.copy(isSearching = true, error = null, loadMoreError = null) }
        if (reset) searchPeople(query, requestedMediaType)
        // Box sets answer beside the first page and land with it, so the grid
        // does not shift under the viewer when they arrive.
        val boxSetsRequest = if (reset && boxSetsAvailable && requestedMediaType.includesBoxSets) {
            viewModelScope.async { catalogRepository.searchBoxSets(query) }
        } else {
            null
        }

        // The box set request ends with the search, whether a newer query or a
        // cleared field replaces it, it fails, or it answers.
        try {
            val result = catalogRepository.browse(
                source = "query",
                query = query,
                mediaType = requestedMediaType.types.singleOrNull(),
                queryGroups = requestedMediaType.queryGroups(showAudiobooks),
                continuation = if (reset) null else continuation,
                limit = pageSize,
            )
            val latest = _uiState.value
            if (generation != searchGeneration || latest.query != query || latest.mediaType != requestedMediaType) return

            when (result) {
                is ApiResult.Success -> {
                    val response = result.data
                    // Box sets only add to the titles, so a slow answer never holds them
                    // back for long: past the grace period this query shows none.
                    val boxSets = withTimeoutOrNull(BOX_SET_SEARCH_GRACE_MILLIS) { boxSetsRequest?.await() }.orEmpty()
                    val current = _uiState.value
                    if (generation != searchGeneration || current.query != query || current.mediaType != requestedMediaType) return
                    continuation = response.continuation
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            results = if (reset) response.items else it.results + response.items,
                            boxSets = if (reset) boxSets else it.boxSets,
                            hasMore = response.hasMore && response.items.isNotEmpty(),
                            total = response.total,
                            totalExact = response.totalExact == true,
                            searchDiagnostics = response.searchDiagnostics,
                            error = null,
                            hasSearched = true,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    if (result.isExpiredCursor) continuation = null
                    val message = result.errorText(CommonR.string.search_failed)
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            error = message.takeIf { reset },
                            loadMoreError = message.takeUnless { reset },
                            hasSearched = true,
                        )
                    }
                }
            }
        } finally {
            boxSetsRequest?.cancel()
        }
    }
}
