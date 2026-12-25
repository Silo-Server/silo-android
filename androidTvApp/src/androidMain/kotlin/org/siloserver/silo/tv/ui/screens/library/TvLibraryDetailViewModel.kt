package org.siloserver.silo.tv.ui.screens.library

import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.model.navigation.isBooksLibraryType
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.viewmodel.localStateIds
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.detailedErrorText
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.catalog.sort.CatalogSortField
import org.siloserver.silo.catalog.sort.CatalogSortRelevance
import org.siloserver.silo.common.catalog.directionLabelRes
import org.siloserver.silo.common.catalog.labelRes
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.BrowsePrefsStore
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.catalog.BookGroup
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.catalog.isEpisodeItemType
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogQueryRule
import org.siloserver.silo.model.section.LibraryCollection
import org.siloserver.silo.model.section.LibraryCollectionsResponse
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.section.showsWholeList
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.isExpiredCursor
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.PersonalWriteIntent
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.tv.ui.components.isTvProgressRow
import org.siloserver.silo.viewmodel.HomeDismissal
import org.siloserver.silo.viewmodel.applyLocalStateOverlay
import org.siloserver.silo.tv.ui.util.tvCatalogMediaTypeFor
import org.siloserver.silo.tv.ui.util.visibleOnTv
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Library content sections committed by the Skyline cascade. The extra browse
 * variants are request presets over the same catalog grid, while Collections
 * and Recommended keep their dedicated surfaces.
 */
enum class TvLibraryTab {
    Recommended,
    Collections,
    Browse,
    Genres,
    Alphabet,
    RecentlyAdded,
    Authors,
    Series,
}

/**
 * One named or anonymous collections section as it should appear on screen,
 * in the order computed from `sort_order`. Mirrors tvOS
 * `LibraryCollectionSection` / the phone client's grouped collections. An
 * empty [name] renders without a group header (the ungrouped / flat bucket).
 */
data class TvCollectionSection(
    val name: String,
    // "regular" or "user_collections". User-created collections resolve via a
    // different catalog source (source=user_collection), so the click must
    // route them to the user-collection detail — otherwise the server rejects
    // the library_collection lookup with "Catalog source not found" (issue #69).
    val kind: String = "regular",
    val collections: List<LibraryCollection>,
)

/**
 * One entry in a TV sort panel: a catalog sort field, or one of the "keep the
 * source's own order" entries. Fields, names, and default directions come from
 * the shared [CatalogSortField] list, which mirrors the web client.
 */
data class TvLibrarySortOption(
    @StringRes val labelRes: Int,
    val wireValue: String,
    /** Null for the source-order entries, which send no sort. */
    val sortField: CatalogSortField?,
) {
    /** The sort key's name, as the sort pill and panel show it. */
    val label: String
        @Composable get() = stringResource(labelRes)

    /**
     * False for the "keep the source's own order" entries: they send no sort,
     * so there is no asc/desc to show, flip, or arrow.
     */
    val hasDirection: Boolean get() = sortField != null

    /** The direction a newly picked sort starts in (the server's natural direction for the field). */
    val defaultOrder: String get() = sortField?.defaultOrder ?: "asc"

    /** Short hint for the active direction ("A–Z", "Newest", ...; tvOS `directionLabel`). */
    @Composable
    fun directionLabel(order: String): String = stringResource(
        // The source-order entries have no direction to report.
        sortField?.directionLabelRes(order) ?: CommonR.string.library_direction_default,
    )

    companion object {
        /**
         * "Send no sort at all" — the server then keeps the source's intrinsic
         * order (a library collection's manual / MDBList / smart order). Only
         * offered where such an order exists ([availableForCollection]); the
         * Browse grid has none, so it never lists this.
         */
        val CollectionOrder = TvLibrarySortOption(CommonR.string.catalog_sort_collectionOrder, "", null)

        /**
         * The same "send no sort" behaviour for personal lists (favorites /
         * watchlist), where the stored order is most-recently-saved-first. It
         * has its own wire value rather than relabelling [CollectionOrder]: two
         * entries sharing the empty wire value would make [fromWire] and the
         * panel's current-selection lookup ambiguous. The personal query
         * builder maps it back to "no sort".
         */
        val ListOrder = TvLibrarySortOption(CommonR.string.catalog_sort_recentlySaved, "__list_order", null)

        val Title = of(CatalogSortField.Title)
        val DateAdded = of(CatalogSortField.DateAdded)

        fun of(field: CatalogSortField, relevance: CatalogSortRelevance = CatalogSortRelevance.Any) =
            TvLibrarySortOption(field.labelRes(relevance), field.wireValue, field)

        /** The entry for a wire value; [fallback] when it names nothing this client knows. */
        fun fromWire(
            value: String,
            relevance: CatalogSortRelevance = CatalogSortRelevance.Any,
            fallback: TvLibrarySortOption = DateAdded,
        ): TvLibrarySortOption = when (value) {
            CollectionOrder.wireValue -> CollectionOrder
            ListOrder.wireValue -> ListOrder
            else -> CatalogSortField.fromWire(value)?.let { of(it, relevance) } ?: fallback
        }

        /**
         * Sort keys for a library's Browse grid, in the web client's order.
         * [mediaScope] is the mixed library side being browsed, if any;
         * [current] stays listed while it is the active sort.
         */
        fun availableFor(
            libraryType: String,
            mediaScope: String? = null,
            shownRatingSources: Set<String> = emptySet(),
            current: String? = null,
        ): List<TvLibrarySortOption> {
            val relevance = CatalogSortRelevance.forLibrary(libraryType, mediaScope ?: tvCatalogMediaTypeFor(libraryType))
            return CatalogSortField.options(
                relevance = relevance,
                includePersonalized = true,
                shownRatingSources = shownRatingSources,
                keep = CatalogSortField.fromWire(current),
            ).map { of(it, relevance) }
        }

        /**
         * Sort keys for a library collection's detail grid. Leads with
         * [CollectionOrder] because that is the collection's own curation and
         * the state the page opens in; the rest follow the owning library's
         * media type, so an audiobook collection offers Author/Narrator/Series
         * rather than the video-only rating and resolution keys. Per-viewer
         * sorts are left out: a library collection resolves without a viewer.
         */
        fun availableForCollection(
            libraryType: String,
            mediaScope: String? = null,
            shownRatingSources: Set<String> = emptySet(),
            current: String? = null,
        ): List<TvLibrarySortOption> {
            val relevance = CatalogSortRelevance.forLibrary(libraryType, mediaScope ?: tvCatalogMediaTypeFor(libraryType))
            return listOf(CollectionOrder) + CatalogSortField.options(
                relevance = relevance,
                includePersonalized = false,
                shownRatingSources = shownRatingSources,
                keep = CatalogSortField.fromWire(current),
            ).map { of(it, relevance) }
        }

        /**
         * Sort keys for a personal list (favorites / watchlist). Leads with
         * [ListOrder] — the stored order the list opens in. [DateAdded] here
         * means "date added to the list", which is what the server sorts
         * `added_at` by for these sources. Matches the web client's favorites
         * and watchlist pages: every field except the per-viewer ones.
         */
        fun availableForPersonalList(
            shownRatingSources: Set<String> = emptySet(),
            current: String? = null,
        ): List<TvLibrarySortOption> = listOf(ListOrder) + CatalogSortField.options(
            relevance = CatalogSortRelevance.Any,
            includePersonalized = false,
            shownRatingSources = shownRatingSources,
            keep = CatalogSortField.fromWire(current),
        ).map { of(it) }
    }
}

