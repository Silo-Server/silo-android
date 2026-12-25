package org.siloserver.silo.tv.ui.screens.library

import org.siloserver.silo.tv.ui.screens.home.tvHomeRowStyle
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.book.BookText
import org.siloserver.silo.tv.ui.util.tvPlayTarget
import org.siloserver.silo.tv.ui.util.audiobookCard
import org.siloserver.silo.model.book.artworkType
import org.siloserver.silo.viewmodel.DetailSeeds
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import org.siloserver.silo.tv.ui.focus.rememberTvFlatReturnRestoration
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import androidx.tv.material3.Card
import androidx.tv.material3.Button
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.ui.components.BookCoverImage
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.BookGroup
import org.siloserver.silo.model.navigation.isBooksLibraryType
import org.siloserver.silo.tv.ui.components.TvAlphabetRail
import org.siloserver.silo.tv.ui.components.TvCardWidth
import org.siloserver.silo.tv.ui.components.TvCatalogEmptyState
import org.siloserver.silo.tv.ui.components.TvCollectionCard
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.components.TvLoadMoreRetryFocus
import org.siloserver.silo.tv.ui.components.TvLoadMoreRetryFooter
import org.siloserver.silo.tv.ui.components.TvFilterChip
import org.siloserver.silo.tv.ui.components.TvMediaCard
import org.siloserver.silo.tv.ui.components.TvPosterCoverAspect
import org.siloserver.silo.tv.ui.components.TvSquareCoverAspect
import org.siloserver.silo.tv.ui.components.TvSkylineSectionFeed
import org.siloserver.silo.tv.ui.components.tvCardPlayKey
import org.siloserver.silo.tv.ui.screens.home.tvSectionCardActions
import org.siloserver.silo.tv.ui.shell.TvTopMenuLayout
import org.siloserver.silo.tv.ui.theme.Spacing
import org.siloserver.silo.tv.ui.theme.SubtleSurface
import org.siloserver.silo.tv.ui.theme.rememberTvGridBringIntoViewSpec
import org.siloserver.silo.tv.ui.theme.siloCardDefaults
import org.siloserver.silo.tv.ui.theme.tvPresetGridColumns
import org.siloserver.silo.tv.ui.components.TvSectionHeader
import org.siloserver.silo.tv.ui.components.tvCardCaption
import androidx.compose.foundation.layout.offset
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.common.ui.OnViewerAccessChanged
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.repository.HomeRealtimeCoordinator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/**
 * Android TV library detail surface, with tvOS as the master.
 *
 * The top-bar cascade owns library switching and section selection. This body
 * only renders the committed sub-destination: Recommended uses the same
 * Skyline feed as Home, Collections renders grouped collection cards, and
 * Browse renders the catalog grid plus the right-edge A-Z rail. There is no
 * in-page library title, switcher pill, or tab slider.
 */
