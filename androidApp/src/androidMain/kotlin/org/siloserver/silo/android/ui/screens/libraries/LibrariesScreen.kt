package org.siloserver.silo.android.ui.screens.libraries

import org.siloserver.silo.catalog.filter.browseFacetMediaType
import org.siloserver.silo.model.book.withoutContinueListening
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.model.navigation.isBooksLibraryType
import org.siloserver.silo.model.navigation.holdsAudiobooks
import org.siloserver.silo.model.navigation.holdsOnlyAudiobooks
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.Theaters
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Layers
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.metadata.LocalLibrary
import org.siloserver.silo.android.ui.components.PosterArtworkAspectRatio
import org.siloserver.silo.android.ui.components.CollectionPosterCard
import org.siloserver.silo.android.ui.components.CustomizeRowsButton
import org.siloserver.silo.android.ui.components.PullableEmptyPage
import org.siloserver.silo.android.ui.components.PullablePage
import org.siloserver.silo.model.navigation.isAudiobookLikeLibraryType
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.detailedErrorText
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.android.ui.components.TabContentGap
import org.siloserver.silo.android.ui.components.TabHeaderPillGap
import org.siloserver.silo.android.ui.components.TabHeaderRowHeight
import org.siloserver.silo.android.ui.components.TopBarEdgeMargin
import org.siloserver.silo.android.ui.components.TopBarRemoteControl
import org.siloserver.silo.android.ui.components.TopBarRowTopInset
import org.siloserver.silo.android.ui.theme.siloPageBackdrop
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.android.ui.navigation.LocalBottomNavPageMovedItself
import org.siloserver.silo.android.ui.navigation.LocalBottomNavScrolledToTop
import org.siloserver.silo.android.ui.navigation.OnTabReselected
import org.siloserver.silo.android.ui.navigation.ReportBottomNavPageTop
import org.siloserver.silo.android.ui.components.MediaGridDefaults
import org.siloserver.silo.android.ui.components.MediaRowsSkeleton
import org.siloserver.silo.android.ui.components.PosterGridSkeleton
import org.siloserver.silo.android.ui.components.TabTopBarActions
import org.siloserver.silo.android.ui.components.SortFilterControlsRow
import org.siloserver.silo.android.ui.components.SortMenuOption
import org.siloserver.silo.android.ui.components.posterGridMinWidth
import dev.chrisbanes.haze.rememberHazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.HazeState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import org.siloserver.silo.android.ui.components.rememberShimmerProgress
import org.siloserver.silo.android.ui.components.LocalTabHeaderCollapse
import org.siloserver.silo.android.ui.components.slidesAwayWith
import org.siloserver.silo.android.ui.components.tabHeaderTravelPx
import org.siloserver.silo.android.ui.components.TabHeaderGlass
import org.siloserver.silo.android.ui.components.rememberTabHeaderScrim
import androidx.compose.material.icons.filled.Cancel
import org.siloserver.silo.common.settings.BrowsePrefsStore
import org.siloserver.silo.android.ui.screens.browse.CatalogGrid
import org.siloserver.silo.android.ui.screens.browse.LoadMoreRetryBar
import org.siloserver.silo.android.ui.screens.browse.LoadMoreRetryBarInset
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.android.ui.screens.browse.CatalogViewDensity
import org.siloserver.silo.android.ui.screens.browse.FilterSheet
import org.siloserver.silo.android.ui.screens.browse.rememberCatalogGridState
import org.siloserver.silo.android.ui.screens.browse.facetValueLabel
import org.siloserver.silo.android.ui.screens.browse.CatalogLetterJump
import org.siloserver.silo.android.ui.screens.browse.CatalogLetterJumpState
import org.siloserver.silo.android.ui.screens.browse.CatalogPositionPager
import org.siloserver.silo.android.ui.screens.browse.CatalogLetterQuery
import org.siloserver.silo.catalog.filter.BrowseFacetMediaType
import org.siloserver.silo.catalog.ScopedLibrarySection
import org.siloserver.silo.catalog.scopeLibrarySection
import org.siloserver.silo.catalog.filter.CatalogFacet
import org.siloserver.silo.catalog.filter.CatalogFilterQueryBuilder
import org.siloserver.silo.catalog.filter.CatalogFilterState
import org.siloserver.silo.catalog.sort.CatalogSortField
import org.siloserver.silo.catalog.sort.CatalogSortRelevance
import org.siloserver.silo.common.catalog.directionLabelRes
import org.siloserver.silo.common.catalog.labelRes
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.common.diagnostics.DiagnosticsListLogger
import org.siloserver.silo.common.diagnostics.DiagnosticsListSnapshot
import org.siloserver.silo.common.diagnostics.DiagnosticsListSurface
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.CatalogFiltersResponse
import org.siloserver.silo.model.catalog.withWatched
import org.siloserver.silo.android.ui.screens.home.HomeSectionRow
import org.siloserver.silo.android.ui.screens.home.HomeSectionsEditor
import org.siloserver.silo.android.ui.util.formatCardDate
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.viewmodel.RecommendationMembershipRead
import org.siloserver.silo.viewmodel.WatchedChanges
import org.siloserver.silo.viewmodel.withWatched
import org.siloserver.silo.viewmodel.withLocalContentState
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.section.LibraryCollection
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.isExpiredCursor
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.HomeRealtimeCoordinator
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.repository.port.canServeCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

enum class LibrariesSubtab {
    Recommended,
    Browse,
    Collections,
}

/** The library Browse grid opens newest first. */
internal val DefaultLibraryBrowseSort = CatalogSortField.DateAdded
internal const val DefaultLibraryBrowseOrder = "desc"

/**
 * The sort and order a persisted [CatalogFilterState] restores. The sort
 * rides that state (same as BrowseViewModel), so restoring saved browse prefs
 * also restores the menu label. A sort this library's list would not offer
 * stays in use, and the menu keeps listing it, as on TV, Apple and Roku. Only
 * a field this client doesn't know falls back to the default; a state saved
 * with no usable order takes the field's own default direction.
 */
internal fun restoredLibraryBrowseSort(state: CatalogFilterState): Pair<CatalogSortField, String> {
    val field = CatalogSortField.fromWire(state.sort)
        ?: return DefaultLibraryBrowseSort to DefaultLibraryBrowseOrder
    val order = state.order.takeIf { it == "asc" || it == "desc" } ?: field.defaultOrder
    return field to order
}

data class LibrariesUiState(
    val isLoadingLibraries: Boolean = true,
    val libraries: List<UserLibrary> = emptyList(),
    val selectedLibraryId: Int? = null,
    val mediaScope: String? = null,
    /** Settings, Show Audiobooks. Off, a library that also holds ebooks stays, without its audiobook filter. */
    val showAudiobooks: Boolean = true,
    val selectedTab: LibrariesSubtab = LibrariesSubtab.Recommended,
    /** The viewer pulled the open page down and it is being read again. */
    val isRefreshing: Boolean = false,
    val isLoadingSections: Boolean = false,
    val sections: List<ResolvedSection> = emptyList(),
    val membershipRead: RecommendationMembershipRead? = null,
    val sectionsError: UiText? = null,
    val isLoadingCatalog: Boolean = false,
    val isLoadingMoreCatalog: Boolean = false,
    /** Browse is being read again behind the grid; its next page waits for the list that brings. */
    val isRefreshingCatalog: Boolean = false,
    val catalogItems: List<BrowseItem> = emptyList(),
    val catalogTotal: Int = 0,
    val catalogHasMore: Boolean = false,
    /** For an empty grid: false when the library itself is empty, true when filters hid everything, null when unknown (#451). */
    val catalogLibraryHasItems: Boolean? = null,
    // Full filter model shared with the standalone Browse screen: facets
    // (genre/decade/rating/studio/language/series/...), match-all/any, and the
    // available-filter vocabulary from the server. Genre is a Categories facet
    // here — no more inline genre chip rail (L3).
    val filterState: CatalogFilterState = CatalogFilterState(),
    val availableFilters: CatalogFiltersResponse? = null,
    val browseMediaType: BrowseFacetMediaType = BrowseFacetMediaType.Video,
    val preserveFilters: Boolean = true,
    val catalogDensity: CatalogViewDensity = CatalogViewDensity.Normal,
    val browseSort: CatalogSortField = DefaultLibraryBrowseSort,
    val catalogError: UiText? = null,
    /** A later Browse page failed; the titles stay and paging can be retried. */
    val catalogLoadMoreError: UiText? = null,
    val isLoadingCollections: Boolean = false,
    val collectionSections: List<LibraryCollectionSection> = emptyList(),
    val collectionsError: UiText? = null,
    val librariesError: UiText? = null,
    /** The selected library's exact size under its Movies/Series scope; null until read, or when the server can't count it. */
    val libraryCount: Int? = null,
    /** The Browse page's exact total under its filters; null until its first page loads, or when the server can't count it. */
    val browseFilteredTotal: Int? = null,
    /** Offer Collections if this library had any at last check or gains some while open. */
    val hasCollections: Boolean = true,
) {
    /**
     * The count under the library's name: the Browse page's filtered total
     * while it narrows the list, otherwise the library's size. Null shows the
     * library's kind instead (iOS #1159).
     */
    val headerCount: Int?
        get() = if (selectedTab == LibrariesSubtab.Browse && filterState.hasActiveFilters) {
            browseFilteredTotal
        } else {
            libraryCount
        }

    /** The pages the menu offers, in order. */
    val availableTabs: List<LibrariesSubtab>
        get() = if (hasCollections) LibrariesSubtab.entries else LibrariesSubtab.entries - LibrariesSubtab.Collections

    /** The sort list's media: the selected library's type, or the mixed library side being browsed. */
    val browseSortRelevance: CatalogSortRelevance
        get() = CatalogSortRelevance.forLibrary(selectedLibrary?.type, mediaScope, selectedLibrary?.bookFormats.orEmpty())

    private val selectedLibrary: UserLibrary? get() = libraries.firstOrNull { it.id == selectedLibraryId }

    /** What the open library can be narrowed to, in the switch's order; null is all of it. A single entry is no choice. */
    val mediaScopes: List<String?> get() = selectedLibrary?.mediaScopes(showAudiobooks) ?: listOf(null)

    /** The browse order, "asc" or "desc"; it rides [filterState] with the sort. */
    val browseOrder: String get() = filterState.order

    val isBrowseSortDefault: Boolean
        get() = browseSort == DefaultLibraryBrowseSort && browseOrder == DefaultLibraryBrowseOrder

    /** The open page is loading, or loading more. A quiet refresh of what it shows does not count. */
    internal val isLoadingOpenPage: Boolean
        get() = when (selectedTab) {
            LibrariesSubtab.Recommended -> isLoadingSections
            LibrariesSubtab.Browse -> isLoadingCatalog || isLoadingMoreCatalog
            LibrariesSubtab.Collections -> isLoadingCollections
        }
}

/**
 * The page after Recommended was read. A [quiet] refresh leaves a shelf whose
 * titles couldn't be read as it was, and adds no error to a page that had none.
 */
