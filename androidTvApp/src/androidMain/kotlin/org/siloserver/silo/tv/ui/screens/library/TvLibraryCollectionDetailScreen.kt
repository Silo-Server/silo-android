package org.siloserver.silo.tv.ui.screens.library

import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.text
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.siloserver.silo.tv.ui.focus.rememberTvFlatReturnRestoration
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.repository.PinnableCollection
import org.siloserver.silo.tv.ui.components.TvCatalogEmptyState
import org.siloserver.silo.tv.ui.components.TvCatalogGrid
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.theme.Spacing
import org.siloserver.silo.tv.ui.theme.tvPresetGridColumns
import org.siloserver.silo.viewmodel.CollectionPlacementArgs
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * A mixed library opens personal collections here too, so the shuffle scope
 * follows the collection's source: a personal collection id means nothing to
 * the library-collection namespace. A Movies- or Series-scoped view offers no
 * shuffle, since a shuffle request carries no media type or library and would
 * draw from the whole collection.
 */
internal fun collectionShuffleKind(
    collectionSource: String,
    mediaScope: String?,
): org.siloserver.silo.model.shuffle.ShuffleScopeKind? = when {
    mediaScope != null -> null
    collectionSource == "user_collection" -> org.siloserver.silo.model.shuffle.ShuffleScopeKind.USER_COLLECTION
    else -> org.siloserver.silo.model.shuffle.ShuffleScopeKind.LIBRARY_COLLECTION
}

/** Which overlay panel is open over the collection grid (mirrors Browse). */
private enum class TvCollectionPanel { Sort, Filter }

@Composable
fun TvLibraryCollectionDetailScreen(
    libraryId: Int,
    collectionId: String,
    title: String,
    libraryType: String,
    collectionSource: String = "library_collection",
    mediaScope: String? = null,
    onItemClick: (contentId: String) -> Unit,
    onBack: () -> Unit,
    // Plays the first pick of a shuffle started from the header.
    onShuffleStarted: (org.siloserver.silo.model.shuffle.Shuffle) -> Unit = {},
    viewModel: TvLibraryCollectionDetailViewModel = koinViewModel(
        key = "library-collection-$libraryId-$collectionId-$libraryType-$collectionSource-${mediaScope.orEmpty()}",
        parameters = { parametersOf(libraryId, collectionId, title, mediaScope, collectionSource) },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val shuffleLauncher = org.siloserver.silo.common.ui.rememberShuffleLauncher(
        org.koin.compose.koinInject(),
        onShuffleStarted,
    )
    val shuffleKind = collectionShuffleKind(collectionSource, mediaScope)
    val onShuffle = if (
        shuffleKind != null &&
        state.items.isNotEmpty() &&
        shuffleLauncher.supports(shuffleKind)
    ) {
        {
            shuffleLauncher.start(shuffleKind, collectionId)
        }
    } else {
        null
    }

    BackHandler(onBack = onBack)

    var openPanel by remember { mutableStateOf<TvCollectionPanel?>(null) }

    // Coming back from a title lands on the card the viewer opened. A first
    // visit is left to the effect below.
    val gridState = rememberLazyGridState()
    val restoreItemFocusRequester = remember { FocusRequester() }
    val restoration = rememberTvFlatReturnRestoration(
        itemIds = state.items.map { it.contentId },
        hasMore = state.hasMore,
        isLoadingMore = state.isLoadingMore,
        errorMessage = (state.error ?: state.loadMoreError)?.text(),
        surfaceKey = "library-collection-$libraryId-$collectionId-$libraryType-$collectionSource-${mediaScope.orEmpty()}",
        onLoadMore = viewModel::loadMore,
        scrollToItem = { itemIndex ->
            // The grid keeps its scroll position, so the card is normally on
            // screen already; scrolling to it would push the header or the
            // rows above it away. The header is one slot ahead of the cards.
            val gridIndex = itemIndex + 1
            if (gridState.layoutInfo.visibleItemsInfo.none { it.index == gridIndex }) {
                gridState.scrollToItem(gridIndex)
            }
        },
        requestFocus = restoreItemFocusRequester::requestFocus,
        onRestored = {},
        focusFirstItemWithoutTarget = false,
    )

    // Without an explicit focus target, the user lands on this screen with
    // nothing focused and has to mash D-pad before anything responds. This
    // fires once per visit: a sort/filter reload replaces the items, and
    // re-requesting then would yank focus off whatever pill the user is on.
    //
    // The landing check watches the first CARD, not the page: the Sort pill is
    // the grid's first focusable (header row), so Compose's default entry
    // parks there before the card is composed, and a page-level hasFocus
    // would report that as success and leave the user on the pill.
    val firstItemFocusRequester = remember { FocusRequester() }
    var firstCardHasFocus by remember { mutableStateOf(false) }
    var initialFocusRequested by remember { mutableStateOf(false) }
    LaunchedEffect(state.items.isNotEmpty()) {
        if (initialFocusRequested || state.items.isEmpty()) return@LaunchedEffect
        if (restoration.isReturning) return@LaunchedEffect
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = firstItemFocusRequester::requestFocus,
            isFocused = { firstCardHasFocus },
        )
        initialFocusRequested = true
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // The title, pills, and count live INSIDE the grid as its header
        // row rather than above it. A header stacked over the grid shrinks
        // the grid's viewport, so bringing row 2 into view scrolled row 1
        // half under the pills — the "cards cut off" look. As a grid row
        // the header scrolls away with the content, and rows leaving the
        // top go under the screen edge like any scrolling list. The grid
        // also stays mounted across sort/filter reloads (spinner row), so
        // the header never blinks out.
        //
        // Failures render in the grid's empty slot rather than replacing
        // the whole surface: load() clears the items before a sort/filter
        // reload, so a whole-surface error would take the Sort/Filter/Clear
        // pills away exactly when the viewer needs them to undo the query
        // that is failing — Retry only repeats it (Codex).
        if (state.error != null) {
            TvErrorScreen(message = state.error!!.text(), onRetry = viewModel::retry)
        } else TvCatalogGrid(
            items = state.items,
            playLibraryId = libraryId,
            isLoading = state.isLoading || state.isLoadingMore,
            hasMore = state.hasMore,
            loadMoreFailed = state.loadMoreError != null,
            onItemClick = { contentId ->
                restoration.onItemClicked(
                    itemId = contentId,
                    index = state.items.indexOfFirst { it.contentId == contentId },
                )
                onItemClick(contentId)
            },
            onLoadMore = viewModel::loadMore,
            fixedColumnCount = tvPresetGridColumns(6),
            contentPadding = PaddingValues(
                start = Spacing.safeArea,
                top = Spacing.xxl,
                end = Spacing.safeArea,
                bottom = Spacing.xxxl,
            ),
            horizontalSpacing = 20.dp,
            verticalSpacing = 30.dp,
            gridState = gridState,
            firstItemFocusRequester = firstItemFocusRequester,
            firstItemCardModifier = Modifier.onFocusChanged { firstCardHasFocus = it.isFocused },
            // Only while returning: the restore requester replaces the first-item
            // requester on its card, which a first visit needs, and a later sort
            // or filter puts a different title at this index.
            restoreItemIndex = if (restoration.isReturning && !restoration.completed) {
                restoration.requesterItemIndex
            } else {
                -1
            },
            restoreItemFocusRequester = restoreItemFocusRequester,
            onRestoreRequesterAttached = restoration::onRequesterAttached,
            onItemFocusedAtIndex = { item, index, focused ->
                if (focused) {
                    restoration.onItemFocused(item.contentId, index)
                } else {
                    restoration.onItemFocusLost(item.contentId)
                }
            },
            header = {
                CollectionHeader(
                    title = viewModel.title.ifBlank { title },
                    placement = CollectionPlacementArgs(
                        collection = PinnableCollection(collectionId, isUserCollection = collectionSource == "user_collection"),
                        libraryId = libraryId,
                    ),
                    state = state,
                    onSort = { openPanel = TvCollectionPanel.Sort },
                    onFilter = { openPanel = TvCollectionPanel.Filter },
                    onClearFilters = viewModel::clearFilters,
                    onShuffle = onShuffle,
                )
            },
            emptyState = {
                val error = state.error
                if (error != null) {
                    TvErrorScreen(message = error.text(), onRetry = viewModel::retry)
                } else {
                    TvCatalogEmptyState(
                        message = if (state.facetSelection.hasActiveFilters) {
                            stringResource(CommonR.string.library_noTitlesMatchFilters)
                        } else {
                            stringResource(CommonR.string.collections_emptyGrid)
                        },
                    )
                }
            },
        )
    }

    when (openPanel) {
        TvCollectionPanel.Sort -> TvBrowseSortPanel(
            options = TvLibrarySortOption.availableForCollection(
                libraryType = libraryType,
                mediaScope = mediaScope,
                shownRatingSources = rememberShownRatingSources(),
                current = state.sort,
            ),
            currentSort = state.sort,
            order = state.order,
            onSelect = { option ->
                viewModel.onSortSelected(option)
                openPanel = null
            },
            onClose = { openPanel = null },
        )
        TvCollectionPanel.Filter -> TvBrowseFilterPanel(
            libraryType = libraryType,
            facetOptions = state.facetOptions,
            initial = state.facetSelection,
            onApply = viewModel::onFacetSelectionApplied,
            onClose = { openPanel = null },
        )
        null -> Unit
    }
}