@Composable
fun TvLibraryDetailScreen(
    libraryId: Int,
    libraryTitle: String,
    libraryType: String,
    onPlayItem: (contentId: String, type: String?, resumePositionSeconds: Double?, libraryId: Int?) -> Unit,
    mediaScope: String? = null,
    onItemClick: (contentId: String) -> Unit,
    onCollectionClick: (collectionId: String, title: String, isUserCollection: Boolean) -> Unit,
    /** Opens a Recommended row's full page from its "Explore all" card. */
    onExploreSection: ((ResolvedSection) -> Unit)? = null,
    onInitialContentFocus: () -> Unit = {},
    // When the screen is opened from the Skyline cascade with a committed
    // section pill, this drives the initial tab (Recommended / Library /
    // Collections). Null leaves the ViewModel's default (Recommended) and any
    // user-driven tab changes alone.
    initialSection: TvLibraryTab? = null,
    // Monotonic nonce bumped by the host on every cascade commit, so the
    // section-apply effect below re-runs when the SAME pill is committed
    // again rather than being keyed on the section value alone.
    sectionRequestNonce: Int = 0,
    onContentUpFallbackChanged: ((((Boolean) -> Boolean)?) -> Unit)? = null,
    // Plays the first pick of a shuffle started from the Library tab.
    onShuffleStarted: (org.siloserver.silo.model.shuffle.Shuffle) -> Unit = {},
    viewModel: TvLibraryDetailViewModel = koinViewModel(
        key = "library-$libraryId-${mediaScope.orEmpty()}",
        parameters = { parametersOf(libraryId, libraryTitle, libraryType, mediaScope) },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val revisions by viewModel.libraryLayoutRevisions.collectAsState()
    LaunchedEffect(viewModel, revisions[libraryId]) { viewModel.refreshEditedLibrary() }
    val shuffleLauncher = org.siloserver.silo.common.ui.rememberShuffleLauncher(
        org.koin.compose.koinInject(),
        onShuffleStarted,
    )
    // Movie, TV, and mixed libraries shuffle when the server offers it. A
    // Movies- or Series-scoped view of a mixed library does not: a shuffle
    // request carries no media type, so it would draw from both.
    val onShuffleLibrary = if (
        mediaScope == null &&
        org.siloserver.silo.model.shuffle.isShuffleLibraryType(libraryType) &&
        shuffleLauncher.supports(org.siloserver.silo.model.shuffle.ShuffleScopeKind.LIBRARY)
    ) {
        { shuffleLauncher.start(org.siloserver.silo.model.shuffle.ShuffleScopeKind.LIBRARY, libraryId.toString()) }
    } else {
        null
    }
    OnViewerAccessChanged(koinInject<AccessChangeSignals>(), viewModel.accessChanges) { viewModel.refreshAfterAccessChange() }

    // Apply the committed cascade section on entry / whenever the commit
    // changes it. Keyed on sectionRequestNonce (bumped on every commit) AND the
    // section value, so a non-commit recomposition leaves manual in-screen tab
    // moves untouched. This fires again on every re-entry — backing out of item
    // detail returns to a surviving ViewModel — so onTabSelected treats the
    // already-active section as a no-op and keeps the viewer's sort/filters.
    LaunchedEffect(sectionRequestNonce, initialSection) {
        initialSection?.let(viewModel::onTabSelected)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        when (state.selectedTab) {
            TvLibraryTab.Recommended -> RecommendedTab(
                surfaceKey = "library-$libraryId-${mediaScope.orEmpty()}",
                state = state,
                onItemClick = onItemClick,
                viewModel = viewModel,
                onPlayItem = { id, type, position, _ -> onPlayItem(id, type, position, libraryId) },
                libraryId = libraryId,
                onInitialContentFocus = onInitialContentFocus,
                focusRequest = sectionRequestNonce,
                onContentUpFallbackChanged = onContentUpFallbackChanged,
                onExploreSection = onExploreSection,
                onCollectionClick = { card ->
                    onCollectionClick(card.id, card.title, card.isUserCollection)
                },
            )
            // Browse is the tvOS `TVLibraryGridView` embed: Sort/Filter
            // control row over the grid, with the A–Z rail always on.
            TvLibraryTab.Browse -> LibraryTab(
                state = state,
                libraryId = libraryId,
                onItemClick = onItemClick,
                onNamePrefixChanged = viewModel::onNamePrefixChanged,
                onGenreChanged = viewModel::onGenreChanged,
                onLoadMore = viewModel::loadMoreBrowse,
                onRetry = viewModel::retryBrowse,
                onInitialContentFocus = onInitialContentFocus,
                showAlphabetRail = true,
                showBrowseControls = true,
                onSortKeySelected = viewModel::onSortKeySelected,
                onFacetSelectionApplied = viewModel::onFacetSelectionApplied,
                onPreserveFiltersChanged = viewModel::onPreserveFiltersChanged,
                onContentUpFallbackChanged = onContentUpFallbackChanged,
                onShuffle = onShuffleLibrary,
            )
            TvLibraryTab.Genres -> LibraryTab(
                state = state,
                libraryId = libraryId,
                onItemClick = onItemClick,
                onNamePrefixChanged = viewModel::onNamePrefixChanged,
                onGenreChanged = viewModel::onGenreChanged,
                onLoadMore = viewModel::loadMoreBrowse,
                onRetry = viewModel::retryBrowse,
                onInitialContentFocus = onInitialContentFocus,
                showGenreChips = true,
            )
            TvLibraryTab.Alphabet -> LibraryTab(
                state = state,
                libraryId = libraryId,
                onItemClick = onItemClick,
                onNamePrefixChanged = viewModel::onNamePrefixChanged,
                onGenreChanged = viewModel::onGenreChanged,
                onLoadMore = viewModel::loadMoreBrowse,
                onRetry = viewModel::retryBrowse,
                onInitialContentFocus = onInitialContentFocus,
                showAlphabetRail = true,
                onContentUpFallbackChanged = onContentUpFallbackChanged,
            )
            TvLibraryTab.RecentlyAdded -> LibraryTab(
                state = state,
                libraryId = libraryId,
                onItemClick = onItemClick,
                onNamePrefixChanged = viewModel::onNamePrefixChanged,
                onGenreChanged = viewModel::onGenreChanged,
                onLoadMore = viewModel::loadMoreBrowse,
                onRetry = viewModel::retryBrowse,
                onInitialContentFocus = onInitialContentFocus,
            )
            TvLibraryTab.Authors -> {
                if (state.selectedAudiobookGroup == null) {
                    AudiobookGroupsTab(
                        state = state,
                        emptyMessage = CommonR.string.library_noAudiobookAuthors,
                        onGroupClick = viewModel::onAudiobookGroupSelected,
                        onLoadMore = viewModel::loadMoreAudiobookGroups,
                        onRetry = viewModel::retryAudiobookGroups,
                        onInitialContentFocus = onInitialContentFocus,
                    )
                } else {
                    LibraryTab(
                        state = state,
                        libraryId = libraryId,
                        onItemClick = onItemClick,
                        onNamePrefixChanged = viewModel::onNamePrefixChanged,
                        onGenreChanged = viewModel::onGenreChanged,
                        onLoadMore = viewModel::loadMoreBrowse,
                        onRetry = viewModel::retryBrowse,
                        onInitialContentFocus = onInitialContentFocus,
                        onClearAudiobookGroup = viewModel::onAudiobookGroupCleared,
                    )
                }
            }
            TvLibraryTab.Series -> {
                if (state.selectedAudiobookGroup == null) {
                    AudiobookGroupsTab(
                        state = state,
                        emptyMessage = CommonR.string.library_noAudiobookSeries,
                        onGroupClick = viewModel::onAudiobookGroupSelected,
                        onLoadMore = viewModel::loadMoreAudiobookGroups,
                        onRetry = viewModel::retryAudiobookGroups,
                        onInitialContentFocus = onInitialContentFocus,
                    )
                } else {
                    LibraryTab(
                        state = state,
                        libraryId = libraryId,
                        onItemClick = onItemClick,
                        onNamePrefixChanged = viewModel::onNamePrefixChanged,
                        onGenreChanged = viewModel::onGenreChanged,
                        onLoadMore = viewModel::loadMoreBrowse,
                        onRetry = viewModel::retryBrowse,
                        onInitialContentFocus = onInitialContentFocus,
                        onClearAudiobookGroup = viewModel::onAudiobookGroupCleared,
                    )
                }
            }
            TvLibraryTab.Collections -> CollectionsTab(
                state = state,
                onCollectionClick = onCollectionClick,
                onRetry = viewModel::retryCollections,
                onInitialContentFocus = onInitialContentFocus,
            )
        }
    }
}

// ============================================================================
// Tab content
// ============================================================================

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun RecommendedTab(
    /** Distinguishes this feed's saveable slots from other surfaces'. */
    surfaceKey: String,
    state: TvLibraryDetailViewModel.UiState,
    onItemClick: (String) -> Unit,
    viewModel: TvLibraryDetailViewModel,
    onPlayItem: (contentId: String, type: String?, resumePositionSeconds: Double?, libraryId: Int?) -> Unit,
    libraryId: Int,
    onInitialContentFocus: () -> Unit,
    focusRequest: Int,
    onContentUpFallbackChanged: ((((Boolean) -> Boolean)?) -> Unit)?,
    onExploreSection: ((ResolvedSection) -> Unit)?,
    onCollectionClick: (SectionCollectionCard) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current
    val realtime = koinInject<HomeRealtimeCoordinator>()
    LaunchedEffect(viewModel, lifecycle, realtime) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.onRecommendedShown()
            realtime.refreshSignals.collect { viewModel.retryRecommended() }
        }
    }
    val rows = remember(state.sections) {
        state.sections.filter { (!it.featured || it.isCollectionRow) && it.hasCards }
    }

    when {
        state.recommendedLoading && state.sections.isEmpty() -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                InlineLoadingState()
            }
        }
        state.recommendedError != null && state.sections.isEmpty() -> {
            TvErrorScreen(
                message = state.recommendedError.text(),
                onRetry = viewModel::retryRecommended,
                modifier = Modifier.padding(
                    start = Spacing.safeArea,
                    top = TvTopMenuLayout.contentTopInset,
                    end = Spacing.safeArea,
                ),
            )
        }
        rows.isEmpty() -> {
            TvCatalogEmptyState(
                message = stringResourceWithNames(CommonR.string.library_namedIsEmpty, state.title),
                modifier = Modifier.fillMaxSize(),
            )
        }
        else -> {
            Box {
                TvSkylineSectionFeed(
                    surfaceKey = surfaceKey,
                    sections = rows,
                    onItemClick = onItemClick,
                    playLibraryId = libraryId,
                    // As on Home: Continue Listening keeps its covers whole.
                    styleForSection = { it.tvHomeRowStyle() },
                    cardActions = tvSectionCardActions(
                        onPlayItem = onPlayItem,
                        onSetWatched = viewModel::setWatched,
                        onToggleFavorite = viewModel::toggleFavorite,
                        onToggleWatchlist = viewModel::toggleWatchlist,
                        onRemoveFromHome = viewModel::dismissFromRecommended,
                    ),
                    focusRequest = focusRequest,
                    onInitialContentFocus = onInitialContentFocus,
                    onContentUpFallbackChanged = onContentUpFallbackChanged,
                    onExploreAllForSection = onExploreSection,
                    onCollectionClick = onCollectionClick,
                    // As the Collections grid: a Movies- or Series-scoped page
                    // would show the whole collection's count.
                    showCollectionCounts = state.mediaScope == null,
                )
                state.recommendedError?.let { message ->
                    Row(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = Spacing.safeArea, vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(message.text(), modifier = Modifier.weight(1f))
                        Button(onClick = viewModel::retryRecommended) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                }
            }
        }
    }
}