data class TvLibraryBrowseFilter(
    val genre: String? = null,
    val namePrefix: String? = null,
    // Default to newest-first (added_at), matching the global browse + the
    // shared CatalogRepository's default; TV previously diverged with Title.
    val sort: String = TvLibrarySortOption.DateAdded.wireValue,
    val order: String = "desc",
    val yearMin: Int? = null,
    val yearMax: Int? = null,
    val queryGroups: List<CatalogQueryGroup> = emptyList(),
    /** Multi-facet selections from the Browse filter panel (tvOS parity). */
    val facetSelection: TvCatalogFacetSelection = TvCatalogFacetSelection(),
)

class TvLibraryDetailViewModel(
    private val sectionRepository: SectionRepository,
    private val catalogRepository: CatalogRepository,
    private val libraryId: Int,
    private val libraryTitle: String,
    private val libraryType: String,
    private val mediaScope: String? = null,
    private val browsePrefs: BrowsePrefsStore? = null,
    catalogLanguage: org.siloserver.silo.domain.settings.CatalogLanguageRevision? = null,
    private val mediaActions: MediaActionsCoordinator? = null,
    private val userItemState: UserItemStatePort = NoOpUserItemStatePort,
) : ViewModel() {
    /** Access changes this ViewModel has applied, kept while its screen is away. */
    val accessChanges = org.siloserver.silo.network.AccessChangeCursor()

    data class UiState(
        val title: String,
        val libraryType: String,
        /** The mixed library side (`movie` / `series`) being browsed, if any. */
        val mediaScope: String? = null,
        val selectedTab: TvLibraryTab = TvLibraryTab.Recommended,
        val sections: List<ResolvedSection> = emptyList(),
        val membershipReadWitnesses: Set<MembershipActions.Intent> = emptySet(),
        val recommendedLoading: Boolean = true,
        val recommendedError: UiText? = null,
        val genres: List<String> = emptyList(),
        /** Full facet vocabulary for the Browse filter panel (lazy-loaded). */
        val facetOptions: org.siloserver.silo.model.catalog.CatalogFiltersResponse? = null,
        val filtersLoading: Boolean = true,
        val browseItems: List<BrowseItem> = emptyList(),
        val browseHasMore: Boolean = false,
        /** For an empty grid: false when the library itself is empty, true when filters hid everything, null when unknown (#451). */
        val browseLibraryHasItems: Boolean? = null,
        val browseLoading: Boolean = false,
        val browseLoadingMore: Boolean = false,
        val browseError: UiText? = null,
        /** A later Browse page failed; the titles stay and paging can be retried. */
        val browseLoadMoreError: UiText? = null,
        val browseFilter: TvLibraryBrowseFilter = TvLibraryBrowseFilter(),
        val audiobookGroups: List<BookGroup> = emptyList(),
        val audiobookGroupsHasMore: Boolean = false,
        val audiobookGroupsLoading: Boolean = false,
        val audiobookGroupsLoadingMore: Boolean = false,
        val audiobookGroupsError: UiText? = null,
        val audiobookGroupsLoadMoreError: UiText? = null,
        val selectedAudiobookGroup: BookGroup? = null,
        val collections: List<LibraryCollection> = emptyList(),
        val collectionSections: List<TvCollectionSection> = emptyList(),
        val collectionsLoading: Boolean = false,
        val collectionsError: UiText? = null,
        /** "Preserve sort & filters" for this library's Browse grid (default ON). */
        val preserveFilters: Boolean = true,
    )

    private val _uiState = MutableStateFlow(
        UiState(
            title = libraryTitle,
            libraryType = libraryType,
            mediaScope = mediaScope,
            preserveFilters = browsePrefs?.preserveEnabled(libraryId, mediaScope) ?: true,
        ),
    )
    private var recommendedOwner: AuthScopeSnapshot? = null
    private data class WatchedChange(val intent: PersonalWriteIntent, val watched: Boolean)
    private val pendingWatched = MutableStateFlow<Map<String, WatchedChange>>(emptyMap())
    private val pendingDismissals = mutableSetOf<String>()
    private val confirmedDismissals = mutableMapOf<String, SectionItem>()
    private var hasShownRecommended = false

    // Keep the server rows intact while a write is pending. A failed watched
    // change then reveals the latest read without undoing any other card.
    val uiState: StateFlow<UiState> = mediaActions?.let { coordinator ->
        val memberships = coordinator.memberships
        combine(_uiState, pendingWatched, memberships.actions, memberships.generation) { state, watched, actions, generation ->
            if (state.sections.isEmpty()) return@combine state
            if (recommendedOwner?.identityGeneration != generation) return@combine state.copy(sections = emptyList())
            if (state.selectedTab != TvLibraryTab.Recommended) return@combine state
            val changes = actions.values.mapNotNull { action ->
                action.baseline?.takeIf { it !in state.membershipReadWitnesses && memberships.current(action.intent) }
            }.groupBy { it.key.itemId }
            if (watched.isEmpty() && changes.isEmpty()) return@combine state
            state.copy(sections = state.sections.mapCards { item ->
                val pending = watched[item.contentId]?.takeIf { coordinator.isCurrent(it.intent) }
                val updated = pending?.let { item.withWatched(it.watched) } ?: item
                changes[item.stateId].orEmpty().fold(updated) { card, change ->
                    val userState = card.userState ?: MediaItemUserState()
                    when (change.key.kind) {
                        MembershipPort.Kind.FAVORITE -> card.copy(userState = userState.copy(isFavorite = change.present))
                        MembershipPort.Kind.WATCHLIST -> card.copy(userState = userState.copy(inWatchlist = change.present))
                        else -> card
                    }
                }
            })
        }.stateIn(viewModelScope, SharingStarted.Eagerly, _uiState.value)
    } ?: _uiState.asStateFlow()

    private val pageSize = 100
    private var loadedRecommended = false
    private var loadedBrowse = false
    private var loadedCollections = false
    private var loadedFilters = false
    private var browseGeneration = 0
    private var browseContinuation: CatalogContinuationV2? = null
    private var audiobookContinuation: CatalogContinuationV2? = null
    private var browseSnapshot: String? = null

    // Raw (pre-visibleOnTv-filter) loaded count = the server offset for the next
    // browse page. Paging off the filtered browseItems.size would double-count
    // (duplicate contentId keys → LazyVerticalGrid crash) whenever a page holds
    // TV-hidden entries, or stall the offset forever if a whole page is hidden.
    // Mirrors the rawLoaded counter in TvBrowseViewModel.
    private var browseRawLoaded = 0
    private var loadedAudiobookGroupBy: String? = null
    private var audiobookGroupsGeneration = 0
    // Declared before init, which starts the first Recommended load: an
    // initializer below it would reset this generation and drop that load's
    // job afterward, so a reload could neither cancel nor outrank it.
    private var recommendedGeneration = 0L
    private var filtersJob: Job? = null
    private var collectionsJob: Job? = null
    private var recommendedJob: Job? = null

    val libraryLayoutRevisions = sectionRepository.libraryLayoutRevisions
    private var loadedLayoutRevision: Long? = null

    init {
        // Only the default Recommended tab loads eagerly. Filters (the genre
        // rail) are fetched lazily when Browse is first opened — the
        // `/catalog/filters` call is slow and is wasted work for the (common)
        // case where the user never leaves Recommended.
        loadRecommended()
        // Titles and descriptions are localized per metadata language.
        catalogLanguage?.let { language ->
            viewModelScope.launch {
                language.revision.drop(1).collect {
                    refreshAfterLanguageChange()
                }
            }
        }
    }

    fun onTabSelected(tab: TvLibraryTab) {
        val state = _uiState.value
        // Re-selecting the section that is already active is a no-op. The
        // screen re-issues the committed section every time it re-enters
        // composition — backing out of item detail / the player returns to a
        // surviving ViewModel and fires the section-apply effect again — so
        // re-applying `forTab` here would reset the viewer's customised sort
        // and facets back to the tab's defaults (Title A–Z). Only a genuine
        // tab CHANGE applies the new tab's defaults.
        if (state.selectedTab == tab) return
        val nextFilter = state.browseFilter.forTab(tab)
        val filterChanged = nextFilter != state.browseFilter
        val audiobookGroupBy = tab.audiobookGroupBy
        _uiState.update {
            it.copy(
                selectedTab = tab,
                browseFilter = nextFilter,
                browseItems = if (audiobookGroupBy != null) emptyList() else it.browseItems,
                browseHasMore = if (audiobookGroupBy != null) false else it.browseHasMore,
                browseError = if (audiobookGroupBy != null) null else it.browseError,
                selectedAudiobookGroup = if (audiobookGroupBy != null) null else it.selectedAudiobookGroup,
            )
        }
        when (tab) {
            TvLibraryTab.Recommended -> if (!loadedRecommended) loadRecommended()
            TvLibraryTab.Browse,
            TvLibraryTab.Genres,
            TvLibraryTab.Alphabet,
            TvLibraryTab.RecentlyAdded -> {
                if (!loadedFilters) loadFilters()
                if (!loadedBrowse || filterChanged || state.selectedTab != tab) loadBrowse(reset = true)
            }
            TvLibraryTab.Authors,
            TvLibraryTab.Series -> {
                if (loadedAudiobookGroupBy != audiobookGroupBy || state.selectedTab != tab) {
                    loadAudiobookGroups(groupBy = audiobookGroupBy ?: return, reset = true)
                }
            }
            TvLibraryTab.Collections -> if (!loadedCollections) loadCollections()
        }
    }

    fun onGenreChanged(genre: String?) {
        updateBrowseFilter(
            _uiState.value.browseFilter.copy(
                genre = genre,
                namePrefix = null,
            ),
        )
    }

    fun onSortChanged(sort: TvLibrarySortOption) {
        updateBrowseFilter(
            _uiState.value.browseFilter.copy(
                sort = sort.wireValue,
                order = sort.defaultOrder,
                namePrefix = null,
            ),
        )
    }

    /**
     * Sort panel behavior (tvOS `setSort`): picking the active key flips the
     * direction; picking a different key selects it at its default order. The
     * A–Z prefix survives — "Action / T" stays a valid composite state.
     */
    fun onSortKeySelected(sort: TvLibrarySortOption) {
        val filter = _uiState.value.browseFilter
        val next = if (filter.sort == sort.wireValue) {
            filter.copy(order = if (filter.order == "asc") "desc" else "asc")
        } else {
            filter.copy(sort = sort.wireValue, order = sort.defaultOrder)
        }
        updateBrowseFilter(next)
    }

    /** Replaces the Browse panel's facet selections and reloads the grid. */
    fun onFacetSelectionApplied(selection: TvCatalogFacetSelection) {
        updateBrowseFilter(
            _uiState.value.browseFilter.copy(
                facetSelection = selection,
                namePrefix = null,
            ),
        )
    }

    fun onNamePrefixChanged(prefix: String?) {
        updateBrowseFilter(
            _uiState.value.browseFilter.copy(namePrefix = prefix),
        )
    }

    fun loadMoreBrowse() {
        val state = _uiState.value
        if (state.browseError != null || state.browseLoading || state.browseLoadingMore || !state.browseHasMore) return
        loadBrowse(reset = browseContinuation == null)
    }

    fun loadMoreAudiobookGroups() {
        val state = _uiState.value
        val groupBy = state.selectedTab.audiobookGroupBy ?: return
        if (state.audiobookGroupsError != null || state.audiobookGroupsLoading || state.audiobookGroupsLoadingMore || !state.audiobookGroupsHasMore) return
        loadAudiobookGroups(groupBy = groupBy, reset = audiobookContinuation == null)
    }

    fun onAudiobookGroupSelected(group: BookGroup) {
        val field = _uiState.value.selectedTab.audiobookCatalogField ?: return
        val queryGroup = CatalogQueryGroup(
            match = "all",
            rules = listOf(
                CatalogQueryRule(
                    field = field,
                    op = "is",
                    value = group.name,
                ),
            ),
        )
        loadedBrowse = false
        _uiState.update {
            it.copy(
                selectedAudiobookGroup = group,
                browseItems = emptyList(),
                browseHasMore = false,
                browseError = null,
                browseLoadMoreError = null,
                browseFilter = TvLibraryBrowseFilter(
                    sort = TvLibrarySortOption.Title.wireValue,
                    order = "asc",
                    queryGroups = listOf(queryGroup),
                ),
            )
        }
        loadBrowse(reset = true)
    }

    fun onAudiobookGroupCleared() {
        loadedBrowse = false
        _uiState.update {
            it.copy(
                selectedAudiobookGroup = null,
                browseItems = emptyList(),
                browseHasMore = false,
                browseLoading = false,
                browseLoadingMore = false,
                browseError = null,
                browseLoadMoreError = null,
                browseFilter = it.browseFilter.forTab(it.selectedTab),
            )
        }
        // The group list went stale while a group was open (an access change).
        val groupBy = _uiState.value.selectedTab.audiobookGroupBy
        if (groupBy != null && loadedAudiobookGroupBy != groupBy) {
            loadAudiobookGroups(groupBy = groupBy, reset = true)
        }
    }

    /** The first entry already has the eager read. Returning from playback or detail needs a fresh one. */
    fun onRecommendedShown() {
        if (hasShownRecommended && !_uiState.value.recommendedLoading) loadRecommended()
        hasShownRecommended = true
    }

    /** The profile whose cards are shown, while one of them has [itemId] as its [id]. */
    private fun cardOwner(itemId: String, id: (SectionItem) -> String = SectionItem::contentId): AuthScopeSnapshot? {
        val owner = recommendedOwner ?: return null
        val state = _uiState.value
        if (state.selectedTab != TvLibraryTab.Recommended ||
            owner.identityGeneration != mediaActions?.memberships?.generation?.value ||
            state.sections.none { row -> row.items.any { id(it) == itemId } }
        ) return null
        return owner
    }

    fun setWatched(itemId: String, watched: Boolean) {
        val owner = cardOwner(itemId) ?: return
        val coordinator = checkNotNull(mediaActions)
        val isBook = _uiState.value.sections.any { row -> row.items.any { it.contentId == itemId && isBookItemType(it.type) } }
        val intent = coordinator.beginWatched(itemId, watched, libraryId.takeIf { isBook })
        pendingWatched.update { it + (itemId to WatchedChange(intent, watched)) }
        viewModelScope.launch {
            val result = coordinator.performPersonalWrite(intent)
            if (pendingWatched.value[itemId]?.intent != intent) return@launch
            if (result is ApiResult.Success && coordinator.isCurrent(intent) && recommendedOwner == owner) {
                _uiState.update { state ->
                    state.copy(sections = state.sections.mapCards { if (it.contentId == itemId) it.withWatched(watched) else it })
                }
                // The server also advances Next Up and recalculates series counts.
                loadRecommended()
            }
            pendingWatched.update { it - itemId }
        }
    }

    fun toggleFavorite(itemId: String, favorite: Boolean) =
        setMembership(itemId, MembershipPort.Kind.FAVORITE, favorite)

    fun toggleWatchlist(itemId: String, inWatchlist: Boolean) =
        setMembership(itemId, MembershipPort.Kind.WATCHLIST, inWatchlist)

    private fun setMembership(itemId: String, kind: MembershipPort.Kind, present: Boolean) {
        // A Continue card is an edition, and its book is the favorite.
        cardOwner(itemId, SectionItem::stateId) ?: return
        val memberships = checkNotNull(mediaActions).memberships
        val intent = memberships.begin(itemId, kind, present)
        viewModelScope.launch { memberships.perform(intent) }
    }

    fun dismissFromRecommended(item: SectionItem) {
        val owner = cardOwner(item.contentId) ?: return
        val dismissal = HomeDismissal.of(item) ?: return
        if (!_uiState.value.sections.hasProgressCard(item) || !pendingDismissals.add(item.contentId)) return
        viewModelScope.launch {
            try {
                val result = sectionRepository.dismissHomeItem(dismissal.surface, item.contentId, dismissal.anchor, owner)
                if (result !is ApiResult.Success || recommendedOwner != owner) return@launch
                if (_uiState.value.sections.hasProgressCard(item)) {
                    confirmedDismissals[item.contentId] = item
                    _uiState.update { it.copy(sections = it.sections.withoutProgressCard(item)) }
                }
                loadRecommended()
            } finally {
                pendingDismissals.remove(item.contentId)
            }
        }
    }

    fun retryRecommended() {
        loadRecommended()
    }

    fun retryBrowse() {
        loadBrowse(reset = true)
    }

    fun retryCollections() {
        loadCollections()
    }

    fun retryAudiobookGroups() {
        val groupBy = _uiState.value.selectedTab.audiobookGroupBy ?: return
        loadAudiobookGroups(groupBy = groupBy, reset = true)
    }

    private fun refreshAfterLanguageChange() {
        recommendedJob?.cancel()
        filtersJob?.cancel()
        collectionsJob?.cancel()
        ++recommendedGeneration
        ++browseGeneration
        ++audiobookGroupsGeneration
        browseContinuation = null
        audiobookContinuation = null
        _uiState.update {
            it.copy(
                sections = emptyList(),
                browseItems = emptyList(),
                collections = emptyList(),
                collectionSections = emptyList(),
                genres = emptyList(),
                facetOptions = null,
                recommendedLoading = false,
                browseLoading = false,
                browseLoadingMore = false,
                audiobookGroups = emptyList(),
                audiobookGroupsLoading = false,
                audiobookGroupsLoadingMore = false,
                filtersLoading = false,
                collectionsLoading = false,
            )
        }
        refreshAfterAccessChange()
    }

    /**
     * The server reported an access change: titles, sections, facets, and
     * collections in this library may differ under the new policy. Reload the
     * visible tab now and let the others reload when next opened, instead of
     * trusting their one-time loaded flags.
     */
    fun refreshAfterAccessChange() {
        loadedRecommended = false
        loadedBrowse = false
        loadedCollections = false
        loadedFilters = false
        loadedAudiobookGroupBy = null
        val state = _uiState.value
        when (state.selectedTab) {
            TvLibraryTab.Recommended -> loadRecommended()
            TvLibraryTab.Browse,
            TvLibraryTab.Genres,
            TvLibraryTab.Alphabet,
            TvLibraryTab.RecentlyAdded -> {
                loadFilters()
                loadBrowse(reset = true)
            }
            TvLibraryTab.Authors,
            TvLibraryTab.Series -> {
                val groupBy = state.selectedTab.audiobookGroupBy ?: return
                // A selected author or series shows its titles; keep the
                // selection and reload those. The group list reloads when the
                // selection is cleared (onAudiobookGroupCleared).
                if (state.selectedAudiobookGroup != null) {
                    loadBrowse(reset = true)
                } else {
                    loadAudiobookGroups(groupBy = groupBy, reset = true)
                }
            }
            TvLibraryTab.Collections -> loadCollections()
        }
    }

    /**
     * Turning preserve off clears the saved state; turning it on saves the
     * current Browse sort and filters at once (tvOS `setPreserveEnabled`).
     */
    fun onPreserveFiltersChanged(enabled: Boolean) {
        browsePrefs?.setPreserveEnabled(libraryId, enabled, mediaScope)
        _uiState.update { it.copy(preserveFilters = enabled) }
        if (enabled) saveBrowseFilter(_uiState.value)
    }

    private fun updateBrowseFilter(filter: TvLibraryBrowseFilter) {
        val previous = _uiState.value.browseFilter
        if (previous == filter) return
        _uiState.update { it.copy(browseFilter = filter) }
        if (previous.sort != filter.sort || previous.order != filter.order || previous.facetSelection != filter.facetSelection) {
            saveBrowseFilter(_uiState.value)
        }
        if (_uiState.value.selectedTab == TvLibraryTab.Browse || loadedBrowse) {
            loadBrowse(reset = true)
        }
    }

    // Only the Browse grid's own sort and filters persist; the other grid
    // sections are fixed presets.
    private fun saveBrowseFilter(state: UiState) {
        if (state.selectedTab != TvLibraryTab.Browse) return
        browsePrefs?.saveState(libraryId, state.browseFilter.toSavedState(), mediaScope)
    }

    private fun clearRecommendedOwner() {
        recommendedOwner = null
        pendingWatched.value = emptyMap()
        confirmedDismissals.clear()
        _uiState.update { it.copy(sections = emptyList(), membershipReadWitnesses = emptySet()) }
    }

    fun refreshEditedLibrary() {
        if (loadedLayoutRevision != libraryLayoutRevisions.value[libraryId]) loadRecommended()
    }

    private fun loadRecommended() {
        loadedLayoutRevision = libraryLayoutRevisions.value[libraryId]
        val run = ++recommendedGeneration
        loadedRecommended = true
        // A retry supersedes the running load; cancel it so its refill
        // cursor chains stop instead of paging until the final publish check.
        recommendedJob?.cancel()
        recommendedJob = viewModelScope.launch {
            _uiState.update { it.copy(recommendedLoading = true, recommendedError = null) }

            val owner = sectionRepository.captureLibrarySectionAuthority()
            if (run != recommendedGeneration || !kotlinx.coroutines.currentCoroutineContext().isActive) return@launch
            if (owner != recommendedOwner) clearRecommendedOwner()
            if (owner == null) {
                loadedRecommended = false
                _uiState.update { it.copy(sections = emptyList(), recommendedLoading = false, recommendedError = UiText.Res(CommonR.string.library_error_signInForSections)) }
                return@launch
            }
            suspend fun mayPublish(): Boolean {
                val valid = sectionRepository.isLibrarySectionAuthorityCurrent(owner)
                if (run != recommendedGeneration || !kotlinx.coroutines.currentCoroutineContext().isActive) return false
                if (!valid) {
                    clearRecommendedOwner()
                    loadedRecommended = false
                    _uiState.update { it.copy(recommendedLoading = false) }
                }
                return valid
            }
            var membershipWitnesses = mediaActions?.memberships?.readWitnesses().orEmpty()
            var readAtMs = System.currentTimeMillis()
            val layoutResult = sectionRepository.getLibrarySections(libraryId, owner) {
                // The offline layout can predate a confirmed change.
                membershipWitnesses = emptySet()
                readAtMs = 0L
            }
            if (!mayPublish()) return@launch
            val layout = when (layoutResult) {
                is ApiResult.Success -> layoutResult.data
                is ApiResult.Error -> {
                    loadedRecommended = false
                    _uiState.update {
                        it.copy(
                            recommendedLoading = false,
                            recommendedError = layoutResult.errorText(CommonR.string.library_error_loadSections),
                        )
                    }
                    return@launch
                }
                is ApiResult.NetworkError -> {
                    loadedRecommended = false
                    _uiState.update {
                        it.copy(
                            recommendedLoading = false,
                            recommendedError = layoutResult.detailedErrorText(),
                        )
                    }
                    return@launch
                }
            }

            // `/library/{id}/sections` already returns every section with its
            // items hydrated inline — byte-for-byte the same objects the
            // per-section `/items` endpoint returns (progress + user_state
            // included). Render them directly instead of re-fetching each one:
            // the previous fan-out was an N+1 that re-downloaded data already in
            // hand (10–14 extra requests per library open).
            //
            // Defensive fallback: resolve only sections the server left
            // un-inlined (older deployments / a dynamically-resolved section
            // type that reports a non-zero total but ships no items). The
            // measured common case has every section populated and makes zero
            // extra calls.
            val sections = layout.sections
            // A row of collections arrives with its cards and has no items to fetch.
            val unresolved = sections.filter { !it.isCollectionRow && it.items.isEmpty() && it.totalCount > 0 }
            val resolved = if (unresolved.isEmpty()) {
                sections
            } else {
                val resolvedById = unresolved.map { section ->
                    async {
                        if (run != recommendedGeneration || !kotlinx.coroutines.currentCoroutineContext().isActive) return@async section.id to section
                        section.id to when (
                            val result = sectionRepository.getLibrarySectionItems(libraryId, section.id, owner)
                        ) {
                            is ApiResult.Success -> result.data.section ?: section
                            else -> section
                        }
                    }
                }.awaitAll().toMap()
                sections.map { section -> resolvedById[section.id] ?: section }
            }

            // Independent shelves can overlap, but keep each cursor chain sequential.
            val refillPermits = Semaphore(3)
            // A row of collections is never a hero, so a featured flag on one
            // is ignored rather than hiding the row.
            val scoped = resolved.filterNot { it.featured && !it.isCollectionRow }.map { section ->
                async {
                    refillPermits.withPermit {
                        scopeTvLibrarySection(section, mediaScope) { cursor ->
                            // Each page request also rechecks the auth identity.
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            sectionRepository.getLibrarySectionCatalogItems(libraryId, section.id, owner, cursor)
                        }
                    }
                }
            }.awaitAll()
            val rows = scoped.map { it.section }.visibleOnTv()
            val ids = rows.flatMap { row -> row.items.flatMap { it.localStateIds() } }.distinct()
            val displayed = if (ids.isEmpty()) rows else applyLocalStateOverlay(
                rows, userItemState.localContentStates(ids), userItemState.localPlaybackProgressForContent(ids), readAtMs,
            )
            if (!mayPublish()) return@launch
            recommendedOwner = owner
            // An offline fallback can still contain the card just removed.
            // Forget the dismissal once a read drops it or playback advances.
            confirmedDismissals.values.removeAll { !displayed.hasProgressCard(it) }
            val current = confirmedDismissals.values.fold(displayed) { sections, item ->
                sections.withoutProgressCard(item)
            }
            _uiState.update {
                it.copy(
                    sections = current,
                    membershipReadWitnesses = membershipWitnesses,
                    recommendedLoading = false,
                    recommendedError = if (scoped.any { it.incomplete }) {
                        UiText.Res(CommonR.string.library_error_someShelvesForType)
                    } else {
                        null
                    },
                )
            }
        }
    }

    private fun loadFilters() {
        loadedFilters = true
        // A reload after an access change replaces an unfinished load, so the
        // older answer cannot land after it.
        filtersJob?.cancel()
        filtersJob = viewModelScope.launch {
            _uiState.update { it.copy(filtersLoading = true) }
            // include_technical adds the resolution / audio-language /
            // subtitle-language vocabularies the filter panel offers (tvOS
            // FacetLoader always requests them).
            val filters = catalogRepository.getFilters(libraryId, includeTechnical = true)
            ensureActive()
            when (filters) {
                is ApiResult.Success -> _uiState.update {
                    it.copy(
                        genres = filters.data.genres.sorted(),
                        facetOptions = filters.data,
                        filtersLoading = false,
                    )
                }
                else -> _uiState.update { it.copy(filtersLoading = false) }
            }
        }
    }

    private fun loadBrowse(reset: Boolean) {
        loadedBrowse = true

        val generation = if (reset) {
            browseGeneration += 1
            browseGeneration
        } else {
            browseGeneration
        }

        if (reset) {
            browseSnapshot = null
            browseRawLoaded = 0
        }

        viewModelScope.launch {
            val state = _uiState.value
            val offset = if (reset) 0 else browseRawLoaded
            val filter = state.browseFilter

            _uiState.update {
                if (reset) {
                    it.copy(
                        browseItems = emptyList(),
                        browseHasMore = false,
                        browseLoading = true,
                        browseLoadingMore = false,
                        browseError = null,
                        browseLoadMoreError = null,
                    )
                } else {
                    it.copy(browseLoadingMore = true, browseLoadMoreError = null)
                }
            }

            val facetGroups = filter.facetSelection.toQueryGroups()
            val browseMediaType = mediaScope ?: mediaTypeFor(libraryType)
            val result = catalogRepository.browse(
                source = "query",
                mediaType = browseMediaType,
                libraryId = libraryId,
                genre = filter.genre,
                sort = filter.sort,
                order = filter.order,
                continuation = if (reset) null else browseContinuation,
                limit = pageSize,
                namePrefix = filter.namePrefix,
                yearMin = filter.yearMin,
                yearMax = filter.yearMax,
                queryGroups = filter.queryGroups + facetGroups,
                match = if (facetGroups.isNotEmpty()) {
                    if (filter.facetSelection.matchAll) "all" else "any"
                } else {
                    null
                },
            )

            if (generation != browseGeneration) return@launch

            when (result) {
                is ApiResult.Success -> {
                    val response = result.data
                    val visibleItems = response.items.visibleOnTv()
                    // An empty first page only says this view matched nothing (#451):
                    // with nothing narrowing it, the page was the whole library;
                    // otherwise one unfiltered item decides, within the Movies/Series
                    // scope of a mixed library as Apple does. Loading stays up
                    // meanwhile, so the wrong message never flashes.
                    val libraryHasItems = when {
                        !reset || visibleItems.isNotEmpty() -> null
                        // Titles the TV does not show (isTvHiddenMediaType) still
                        // mean the library is not empty.
                        response.items.isNotEmpty() -> true
                        filter == TvLibraryBrowseFilter(sort = filter.sort, order = filter.order) -> false
                        else -> catalogRepository.libraryHasItems(libraryId, browseMediaType)
                    }
                    if (generation != browseGeneration) return@launch
                    browseContinuation = response.continuation
                    if (browseSnapshot == null) {
                        browseSnapshot = response.snapshot
                    }
                    browseRawLoaded = if (reset) {
                        response.items.size
                    } else {
                        browseRawLoaded + response.items.size
                    }
                    _uiState.update {
                        it.copy(
                            // distinctBy contentId is a belt-and-suspenders guard
                            // against duplicate keys crashing LazyVerticalGrid if a
                            // page ever overlaps the previous one.
                            browseItems = if (reset) {
                                visibleItems
                            } else {
                                (it.browseItems + visibleItems).distinctBy { item -> item.contentId }
                            },
                            browseHasMore = response.hasMore,
                            browseLibraryHasItems = if (reset) libraryHasItems else it.browseLibraryHasItems,
                            browseLoading = false,
                            browseLoadingMore = false,
                            browseError = null,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    if (reset) loadedBrowse = false
                    if (result.isExpiredCursor) browseContinuation = null
                    val message = if (result is ApiResult.NetworkError) {
                        result.detailedErrorText()
                    } else {
                        result.errorText(CommonR.string.library_error_loadLibrary)
                    }
                    _uiState.update {
                        it.copy(
                            browseLoading = false,
                            browseLoadingMore = false,
                            browseError = if (reset) message else it.browseError,
                            browseLoadMoreError = message.takeUnless { reset },
                        )
                    }
                }
            }
        }
    }

    private fun loadAudiobookGroups(groupBy: String, reset: Boolean) {
        loadedAudiobookGroupBy = groupBy

        val generation = if (reset) {
            audiobookGroupsGeneration += 1
            audiobookGroupsGeneration
        } else {
            audiobookGroupsGeneration
        }

        viewModelScope.launch {
            val state = _uiState.value
            val offset = if (reset) 0 else state.audiobookGroups.size

            _uiState.update {
                if (reset) {
                    it.copy(
                        audiobookGroups = emptyList(),
                        audiobookGroupsHasMore = false,
                        audiobookGroupsLoading = true,
                        audiobookGroupsLoadingMore = false,
                        audiobookGroupsError = null,
                        audiobookGroupsLoadMoreError = null,
                        selectedAudiobookGroup = null,
                    )
                } else {
                    it.copy(audiobookGroupsLoadingMore = true, audiobookGroupsLoadMoreError = null)
                }
            }

            when (
                val result = catalogRepository.getBookGroups(
                    libraryId = libraryId,
                    mediaType = BookFormats.AUDIOBOOK.takeIf { isBooksLibraryType(libraryType) },
                    groupBy = groupBy,
                    sort = "name",
                    continuation = if (reset) null else audiobookContinuation,
                    limit = pageSize,
                )
            ) {
                is ApiResult.Success -> {
                    if (generation != audiobookGroupsGeneration) return@launch
                    audiobookContinuation = result.data.continuation
                    val response = result.data
                    _uiState.update {
                        it.copy(
                            audiobookGroups = if (reset) response.groups else it.audiobookGroups + response.groups,
                            audiobookGroupsHasMore = response.hasMore,
                            audiobookGroupsLoading = false,
                            audiobookGroupsLoadingMore = false,
                            audiobookGroupsError = null,
                        )
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    if (generation != audiobookGroupsGeneration) return@launch
                    if (reset) loadedAudiobookGroupBy = null
                    if (result.isExpiredCursor) audiobookContinuation = null
                    val message = if (result is ApiResult.NetworkError) {
                        result.detailedErrorText()
                    } else {
                        result.errorText(CommonR.string.library_error_loadAudiobookGroups)
                    }
                    _uiState.update {
                        it.copy(
                            audiobookGroupsLoading = false,
                            audiobookGroupsLoadingMore = false,
                            audiobookGroupsError = if (reset) message else it.audiobookGroupsError,
                            audiobookGroupsLoadMoreError = message.takeUnless { reset },
                        )
                    }
                }
            }
        }
    }

    private fun loadCollections() {
        loadedCollections = true
        // As in loadFilters: the newest load is the only one that publishes.
        collectionsJob?.cancel()
        collectionsJob = viewModelScope.launch {
            _uiState.update { it.copy(collectionsLoading = true, collectionsError = null) }
            val result = sectionRepository.getLibraryCollectionsGrouped(libraryId)
            ensureActive()
            when (result) {
                is ApiResult.Success -> {
                    val sections = buildCollectionSections(result.data)
                    _uiState.update {
                        it.copy(
                            collections = sections.flatMap { section -> section.collections },
                            collectionSections = sections,
                            collectionsLoading = false,
                            collectionsError = null,
                        )
                    }
                }
                is ApiResult.Error -> {
                    loadedCollections = false
                    _uiState.update {
                        it.copy(
                            collectionsLoading = false,
                            collectionsError = result.errorText(CommonR.string.collections_error_loadCollections),
                        )
                    }
                }
                is ApiResult.NetworkError -> {
                    loadedCollections = false
                    _uiState.update {
                        it.copy(
                            collectionsLoading = false,
                            collectionsError = result.detailedErrorText(),
                        )
                    }
                }
            }
        }
    }

    /**
     * Builds the ordered render list: each non-empty group becomes a section in
     * `sort_order` order, and the ungrouped bucket is woven in at its own
     * `sort_order` slot. When the response is flat (no groups), a single
     * anonymous section is produced. Mirrors the phone client's `buildSections`.
     */
    private fun buildCollectionSections(
        response: LibraryCollectionsResponse,
    ): List<TvCollectionSection> {
        val groups = response.groups
        val ungrouped = response.ungrouped

        if (groups.isEmpty() && ungrouped == null) {
            return if (response.collections.isEmpty()) {
                emptyList()
            } else {
                listOf(TvCollectionSection(name = "", collections = response.collections))
            }
        }

        data class Slot(val order: Int, val section: TvCollectionSection)
        val slots = mutableListOf<Slot>()
        for (group in groups) {
            if (group.collections.isEmpty()) continue
            slots += Slot(
                order = group.sortOrder,
                section = TvCollectionSection(name = group.name, kind = group.kind, collections = group.collections),
            )
        }
        if (ungrouped != null && ungrouped.collections.isNotEmpty()) {
            slots += Slot(
                order = ungrouped.sortOrder,
                section = TvCollectionSection(name = "", collections = ungrouped.collections),
            )
        }
        return slots.sortedBy { it.order }.map { it.section }
    }

    private fun mediaTypeFor(type: String): String? = tvCatalogMediaTypeFor(type)

    private fun TvLibraryBrowseFilter.forTab(tab: TvLibraryTab): TvLibraryBrowseFilter =
        when (tab) {
            TvLibraryTab.Recommended,
            TvLibraryTab.Collections -> this
            // Browse restores the saved sort and filters, else lands on the
            // tvOS default view: Title A–Z, no facets.
            TvLibraryTab.Browse -> browsePrefs?.savedState(libraryId, mediaScope)?.toTvBrowseFilter() ?: copy(
                genre = null,
                namePrefix = null,
                sort = TvLibrarySortOption.Title.wireValue,
                order = "asc",
                queryGroups = emptyList(),
                facetSelection = TvCatalogFacetSelection(),
            )
            TvLibraryTab.Genres -> copy(
                namePrefix = null,
                sort = TvLibrarySortOption.Title.wireValue,
                order = "asc",
                queryGroups = emptyList(),
                facetSelection = TvCatalogFacetSelection(),
            )
            TvLibraryTab.Alphabet -> copy(
                genre = null,
                sort = TvLibrarySortOption.Title.wireValue,
                order = "asc",
                queryGroups = emptyList(),
                facetSelection = TvCatalogFacetSelection(),
            )
            TvLibraryTab.RecentlyAdded -> copy(
                genre = null,
                namePrefix = null,
                sort = TvLibrarySortOption.DateAdded.wireValue,
                order = "desc",
                queryGroups = emptyList(),
                facetSelection = TvCatalogFacetSelection(),
            )
            TvLibraryTab.Authors -> copy(
                genre = null,
                namePrefix = null,
                sort = TvLibrarySortOption.Title.wireValue,
                order = "asc",
                queryGroups = emptyList(),
                facetSelection = TvCatalogFacetSelection(),
            )
            TvLibraryTab.Series -> copy(
                genre = null,
                namePrefix = null,
                sort = TvLibrarySortOption.Title.wireValue,
                order = "asc",
                queryGroups = emptyList(),
                facetSelection = TvCatalogFacetSelection(),
            )
        }
}

private val TvLibraryTab.audiobookGroupBy: String?
    get() = when (this) {
        TvLibraryTab.Authors -> "author"
        TvLibraryTab.Series -> "series"
        else -> null
    }

private val TvLibraryTab.audiobookCatalogField: String?
    get() = when (this) {
        TvLibraryTab.Authors -> "author"
        TvLibraryTab.Series -> "series"
        else -> null
    }

private fun List<ResolvedSection>.mapCards(transform: (SectionItem) -> SectionItem): List<ResolvedSection> =
    map { row -> row.copy(items = row.items.map(transform)) }

private fun SectionItem.withWatched(watched: Boolean): SectionItem =
    copy(userState = (userState ?: MediaItemUserState()).withPlayed(watched), positionSeconds = 0.0)

private fun List<ResolvedSection>.hasProgressCard(item: SectionItem): Boolean = any { row ->
    row.isTvProgressRow() && row.items.any {
        it.contentId == item.contentId && it.progressUpdatedAt == item.progressUpdatedAt && it.seriesId == item.seriesId
    }
}

/** A video episode dismissal removes the show from every progress row. Books leave individually. */
private fun List<ResolvedSection>.withoutProgressCard(item: SectionItem): List<ResolvedSection> {
    val series = when {
        item.type.trim().equals("series", ignoreCase = true) -> item.contentId
        isEpisodeItemType(item.type) -> item.seriesId?.takeIf { it.isNotBlank() }
        else -> null
    }
    return mapNotNull { row ->
        if (!row.isTvProgressRow()) return@mapNotNull row
        val kept = row.items.filterNot {
            it.contentId == item.contentId || (series != null && (it.seriesId == series || it.contentId == series))
        }
        row.copy(items = kept, totalCount = if (row.showsWholeList) kept.size else row.totalCount).takeIf { it.hasCards }
    }
}
