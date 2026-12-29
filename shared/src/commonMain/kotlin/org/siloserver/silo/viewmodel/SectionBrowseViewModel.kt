package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.book.inListOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.catalog.matchesLibraryMediaScope
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.repository.PinnableCollection
import org.siloserver.silo.repository.ProfileHomeLayoutRepository
import org.siloserver.silo.repository.SectionRepository

/** Which row a section page shows. */
data class SectionBrowseArgs(
    val sectionId: String,
    val title: String,
    /** The library page the row sits on; null for a Home row. */
    val libraryId: Int? = null,
    /** A mixed library's Movies or Series view keeps the row's filter on its page. */
    val mediaScope: String? = null,
    /** The row shows one collection's titles, so its page can shuffle them. */
    val isCollection: Boolean = false,
)

data class SectionBrowseUiState(
    val items: List<BrowseItem> = emptyList(),
    val isLoading: Boolean = true,
    val isLoadingMore: Boolean = false,
    /** The viewer pulled the page down; its titles stay until the new first page arrives. */
    val isRefreshing: Boolean = false,
    val hasMore: Boolean = false,
    /** The first page failed; the page shows this with a retry. */
    val error: UiText? = null,
    /** A later page failed; the items stay and paging can be retried. */
    val loadMoreError: UiText? = null,
    /** The server answered 404: the row was removed, hidden, or is no longer visible to this profile. */
    val unavailable: Boolean = false,
    /** The collection the page can shuffle, once known. */
    val collection: PinnableCollection? = null,
)

/**
 * A Home or library row's full page ("Explore all"): pages the row through
 * the catalog's `source=section` read. The acting profile is captured on the
 * first page and every later page is read for it, so a profile switch ends
 * the paging instead of mixing two profiles' rows.
 */
class SectionBrowseViewModel(
    private val repository: SectionRepository,
    private val layout: ProfileHomeLayoutRepository,
    val args: SectionBrowseArgs,
    /** Platform filter on top of [SectionBrowseArgs.mediaScope] (TV hides reading items). */
    private val itemFilter: (BrowseItem) -> Boolean = { true },
) : ViewModel() {
    private val state = MutableStateFlow(SectionBrowseUiState())
    val uiState: StateFlow<SectionBrowseUiState> = state.asStateFlow()

    private var owner: AuthScopeSnapshot? = null
    private var continuation: CatalogContinuationV2? = null
    private var generation = 0
    private var job: Job? = null
    private var collectionJob: Job? = null

    init {
        load(reset = true)
    }

    fun retry() = load(reset = true)

    /** Read the row again from its first page. As on Home, a failed read leaves the titles as they were. */
    fun refresh() {
        if (state.value.isLoading || state.value.isRefreshing) return
        load(reset = true, keepTitles = true)
    }

    fun loadMore() {
        val current = state.value
        if (current.isLoading || current.isLoadingMore || !current.hasMore || current.unavailable) return
        if (job?.isActive == true) return
        load(reset = false)
    }

    private fun keep(item: BrowseItem) =
        item.matchesLibraryMediaScope(args.mediaScope) && itemFilter(item)

    /**
     * The section read doesn't name the row's collection, so it comes from the
     * profile's layout. A failed read only leaves Shuffle out. A Movies or
     * Series view offers none: a shuffle has no media type.
     */
    private fun findCollection(scope: AuthScopeSnapshot) {
        if (!args.isCollection || args.mediaScope != null) return
        collectionJob = viewModelScope.launch {
            // The row may show another collection by now, so a failed read drops the old one.
            val found = layout.rowCollection(scope, args.libraryId, args.sectionId).getOrNull()
            state.update { it.copy(collection = found) }
        }
    }

    private fun load(reset: Boolean, keepTitles: Boolean = false) {
        if (reset) {
            generation++
            job?.cancel()
            collectionJob?.cancel()
            if (keepTitles) {
                state.update { it.copy(isRefreshing = true, isLoadingMore = false) }
            } else {
                continuation = null
                owner = null
                state.value = SectionBrowseUiState(isLoading = true)
            }
        } else {
            state.update { it.copy(isLoadingMore = true, loadMoreError = null) }
        }
        val requestGeneration = generation
        job = viewModelScope.launch {
            val scope = owner ?: repository.captureHomeAuthority()
            if (requestGeneration != generation) return@launch
            if (scope == null) {
                state.update { it.copy(isLoading = false, isLoadingMore = false, isRefreshing = false, error = UiText.Key(SharedString.RowSignedOut)) }
                return@launch
            }
            owner = scope
            if (reset) findCollection(scope)
            var cursor = if (reset) null else continuation
            while (true) {
                val result = repository.getSectionCatalogItems(args.libraryId, args.sectionId, scope, cursor)
                if (requestGeneration != generation) return@launch
                when (result) {
                    is ApiResult.Success -> {
                        val page = result.data
                        val added = page.items.filter(::keep).inListOf(args.mediaScope)
                        cursor = page.continuation
                        // A refresh that fails later must still page on from the old titles.
                        if (!keepTitles) continuation = cursor
                        val more = page.hasMore && cursor != null
                        // A filtered page can come back empty; read on until a
                        // card matches or the row ends, since neither grid can
                        // page past a load that added nothing.
                        if (more && added.isEmpty()) continue
                        continuation = cursor
                        state.update { current ->
                            current.copy(
                                items = (if (reset) added else current.items + added).distinctBy { it.contentId },
                                isLoading = false,
                                isLoadingMore = false,
                                isRefreshing = false,
                                hasMore = more,
                                error = null,
                                loadMoreError = null,
                            )
                        }
                        return@launch
                    }
                    is ApiResult.Error, is ApiResult.NetworkError -> {
                        val notFound = result is ApiResult.Error && result.code == 404
                        val message = result.errorText(SharedString.RowLoadFailed)
                        if (notFound) collectionJob?.cancel()
                        state.update { current ->
                            when {
                                notFound -> current.copy(isLoading = false, isLoadingMore = false, isRefreshing = false, hasMore = false, unavailable = true, collection = null)
                                keepTitles -> current.copy(isRefreshing = false)
                                reset -> current.copy(isLoading = false, error = message)
                                else -> current.copy(isLoadingMore = false, loadMoreError = message)
                            }
                        }
                        return@launch
                    }
                }
            }
        }
    }
}