private fun LibrariesUiState.withShelves(
    read: List<ScopedLibrarySection>,
    membershipRead: RecommendationMembershipRead,
    quiet: Boolean,
): LibrariesUiState {
    val previousRead = this.membershipRead?.takeIf { quiet && it.generation == membershipRead.generation }
    val previous = if (previousRead == null) emptyMap() else sections.associateBy { it.id }
    val kept = read.filter { it.refillFailed }.mapNotNull { previous[it.section.id] }.associateBy { it.id }
    val incomplete = read.any { it.incomplete }
    val failedQuietly = quiet && sectionsError == null && read.any { it.refillFailed }
    return copy(
        isLoadingSections = false,
        sections = read.map { kept[it.section.id] ?: it.section }.filter { it.hasCards },
        // A kept shelf knows only what the read that brought it knew.
        membershipRead = if (kept.isEmpty() || previousRead == null) {
            membershipRead
        } else {
            membershipRead.copy(witnesses = membershipRead.witnesses intersect previousRead.witnesses)
        },
        sectionsError = UiText.Res(CommonR.string.library_error_someShelves).takeIf { incomplete && !failedQuietly },
    )
}

class LibrariesViewModel(
    private val personalDataRepository: PersonalDataRepository,
    private val sectionRepository: SectionRepository,
    private val catalogRepository: CatalogRepository,
    private val userItemState: org.siloserver.silo.repository.port.UserItemStatePort =
        org.siloserver.silo.repository.port.NoOpUserItemStatePort,
    private val playerSettingsStore: org.siloserver.silo.common.settings.PlayerSettingsStore? = null,
    private val browsePrefs: BrowsePrefsStore? = null,
    catalogLanguage: org.siloserver.silo.domain.settings.CatalogLanguageRevision? = null,
) : ViewModel() {
    /** Access changes this ViewModel has applied, kept while its screen is away. */
    val accessChanges = org.siloserver.silo.network.AccessChangeCursor()

    private val _uiState = MutableStateFlow(LibrariesUiState())
    val uiState: StateFlow<LibrariesUiState> = _uiState.asStateFlow()
    internal val memberships = personalDataRepository.memberships
    private val watchedChanges = WatchedChanges(
        scope = viewModelScope,
        mediaActions = MediaActionsCoordinator(personalDataRepository),
        onSaved = ::showSavedWatched,
    )
    /** Watched changes on Recommended cards that the server has not answered yet, by title. */
    internal val pendingWatched: StateFlow<Map<String, WatchedChanges.Change>> = watchedChanges.pending
    /** Every watched change saved here, oldest first; a page also gets the ones saved while it was being read. */
    private var savedWatched = emptyList<Pair<String, Boolean>>()
    // Manifest rev 37: audiobook libraries are shown by default when present,
    // controlled via Settings > General > Features > Audiobooks.
    private var showAudiobooks = true
    private var recommendedLoadedLibraryId: Int? = null
    private var recommendedLayoutRevision: Long? = null
    private var browseLoadedLibraryId: Int? = null
    private var collectionsLoadedLibraryId: Int? = null
    private var recommendedJob: Job? = null
    private var recommendedRequestGeneration = 0L
    private var catalogContinuation: CatalogContinuationV2? = null
    /** The page size [catalogContinuation] belongs to; the server ties a cursor to it. */
    private var catalogPageLimit = 0
    private var catalogRequestGeneration = 0L
    private var catalogQueryGeneration = 0L
    private var collectionsRequestGeneration = 0L
    private var headerDetailsGeneration = 0L
    // Library-list loads run one at a time, in order, so an older response
    // can't overwrite a newer one (on screen or in the offline cache). A
    // request made mid-load queues one follow-up pass.
    private var librariesJob: Job? = null
    private var librariesRecheckQueued = false
    // The last library list the server confirmed, hidden audiobook
    // libraries included. Later loads confirm a shrink against it, so a
    // partial list can't hide libraries or reach the offline cache, and a
    // transient failure re-shows it instead of the cache.
    private var serverLibraries: List<UserLibrary> = emptyList()
    private var pendingContentReload = false
    private val pageSize = 42

    private var shownBefore = false
    /** Counts the moments the server's pages may have changed under the ones held here. */
    private var changes = 0
    /** The [changes] each page's last successful read already covers. A page behind the count is stale. */
    private val changesRead = mutableMapOf<LibrariesSubtab, Int>()
    private var openPageRefresh: Job? = null
    /** [refreshOpenPage] was asked for while one ran. */
    private var refreshAgain = false
    /** How many titles, from the top of Browse, reach the end of what the grid shows. */
    private var browseTitlesShown = 0

    /** The A–Z jump while the Browse grid is in title order; see [CatalogLetterJump]. */
    private val letterJumpController = CatalogLetterJump(
        scope = viewModelScope,
        repository = catalogRepository,
        overlay = ::overlayLocalState,
    )
    val letterJump: StateFlow<CatalogLetterJumpState?> = letterJumpController.state

    /** Bumps when the profile hides or shows a library on another device. */
    val hiddenLibrariesRevision: StateFlow<Int> = personalDataRepository.hiddenLibrariesRevision
    private var seenHiddenLibrariesRevision = hiddenLibrariesRevision.value

    val libraryLayoutRevisions = sectionRepository.libraryLayoutRevisions

    fun refreshEditedLibrary() {
        val id = recommendedLoadedLibraryId ?: return
        if (_uiState.value.selectedTab == LibrariesSubtab.Recommended) loadRecommended(id, force = false)
    }

    init {
        playerSettingsStore?.showAudiobooksFlow
            ?.onEach { show ->
                if (show != showAudiobooks) {
                    showAudiobooks = show
                    _uiState.update { it.copy(showAudiobooks = show) }
                    refresh()
                }
            }
            ?.launchIn(viewModelScope)
        // Titles and descriptions are localized per metadata language.
        catalogLanguage?.revision
            ?.drop(1)
            ?.onEach { refreshAfterLanguageChange() }
            ?.launchIn(viewModelScope)
        refresh()
    }

    fun onHiddenLibrariesRevision(revision: Int) {
        if (revision == seenHiddenLibrariesRevision) return
        seenHiddenLibrariesRevision = revision
        refreshLibraryList()
    }

    private fun isHiddenAudiobookLibrary(library: UserLibrary): Boolean =
        !showAudiobooks && library.holdsOnlyAudiobooks

    fun refresh() = loadLibraries(reloadContent = true)

    /** Shows the change on the title's Recommended cards at once and drops it if the write fails. */
    fun setWatched(itemId: String, watched: Boolean) = watchedChanges.set(itemId, watched)

    /** Puts a change the server saved into the pages already loaded, Browse included. */
    private fun showSavedWatched(itemId: String, watched: Boolean) {
        val change = itemId to watched
        savedWatched = savedWatched + change
        _uiState.update {
            it.copy(
                sections = it.sections.withWatched(listOf(change)),
                catalogItems = it.catalogItems.withSavedWatched(listOf(change)),
            )
        }
        letterJumpController.update { if (it.contentId == itemId) it.withWatched(watched) else it }
        if (_uiState.value.filterState.dependsOnWatched) rereadBrowse()
    }

    /**
     * The change can add titles to the Browse list or take some out: read it
     * again, now if it is open and otherwise when it next is. A page of the old
     * list still on its way is dropped.
     */
    private fun rereadBrowse() {
        browseLoadedLibraryId = null
        ++catalogRequestGeneration
        _uiState.update { it.copy(isLoadingCatalog = false, isLoadingMoreCatalog = false) }
        val state = _uiState.value
        if (state.selectedTab == LibrariesSubtab.Browse) state.selectedLibraryId?.let { loadCatalog(it, reset = true, force = true) }
    }

    private fun List<BrowseItem>.withSavedWatched(changes: List<Pair<String, Boolean>>): List<BrowseItem> {
        if (changes.isEmpty()) return this
        val watched = changes.toMap()
        return map { item -> watched[item.contentId]?.let(item::withWatched) ?: item }
    }

    fun toggleFavorite(itemId: String, favorite: Boolean) =
        setMembership(itemId, MembershipPort.Kind.FAVORITE, favorite)

    fun toggleWatchlist(itemId: String, inWatchlist: Boolean) =
        setMembership(itemId, MembershipPort.Kind.WATCHLIST, inWatchlist)

    private fun setMembership(itemId: String, kind: MembershipPort.Kind, present: Boolean) {
        val intent = memberships.begin(itemId, kind, present)
        viewModelScope.launch { memberships.perform(intent) }
    }

    /**
     * The screen is on show: the tab was opened, a title or the player was
     * closed, or the app came back. Anything may have changed since it was
     * last here, so every page re-reads: the open one now, the others when
     * they are opened. What a page shows stays up until the answer arrives.
     */
    fun onShown() {
        refreshLibraryList()
        if (shownBefore) {
            changes++
            refreshOpenPage()
        }
        shownBefore = true
    }

    /**
     * The server reported a change while the screen is on show, which during
     * playback elsewhere is every few seconds. Recommended follows it live, as
     * Home does. Browse and Collections wait until they are next opened, as on
     * iPhone, so a grid being scrolled is not read again and again.
     */
    fun onServerChange() {
        changes++
        if (_uiState.value.selectedTab == LibrariesSubtab.Recommended) refreshOpenPage()
    }

    /** Read the open page again, with the indicator up. As on Home, a failed one leaves the page as it was. */
    fun pullToRefresh() {
        if (_uiState.value.isRefreshing) return
        _uiState.update { it.copy(isRefreshing = true) }
        refreshLibraryList()
        changes++
        refreshOpenPage()
        val refresh = openPageRefresh
        viewModelScope.launch {
            refresh?.join()
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    private fun isStale(page: LibrariesSubtab): Boolean = changesRead.getOrElse(page) { 0 } != changes

    /**
     * Re-read the open page and the library's size if the page is stale,
     * without clearing either. A load already running goes first, and may be
     * all it takes. One refresh runs at a time, and being asked again meanwhile
     * adds one more. A page that is stale without anyone asking stays so: a
     * change reported while Browse is being read waits for its next opening.
     * [openSelectedTab] cancels it, so the page on screen never waits for
     * another one; that one is still stale, and is read when it is next opened.
     */
    private fun refreshOpenPage() {
        if (openPageRefresh?.isActive == true) {
            refreshAgain = true
            return
        }
        if (!isStale(_uiState.value.selectedTab)) return
        openPageRefresh = viewModelScope.launch {
            do {
                refreshAgain = false
                val state = _uiState.first { !it.isLoadingOpenPage }
                val libraryId = state.selectedLibraryId ?: return@launch
                if (state.libraries.isEmpty() || !isStale(state.selectedTab)) continue
                loadLibraryCount(libraryId, keepOnFailure = true)
                // Not answered: the page stays as it is, and stale.
                when (state.selectedTab) {
                    LibrariesSubtab.Recommended -> {
                        loadRecommended(libraryId, force = true, quiet = true)
                        recommendedJob?.joinOrCancel()
                    }
                    LibrariesSubtab.Browse -> refreshCatalog(libraryId)
                    LibrariesSubtab.Collections -> readCollections(libraryId, quiet = true).joinOrCancel()
                }
            } while (refreshAgain)
        }
    }

    /** Wait for this read, and stop it when the wait is cancelled. */
    private suspend fun Job.joinOrCancel() = try {
        join()
    } finally {
        cancel()
    }

    /**
     * Re-fetch the library list, reloading the open library's content only when
     * the selection has to change. The screen calls this on every resume: this
     * VM outlives tab switches, so a list that loaded short (a partial server
     * response, or the cached fallback after a failed request) used to stay
     * short — hiding the switcher and every other library — until the process
     * died.
     */
    fun refreshLibraryList() {
        // A library opened without collections can gain some while the app
        // runs; with one library there is no reopening to learn it, so look
        // again each time the screen comes back.
        val state = _uiState.value
        val libraryId = state.selectedLibraryId
        if (libraryId != null && !state.hasCollections) loadCollections(libraryId, force = true)
        loadLibraries(reloadContent = false)
    }

    private fun loadLibraries(reloadContent: Boolean) {
        if (reloadContent) pendingContentReload = true
        if (librariesJob?.isActive == true) {
            librariesRecheckQueued = true
            return
        }
        librariesJob = viewModelScope.launch {
            do {
                librariesRecheckQueued = false
                // Each pass takes the reload owed so far, so a background
                // re-check never inherits a full refresh it didn't run.
                val reload = pendingContentReload
                pendingContentReload = false
                loadLibrariesPass(reload)
            } while (librariesRecheckQueued)
        }
    }

    private suspend fun loadLibrariesPass(reload: Boolean) {
        _uiState.update {
            it.copy(
                isLoadingLibraries = true,
                librariesError = null,
            )
        }

        // Once a list is known, every load confirms a shrink before trusting
        // it (a short list is the failure this screen recovers from); a real
        // removal (revoked access, deleted library) repeats and applies. Only
        // the first load may fall back to the offline cache.
        val known = serverLibraries
        val fetched = if (reload && known.isEmpty()) {
            personalDataRepository.listUserLibraries()
        } else {
            personalDataRepository.recheckUserLibraries(known.mapTo(mutableSetOf()) { it.id })
        }
        // A transient failure re-shows the known list, re-filtered so a Show
        // Audiobooks change or a newly hidden library still applies. Auth
        // failures fall through and clear it.
        val result = if (fetched.canServeCache() && known.isNotEmpty()) {
            ApiResult.Success(personalDataRepository.withoutHidden(known))
        } else {
            fetched
        }
        when (result) {
            is ApiResult.Success -> {
                serverLibraries = result.data
                // Libraries is the unified hub for every library type
                // (video / audio / reading). The selector lists them all
                // and ItemDetail routes each item to the right player or
                // reader by its type.
                val libraries = result.data
                    .filterNot(::isHiddenAudiobookLibrary)
                    .sortedBy { library -> library.sortOrder }
                // Recovering from an emptied list (an earlier failure
                // cleared it, sections included) owes a content reload too.
                val recovering = _uiState.value.libraries.isEmpty()
                val previousLibraryId = _uiState.value.selectedLibraryId
                // The first load reopens the library this profile picked last.
                val selectedLibraryId = (previousLibraryId ?: browsePrefs?.lastLibraryId())
                    ?.takeIf { currentId -> libraries.any { it.id == currentId } }
                    ?: libraries.firstOrNull()?.id
                // A *new* selection (first load, or the prior library
                // vanished) gets the same reset as selectLibrary. An
                // unchanged selection keeps its rows and active filters.
                // A library keeps what it is narrowed to across a list refresh
                // while it still offers that: a mixed one its Movies or Series
                // side, a books one its format.
                val previousScope = _uiState.value.mediaScope
                val offered = libraries.firstOrNull { it.id == selectedLibraryId }?.mediaScopes(showAudiobooks) ?: listOf(null)
                val mediaScope = previousScope.takeIf { selectedLibraryId == previousLibraryId && it in offered } ?: offered.first()
                val selectionChanged = selectedLibraryId != previousLibraryId || mediaScope != previousScope
                if (selectionChanged) resetForLibrary(selectedLibraryId, mediaScope)
                _uiState.update {
                    it.copy(
                        isLoadingLibraries = false,
                        libraries = libraries,
                        librariesError = null,
                    )
                }

                if (selectedLibraryId != null && (reload || selectionChanged || recovering)) {
                    loadCurrentTab(selectedLibraryId, force = true)
                    loadHeaderDetails(selectedLibraryId)
                }
            }
            is ApiResult.Error -> {
                // Revoked access drops the baseline; a transient failure keeps
                // it, since hidden libraries can outlive an empty screen.
                if (!result.canServeCache()) serverLibraries = emptyList()
                _uiState.update {
                    it.copy(
                        isLoadingLibraries = false,
                        libraries = emptyList(),
                        sections = emptyList(),
                        librariesError = result.errorText(CommonR.string.library_error_loadLibraries),
                    )
                }
            }
            is ApiResult.NetworkError -> {
                _uiState.update {
                    it.copy(
                        isLoadingLibraries = false,
                        libraries = emptyList(),
                        sections = emptyList(),
                        librariesError = result.detailedErrorText(),
                    )
                }
            }
        }
    }

    private fun refreshAfterLanguageChange() {
        recommendedJob?.cancel()
        recommendedLoadedLibraryId = null
        browseLoadedLibraryId = null
        collectionsLoadedLibraryId = null
        ++recommendedRequestGeneration
        ++catalogRequestGeneration
        ++catalogQueryGeneration
        ++collectionsRequestGeneration
        catalogContinuation = null
        letterJumpController.reset(null)
        _uiState.update {
            it.copy(
                sections = emptyList(),
                catalogItems = emptyList(),
                collectionSections = emptyList(),
                availableFilters = null,
                isLoadingSections = false,
                isLoadingCatalog = false,
                isLoadingMoreCatalog = false,
                isLoadingCollections = false,
            )
        }
        refresh()
    }

    /**
     * The server reported an access change: the library list, sections,
     * titles, facets, and collections may all differ under the new policy.
     * Forget which subtabs are loaded and the cached facets, then reload the
     * library list and the visible subtab; the others reload when opened.
     */
    fun refreshAfterAccessChange() {
        recommendedLoadedLibraryId = null
        browseLoadedLibraryId = null
        collectionsLoadedLibraryId = null
        // A facet load still in flight was answered under the old policy;
        // without a new query generation it would refill the facets cleared
        // here, and Browse would not fetch them again.
        ++catalogQueryGeneration
        _uiState.update { it.copy(availableFilters = null) }
        refresh()
    }

    fun selectLibrary(libraryId: Int) {
        // Only a pick is remembered. A library opened because the picked one is
        // missing must not replace it: it may be back next time.
        browsePrefs?.rememberLastLibrary(libraryId)
        if (_uiState.value.selectedLibraryId == libraryId) return
        val library = _uiState.value.libraries.firstOrNull { it.id == libraryId }
        resetForLibrary(libraryId, library?.mediaScopes(showAudiobooks)?.first())
        loadCurrentTab(libraryId, force = true)
        loadHeaderDetails(libraryId)
    }

    fun selectMediaScope(mediaScope: String?) {
        val state = _uiState.value
        if (mediaScope !in state.mediaScopes || state.mediaScope == mediaScope) return
        val libraryId = state.selectedLibraryId ?: return
        resetForLibrary(libraryId, mediaScope)
        loadCurrentTab(libraryId, force = true)
        loadHeaderDetails(libraryId)
    }

    /**
     * Read what the phone header and menu show about the open library: its
     * size under the current scope, and whether it has collections. The
     * collections load early so a new section can appear immediately.
     * [loadCollections] defers removing a section until the next visit.
     */
    private fun loadHeaderDetails(libraryId: Int) {
        loadLibraryCount(libraryId, keepOnFailure = false)
        loadCollections(libraryId, force = false)
    }

    private fun loadLibraryCount(libraryId: Int, keepOnFailure: Boolean) {
        val mediaScope = _uiState.value.mediaScope
        val generation = ++headerDetailsGeneration
        viewModelScope.launch {
            val count = catalogRepository.libraryCount(libraryId, mediaScope)
            _uiState.update {
                if (generation == headerDetailsGeneration && it.selectedLibraryId == libraryId && it.mediaScope == mediaScope) {
                    it.copy(libraryCount = count ?: it.libraryCount.takeIf { keepOnFailure })
                } else {
                    it
                }
            }
        }
    }

    /**
     * Point the state at [libraryId] and [mediaScope], dropping the previous
     * selection's rows, filter vocabulary and letter, and invalidating its
     * in-flight requests. Restores this library and scope's persisted
     * filter/sort state (iOS parity) so a preserved selection doesn't flash the
     * unfiltered grid; defaults to a clean filter — and therefore Date
     * Added, newest first — when nothing is saved.
     */
    private fun resetForLibrary(libraryId: Int?, mediaScope: String?) {
        // A pull on the page being left must not keep its indicator over the new one.
        openPageRefresh?.cancel()
        recommendedJob?.cancel()
        recommendedLoadedLibraryId = null
        browseLoadedLibraryId = null
        collectionsLoadedLibraryId = null
        ++recommendedRequestGeneration
        ++catalogRequestGeneration
        ++catalogQueryGeneration
        ++collectionsRequestGeneration
        catalogContinuation = null
        letterJumpController.reset(null)
        val savedFilterState = libraryId?.let { browsePrefs?.savedState(it, mediaScope) } ?: CatalogFilterState()
        val hasCollections = libraryId?.let { browsePrefs?.hasCollections(it) } ?: true
        _uiState.update {
            val (restoredSort, restoredOrder) = restoredLibraryBrowseSort(savedFilterState)
            val restoredFilterState = savedFilterState.copy(sort = restoredSort.wireValue, order = restoredOrder)
            it.copy(
                selectedLibraryId = libraryId,
                mediaScope = mediaScope,
                // A library without the Collections section never opens on
                // it, which would leave no section selected in the menu.
                selectedTab = if (!hasCollections && it.selectedTab == LibrariesSubtab.Collections) {
                    LibrariesSubtab.Recommended
                } else {
                    it.selectedTab
                },
                hasCollections = hasCollections,
                libraryCount = if (libraryId == it.selectedLibraryId && mediaScope == it.mediaScope) it.libraryCount else null,
                browseFilteredTotal = null,
                sections = emptyList(),
                sectionsError = null,
                isLoadingSections = false,
                catalogItems = emptyList(),
                catalogTotal = 0,
                catalogHasMore = false,
                isLoadingCatalog = false,
                isLoadingMoreCatalog = false,
                filterState = restoredFilterState,
                browseSort = restoredSort,
                availableFilters = null,
                preserveFilters = libraryId?.let { id -> browsePrefs?.preserveEnabled(id, mediaScope) } ?: true,
                catalogError = null,
                catalogLoadMoreError = null,
                collectionSections = emptyList(),
                collectionsError = null,
                isLoadingCollections = false,
            )
        }
    }

    fun selectTab(tab: LibrariesSubtab) {
        if (_uiState.value.selectedTab == tab) return
        _uiState.update { it.copy(selectedTab = tab) }
        openSelectedTab()
    }

    /** Load the page just opened, or re-read it if it went stale while another was open. */
    private fun openSelectedTab() {
        val libraryId = _uiState.value.selectedLibraryId ?: return
        openPageRefresh?.cancel()
        loadCurrentTab(libraryId, force = false)
        refreshOpenPage()
    }

    /** Apply a new facet/match filter selection, persist it (when preserve is
     *  on), and reload the catalog. Mirrors BrowseViewModel.applyFilterState. */
    fun applyFilterState(state: CatalogFilterState) {
        val current = _uiState.value.filterState
        // [selectBrowseSort] owns sort/order. Callers derive `state` from a
        // composition snapshot that can be a frame stale — the Reset control
        // changes the sort and clears the facets in the same frame — so take
        // only the facet/match parts and keep the sort already committed here.
        val reconciled = state.copy(sort = current.sort, order = current.order)
        if (reconciled == current) return
        _uiState.update {
            it.copy(
                filterState = reconciled,
                catalogItems = emptyList(),
                catalogTotal = 0,
                catalogHasMore = false,
                browseFilteredTotal = null,
            )
        }
        browsePrefs?.saveState(_uiState.value.selectedLibraryId, reconciled, _uiState.value.mediaScope)
        _uiState.value.selectedLibraryId?.let { loadCatalog(it, reset = true, force = true) }
    }

    fun setPreserveFilters(enabled: Boolean) {
        val libraryId = _uiState.value.selectedLibraryId
        browsePrefs?.setPreserveEnabled(libraryId, enabled, _uiState.value.mediaScope)
        _uiState.update { it.copy(preserveFilters = enabled) }
        if (enabled) browsePrefs?.saveState(libraryId, _uiState.value.filterState, _uiState.value.mediaScope)
    }

    /**
     * Sort the Browse grid by [sort]. Picking the active sort again flips its
     * direction; a new sort starts in its own default direction. [order]
     * forces a direction (Reset).
     */
    fun selectBrowseSort(sort: CatalogSortField, order: String? = null) {
        val current = _uiState.value
        val nextOrder = order ?: if (sort == current.browseSort) {
            if (current.browseOrder == "asc") "desc" else "asc"
        } else {
            sort.defaultOrder
        }
        // The sort rides the persisted filter state so "Preserve sort & filters"
        // actually restores it, instead of the chips coming back while the sort
        // snaps to Date Added.
        val nextFilterState = current.filterState.copy(
            sort = sort.wireValue,
            order = nextOrder,
        )
        // The current page stays on screen until the re-sorted one replaces
        // it, so the grid and its sort menu stay mounted: picking the active
        // sort again flips it with the menu still open.
        _uiState.update {
            it.copy(
                browseSort = sort,
                filterState = nextFilterState,
            )
        }
        browsePrefs?.saveState(_uiState.value.selectedLibraryId, nextFilterState, _uiState.value.mediaScope)
        _uiState.value.selectedLibraryId?.let { loadCatalog(it, reset = true, force = true) }
    }

    /** The finger rests on [letter] in the rail: read where a jump would land. */
    fun prepareLetterJump(letter: String) = letterJumpController.prepareJump(letter)

    /** List position of [letter]'s first title, once the titles there are read or briefly awaited. */
    suspend fun letterJumpPosition(letter: String): Int? = letterJumpController.positionForJump(letter)

    fun selectViewDensity(density: CatalogViewDensity) {
        if (_uiState.value.catalogDensity == density) return
        _uiState.update { it.copy(catalogDensity = density) }
    }

    /** The Browse grid shows titles up to the [count]th. */
    fun onTitlesShown(count: Int) {
        browseTitlesShown = count
    }

    fun loadMoreCatalog() {
        val state = _uiState.value
        val libraryId = state.selectedLibraryId ?: return
        if (state.catalogError != null || state.isLoadingCatalog || state.isLoadingMoreCatalog || !state.catalogHasMore) return
        // The next page follows on from the list the refresh is about to show; the grid asks again then.
        if (state.isRefreshingCatalog) return
        loadCatalog(libraryId, reset = catalogContinuation == null, force = true)
    }

    private fun loadCurrentTab(libraryId: Int, force: Boolean) {
        when (_uiState.value.selectedTab) {
            LibrariesSubtab.Recommended -> loadRecommended(libraryId, force)
            LibrariesSubtab.Browse -> loadCatalog(libraryId, reset = true, force = force)
            LibrariesSubtab.Collections -> loadCollections(libraryId, force)
        }
    }

    fun showBrowseFromRecommended() {
        _uiState.update { it.copy(selectedTab = LibrariesSubtab.Browse) }
        openSelectedTab()
    }

    fun retryCurrentTab() {
        _uiState.value.selectedLibraryId?.let { loadCurrentTab(it, force = true) }
    }

    /** [quiet] keeps the rows on screen until the server answers, and when it doesn't. */
    private fun loadRecommended(libraryId: Int, force: Boolean, quiet: Boolean = false) {
        val revision = libraryLayoutRevisions.value[libraryId]
        if (!force && recommendedLoadedLibraryId == libraryId && recommendedLayoutRevision == revision) return
        // A page forgotten after an access change stays forgotten until a full load, so its old rows can't return.
        if (!quiet) recommendedLoadedLibraryId = libraryId
        recommendedLayoutRevision = revision
        val mediaScope = _uiState.value.mediaScope
        val covers = changes
        val requestGeneration = ++recommendedRequestGeneration
        val savedBefore = savedWatched.size
        recommendedJob?.cancel()
        recommendedJob = viewModelScope.launch {
            if (!isRecommendedRequestCurrent(requestGeneration, libraryId)) return@launch
            _uiState.update {
                if (!quiet && isRecommendedRequestCurrent(requestGeneration, libraryId, it)) {
                    it.copy(
                        isLoadingSections = true,
                        sectionsError = null,
                        sections = emptyList(),
                    )
                } else {
                    it
                }
            }

            val owner = sectionRepository.captureLibrarySectionAuthority()
            if (!isRecommendedRequestCurrent(requestGeneration, libraryId)) return@launch
            if (owner == null) {
                recommendedLoadedLibraryId = null
                _uiState.update { it.copy(isLoadingSections = false, sections = emptyList(), sectionsError = UiText.Res(CommonR.string.library_error_signInForSections)) }
                return@launch
            }
            var read = RecommendationMembershipRead(owner.identityGeneration, memberships.readWitnesses())
            var offline = false
            val result = sectionRepository.getLibrarySections(libraryId, owner) {
                offline = true
                // Offline rows may predate every confirmation in this session.
                read = read.copy(witnesses = emptySet())
            }
            val valid = sectionRepository.isLibrarySectionAuthorityCurrent(owner)
            if (!isRecommendedRequestCurrent(requestGeneration, libraryId) || !kotlinx.coroutines.currentCoroutineContext().isActive) return@launch
            if (!valid) {
                recommendedLoadedLibraryId = null
                _uiState.update { it.copy(isLoadingSections = false, sections = emptyList()) }
                return@launch
            }
            if (quiet && (offline || result !is ApiResult.Success)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val permits = Semaphore(3)
                    val shown = if (showAudiobooks) result.data.sections else result.data.sections.withoutContinueListening()
                    val scoped = shown.map { section ->
                        async {
                            permits.withPermit {
                                scopeLibrarySection(section, mediaScope) { cursor ->
                                    currentCoroutineContext().ensureActive()
                                    sectionRepository.getLibrarySectionCatalogItems(libraryId, section.id, owner, cursor)
                                }
                            }
                        }
                    }.awaitAll()
                    if (!isRecommendedRequestCurrent(requestGeneration, libraryId)) return@launch
                    val stillAuthorized = sectionRepository.isLibrarySectionAuthorityCurrent(owner)
                    if (!isRecommendedRequestCurrent(requestGeneration, libraryId) || !currentCoroutineContext().isActive) return@launch
                    if (!stillAuthorized) {
                        recommendedLoadedLibraryId = null
                        _uiState.update { it.copy(isLoadingSections = false, sections = emptyList()) }
                        return@launch
                    }
                    if (!offline && scoped.none { it.refillFailed }) changesRead[LibrariesSubtab.Recommended] = covers
                    _uiState.update {
                        if (isRecommendedRequestCurrent(requestGeneration, libraryId, it)) {
                            it.withShelves(scoped, read, quiet)
                                .let { page -> page.copy(sections = page.sections.withWatched(savedWatched.drop(savedBefore))) }
                        } else {
                            it
                        }
                    }
                }
                is ApiResult.Error -> {
                    if (!isRecommendedRequestCurrent(requestGeneration, libraryId)) return@launch
                    _uiState.update {
                        if (isRecommendedRequestCurrent(requestGeneration, libraryId, it)) {
                            it.copy(
                                isLoadingSections = false,
                                sections = emptyList(),
                                sectionsError = result.errorText(CommonR.string.library_error_loadRecommendations),
                            )
                        } else {
                            it
                        }
                    }
                }
                is ApiResult.NetworkError -> {
                    if (!isRecommendedRequestCurrent(requestGeneration, libraryId)) return@launch
                    _uiState.update {
                        if (isRecommendedRequestCurrent(requestGeneration, libraryId, it)) {
                            it.copy(
                                isLoadingSections = false,
                                sections = emptyList(),
                                sectionsError = result.detailedErrorText(),
                            )
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    private fun loadCatalog(libraryId: Int, reset: Boolean, force: Boolean) {
        if (reset && !force && browseLoadedLibraryId == libraryId && _uiState.value.catalogItems.isNotEmpty()) {
            return
        }
        browseLoadedLibraryId = libraryId
        // A list read from its start needs no refresh of the one it replaces.
        if (reset) openPageRefresh?.cancel()
        val requestState = _uiState.value
        val requestIdentity = requestState.catalogIdentity(libraryId)
        val covers = changes
        // The letter index is read beside the first page, so the rail is
        // ready when the grid is.
        if (reset) {
            letterJumpController.reset(
                requestState.letterQuery(libraryId).takeIf { requestState.isTitleOrdered },
            )
        }
        val requestGeneration = ++catalogRequestGeneration
        val queryGeneration =
            if (reset) ++catalogQueryGeneration else catalogQueryGeneration
        val savedBefore = savedWatched.size
        val offset = if (reset) 0 else requestState.catalogItems.size
        val limit = if (reset) requestState.firstPageLimit else catalogPageLimit
        viewModelScope.launch {
            if (!isCatalogRequestCurrent(requestGeneration, requestIdentity)) return@launch

            if (reset && requestState.availableFilters == null) {
                launch {
                    // includeTechnical: resolution + audio/subtitle-language facets
                    // are only fetched on request (iOS parity). Keep the FULL
                    // response so the filter sheet has every facet, not just genres.
                    when (val filters = catalogRepository.getFilters(libraryId, includeTechnical = true)) {
                        is ApiResult.Success -> {
                            if (!isCatalogQueryCurrent(queryGeneration, requestIdentity)) {
                                return@launch
                            }
                            _uiState.update {
                                if (isCatalogQueryCurrent(queryGeneration, requestIdentity, it)) {
                                    it.copy(availableFilters = filters.data)
                                } else {
                                    it
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }

            _uiState.update {
                if (!isCatalogRequestCurrent(requestGeneration, requestIdentity, it)) {
                    it
                } else if (reset) {
                    it.copy(isLoadingCatalog = true, isLoadingMoreCatalog = false, catalogError = null, catalogLoadMoreError = null, catalogLibraryHasItems = null)
                } else {
                    it.copy(isLoadingMoreCatalog = true, catalogLoadMoreError = null)
                }
            }

            var offline = false
            val readAtMs = System.currentTimeMillis()
            when (
                val result = browsePage(requestState, libraryId, if (reset) null else catalogContinuation, limit) { offline = true }
            ) {
                is ApiResult.Success -> {
                    // Overlay local optimistic watched/favorite (mirrors Home/Browse).
                    // The saved page can predate any change made here.
                    val overlaid = overlayLocalState(result.data.items, if (offline) 0L else readAtMs)
                    if (!isCatalogRequestCurrent(requestGeneration, requestIdentity)) return@launch
                    // Loading stays up meanwhile, so the wrong message never flashes.
                    val libraryHasItems = if (reset) libraryHasItems(requestState, libraryId, overlaid) else null
                    if (!isCatalogRequestCurrent(requestGeneration, requestIdentity)) return@launch
                    catalogContinuation = result.data.continuation
                    catalogPageLimit = limit
                    val items = overlaid.withSavedWatched(savedWatched.drop(savedBefore))
                    if (reset) letterJumpController.seed(items, result.data.windowCursor)
                    if (reset && !offline) changesRead[LibrariesSubtab.Browse] = covers
                    _uiState.update {
                        if (isCatalogRequestCurrent(requestGeneration, requestIdentity, it)) {
                            it.copy(
                                isLoadingCatalog = false,
                                isLoadingMoreCatalog = false,
                                catalogItems = if (reset) items else it.catalogItems + items,
                                catalogTotal = result.data.total,
                                browseFilteredTotal = if (reset) {
                                    result.data.total.takeIf { result.data.totalExact != false }
                                } else {
                                    it.browseFilteredTotal
                                },
                                catalogHasMore = result.data.hasMore,
                                catalogLibraryHasItems = if (reset) libraryHasItems else it.catalogLibraryHasItems,
                                browseMediaType = facetMediaType(overlaid) ?: it.browseMediaType,
                                catalogError = null,
                            )
                        } else {
                            it
                        }
                    }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    if (!isCatalogRequestCurrent(requestGeneration, requestIdentity)) return@launch
                    if (result.isExpiredCursor) catalogContinuation = null
                    val message = if (result is ApiResult.NetworkError) {
                        result.detailedErrorText()
                    } else {
                        result.errorText(CommonR.string.library_error_loadCatalog)
                    }
                    _uiState.update {
                        if (isCatalogRequestCurrent(requestGeneration, requestIdentity, it)) {
                            it.copy(
                                isLoadingCatalog = false,
                                isLoadingMoreCatalog = false,
                                catalogError = if (reset) message else it.catalogError,
                                catalogLoadMoreError = message.takeUnless { reset },
                            )
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    /**
     * Read Browse again from its top to just past what the grid shows, and keep
     * the grid as it is until all of that is here, so it keeps its place. The
     * titles loaded beyond go: any of them may have left the list, as one just
     * watched leaves Unwatched. Scrolling on loads them again from the new read.
     */
    private suspend fun refreshCatalog(libraryId: Int) {
        _uiState.update { it.copy(isRefreshingCatalog = true) }
        try {
            readCatalogAgain(libraryId)
        } finally {
            _uiState.update { it.copy(isRefreshingCatalog = false) }
        }
    }

    private suspend fun readCatalogAgain(libraryId: Int) {
        val request = _uiState.value
        val identity = request.catalogIdentity(libraryId)
        val covers = changes
        val savedBefore = savedWatched.size
        val generation = ++catalogRequestGeneration
        // Asked again after each page, since the grid can scroll on meanwhile.
        fun titlesWanted() = minOf(request.catalogItems.size, browseTitlesShown + pageSize)
        // Past the first page, the largest pages take the fewest reads.
        val limit = if (titlesWanted() > pageSize) CatalogPositionPager.PAGE_SIZE else request.firstPageLimit
        val pages = mutableListOf<CatalogResponse>()
        val readAtMs = System.currentTimeMillis()
        do {
            var offline = false
            val page = browsePage(request, libraryId, pages.lastOrNull()?.continuation, limit) { offline = true }
            if (page !is ApiResult.Success || offline || !isCatalogRequestCurrent(generation, identity)) return
            pages += page.data
        } while (page.data.continuation != null && pages.sumOf { it.items.size } < titlesWanted())
        val first = pages.first()
        val last = pages.last()
        val fresh = overlayLocalState(pages.flatMap { it.items }, readAtMs)
        val libraryHasItems = libraryHasItems(request, libraryId, fresh)
        if (!isCatalogRequestCurrent(generation, identity)) return
        if (request.isTitleOrdered && !letterJumpController.refresh(request.letterQuery(libraryId), fresh.withSavedWatched(savedWatched.drop(savedBefore)), first.windowCursor)) {
            return
        }
        if (!isCatalogRequestCurrent(generation, identity)) return
        catalogContinuation = last.continuation
        catalogPageLimit = limit
        changesRead[LibrariesSubtab.Browse] = covers
        _uiState.update {
            it.copy(
                catalogItems = fresh.withSavedWatched(savedWatched.drop(savedBefore)),
                catalogTotal = first.total,
                browseFilteredTotal = first.total.takeIf { first.totalExact != false },
                catalogHasMore = last.hasMore,
                catalogLibraryHasItems = libraryHasItems,
                browseMediaType = facetMediaType(fresh) ?: it.browseMediaType,
                catalogError = null,
                catalogLoadMoreError = null,
            )
        }
    }

    private suspend fun browsePage(
        request: LibrariesUiState,
        libraryId: Int,
        continuation: CatalogContinuationV2?,
        limit: Int,
        onCached: () -> Unit,
    ): ApiResult<CatalogResponse> = catalogRepository.browse(
        libraryId = libraryId,
        mediaType = request.mediaScope,
        sort = request.browseSort.wireValue,
        order = request.browseOrder,
        continuation = continuation,
        limit = limit,
        // Full facet filtering (genre/decade/rating/studio/language/...)
        // via the shared query builder — replaces the single-genre param.
        queryGroups = CatalogFilterQueryBuilder.buildGroups(request.filterState),
        match = CatalogFilterQueryBuilder.matchParam(request.filterState)
            .takeIf { request.filterState.hasActiveFilters },
        onCached = onCached,
    )

    private val LibrariesUiState.isTitleOrdered: Boolean
        get() = browseSort.wireValue == CatalogLetterJump.TITLE_SORT

    /**
     * In title order the first page is one whole pager page, so the full-length
     * grid need not read it again.
     */
    private val LibrariesUiState.firstPageLimit: Int
        get() = if (isTitleOrdered) CatalogLetterJump.TITLE_FIRST_PAGE_SIZE else pageSize

    private fun LibrariesUiState.letterQuery(libraryId: Int) =
        CatalogLetterQuery.of(libraryId, mediaScope, browseOrder, filterState)

    /**
     * Why a first page is empty: it only says this view matched nothing (#451).
     * With nothing narrowing it, the page was the whole library; otherwise one
     * unfiltered item decides. A Movies/Series view of a mixed library asks
     * within that type, as Apple does. Null when the page has titles.
     */
    private suspend fun libraryHasItems(request: LibrariesUiState, libraryId: Int, firstPage: List<BrowseItem>): Boolean? = when {
        firstPage.isNotEmpty() -> null
        !request.filterState.hasActiveFilters -> false
        else -> catalogRepository.libraryHasItems(libraryId, request.mediaScope)
    }

    /** Books have facets of their own (author/narrator/series); an ebook has no narrator. */
    private fun facetMediaType(items: List<BrowseItem>): BrowseFacetMediaType? {
        val state = _uiState.value
        val library = state.libraries.firstOrNull { it.id == state.selectedLibraryId }
        return when {
            library != null && isBooksLibraryType(library.type) ->
                if (state.mediaScope == BookFormats.EBOOK || !library.holdsAudiobooks) BrowseFacetMediaType.Ebook
                else BrowseFacetMediaType.Audiobook
            else -> items.firstOrNull()?.browseFacetMediaType
        }
    }

    /** Overlay local optimistic watched/favorite onto the library grid, so an
     *  offline mutation, or one made after the read that started at [readAtMs],
     *  shows immediately. Mirrors Home/Browse. No-op on the default port. */
    private suspend fun overlayLocalState(items: List<BrowseItem>, readAtMs: Long): List<BrowseItem> {
        val ids = items.map { it.contentId }.distinct()
        if (ids.isEmpty()) return items
        val local = userItemState.localContentStates(ids)
        if (local.isEmpty()) return items
        return items.map { item ->
            val ls = local[item.contentId] ?: return@map item
            item.copy(userState = item.userState.withLocalContentState(ls, readAtMs))
        }
    }

    private fun loadCollections(libraryId: Int, force: Boolean) {
        // Already shown, or already on its way (the early load the header
        // starts when a library opens).
        val current = _uiState.value
        if (!force && collectionsLoadedLibraryId == libraryId && (current.collectionSections.isNotEmpty() || current.isLoadingCollections)) {
            return
        }
        readCollections(libraryId, quiet = false)
    }

    /** [quiet] keeps the collections on screen until the server answers, and when it doesn't. */
    private fun readCollections(libraryId: Int, quiet: Boolean): Job {
        if (!quiet) collectionsLoadedLibraryId = libraryId // As in [loadRecommended].
        val covers = changes
        val requestGeneration = ++collectionsRequestGeneration
        return viewModelScope.launch {
            if (!isCollectionsRequestCurrent(requestGeneration, libraryId)) return@launch
            _uiState.update {
                if (!quiet && isCollectionsRequestCurrent(requestGeneration, libraryId, it)) {
                    it.copy(
                        isLoadingCollections = true,
                        collectionsError = null,
                        collectionSections = emptyList(),
                    )
                } else {
                    it
                }
            }
            val result = sectionRepository.getLibraryCollectionsGrouped(libraryId)
            if (quiet && result !is ApiResult.Success) return@launch
            when (result) {
                is ApiResult.Success -> {
                    if (!isCollectionsRequestCurrent(requestGeneration, libraryId)) return@launch
                    changesRead[LibrariesSubtab.Collections] = covers
                    val sections = result.data.toSections()
                    browsePrefs?.rememberHasCollections(libraryId, sections.isNotEmpty())
                    _uiState.update {
                        if (isCollectionsRequestCurrent(requestGeneration, libraryId, it)) {
                            it.copy(
                                isLoadingCollections = false,
                                collectionSections = sections,
                                collectionsError = null,
                                // The menu gains the section as soon as there
                                // is something in it; losing it waits for the
                                // library's next opening, so a section never
                                // vanishes from under a finger.
                                hasCollections = it.hasCollections || sections.isNotEmpty(),
                            )
                        } else {
                            it
                        }
                    }
                }
                is ApiResult.Error -> {
                    if (!isCollectionsRequestCurrent(requestGeneration, libraryId)) return@launch
                    _uiState.update {
                        if (isCollectionsRequestCurrent(requestGeneration, libraryId, it)) {
                            it.copy(
                                isLoadingCollections = false,
                                collectionsError = result.errorText(CommonR.string.collections_error_loadCollections),
                            )
                        } else {
                            it
                        }
                    }
                }
                is ApiResult.NetworkError -> {
                    if (!isCollectionsRequestCurrent(requestGeneration, libraryId)) return@launch
                    _uiState.update {
                        if (isCollectionsRequestCurrent(requestGeneration, libraryId, it)) {
                            it.copy(
                                isLoadingCollections = false,
                                collectionsError = result.detailedErrorText(),
                            )
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    private fun isRecommendedRequestCurrent(
        generation: Long,
        libraryId: Int,
        state: LibrariesUiState = _uiState.value,
    ): Boolean =
        generation == recommendedRequestGeneration && state.selectedLibraryId == libraryId

    private fun isCatalogRequestCurrent(
        generation: Long,
        identity: CatalogRequestIdentity,
        state: LibrariesUiState = _uiState.value,
    ): Boolean =
        generation == catalogRequestGeneration &&
            identity.matches(state)

    private fun isCatalogQueryCurrent(
        generation: Long,
        identity: CatalogRequestIdentity,
        state: LibrariesUiState = _uiState.value,
    ): Boolean =
        generation == catalogQueryGeneration &&
            identity.matches(state)

    private fun CatalogRequestIdentity.matches(state: LibrariesUiState): Boolean =
        state.selectedLibraryId == libraryId &&
            state.mediaScope == mediaScope &&
            state.browseSort == browseSort &&
            state.filterState == filterState

    private fun isCollectionsRequestCurrent(
        generation: Long,
        libraryId: Int,
        state: LibrariesUiState = _uiState.value,
    ): Boolean =
        generation == collectionsRequestGeneration && state.selectedLibraryId == libraryId

    private data class CatalogRequestIdentity(
        val libraryId: Int,
        val mediaScope: String?,
        val browseSort: CatalogSortField,
        val filterState: CatalogFilterState,
    )

    private fun LibrariesUiState.catalogIdentity(libraryId: Int) =
        CatalogRequestIdentity(libraryId, mediaScope, browseSort, filterState)
}

@Composable
fun LibrariesScreen(
    onItemClick: (String, Int?) -> Unit,
    onCollectionClick: (LibraryCollection, Int, String?) -> Unit,
    /** Opens a personal collection by id, from a Recommended row of collections. */
    onPersonalCollectionClick: ((String) -> Unit)? = null,
    /** Opens a Recommended row's full page: the row, its library, and the Movies/Series scope. */
    onExploreSection: ((ResolvedSection, Int, String?) -> Unit)? = null,
    viewModel: LibrariesViewModel,
    activeProfile: Profile?,
    remoteControl: TopBarRemoteControl,
    onSearchClick: () -> Unit,
    onRequestsClick: (() -> Unit)?,
    onWatchPartyClick: (() -> Unit)?,
    onSettingsClick: () -> Unit,
    onSignOutClick: (removeServer: Boolean) -> Unit,
    shuffleLauncher: org.siloserver.silo.common.ui.ShuffleLauncher? = null,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsState()
    val letterJump by viewModel.letterJump.collectAsState()
    val shownRatingSources = org.siloserver.silo.android.ui.components.rememberShownRatingSources()
    val selectedLibrary = state.libraries.firstOrNull { it.id == state.selectedLibraryId }
    var editingRows by rememberSaveable { mutableStateOf(false) }
    // Without a library the editor would open on Home.
    val customizedLibraryId = state.selectedLibraryId.takeIf { editingRows }
    if (customizedLibraryId != null) {
        HomeSectionsEditor(
            onDismiss = { editingRows = false },
            activeProfile = activeProfile,
            libraryId = customizedLibraryId,
        )
    }
    // Movie, TV, and mixed libraries shuffle from the Browse tab when the
    // server offers it.
    // A Movies- or Series-scoped mixed library offers no shuffle: a shuffle
    // request carries no media type, so it would draw from both.
    val onShuffle = selectedLibrary
        ?.takeIf { state.selectedTab == LibrariesSubtab.Browse }
        ?.takeIf { state.mediaScope == null }
        ?.takeIf { org.siloserver.silo.model.shuffle.isShuffleLibraryType(it.type) }
        ?.takeIf { shuffleLauncher?.supports(org.siloserver.silo.model.shuffle.ShuffleScopeKind.LIBRARY) == true }
        ?.let { library ->
            {
                shuffleLauncher?.start(org.siloserver.silo.model.shuffle.ShuffleScopeKind.LIBRARY, library.id.toString())
                Unit
            }
        }

    // Re-check the library list and pages on every resume: entering the tab,
    // closing a title and returning to the app. The VM outlives all three, so
    // without this it keeps showing what it loaded first until restart.
    val lifecycleOwner = LocalLifecycleOwner.current
    val realtime = koinInject<HomeRealtimeCoordinator>()
    LaunchedEffect(lifecycleOwner, viewModel, realtime) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.onShown()
            realtime.refreshSignals.collect { viewModel.onServerChange() }
        }
    }
    // A library hidden or shown on another device lands on foreground, which
    // can be after this resume's re-check; re-check again when it does.
    val hiddenLibrariesRevision by viewModel.hiddenLibrariesRevision.collectAsState()
    LaunchedEffect(viewModel, hiddenLibrariesRevision) {
        viewModel.onHiddenLibrariesRevision(hiddenLibrariesRevision)
    }

    // Settings may have edited the retained page while Libraries was off screen.
    val layouts by viewModel.libraryLayoutRevisions.collectAsState()
    LaunchedEffect(viewModel, layouts[state.selectedLibraryId]) { viewModel.refreshEditedLibrary() }

    // Recommended tab scroll state — drives the chrome scrim opacity so the
    // header fades in its scrim once the user scrolls the rows underneath it.
    val recommendedListState = rememberLazyListState()
    // Each page keeps its own position while another is on screen, and when
    // the screen comes back from a title. A new library or Movies/Series side
    // starts every page at its top, and a new sort or filter starts Browse at
    // its top. The keys are saved with the positions, so returning to the
    // screen is not mistaken for a change. requestScrollToItem waits for no
    // layout, so a page not on screen moves too.
    val browseGridState = rememberCatalogGridState()
    val collectionsGridState = rememberLazyGridState()
    val pagesKey = "${state.selectedLibraryId}|${state.mediaScope}"
    val browseListKey = "$pagesKey|${state.filterState}"
    var positionsPagesKey by rememberSaveable { mutableStateOf(pagesKey) }
    var positionsBrowseKey by rememberSaveable { mutableStateOf(browseListKey) }
    if (positionsPagesKey != pagesKey) {
        positionsPagesKey = pagesKey
        recommendedListState.requestScrollToItem(0)
        collectionsGridState.requestScrollToItem(0)
    }
    if (positionsBrowseKey != browseListKey) {
        positionsBrowseKey = browseListKey
        browseGridState.requestScrollToItem(0)
    }
    // A list keeps its first visible row in place, so a row added above it, such
    // as Continue Watching after a first play, would arrive out of sight. A page
    // at its top stays at its top instead.
    DisposableEffect(state.sections) {
        if (recommendedListState.firstVisibleItemIndex == 0 && recommendedListState.firstVisibleItemScrollOffset == 0) {
            recommendedListState.requestScrollToItem(0)
        }
        onDispose {}
    }
    DisposableEffect(state.collectionSections) {
        if (collectionsGridState.firstVisibleItemIndex == 0 && collectionsGridState.firstVisibleItemScrollOffset == 0) {
            collectionsGridState.requestScrollToItem(0)
        }
        onDispose {}
    }
    LaunchedEffect(viewModel, browseGridState) {
        snapshotFlow { browseGridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .collect { last -> if (last != null) viewModel.onTitlesShown(last + 1) }
    }
    val pageScope = rememberCoroutineScope()
    // The browse grid reports its own top (CatalogGrid).
    ReportBottomNavPageTop(recommendedListState)
    ReportBottomNavPageTop(collectionsGridState)
    val bottomNavScrolledToTop = LocalBottomNavScrolledToTop.current
    val bottomNavPageMovedItself = LocalBottomNavPageMovedItself.current
    val latestSelectedTab by rememberUpdatedState(state.selectedTab)
    val scrollPageToTop: (LibrariesSubtab) -> Unit = { tab ->
        bottomNavPageMovedItself()
        pageScope.launch {
            when (tab) {
                LibrariesSubtab.Recommended -> recommendedListState.animateScrollToItem(0)
                LibrariesSubtab.Browse -> browseGridState.animateScrollToItem(0)
                LibrariesSubtab.Collections -> collectionsGridState.animateScrollToItem(0)
            }
            // Arriving at the top expands a minimized tab bar, as a user
            // scroll would. An interrupted scroll never gets here, and a
            // page left mid-scroll no longer speaks for the tab.
            if (latestSelectedTab == tab) bottomNavScrolledToTop()
        }
    }
    OnTabReselected { scrollPageToTop(latestSelectedTab) }
    val density = LocalDensity.current
    val recommendedScrollProgress by rememberTabHeaderScrim(recommendedListState)
    val chromeScrimProgress = if (state.selectedTab == LibrariesSubtab.Recommended) {
        recommendedScrollProgress
    } else {
        1f
    }

    // The chrome floats over the content, which scrolls up beneath its
    // feathered glass edge. Measure it with the optional Movies/Series row
    // and give each page enough room to clear the whole header.
    val chromeHaze = rememberHazeState()
    var chromeHeightPx by remember { mutableIntStateOf(0) }
    val chromeHeight = with(density) { chromeHeightPx.toDp() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        CompositionLocalProvider(LocalLibrary provides state.selectedLibraryId?.toString()) {
            PullablePage(
                isRefreshing = state.isRefreshing,
                onRefresh = viewModel::pullToRefresh,
                topInset = chromeHeight,
                modifier = Modifier
                    .fillMaxSize()
                    // Background inside the source so the glass captures an
                    // opaque scene rather than compositing over the sharp content.
                    .hazeSource(chromeHaze)
                    .siloPageBackdrop()
                    .clipToBounds(),
            ) {
                // Hold content until the chrome has been measured once so the
                // first frame does not lay rows out under the header and jump.
                if (chromeHeightPx > 0) {
                    val topInset = chromeHeight
                    when {
                        state.isLoadingLibraries && state.libraries.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(top = topInset),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator()
                            }
                        }
                        state.librariesError != null && state.libraries.isEmpty() -> {
                            ErrorView(
                                message = state.librariesError?.text() ?: stringResource(CommonR.string.library_error_loadLibraries),
                                onRetry = viewModel::refresh,
                                modifier = Modifier.fillMaxSize().padding(top = topInset),
                            )
                        }
                        selectedLibrary == null -> {
                            EmptyStateView(
                                title = stringResource(CommonR.string.library_noLibraries),
                                subtitle = stringResource(CommonR.string.library_noLibrariesBody),
                                icon = Icons.Default.VideoLibrary,
                                modifier = Modifier.fillMaxSize().padding(top = topInset),
                            )
                        }
                        state.selectedTab == LibrariesSubtab.Recommended -> {
                            val actions by viewModel.memberships.actions.collectAsState()
                            val generation by viewModel.memberships.generation.collectAsState()
                            val pendingWatched by viewModel.pendingWatched.collectAsState()
                            val sections = remember(state.sections, state.membershipRead, pendingWatched, actions, generation) {
                                state.membershipRead?.project(state.sections, actions, generation, discover = false).orEmpty()
                                    .withWatched(pendingWatched.map { (itemId, change) -> itemId to change.watched })
                            }
                            RecommendedTabContent(
                                state = state.copy(sections = sections),
                                listState = recommendedListState,
                                topInset = topInset,
                                onItemClick = { onItemClick(it, state.selectedLibraryId) },
                                onRetry = viewModel::retryCurrentTab,
                                onExploreSection = state.selectedLibraryId?.let { libraryId ->
                                    onExploreSection?.let { open -> { section -> open(section, libraryId, state.mediaScope) } }
                                },
                                // A server collection opens in this library and scope,
                                // as the Collections tab opens it. A personal one opens
                                // as the Collections screen does, except in a Movies- or
                                // Series-scoped view, where it keeps that scope (as on TV).
                                onCollectionClick = { card ->
                                    val libraryId = state.selectedLibraryId
                                    when {
                                        card.isUserCollection && state.mediaScope == null ->
                                            onPersonalCollectionClick?.invoke(card.id)
                                        libraryId != null ->
                                            onCollectionClick(card.toLibraryCollection(), libraryId, state.mediaScope)
                                        card.isUserCollection -> onPersonalCollectionClick?.invoke(card.id)
                                    }
                                },
                                activeProfileId = activeProfile?.id,
                                onCustomize = { editingRows = true },
                                onSetWatched = viewModel::setWatched,
                                onToggleFavorite = viewModel::toggleFavorite,
                                onToggleWatchlist = viewModel::toggleWatchlist,
                            )
                        }
                        state.selectedTab == LibrariesSubtab.Browse -> {
                            BrowseTabContent(
                                state = state,
                                topInset = topInset,
                                onItemClick = { onItemClick(it, state.selectedLibraryId) },
                                onRetry = viewModel::retryCurrentTab,
                                onLoadMore = viewModel::loadMoreCatalog,
                                onSortChanged = viewModel::selectBrowseSort,
                                letterJump = letterJump,
                                onPrepareLetterJump = viewModel::prepareLetterJump,
                                letterJumpPosition = viewModel::letterJumpPosition,
                                shownRatingSources = shownRatingSources,
                                onDensityChanged = viewModel::selectViewDensity,
                                onApplyFilter = viewModel::applyFilterState,
                                onSetPreserve = viewModel::setPreserveFilters,
                                gridState = browseGridState,
                                onShuffle = onShuffle,
                                shuffleEnabled = shuffleLauncher?.isStarting != true,
                            )
                        }
                        else -> {
                            CollectionsTabContent(
                                state = state,
                                gridState = collectionsGridState,
                                topInset = topInset,
                                onCollectionClick = { collection ->
                                    state.selectedLibraryId?.let { libraryId ->
                                        onCollectionClick(collection, libraryId, state.mediaScope)
                                    }
                                },
                                onRetry = viewModel::retryCurrentTab,
                            )
                        }
                    }
                }
            }
        }

        LibrariesFloatingChrome(
            scrimProgress = chromeScrimProgress,
            hazeState = chromeHaze,
            selectedLibrary = selectedLibrary,
            libraries = state.libraries,
            tabs = state.availableTabs,
            headerCount = state.headerCount,
            activeProfile = activeProfile,
            remoteControl = remoteControl,
            selectedTab = state.selectedTab,
            mediaScope = state.mediaScope,
            mediaScopes = state.mediaScopes,
            onMediaScopeSelected = viewModel::selectMediaScope,
            onPickLibrary = viewModel::selectLibrary,
            onTabSelected = { tab ->
                if (tab == state.selectedTab) scrollPageToTop(tab) else viewModel.selectTab(tab)
            },
            onSearchClick = onSearchClick,
            onRequestsClick = onRequestsClick,
            onWatchPartyClick = onWatchPartyClick,
            onSettingsClick = onSettingsClick,
            onSignOutClick = onSignOutClick,
            modifier = Modifier.onSizeChanged { chromeHeightPx = it.height },
        )
    }
}

@Composable
private fun RecommendedTabContent(
    state: LibrariesUiState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    topInset: Dp,
    onItemClick: (String) -> Unit,
    onRetry: () -> Unit,
    onExploreSection: ((ResolvedSection) -> Unit)? = null,
    onCollectionClick: ((SectionCollectionCard) -> Unit)? = null,
    activeProfileId: String? = null,
    onCustomize: () -> Unit,
    onSetWatched: (String, Boolean) -> Unit,
    onToggleFavorite: (String, Boolean) -> Unit,
    onToggleWatchlist: (String, Boolean) -> Unit,
) {
    val customizeRows = stringResource(CommonR.string.home_customize_rowsButton)
    val diagnosticsListSnapshot = remember(state.sections) {
        DiagnosticsListSnapshot.fromKeys(
            keys = state.sections.map { it.id },
            rowKeys = state.sections.map { section -> section.items.map { it.contentId } },
        )
    }
    LaunchedEffect(diagnosticsListSnapshot, state.isLoadingSections) {
        if (!state.isLoadingSections && state.sections.isNotEmpty()) {
            DiagnosticsListLogger.snapshot(
                DiagnosticsListSurface.PHONE_LIBRARY_RECOMMENDED,
                diagnosticsListSnapshot,
            )
        }
    }
    when {
        state.isLoadingSections && state.sections.isEmpty() -> {
            MediaRowsSkeleton(
                modifier = Modifier.fillMaxSize().padding(top = topInset),
                posterAspect = state.loadingCardAspect,
            )
        }
        state.sectionsError != null && state.sections.isEmpty() -> {
            ErrorView(
                message = state.sectionsError?.text() ?: stringResource(CommonR.string.library_error_loadRecommendations),
                onRetry = onRetry,
                modifier = Modifier.fillMaxSize().padding(top = topInset),
            )
        }
        state.sections.isEmpty() -> {
            PullableEmptyPage(Modifier.fillMaxSize().padding(top = topInset)) {
                EmptyStateView(
                    title = stringResource(CommonR.string.library_noRecommendations),
                    subtitle = stringResource(CommonR.string.library_noRecommendationsBody),
                    icon = libraryIcon(state.libraries.firstOrNull { it.id == state.selectedLibraryId }),
                    action = { CustomizeRowsButton(customizeRows, onClick = onCustomize) },
                )
            }
        }
        else -> {
            // No hero carousel (matches iOS): a `featured` section is just
            // another row, kept in the order the server configured it.
            // iOS `LibraryRecommendedView`: LazyVStack(spacing: largePadding = 24)
            // between section rows.
            DeferImagePresentationWhileScrolling(listState) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                // Rows start below the floating chrome and scroll up under it.
                contentPadding = PaddingValues(top = topInset),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {

                state.sectionsError?.let { sectionsError ->
                    item(key = "scope-load-error") {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            Text(sectionsError.text(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = onRetry) { Text(stringResource(CommonR.string.common_retry)) }
                        }
                    }
                }
                items(
                    items = state.sections,
                    key = { section -> section.id },
                ) { section ->
                    HomeSectionRow(
                        section = section,
                        onItemClick = onItemClick,
                        onSetWatched = onSetWatched,
                        onToggleFavorite = onToggleFavorite,
                        onToggleWatchlist = onToggleWatchlist,
                        onExploreAllClick = onExploreSection?.let { open -> { open(section) } },
                        onCollectionClick = onCollectionClick,
                        activeProfileId = activeProfileId,
                        showCollectionCounts = state.mediaScope == null,
                    )
                }

                item(key = "customize") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CustomizeRowsButton(customizeRows, onClick = onCustomize)
                    }
                }

                item {
                    Spacer(modifier = Modifier.height(24.dp + LocalBottomChromeInset.current))
                }
            }
            }
        }
    }
}

@Composable
private fun BrowseTabContent(
    state: LibrariesUiState,
    topInset: Dp,
    onItemClick: (String) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onSortChanged: (CatalogSortField, String?) -> Unit,
    shownRatingSources: Set<String>,
    letterJump: CatalogLetterJumpState?,
    onPrepareLetterJump: (String) -> Unit,
    letterJumpPosition: suspend (String) -> Int?,
    onDensityChanged: (CatalogViewDensity) -> Unit,
    onApplyFilter: (CatalogFilterState) -> Unit,
    onSetPreserve: (Boolean) -> Unit,
    gridState: LazyGridState,
    onShuffle: (() -> Unit)? = null,
    shuffleEnabled: Boolean = true,
) {
    var showFilterSheet by remember { mutableStateOf(false) }
    val isCustomised = !state.isBrowseSortDefault ||
        state.filterState.hasActiveFilters

    // Sort ▾ / Filter (n) / Reset — the same control row as the saved lists —
    // plus removable chips for active facets. Rendered as the grid's header
    // so it scrolls with the content under the chrome's glass.
    val controlsHeader: @Composable () -> Unit = {
        Column(modifier = Modifier.padding(bottom = 4.dp)) {
            val relevance = state.browseSortRelevance
            val sortOptions = CatalogSortField.options(
                relevance = relevance,
                includePersonalized = true,
                shownRatingSources = shownRatingSources,
                keep = state.browseSort,
            )
            SortFilterControlsRow(
                sortLabel = stringResource(state.browseSort.labelRes(relevance)),
                sortActive = !state.isBrowseSortDefault,
                sortOptions = sortOptions.map { field ->
                    val label = stringResource(field.labelRes(relevance))
                    SortMenuOption(
                        id = field.name,
                        label = label,
                        selectedLabel = "$label  ·  ${stringResource(field.directionLabelRes(state.browseOrder))}",
                        flipsOnReselect = true,
                    )
                },
                selectedSortId = state.browseSort.name,
                onSelectSort = { id -> onSortChanged(CatalogSortField.valueOf(id), null) },
                filterCount = state.filterState.activeFacetCount,
                onOpenFilters = { showFilterSheet = true },
                onShuffle = onShuffle,
                shuffleEnabled = shuffleEnabled,
                showReset = isCustomised,
                onReset = {
                    onSortChanged(DefaultLibraryBrowseSort, DefaultLibraryBrowseOrder)
                    onApplyFilter(state.filterState.resetFilters())
                },
            )
            if (state.filterState.hasActiveFilters) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CatalogFacet.available(state.browseMediaType).forEach { facet ->
                        state.filterState.valuesFor(facet).sorted().forEach { value ->
                            LibraryActiveFilterChip(
                                label = facetValueLabel(facet, value),
                                onRemove = { onApplyFilter(state.filterState.toggle(facet, value)) },
                            )
                        }
                    }
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when {
            state.isLoadingCatalog && state.catalogItems.isEmpty() -> {
                PosterGridSkeleton(
                    progress = rememberShimmerProgress(),
                    modifier = Modifier.fillMaxSize().padding(top = topInset),
                    posterAspect = state.loadingCardAspect,
                )
            }
            state.catalogError != null -> {
                // Controls stay mounted so a rejected sort/filter/letter can be
                // changed from here rather than only retried.
                Column(modifier = Modifier.fillMaxSize().padding(top = topInset)) {
                    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { controlsHeader() }
                    ErrorView(
                        message = state.catalogError?.text() ?: stringResource(CommonR.string.library_error_loadCatalog),
                        onRetry = onRetry,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            state.catalogItems.isEmpty() -> {
                Column(modifier = Modifier.fillMaxSize().padding(top = topInset)) {
                    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { controlsHeader() }
                    PullableEmptyPage(Modifier.weight(1f)) {
                        EmptyStateView(
                            title = stringResource(
                                when (state.catalogLibraryHasItems) {
                                    false -> CommonR.string.library_empty
                                    true -> CommonR.string.library_noMatchesShort
                                    null -> if (isCustomised) CommonR.string.library_noMatchesShort else CommonR.string.library_noItems
                                },
                            ),
                            subtitle = stringResource(
                                when (state.catalogLibraryHasItems) {
                                    false -> CommonR.string.library_emptyBody
                                    true -> CommonR.string.library_noTitlesMatchFilters
                                    null -> if (isCustomised) {
                                        CommonR.string.library_noTitlesMatchSortOrFilters
                                    } else {
                                        CommonR.string.library_trySwitchingLibraries
                                    }
                                },
                            ),
                            icon = libraryIcon(state.libraries.firstOrNull { it.id == state.selectedLibraryId }),
                        )
                    }
                }
            }
            else -> {
                val dateLocale = currentFormatLocale()
                // The letter index can arrive after a page failed; its grid reads by position.
                val showRetry = state.catalogLoadMoreError != null && letterJump == null
                CatalogGrid(
                    items = state.catalogItems,
                    // A re-sort keeps the old page up while it reloads, and
                    // loadMoreCatalog turns a next page away until then. Count
                    // that reload as loading so the grid asks again once it
                    // ends, even if the new page equals the old one.
                    isLoadingMore = state.isLoadingMoreCatalog || state.isLoadingCatalog,
                    // A failed page waits for Retry instead of re-firing as the grid settles.
                    hasMore = state.catalogHasMore && state.catalogLoadMoreError == null && !state.isRefreshingCatalog,
                    onItemClick = onItemClick,
                    onLoadMore = onLoadMore,
                    // Date sorts surface the sorted-by date under each card
                    // (mirrors the standalone BrowseScreen), Jim QA 2026-07-09.
                    cardSubtitle = when (state.browseSort.wireValue) {
                        "added_at" -> { item -> formatCardDate(item.addedAt, dateLocale) }
                        "release_date" -> { item -> formatCardDate(item.releaseDate, dateLocale) }
                        "last_air_date" -> { item -> formatCardDate(item.lastAirDate, dateLocale) }
                        else -> null
                    },
                    letterJump = letterJump,
                    listKey = state.filterState,
                    onPrepareLetterJump = onPrepareLetterJump,
                    letterJumpPosition = letterJumpPosition,
                    viewDensity = state.catalogDensity,
                    bottomContentInset = LocalBottomChromeInset.current +
                        if (showRetry) LoadMoreRetryBarInset else 0.dp,
                    topContentInset = topInset,
                    header = controlsHeader,
                    gridState = gridState,
                    modifier = Modifier.fillMaxSize(),
                )
                if (showRetry) {
                    LoadMoreRetryBar(
                        onRetry = onLoadMore,
                        // A list being read again takes no next page; see loadMoreCatalog.
                        enabled = !state.isRefreshingCatalog,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = LocalBottomChromeInset.current)
                            .padding(16.dp),
                    )
                }
            }
        }
    }

    if (showFilterSheet) {
        FilterSheet(
            viewDensity = state.catalogDensity,
            onSelectDensity = onDensityChanged,
            currentFilters = state.filterState,
            availableFilters = state.availableFilters,
            mediaType = state.browseMediaType,
            preserveFilters = state.preserveFilters,
            onCommit = onApplyFilter,
            onSetPreserve = onSetPreserve,
            onDismiss = { showFilterSheet = false },
        )
    }
}

/**
 * Removable active-filter capsule chip for the Libraries browse tab (mirrors the
 * standalone Browse screen's private chip). Removing a chip toggles that one
 * facet value off.
 */
@Composable
private fun LibraryActiveFilterChip(
    label: String,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Icon(
            imageVector = Icons.Filled.Cancel,
            contentDescription = stringResource(CommonR.string.filters_remove),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(14.dp)
                .clickable(onClick = onRemove),
        )
    }
}

@Composable
private fun CollectionsTabContent(
    state: LibrariesUiState,
    gridState: LazyGridState,
    topInset: Dp,
    onCollectionClick: (LibraryCollection) -> Unit,
    onRetry: () -> Unit,
) {
    when {
        state.isLoadingCollections && state.collectionSections.isEmpty() -> {
            PosterGridSkeleton(
                progress = rememberShimmerProgress(),
                modifier = Modifier.fillMaxSize().padding(top = topInset),
            )
        }
        state.collectionsError != null && state.collectionSections.isEmpty() -> {
            ErrorView(
                message = state.collectionsError?.text() ?: stringResource(CommonR.string.collections_error_loadCollections),
                onRetry = onRetry,
                modifier = Modifier.fillMaxSize().padding(top = topInset),
            )
        }
        state.collectionSections.isEmpty() -> {
            PullableEmptyPage(Modifier.fillMaxSize().padding(top = topInset)) {
                EmptyStateView(
                    title = stringResource(CommonR.string.library_noCollections),
                    subtitle = stringResource(CommonR.string.library_noCollectionsBody),
                    icon = Icons.Default.VideoLibrary,
                )
            }
        }
        else -> {
            // iOS `LibraryCollectionsView`: adaptive poster grid with shared
            // column/row spacing and 16pt padding insets. Follows the Library
            // grid's view density so both tabs show the same column count.
            DeferImagePresentationWhileScrolling(gridState) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(
                    posterGridMinWidth(state.catalogDensity.minCardWidth),
                ),
                state = gridState,
                horizontalArrangement = Arrangement.spacedBy(MediaGridDefaults.PosterGridHorizontalSpacing),
                verticalArrangement = Arrangement.spacedBy(MediaGridDefaults.PosterGridVerticalSpacing),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = topInset,
                    bottom = 24.dp + LocalBottomChromeInset.current,
                ),
            ) {
                state.collectionSections.forEachIndexed { index, section ->
                    if (section.name.isNotEmpty()) {
                        item(
                            key = "heading:$index",
                            span = { GridItemSpan(maxLineSpan) },
                            contentType = "library-collection-heading",
                        ) {
                            Text(
                                text = section.name,
                                style = MaterialTheme.typography.titleLarge,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .padding(top = if (index == 0) 0.dp else 8.dp)
                                    .semantics { heading() },
                            )
                        }
                    } else if (index > 0) {
                        // Without a row of their own, ungrouped collections would read as part of the group above.
                        item(
                            key = "gap:$index",
                            span = { GridItemSpan(maxLineSpan) },
                            contentType = "library-collection-gap",
                        ) {
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                    items(
                        items = section.collections,
                        key = { "$index:${it.id}" },
                        contentType = { "library-collection" },
                    ) { collection ->
                        CollectionPosterCard(
                            collection = collection,
                            showItemCount = state.mediaScope == null,
                            onClick = { onCollectionClick(collection) },
                        )
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun LibrariesFloatingChrome(
    scrimProgress: Float,
    hazeState: HazeState,
    selectedLibrary: UserLibrary?,
    libraries: List<UserLibrary>,
    tabs: List<LibrariesSubtab>,
    onPickLibrary: (Int) -> Unit,
    headerCount: Int?,
    activeProfile: Profile?,
    remoteControl: TopBarRemoteControl,
    selectedTab: LibrariesSubtab,
    mediaScope: String?,
    mediaScopes: List<String?>,
    onMediaScopeSelected: (String?) -> Unit,
    onTabSelected: (LibrariesSubtab) -> Unit,
    onSearchClick: () -> Unit,
    onRequestsClick: (() -> Unit)?,
    onWatchPartyClick: (() -> Unit)?,
    onSettingsClick: () -> Unit,
    onSignOutClick: (removeServer: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val statusBarPadding = WindowInsets.statusBars.asPaddingValues()
    val animatedFill by animateFloatAsState(
        targetValue = scrimProgress,
        label = "librariesChromeFill",
    )
    val collapse = LocalTabHeaderCollapse.current

    Box(modifier = modifier.fillMaxWidth()) {
        // Progressive glass, faded in by the scroll-driven opacity on the
        // Recommended tab and always on for Browse / Collections. Its bottom
        // edge feathers to clear so rows dissolve into the chrome.
        TabHeaderGlass(hazeState, collapse) { animatedFill }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = statusBarPadding.calculateTopPadding() + TopBarRowTopInset),
        ) {
            Row(
                modifier = Modifier
                    .slidesAwayWith(collapse)
                    .fillMaxWidth()
                    .height(TabHeaderRowHeight)
                    .padding(horizontal = TopBarEdgeMargin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LibraryHeaderTitle(
                    library = selectedLibrary,
                    count = headerCount,
                    mediaScope = mediaScope,
                    kindLabel = selectedLibrary?.typeLabel() ?: stringResource(CommonR.string.library_chooseLibrary),
                    modifier = Modifier.weight(1f).padding(vertical = 2.dp),
                )
                TabTopBarActions(
                    glass = hazeState,
                    pageAction = selectedLibrary?.let { library ->
                        {
                            LibrarySectionMenu(
                                library = library,
                                libraries = libraries,
                                tabs = tabs,
                                selectedTab = selectedTab,
                                onTabSelected = onTabSelected,
                                onPickLibrary = onPickLibrary,
                            )
                        }
                    },
                    activeProfile = activeProfile,
                    remoteControl = remoteControl,
                    onSearchClick = onSearchClick,
                    onRequestsClick = onRequestsClick,
                    onWatchPartyClick = onWatchPartyClick,
                    onSettingsClick = onSettingsClick,
                    onSignOutClick = onSignOutClick,
                )
            }
            if (mediaScopes.size > 1) {
                Spacer(modifier = Modifier.height(TabHeaderPillGap))
                LibraryScopeSwitch(
                    scopes = mediaScopes,
                    mediaScope = mediaScope,
                    onSelect = onMediaScopeSelected,
                    // Stays on screen, moving up into the row's place.
                    modifier = Modifier
                        .offset { IntOffset(0, -tabHeaderTravelPx(collapse)) }
                        .padding(horizontal = TopBarEdgeMargin),
                )
            }
            Spacer(modifier = Modifier.height(TabContentGap))
        }
    }
}

internal fun libraryIcon(library: UserLibrary?): ImageVector = when {
    library == null -> Icons.Outlined.VideoLibrary
    library.holdsOnlyAudiobooks -> Icons.Outlined.Headphones
    else -> when (library.type.trim().lowercase()) {
        "mixed" -> Icons.Outlined.Layers
        "music" -> Icons.Outlined.MusicNote
        "movies", "movie" -> Icons.Outlined.Theaters
        "series", "tv", "shows" -> Icons.Outlined.Tv
        "book", "books", "ebook", "ebooks" -> Icons.AutoMirrored.Outlined.MenuBook
        "comic", "comics", "manga" -> Icons.Outlined.AutoStories
        else -> Icons.Outlined.VideoLibrary
    }
}

@Composable
private fun UserLibrary.typeLabel(): String = stringResource(
    if (holdsOnlyAudiobooks) {
        CommonR.string.library_type_audiobooks
    } else {
        when (type.lowercase()) {
            "movies", "movie" -> CommonR.string.library_type_movies
            "series", "tv", "shows" -> CommonR.string.library_type_tv
            "book", "books", "ebook", "ebooks" -> CommonR.string.library_type_books
            "comic", "comics", "manga" -> CommonR.string.library_type_comics
            else -> CommonR.string.library_type_generic
        }
    },
)

/** The shape of the cards a Recommended or Browse page is loading: square in an audiobook library. */
private val LibrariesUiState.loadingCardAspect: Float
    get() = if (isAudiobookLikeLibraryType(libraries.firstOrNull { it.id == selectedLibraryId }?.type)) {
        1f
    } else {
        PosterArtworkAspectRatio
    }
