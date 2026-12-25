package org.siloserver.silo.android.ui.screens.personal

import org.siloserver.silo.model.catalog.cardYears
import org.siloserver.silo.model.book.openTarget
import org.siloserver.silo.model.book.bookCard
import org.siloserver.silo.common.ui.components.WatchProgressBar
import org.siloserver.silo.common.ui.components.BookCoverImage
import org.siloserver.silo.android.ui.components.BookCardLine
import org.siloserver.silo.android.ui.components.artworkType
import org.siloserver.silo.android.ui.components.cardArtworkAspectRatio
import org.siloserver.silo.android.ui.components.cardCaption
import org.siloserver.silo.viewmodel.DetailSeeds
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers

import androidx.annotation.StringRes
import org.siloserver.silo.android.ui.components.CardMenuState
import org.siloserver.silo.android.ui.components.cardMenuClickable
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.DownloadedMark
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.PosterGridSkeleton
import org.siloserver.silo.android.ui.screens.browse.CatalogGrid
import org.siloserver.silo.android.ui.screens.browse.rememberCatalogGridState
import org.siloserver.silo.android.ui.components.rememberShimmerProgress
import org.siloserver.silo.android.ui.components.MediaCardContextMenu
import org.siloserver.silo.android.ui.components.rememberBrowseItemCardActions
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.common.overlays.CardOverlays
import org.siloserver.silo.common.overlays.LocalCardOverlayUiState
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.overlays.OverlayDataExtractor
import org.siloserver.silo.viewmodel.FavoritesViewModel
import org.siloserver.silo.viewmodel.HistoryViewModel
import org.siloserver.silo.viewmodel.PersonalListQuery
import org.siloserver.silo.viewmodel.PersonalListViewModel
import org.siloserver.silo.viewmodel.PersonalListUiState
import org.siloserver.silo.viewmodel.WatchlistViewModel
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.navigation.LocalHeroSourceHandoff
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text

private enum class PersonalMediaType(
    @StringRes val label: Int,
    @StringRes val emptyTitle: Int,
    @StringRes val emptySubtitle: Int,
) {
    Movies(CommonR.string.personal_filter_movies, CommonR.string.personal_movies_empty, CommonR.string.personal_movies_emptyBody),
    TvShows(CommonR.string.personal_filter_tvShows, CommonR.string.personal_tvShows_empty, CommonR.string.personal_tvShows_emptyBody),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PersonalMediaTypeSelector(
    selected: PersonalMediaType,
    onSelected: (PersonalMediaType) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        PersonalMediaType.entries.forEachIndexed { index, type ->
            SegmentedButton(
                selected = selected == type,
                onClick = { onSelected(type) },
                shape = SegmentedButtonDefaults.itemShape(index, PersonalMediaType.entries.size),
                label = { androidx.compose.material3.Text(stringResource(type.label)) },
            )
        }
    }
}

@Composable
fun FavoritesGridContent(
    onItemClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    header: (@Composable (PersonalListUiState) -> Unit)? = null,
    /** Sort/filter to fetch with; null keeps whatever the ViewModel has. */
    query: PersonalListQuery? = null,
    viewModel: FavoritesViewModel = koinViewModel(),
    showMediaSelector: Boolean = true,
    gridState: LazyGridState = rememberCatalogGridState(),
) {
    SavedMediaGridContent(
        viewModel = viewModel,
        query = query,
        showMediaSelector = showMediaSelector,
        gridState = gridState,
        onItemClick = onItemClick,
        modifier = modifier,
        contentPadding = contentPadding,
        header = header,
        emptyTitle = stringResource(CommonR.string.personal_favorites_empty),
        emptySubtitle = stringResource(CommonR.string.personal_favorites_emptyTapHint),
        emptyIcon = Icons.Outlined.FavoriteBorder,
    )
}

@Composable
fun WatchlistGridContent(
    onItemClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    header: (@Composable (PersonalListUiState) -> Unit)? = null,
    /** Sort/filter to fetch with; null keeps whatever the ViewModel has. */
    query: PersonalListQuery? = null,
    viewModel: WatchlistViewModel = koinViewModel(),
    showMediaSelector: Boolean = true,
    gridState: LazyGridState = rememberCatalogGridState(),
) {
    SavedMediaGridContent(
        viewModel = viewModel,
        query = query,
        showMediaSelector = showMediaSelector,
        gridState = gridState,
        onItemClick = onItemClick,
        modifier = modifier,
        contentPadding = contentPadding,
        header = header,
        emptyTitle = stringResource(CommonR.string.personal_watchlist_empty),
        emptySubtitle = stringResource(CommonR.string.personal_watchlist_emptyTapHint),
        emptyIcon = Icons.Outlined.BookmarkBorder,
    )
}