/** Title, Sort/Filter pills, and item count — the grid's spanning header row. */
@Composable
private fun CollectionHeader(
    title: String,
    placement: CollectionPlacementArgs,
    state: TvLibraryCollectionDetailViewModel.UiState,
    onSort: () -> Unit,
    onFilter: () -> Unit,
    onClearFilters: () -> Unit,
    onShuffle: (() -> Unit)? = null,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        TvCollectionTitleRow(title, placement)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val sortOption = state.sortOption
            TvBrowseControlRow(
                sortLabel = sortOption.label,
                sortDirection = sortOption.directionLabel(state.order),
                filterCount = state.facetSelection.activeFacetCount,
                onSort = onSort,
                onFilter = onFilter,
                onClearFilters = onClearFilters,
                onShuffle = onShuffle,
            )
            Spacer(modifier = Modifier.weight(1f))
            itemCountLabel(state)?.let { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
                )
            }
        }
    }
}

/**
 * "24 items" beside the controls, counted from the cards this client actually
 * shows. The server's collection total includes reading items TV hides
 * (`visibleOnTv`), so reporting it would claim a count the grid can never
 * reach — and would leak the excluded ebook membership. Hidden until paging
 * has exhausted, which is the first moment a TV-visible count is knowable.
 */
@Composable
private fun itemCountLabel(state: TvLibraryCollectionDetailViewModel.UiState): String? {
    if (state.isLoading || state.isLoadingMore || state.hasMore) return null
    val total = state.items.size
    if (total == 0) return null
    return pluralStringResource(CommonR.plurals.collections_itemCount, total, total, LocaleFormat.integer(total))
}