/** Which browse overlay panel is open over the grid (tvOS `TVBrowsePanel`). */
private enum class TvBrowsePanel { Sort, Filter }

/**
 * The LazyGrid position of the [itemIndex]th card.
 *
 * Headers occupy full-span slots ahead of the cards, so the grid's own index
 * runs ahead of the item index by however many are showing.
 */
internal fun libraryLazyGridIndex(itemIndex: Int, headerCount: Int): Int =
    itemIndex.coerceAtLeast(0) + headerCount.coerceAtLeast(0)

/**
 * How far to scroll to put a grid that opens with one control row back at its
 * top, when a card at [offset] is in its first row of titles. Null for any
 * other card, and while the control row is out of view.
 */
private fun LazyGridLayoutInfo.firstRowFromTop(offset: Float): Float? {
    val controls = visibleItemsInfo.firstOrNull { it.index == 0 } ?: return null
    val firstCard = visibleItemsInfo.firstOrNull { it.index == 1 } ?: return null
    val rowTop = (firstCard.offset.y + beforeContentPadding).toFloat()
    val inFirstRow = offset > rowTop - 1f && offset < rowTop + firstCard.size.height
    return if (inFirstRow) controls.offset.y.toFloat() else null
}

@Composable
private fun LibraryTab(
    state: TvLibraryDetailViewModel.UiState,
    libraryId: Int,
    onItemClick: (String) -> Unit,
    onNamePrefixChanged: (String?) -> Unit,
    onGenreChanged: (String?) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onInitialContentFocus: () -> Unit,
    showAlphabetRail: Boolean = false,
    showGenreChips: Boolean = false,
    showBrowseControls: Boolean = false,
    onSortKeySelected: (TvLibrarySortOption) -> Unit = {},
    onFacetSelectionApplied: (TvCatalogFacetSelection) -> Unit = {},
    onPreserveFiltersChanged: ((Boolean) -> Unit)? = null,
    /** Shell hook for overriding D-pad Up while the A–Z rail holds focus. */
    onContentUpFallbackChanged: ((((Boolean) -> Boolean)?) -> Unit)? = null,
    onClearAudiobookGroup: (() -> Unit)? = null,
    onShuffle: (() -> Unit)? = null,
) {
    val restoredGridItemFocusRequester = remember { FocusRequester() }
    val gridState = rememberLazyGridState()
    var openPanel by remember { mutableStateOf<TvBrowsePanel?>(null) }
    val gridHeaderCount = listOf(
        showBrowseControls,
        showGenreChips,
        state.selectedAudiobookGroup != null && onClearAudiobookGroup != null,
    ).count { it }

    val restoration = rememberTvFlatReturnRestoration(
        itemIds = state.browseItems.map { it.contentId },
        hasMore = state.browseHasMore,
        isLoadingMore = state.browseLoadingMore,
        errorMessage = (state.browseError ?: state.browseLoadMoreError)?.text(),
        surfaceKey = state.selectedTab.name,
        onLoadMore = onLoadMore,
        // Headers occupy full-span slots ahead of the cards, so the grid's own
        // index runs ahead of the item index by however many are showing.
        scrollToItem = { itemIndex ->
            gridState.scrollToItem(
                libraryLazyGridIndex(itemIndex = itemIndex, headerCount = gridHeaderCount),
            )
        },
        requestFocus = restoredGridItemFocusRequester::requestFocus,
        onRestored = onInitialContentFocus,
        focusFirstItemWithoutTarget = !showBrowseControls,
    )

    // Browse opens on Sort, as on Apple TV, with the titles still to load. An
    // error page takes the controls' place until Retry, and focus follows, but
    // only from the part that goes away: a background refresh clears the error
    // too, and must not pull focus out of the menu. A return from a title
    // belongs to the restoration above until it has landed.
    val showsError = state.browseError != null
    val sortFocusRequester = remember { FocusRequester() }
    val errorFocusRequester = remember { FocusRequester() }
    var controlsHaveFocus by remember { mutableStateOf(false) }
    // Stays true when the next switch comes before focus has landed.
    var focusPending by remember { mutableStateOf(true) }
    val claimsFocus = remember(showsError) { focusPending || controlsHaveFocus }
    LaunchedEffect(showsError) {
        focusPending = claimsFocus && showBrowseControls && (!restoration.isReturning || restoration.completed)
        if (!focusPending) return@LaunchedEffect
        controlsHaveFocus = false
        val target = if (showsError) errorFocusRequester else sortFocusRequester
        val landed = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { controlsHaveFocus },
        )
        focusPending = false
        if (landed == TvObservedFocusResult.Focused) onInitialContentFocus()
    }

    if (state.browseError != null) {
        // The error replaces the Sort/Filter row, and Retry resends the same
        // query. A saved filter the server rejects would otherwise keep
        // Browse failing across restarts, so offer to clear it here; that
        // also overwrites the saved state.
        val canClearFilters = showBrowseControls && state.browseFilter.facetSelection.canReset
        TvErrorScreen(
            message = state.browseError.text(),
            onRetry = onRetry,
            secondaryActionLabel = stringResource(CommonR.string.library_clearFilters).takeIf { canClearFilters },
            onSecondaryAction = { onFacetSelectionApplied(TvCatalogFacetSelection()) }.takeIf { canClearFilters },
            // On a box that takes no focus itself, the requester focuses Retry.
            modifier = Modifier
                .focusRequester(errorFocusRequester)
                .onFocusChanged { controlsHaveFocus = it.hasFocus }
                .padding(
                    start = Spacing.safeArea,
                    top = TvTopMenuLayout.contentTopInset,
                    end = Spacing.safeArea,
                ),
        )
        return
    }

    // Grid + right-edge alphabet rail (tvOS `TVLibraryGridView`): the rail
    // sits to the right of the grid and jumps the browse name-prefix filter.
    Row(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            LibraryGrid(
                state = state,
                libraryId = libraryId,
                onItemClick = { contentId ->
                    restoration.onItemClicked(
                        itemId = contentId,
                        index = state.browseItems.indexOfFirst { it.contentId == contentId },
                    )
                    onItemClick(contentId)
                },
                onLoadMore = onLoadMore,
                gridState = gridState,
                restoredItemFocusRequester = restoredGridItemFocusRequester,
                restoredItemIndex = restoration.requesterItemIndex,
                onRestoreRequesterAttached = restoration::onRequesterAttached,
                onItemFocused = { index, focused ->
                    state.browseItems.getOrNull(index)?.let { item ->
                        if (focused) {
                            restoration.onItemFocused(item.contentId, index)
                        } else {
                            restoration.onItemFocusLost(item.contentId)
                        }
                    }
                },
                showGenreChips = showGenreChips,
                onGenreChanged = onGenreChanged,
                onClearAudiobookGroup = onClearAudiobookGroup,
                showBrowseControls = showBrowseControls,
                sortFocusRequester = sortFocusRequester,
                enterOnControls = showBrowseControls && !restoration.isReturning,
                onControlsFocusChanged = { controlsHaveFocus = it },
                onOpenSortPanel = { openPanel = TvBrowsePanel.Sort },
                onOpenFilterPanel = { openPanel = TvBrowsePanel.Filter },
                onClearFilters = { onFacetSelectionApplied(TvCatalogFacetSelection()) },
                onShuffle = onShuffle,
            )
        }
        // The A–Z jump rail only makes sense for title-sorted browsing (the
        // tvOS `showsAlphabetRail` contract); any other sort hides it so the
        // right edge stays plain up/down grid navigation.
        if (showAlphabetRail && state.browseFilter.sort == TvLibrarySortOption.Title.wireValue) {
            TvAlphabetRail(
                selected = state.browseFilter.namePrefix,
                onSelect = onNamePrefixChanged,
                onUpFallbackChanged = onContentUpFallbackChanged,
                modifier = Modifier.padding(end = Spacing.md),
            )
        }
    }

    when (openPanel) {
        TvBrowsePanel.Sort -> TvBrowseSortPanel(
            options = TvLibrarySortOption.availableFor(
                libraryType = state.libraryType,
                mediaScope = state.mediaScope,
                shownRatingSources = rememberShownRatingSources(),
                current = state.browseFilter.sort,
            ),
            currentSort = state.browseFilter.sort,
            order = state.browseFilter.order,
            onSelect = { option ->
                onSortKeySelected(option)
                openPanel = null
            },
            onClose = { openPanel = null },
        )
        TvBrowsePanel.Filter -> TvBrowseFilterPanel(
            libraryType = state.libraryType,
            facetOptions = state.facetOptions,
            initial = state.browseFilter.facetSelection,
            onApply = onFacetSelectionApplied,
            onClose = { openPanel = null },
            preserve = onPreserveFiltersChanged?.let { TvBrowsePreserveToggle(state.preserveFilters, it) },
        )
        null -> Unit
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun LibraryGrid(
    state: TvLibraryDetailViewModel.UiState,
    libraryId: Int,
    onItemClick: (String) -> Unit,
    onLoadMore: () -> Unit,
    gridState: LazyGridState,
    restoredItemFocusRequester: FocusRequester,
    restoredItemIndex: Int?,
    onRestoreRequesterAttached: (String?) -> Unit,
    /**
     * Both edges. Gain alone makes the caller's record of what holds focus
     * sticky, and the restoration reads that record as CURRENT focus.
     */
    onItemFocused: (index: Int, focused: Boolean) -> Unit,
    showGenreChips: Boolean,
    onGenreChanged: (String?) -> Unit,
    onClearAudiobookGroup: (() -> Unit)?,
    showBrowseControls: Boolean = false,
    sortFocusRequester: FocusRequester,
    /** Whether focus first enters on the control row rather than on a card. */
    enterOnControls: Boolean,
    onControlsFocusChanged: (Boolean) -> Unit,
    onOpenSortPanel: () -> Unit = {},
    onOpenFilterPanel: () -> Unit = {},
    onClearFilters: () -> Unit = {},
    onShuffle: (() -> Unit)? = null,
) {
    var attachedRestoreItemId by remember { mutableStateOf<String?>(null) }
    // Focus that leaves for the menu comes back to where it was.
    var controlsFocusedLast by remember { mutableStateOf(enterOnControls) }
    val retryFocus = remember { TvLoadMoreRetryFocus() }
    val nearEnd by remember(
        gridState,
        state.browseHasMore,
        state.browseLoadMoreError,
        state.browseItems.size,
        state.browseLoading,
        state.browseLoadingMore,
    ) {
        derivedStateOf {
            // A failed page waits for Retry instead of re-firing as the grid settles.
            if (!state.browseHasMore || state.browseLoadMoreError != null || state.browseLoading || state.browseLoadingMore) {
                false
            } else {
                val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()
                state.browseItems.isNotEmpty() &&
                    lastVisible != null &&
                    lastVisible.index >= state.browseItems.size -
                        (LibraryGridLoadMoreRowsThreshold * LibraryBrowseGridColumns)
            }
        }
    }

    LaunchedEffect(nearEnd) {
        if (nearEnd) onLoadMore()
    }

    // Jump to the top of the result set whenever the A–Z prefix changes, so an
    // alphabet-rail letter-jump actually lands at the start of that prefix's
    // results instead of keeping a deep scroll position from the old set.
    LaunchedEffect(state.browseFilter.namePrefix) {
        gridState.scrollToItem(0)
    }


    val browseTopInset = if (showBrowseControls) LibraryBrowseContentTopInset else TvTopMenuLayout.contentTopInset
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides rememberTvGridBringIntoViewSpec(browseTopInset) { offset ->
            if (showBrowseControls) gridState.layoutInfo.firstRowFromTop(offset) else null
        },
    ) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(tvPresetGridColumns(LibraryBrowseGridColumns)),
            modifier = Modifier
                .fillMaxSize()
                // Entry lands on the return-target card while its requester is
                // attached (the grid state restores the scroll, so the card the
                // viewer opened is composed on the way back). Without this the
                // shell's return-resume claim entered at the first focusable —
                // the Sort button — and the restoration then visibly walked
                // focus down to the card.
                .focusProperties {
                    enter = { direction ->
                        // Sideways entry comes from the letter rail and wants
                        // the titles, also when the rail was reached from Sort.
                        val fromRail = direction == FocusDirection.Left || direction == FocusDirection.Right
                        when {
                            controlsFocusedLast && !fromRail -> sortFocusRequester
                            attachedRestoreItemId != null -> restoredItemFocusRequester
                            else -> FocusRequester.Default
                        }
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(LibraryGridColumnSpacing),
            verticalArrangement = Arrangement.spacedBy(LibraryGridRowSpacing),
            contentPadding = PaddingValues(
                start = Spacing.safeArea,
                // The control-row embed uses the taller tvOS library inset
                // (`ContinuumTheme.Skyline.libraryContentTopInset`, 216pt → 108dp).
                top = browseTopInset,
                end = Spacing.md,
                bottom = Spacing.xxxl,
            ),
        ) {
            if (showBrowseControls) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "browse-controls") {
                    val sortOption = TvLibrarySortOption.fromWire(
                        state.browseFilter.sort,
                        org.siloserver.silo.catalog.sort.CatalogSortRelevance.forLibrary(
                            state.libraryType, state.mediaScope ?: org.siloserver.silo.tv.ui.util.tvCatalogMediaTypeFor(state.libraryType),
                        ),
                    )
                    var controlsFocused by remember { mutableStateOf(false) }
                    // Scrolling back up lands the pills via minimal
                    // bring-into-view (pinned at the viewport top edge);
                    // re-anchor to offset 0 so the row sits under the same
                    // tvOS headroom as on entry. The effect loops while the
                    // row holds focus because the focus-driven bring-into-view
                    // scroll runs AFTER the focus event and would cancel a
                    // single immediate animateScrollToItem on the shared
                    // scrollable state.
                    LaunchedEffect(controlsFocused) {
                        while (controlsFocused &&
                            (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0)
                        ) {
                            kotlinx.coroutines.delay(80)
                            if (!controlsFocused) break
                            runCatching { gridState.animateScrollToItem(0) }
                        }
                    }
                    TvBrowseControlRow(
                        sortLabel = sortOption.label,
                        sortDirection = sortOption.directionLabel(state.browseFilter.order),
                        filterCount = state.browseFilter.facetSelection.activeFacetCount,
                        onSort = onOpenSortPanel,
                        onFilter = onOpenFilterPanel,
                        onClearFilters = onClearFilters,
                        modifier = Modifier.onFocusChanged {
                            controlsFocused = it.hasFocus
                            if (it.hasFocus) controlsFocusedLast = true
                            onControlsFocusChanged(it.hasFocus)
                        },
                        sortPillFocusRequester = sortFocusRequester,
                        onShuffle = onShuffle,
                    )
                }
            }

            if (showGenreChips) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "genres") {
                    GenreChipCloud(
                        genres = state.genres,
                        selectedGenre = state.browseFilter.genre,
                        loading = state.filtersLoading,
                        onGenreChanged = onGenreChanged,
                    )
                }
            }

            if (state.selectedAudiobookGroup != null && onClearAudiobookGroup != null) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "audiobook-group-header") {
                    AudiobookGroupDrillInHeader(
                        tab = state.selectedTab,
                        group = state.selectedAudiobookGroup,
                        onClear = onClearAudiobookGroup,
                    )
                }
            }

            if (state.browseLoading && state.browseItems.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "loading") {
                    InlineLoadingState()
                }
            } else if (state.browseItems.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "empty") {
                    TvCatalogEmptyState(
                        message = if (state.browseLibraryHasItems == false) {
                            stringResource(CommonR.string.library_isEmptySentence)
                        } else {
                            stringResource(CommonR.string.library_noTitlesMatchFilters)
                        },
                    )
                }
            } else {
                itemsIndexed(
                    state.browseItems,
                    key = { _, item -> item.contentId },
                    contentType = { _, item -> item.type },
                ) { index, item ->
                    val (actions, userState) = org.siloserver.silo.tv.ui.components.rememberTvBrowseItemCardActions(item, libraryId)
                    if (index == restoredItemIndex) {
                        // Report which identity the restore requester is
                        // actually bound to, once composition has applied.
                        // "The slot is visible" does not prove that: a card can
                        // be laid out while the modifier still carries the
                        // previous binding, so a restoration gated on layout
                        // alone can request focus at the wrong card.
                        DisposableEffect(item.contentId) {
                            attachedRestoreItemId = item.contentId
                            onRestoreRequesterAttached(item.contentId)
                            onDispose {
                                // Only when this card is still the owner. When
                                // the requester moves, the new card attaches
                                // before the old one disposes, so an
                                // unconditional clear wipes the live attachment
                                // and the restoration is reported NotReady
                                // against a requester that is in fact bound.
                                if (attachedRestoreItemId == item.contentId) {
                                    attachedRestoreItemId = null
                                    onRestoreRequesterAttached(null)
                                }
                            }
                        }
                    }
                    val caption = item.tvCardCaption()
                    val book = item.audiobookCard?.let { if (userState.played) it.copy(progressRatio = null) else it }
                    TvMediaCard(
                        title = caption.title,
                        caption = book?.let { BookText.cardStatus(localizedResources(), it) } ?: caption.line,
                        progress = book?.progressRatio?.toFloat(),
                        captionMaxLines = 1,
                        posterUrl = item.posterUrl,
                        posterThumbhash = item.posterThumbhash,
                        userState = userState,
                        mediaType = item.artworkType,
                        width = TvCardWidth,
                        fillWidth = true,
                        onClick = {
                            DetailSeeds.offer(item)
                            onItemClick(item.contentId)
                        },
                        focusRequester = restoredItemFocusRequester.takeIf { index == restoredItemIndex },
                        cardModifier = Modifier.tvCardPlayKey(item.tvPlayTarget.contentId, item.tvPlayTarget.type, libraryId),
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(retryFocus.cardModifier(index, state.browseItems.size))
                            .onFocusChanged {
                                if (it.hasFocus) controlsFocusedLast = false
                                onItemFocused(index, it.hasFocus)
                            },
                        overlay = org.siloserver.silo.overlays.OverlayDataExtractor.fromBrowseItem(item),
                        actions = actions,
                    )
                }
            }

            val loadMoreFailed = state.browseLoadMoreError != null
            val isLoading = state.browseLoading || state.browseLoadingMore
            if (retryFocus.showsFooter(loadMoreFailed, isLoading, state.browseItems.size)) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "load-more-failed") {
                    TvLoadMoreRetryFooter(retryFocus, loadMoreFailed, isLoading, state.browseItems.size, onRetry = onLoadMore)
                }
            } else if (state.browseLoadingMore) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "loading-more") {
                    InlineLoadingState(verticalPadding = 24.dp)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AudiobookGroupsTab(
    state: TvLibraryDetailViewModel.UiState,
    /** What the grid says when there are no groups, e.g. no audiobook authors. */
    @StringRes emptyMessage: Int,
    onGroupClick: (BookGroup) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onInitialContentFocus: () -> Unit,
) {
    val gridState: LazyGridState = rememberLazyGridState()
    val firstGroupFocusRequester = remember { FocusRequester() }
    var groupGridHasFocus by remember { mutableStateOf(false) }
    var initialFocusRequested by remember { mutableStateOf(false) }
    val retryFocus = remember { TvLoadMoreRetryFocus() }

    val nearEnd by remember(
        gridState,
        state.audiobookGroupsHasMore,
        state.audiobookGroupsLoadMoreError,
        state.audiobookGroups.size,
        state.audiobookGroupsLoading,
        state.audiobookGroupsLoadingMore,
    ) {
        derivedStateOf {
            if (
                !state.audiobookGroupsHasMore || state.audiobookGroupsLoadMoreError != null ||
                state.audiobookGroupsLoading || state.audiobookGroupsLoadingMore
            ) {
                false
            } else {
                val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()
                state.audiobookGroups.isNotEmpty() &&
                    lastVisible != null &&
                    lastVisible.index >= state.audiobookGroups.size -
                        (LibraryGridLoadMoreRowsThreshold * LibraryGridColumns)
            }
        }
    }

    LaunchedEffect(nearEnd) {
        if (nearEnd) onLoadMore()
    }

    LaunchedEffect(state.selectedTab, state.audiobookGroups.isNotEmpty()) {
        if (initialFocusRequested || state.audiobookGroups.isEmpty()) return@LaunchedEffect
        kotlinx.coroutines.delay(120)
        // onInitialContentFocus() hands content focus over to the shell. Firing
        // it after an unobserved claim tells the shell focus landed when it may
        // not have, which is how a screen ends up with no focus owner at all —
        // so it now fires only on observed acquisition.
        val landed = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = firstGroupFocusRequester::requestFocus,
            isFocused = { groupGridHasFocus },
        )
        if (landed == TvObservedFocusResult.Focused) onInitialContentFocus()
        initialFocusRequested = true
    }

    CompositionLocalProvider(
        LocalBringIntoViewSpec provides rememberTvGridBringIntoViewSpec(TvTopMenuLayout.contentTopInset),
    ) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(tvPresetGridColumns(LibraryGridColumns)),
            modifier = Modifier
                .fillMaxSize()
                .onFocusChanged { groupGridHasFocus = it.hasFocus },
            horizontalArrangement = Arrangement.spacedBy(LibraryGridColumnSpacing),
            verticalArrangement = Arrangement.spacedBy(LibraryGridRowSpacing),
            contentPadding = PaddingValues(
                start = Spacing.safeArea,
                top = TvTopMenuLayout.contentTopInset,
                end = Spacing.safeArea,
                bottom = Spacing.xxxl,
            ),
        ) {
            when {
                state.audiobookGroupsLoading && state.audiobookGroups.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "loading") {
                        InlineLoadingState()
                    }
                }
                state.audiobookGroupsError != null -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "error") {
                        TvErrorScreen(message = state.audiobookGroupsError.text(), onRetry = onRetry)
                    }
                }
                state.audiobookGroups.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "empty") {
                        TvCatalogEmptyState(message = stringResource(emptyMessage))
                    }
                }
                else -> {
                    itemsIndexed(
                        state.audiobookGroups,
                        key = { _, group -> group.name },
                        contentType = { _, _ -> "audiobook-group" },
                    ) { index, group ->
                        TvAudiobookGroupCard(
                            group = group,
                            hasBookCovers = isBooksLibraryType(state.libraryType),
                            onClick = { onGroupClick(group) },
                            modifier = retryFocus.cardModifier(index, state.audiobookGroups.size),
                            focusRequester = firstGroupFocusRequester.takeIf { index == 0 },
                        )
                    }
                }
            }

            val loadMoreFailed = state.audiobookGroupsLoadMoreError != null
            val isLoading = state.audiobookGroupsLoading || state.audiobookGroupsLoadingMore
            if (retryFocus.showsFooter(loadMoreFailed, isLoading, state.audiobookGroups.size)) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "load-more-failed") {
                    TvLoadMoreRetryFooter(retryFocus, loadMoreFailed, isLoading, state.audiobookGroups.size, onRetry = onLoadMore)
                }
            } else if (state.audiobookGroupsLoadingMore) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "loading-more") {
                    InlineLoadingState(verticalPadding = 24.dp)
                }
            }
        }
    }
}