@Composable
private fun SavedMediaGridContent(
    viewModel: PersonalListViewModel,
    query: PersonalListQuery?,
    showMediaSelector: Boolean,
    gridState: LazyGridState,
    onItemClick: (String) -> Unit,
    modifier: Modifier,
    contentPadding: PaddingValues,
    header: (@Composable (PersonalListUiState) -> Unit)?,
    emptyTitle: String,
    emptySubtitle: String,
    emptyIcon: ImageVector,
) {
    val state by viewModel.uiState.collectAsState()
    var mediaType by remember { mutableStateOf(PersonalMediaType.Movies) }
    if (query != null) {
        LaunchedEffect(viewModel, query) {
            // Refresh reads the list again and clears errors. Only refresh a
            // successful, idle list at the top, so Back keeps a scrolled list
            // as it was and keeps Retry after a failed read.
            val atTop = gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0
            val idle = !state.isLoading && !state.isLoadingMore && !state.isRefreshing
            if (!showMediaSelector && atTop && idle && state.error == null && state.query == query) {
                viewModel.refresh()
            } else {
                // An unchanged query preserves the list. A new sort or filter resets it.
                viewModel.applyQuery(query)
            }
        }
    }

    // Standalone saved lists have their own selector. In For You the toolbar
    // sets the catalog type on every page, including subsequent grid pages.
    PersonalMediaGridContent(
        state = state,
        modifier = modifier,
        contentPadding = contentPadding,
        gridState = gridState,
        header = if (showMediaSelector) {
            { listState ->
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PersonalMediaTypeSelector(mediaType, onSelected = { mediaType = it })
                    header?.invoke(listState)
                }
            }
        } else header,
        mediaType = mediaType.takeIf { showMediaSelector },
        emptyTitle = emptyTitle,
        emptySubtitle = emptySubtitle,
        emptyIcon = emptyIcon,
        onRetry = viewModel::retry,
        onRefresh = viewModel::refresh,
        onLoadMore = viewModel::loadMore,
        onItemClick = onItemClick,
    )
}

@Composable
fun HistoryGridContent(
    onItemClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    header: (@Composable (PersonalListUiState) -> Unit)? = null,
    viewModel: HistoryViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()

    PersonalMediaGridContent(
        state = state,
        modifier = modifier,
        contentPadding = contentPadding,
        header = header,
        emptyTitle = stringResource(CommonR.string.personal_history_empty),
        emptySubtitle = stringResource(CommonR.string.personal_history_emptyBody),
        emptyIcon = Icons.Outlined.History,
        onRetry = viewModel::retry,
        onRefresh = viewModel::refresh,
        onLoadMore = viewModel::loadMore,
        onItemClick = onItemClick,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PersonalMediaGridContent(
    state: PersonalListUiState,
    emptyTitle: String,
    emptySubtitle: String,
    emptyIcon: ImageVector,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onItemClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    // The header scrolls with the grid and also renders above the loading /
    // empty / error views so the controls stay reachable when the list has
    // nothing to show. Receives the state so it can show the item count.
    header: (@Composable (PersonalListUiState) -> Unit)? = null,
    mediaType: PersonalMediaType? = null,
    gridState: LazyGridState = rememberCatalogGridState(),
) {
    val layoutDirection = LocalLayoutDirection.current
    val visibleItems = remember(state.items, mediaType) {
        when (mediaType) {
            PersonalMediaType.Movies -> state.items.filter { it.type.equals("movie", ignoreCase = true) }
            PersonalMediaType.TvShows -> state.items.filter {
                it.type.equals("series", ignoreCase = true) || it.type.equals("show", ignoreCase = true)
            }
            null -> state.items
        }
    }
    LaunchedEffect(visibleItems.isEmpty(), state.hasMore, state.isLoadingMore, state.isLoading) {
        if (visibleItems.isEmpty() && state.hasMore && !state.isLoadingMore && !state.isLoading) {
            onLoadMore()
        }
    }
    when {
        state.isLoading -> {
            // Poster-grid skeleton (not a spinner) so the list keeps its shape
            // while it loads; the header's controls stay reachable above it.
            Column(modifier = modifier.padding(contentPadding)) {
                header?.let { Box(modifier = Modifier.padding(16.dp)) { it(state) } }
                PosterGridSkeleton(
                    progress = rememberShimmerProgress(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        state.error != null -> {
            Column(modifier = modifier.padding(contentPadding)) {
                header?.let { Box(modifier = Modifier.padding(16.dp)) { it(state) } }
                ErrorView(
                    message = state.error?.text() ?: stringResource(CommonR.string.catalog_error_unknown),
                    onRetry = onRetry,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        visibleItems.isEmpty() -> {
            Column(modifier = modifier.padding(contentPadding)) {
                header?.let { Box(modifier = Modifier.padding(16.dp)) { it(state) } }
                // A narrowed query with no hits is not an empty list — say so,
                // and keep the header's controls reachable to widen it (TV parity).
                val filtered = !state.query.isDefault
                val selectedTypeEmpty = mediaType != null && state.items.isNotEmpty()
                EmptyStateView(
                    title = when {
                        filtered -> stringResource(CommonR.string.personal_noMatches)
                        selectedTypeEmpty -> mediaType?.let { stringResource(it.emptyTitle) } ?: emptyTitle
                        else -> emptyTitle
                    },
                    subtitle = when {
                        filtered -> stringResource(CommonR.string.personal_noMatchesBody)
                        selectedTypeEmpty -> mediaType?.let { stringResource(it.emptySubtitle) } ?: emptySubtitle
                        else -> emptySubtitle
                    },
                    icon = emptyIcon,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        else -> {
            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = onRefresh,
                modifier = modifier.fillMaxSize(),
            ) {
                // The library's own grid: adaptive columns, MediaCard, and
                // load-more. contentPadding becomes insets inside the grid so
                // items scroll edge to edge under any chrome the caller
                // reserved space for.
                CatalogGrid(
                    gridState = gridState,
                    items = visibleItems,
                    isLoadingMore = state.isLoadingMore,
                    hasMore = state.hasMore && !state.isLoading,
                    onItemClick = onItemClick,
                    onLoadMore = onLoadMore,
                    topContentInset = contentPadding.calculateTopPadding(),
                    bottomContentInset = contentPadding.calculateBottomPadding(),
                    header = header?.let { content -> { content(state) } },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            start = contentPadding.calculateStartPadding(layoutDirection),
                            end = contentPadding.calculateEndPadding(layoutDirection),
                        ),
                )
            }
        }
    }
}

@Composable
fun MediaGridItem(
    item: BrowseItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onFavoriteToggle: (() -> Unit)? = null,
    isFavorite: Boolean = false,
    onWatchlistToggle: (() -> Unit)? = null,
    isInWatchlist: Boolean = false,
) {
    val (actions, userState, positionSeconds) = rememberBrowseItemCardActions(item)
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    val hideArtwork = EpisodeSpoilers.hidesBrowseArtwork(item, spoilerPrefs, userState.played, positionSeconds = positionSeconds)
    val hideDetailArtwork = EpisodeSpoilers.hidesBrowseArtwork(item, spoilerPrefs, userState.played, selectBackdrop = true, positionSeconds = positionSeconds)
    val overlayState = LocalCardOverlayUiState.current
    val menu = remember { CardMenuState() }
    val heroHandoff = LocalHeroSourceHandoff.current
    val caption = item.cardCaption()
    val book = item.bookCard?.let { if (userState.played) it.copy(progressRatio = null) else it }

    androidx.compose.foundation.layout.Column(
        modifier = modifier.cardMenuClickable(
            menu = menu,
            onClick = {
                heroHandoff?.pendingArtworkUrl = (item.backdropUrl ?: item.posterUrl).takeUnless { hideDetailArtwork }
                heroHandoff?.pendingArtworkThumbhash = if (hideDetailArtwork) null else item.backdropThumbhash ?: item.posterThumbhash
                DetailSeeds.offer(item)
                onClick()
            },
        ),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(cardArtworkAspectRatio(item.artworkType))
                .clip(RoundedCornerShape(8.dp)),
        ) {
            if (book != null) {
                BookCoverImage(
                    url = item.posterUrl,
                    thumbhash = item.posterThumbhash,
                    contentDescription = caption.title,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                SpoilerImage(
                    hidden = hideArtwork,
                    url = item.posterUrl,
                    thumbhash = item.posterThumbhash,
                    contentDescription = caption.title,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            CardOverlays(
                data = if (overlayState.enabled) OverlayDataExtractor.fromBrowseItem(item) else null,
                prefs = overlayState.prefs,
                watchStatus = CardWatchStatus.of(userState),
            )
            val bookProgress = book?.progressRatio?.toFloat()?.takeIf { it > 0f }
            if (bookProgress != null) WatchProgressBar(bookProgress)
            DownloadedMark(item.openTarget?.contentId, clearsProgressBar = bookProgress != null)

            // In the artwork box: an open menu adds an empty child, which the spaced Column would add a gap for.
            MediaCardContextMenu(
                menu = menu,
                actions = actions,
                isPlayed = userState.played,
                isFavorite = userState.isFavorite,
                isNotInterested = userState.notInterested,
                isInWatchlist = userState.inWatchlist,
            )
        }

        androidx.compose.material3.Text(
            text = caption.title,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        val line = caption.episode ?: caption.years
        if (book != null) {
            BookCardLine(book, year = item.cardYears()?.text())
        } else if (line != null) {
            androidx.compose.material3.Text(
                text = line,
                fontSize = 12.sp,
                fontWeight = FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