@Composable
private fun AudiobookGroupDrillInHeader(
    tab: TvLibraryTab,
    group: BookGroup,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.md),
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvFilterChip(
            text = stringResource(
                if (tab == TvLibraryTab.Series) CommonR.string.library_allSeries else CommonR.string.library_allAuthors,
            ),
            selected = false,
            onClick = onClear,
        )
        Column {
            Text(
                text = group.name,
                style = MaterialTheme.typography.titleLarge,
                color = Color.White.copy(alpha = 0.94f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            audiobookGroupSubtitle(group)?.let { subtitle ->
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvAudiobookGroupCard(
    group: BookGroup,
    /** The covers are books', upright as on their cards. An older server's are audiobooks', which are square. */
    hasBookCovers: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
) {

    val shape = RoundedCornerShape(8.dp)
    val cardFocus = siloCardDefaults(shape = shape)
    Column(modifier = modifier.fillMaxWidth()) {
        Card(
            onClick = onClick,
            shape = CardDefaults.shape(shape = shape),
            scale = cardFocus.scale,
            border = cardFocus.border,
            glow = cardFocus.glow,
            modifier = Modifier
                .let { if (focusRequester != null) it.focusRequester(focusRequester) else it }
                .fillMaxWidth()
                .aspectRatio(if (hasBookCovers) TvPosterCoverAspect else TvSquareCoverAspect),
        ) {
            val posterUrl = group.posterUrls.firstOrNull { it.isNotBlank() }
            if (posterUrl != null && hasBookCovers) {
                BookCoverImage(
                    url = posterUrl,
                    thumbhash = null,
                    contentDescription = group.name,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (posterUrl != null) {
                ThumbhashImage(
                    url = posterUrl,
                    thumbhash = null,
                    contentDescription = group.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(SubtleSurface),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Headphones,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.8f),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = group.name,
            style = MaterialTheme.typography.titleSmall,
            color = Color.White.copy(alpha = 0.92f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        audiobookGroupSubtitle(group)?.let { subtitle ->
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.68f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GenreChipCloud(
    genres: List<String>,
    selectedGenre: String?,
    loading: Boolean,
    onGenreChanged: (String?) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        Text(
            text = stringResource(if (loading) CommonR.string.library_loadingGenres else CommonR.string.library_genres),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White.copy(alpha = 0.74f),
        )
        // One scrollable line, not a 3-row wall — the FlowRow cloud consumed
        // half the viewport and read as clutter (QA 2026-07-08).
        androidx.compose.foundation.lazy.LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            item(key = "genre-all") {
                TvFilterChip(
                    text = stringResource(CommonR.string.filters_all),
                    selected = selectedGenre == null,
                    onClick = { onGenreChanged(null) },
                )
            }
            // Server genre lists can contain duplicates — a repeated string
            // would collide as a Lazy key and crash (CodeRabbit PR#44).
            items(genres.distinct(), key = { it }) { genre ->
                TvFilterChip(
                    text = genre,
                    selected = selectedGenre == genre,
                    onClick = { onGenreChanged(genre) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun CollectionsTab(
    state: TvLibraryDetailViewModel.UiState,
    onCollectionClick: (String, String, Boolean) -> Unit,
    onRetry: () -> Unit,
    onInitialContentFocus: () -> Unit,
) {
    val entryFocusRequester = remember { FocusRequester() }
    var collectionGridHasFocus by remember { mutableStateOf(false) }
    var initialFocusRequested by remember { mutableStateOf(false) }
    val gridState = rememberLazyGridState()

    // The card focus should come back to. Saveable: opening a collection is an
    // outer route that takes the shell (and this tab) out of composition, so a
    // plain remember forgot the card and re-entry landed on the first one.
    var lastFocusedCollectionId by rememberSaveable { mutableStateOf<String?>(null) }

    // Entry target: the remembered card when it still exists, else the first
    // collection of the first non-empty group.
    val allCollectionIds = remember(state.collectionSections) {
        state.collectionSections.flatMap { section -> section.collections.map { it.id } }
    }
    val firstCollectionId = allCollectionIds.firstOrNull()
    val entryCollectionId = lastFocusedCollectionId?.takeIf { it in allCollectionIds } ?: firstCollectionId

    // Flat grid index of each collection (group headers occupy a slot each), so
    // a remembered card deep in the grid can be scrolled into composition
    // before its requester is asked to take focus.
    val gridIndexById = remember(state.collectionSections) {
        buildMap {
            var index = 0
            state.collectionSections.forEach { section ->
                if (section.collections.isEmpty()) return@forEach
                if (section.name.isNotEmpty()) index++
                section.collections.forEach { put(it.id, index++) }
            }
        }
    }

    LaunchedEffect(entryCollectionId) {
        if (initialFocusRequested || entryCollectionId == null) return@LaunchedEffect
        // Only when nothing has focus yet: the shell's return-resume claim may
        // already have entered the grid via focusProperties.enter below.
        if (collectionGridHasFocus) {
            initialFocusRequested = true
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(120)
        if (collectionGridHasFocus) {
            initialFocusRequested = true
            return@LaunchedEffect
        }
        gridIndexById[entryCollectionId]?.let { index ->
            if (gridState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                gridState.scrollToItem(index)
                withFrameNanos { }
            }
        }
        val landed = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = entryFocusRequester::requestFocus,
            isFocused = { collectionGridHasFocus },
        )
        if (landed == TvObservedFocusResult.Focused) onInitialContentFocus()
        initialFocusRequested = true
    }

    CompositionLocalProvider(
        LocalBringIntoViewSpec provides rememberTvGridBringIntoViewSpec(TvTopMenuLayout.contentTopInset),
    ) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(tvPresetGridColumns(LibraryGridColumns)),
            modifier = Modifier
                .fillMaxSize()
                .onFocusChanged { collectionGridHasFocus = it.hasFocus }
                // Any entry into the grid (the shell's content claim on a
                // return, D-pad down from the bar) lands on the remembered
                // card rather than the first one. With no collection to land on
                // — loading, empty, or the initial-load error — nothing holds
                // that requester, so entry has to fall back to an ordinary
                // focus search or the error state's Retry button is unreachable
                // (Codex).
                .focusProperties {
                    enter = {
                        if (entryCollectionId != null) entryFocusRequester else FocusRequester.Default
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(LibraryGridColumnSpacing),
            verticalArrangement = Arrangement.spacedBy(LibraryGridRowSpacing),
            contentPadding = PaddingValues(
                start = Spacing.safeArea,
                top = TvTopMenuLayout.contentTopInset,
                end = Spacing.safeArea,
                bottom = Spacing.xxxl,
            ),
        ) {
            when {
                state.collectionsLoading && state.collections.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "loading") {
                        InlineLoadingState()
                    }
                }
                state.collectionsError != null && state.collections.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "error") {
                        TvErrorScreen(message = state.collectionsError.text(), onRetry = onRetry)
                    }
                }
                state.collections.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "empty") {
                        TvCatalogEmptyState(message = stringResource(CommonR.string.library_noCollectionsInLibrary))
                    }
                }
                // Grouped collections (tvOS `TVLibraryCollectionsView`): the
                // shared row-style section header, then a grid of 2:3 poster
                // cards. A section with an empty name (flat / ungrouped bucket)
                // renders no header.
                else -> state.collectionSections.forEachIndexed { sectionIndex, section ->
                    if (section.collections.isEmpty()) return@forEachIndexed
                    if (section.name.isNotEmpty()) {
                        item(
                            span = { GridItemSpan(maxLineSpan) },
                            key = "group-header:$sectionIndex:${section.name}",
                        ) {
                            CollectionsGroupHeader(name = section.name)
                        }
                    }
                    itemsIndexed(
                        section.collections,
                        key = { _, collection -> "$sectionIndex:${collection.id}" },
                        contentType = { _, collection -> "collection" },
                    ) { _, collection ->
                        TvCollectionCard(
                            collection = collection,
                            onClick = {
                                lastFocusedCollectionId = collection.id
                                onCollectionClick(
                                    collection.id,
                                    collection.name,
                                    section.kind == "user_collections",
                                )
                            },
                            focusRequester = entryFocusRequester
                                .takeIf { collection.id == entryCollectionId },
                            modifier = Modifier.onFocusChanged {
                                if (it.isFocused) lastFocusedCollectionId = collection.id
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Group header for the grouped collections grid — the same header the Home /
 * Recommended rows use, so the page reads like the rest of the app. The grid's
 * row gap ([LibraryGridRowSpacing]) sits both above and below a header slot,
 * which reads loose between a header and its own cards; nudging the header
 * down (draw offset only, no layout change) tucks it against its group and
 * widens the gap to the previous group's captions instead.
 */
@Composable
private fun CollectionsGroupHeader(name: String) {
    TvSectionHeader(
        title = name,
        modifier = Modifier.offset(y = CollectionsGroupHeaderNudge),
    )
}

private val CollectionsGroupHeaderNudge = 10.dp

@Composable
private fun audiobookGroupSubtitle(group: BookGroup): String? {
    val parts = mutableListOf<String>()
    if (group.itemCount > 0) {
        parts += pluralStringResource(CommonR.plurals.library_audiobookGroup_books, group.itemCount, group.itemCount, LocaleFormat.integer(group.itemCount))
    }
    group.totalDurationSeconds
        ?.takeIf { it > 0 }
        ?.let { parts += formatAudiobookGroupDuration(it) }
    if (group.inProgressCount > 0) {
        parts += pluralStringResource(
            CommonR.plurals.library_audiobookGroup_inProgress,
            group.inProgressCount,
            group.inProgressCount,
            LocaleFormat.integer(group.inProgressCount),
        )
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" • ")
}

@Composable
private fun formatAudiobookGroupDuration(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    return when {
        hours > 0 && minutes > 0 ->
            stringResource(CommonR.string.catalog_runtimeHoursMinutes, LocaleFormat.integer(hours), LocaleFormat.integer(minutes))
        hours > 0 -> stringResource(CommonR.string.catalog_runtimeHours, LocaleFormat.integer(hours))
        minutes > 0 -> stringResource(CommonR.string.catalog_runtimeMinutesShort, LocaleFormat.integer(minutes))
        else -> stringResource(CommonR.string.catalog_runtimeUnderMinute)
    }
}

// ============================================================================
// Helpers
// ============================================================================

@Composable
private fun InlineLoadingState(verticalPadding: androidx.compose.ui.unit.Dp = 48.dp) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(color = Color.White)
    }
}

// Catalog grid metrics, 1:1 with tvOS `TVCatalogGrid`: 6 columns (tvOS keeps
// all 6 beside the A–Z rail — the rail collapses to an edge peek), 40pt→20dp
// column spacing, 60pt→30dp row spacing.
private const val LibraryGridColumns = 6
private const val LibraryBrowseGridColumns = 6
private val LibraryGridColumnSpacing = 20.dp
private val LibraryGridRowSpacing = 30.dp
private const val LibraryGridLoadMoreRowsThreshold = 8

// tvOS `ContinuumTheme.Skyline.libraryContentTopInset` (216pt) — the taller
// clearance for the Browse pill's control-row embed.
private val LibraryBrowseContentTopInset = 108.dp
