package org.siloserver.silo.android.ui.screens.browse

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.android.ui.metadata.LocalManagement
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.LoadingIndicator
import org.siloserver.silo.android.ui.components.PullableEmptyPage
import org.siloserver.silo.android.ui.components.PullablePage
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.shuffle.rememberShuffleLauncher
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.shuffle.Shuffle
import org.siloserver.silo.viewmodel.SectionBrowseArgs
import org.siloserver.silo.viewmodel.SectionBrowseViewModel

/**
 * A Home or library row's full page, opened from its "Explore all" card or
 * its title: the row's titles in a paged grid under the row's title.
 */
@Composable
fun SectionBrowseScreen(
    args: SectionBrowseArgs,
    onBackClick: () -> Unit,
    onItemClick: (BrowseItem) -> Unit,
    // Plays the first pick of a shuffle started from the top bar.
    onShuffleStarted: (Shuffle) -> Unit,
    viewModel: SectionBrowseViewModel = koinViewModel(
        key = "section-${args.libraryId ?: "home"}-${args.sectionId}-${args.mediaScope.orEmpty()}",
        parameters = { parametersOf(args) },
    ),
) = CompositionLocalProvider(LocalManagement provides null) {
    val state by viewModel.uiState.collectAsState()
    val shuffleLauncher = rememberShuffleLauncher(onShuffleStarted)
    val collection = state.collection

    Scaffold(
        topBar = {
            SiloTopBar(
                title = args.title,
                onBackClick = onBackClick,
                actions = {
                    if (collection != null && state.items.isNotEmpty() && shuffleLauncher.supports(collection.shuffleKind)) {
                        IconButton(
                            onClick = { shuffleLauncher.start(collection.shuffleKind, collection.id) },
                            enabled = !shuffleLauncher.isStarting,
                        ) {
                            Icon(Icons.Filled.Shuffle, contentDescription = stringResource(CommonR.string.shuffle_action))
                        }
                    }
                },
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val contentModifier = Modifier.padding(padding)
        when {
            state.unavailable -> EmptyStateView(
                title = stringResource(CommonR.string.rowPage_noLongerAvailable),
                subtitle = stringResource(CommonR.string.rowPage_removedOrHidden),
                icon = Icons.Outlined.VisibilityOff,
                modifier = contentModifier,
            )
            state.isLoading && state.items.isEmpty() -> LoadingIndicator(modifier = contentModifier)
            state.error != null -> ErrorView(
                message = state.error?.text() ?: stringResource(CommonR.string.rowPage_loadFailed),
                onRetry = viewModel::retry,
                modifier = contentModifier,
            )
            state.items.isEmpty() -> PullablePage(state.isRefreshing, viewModel::refresh, contentModifier) {
                PullableEmptyPage(Modifier.fillMaxSize()) {
                    EmptyStateView(
                        title = stringResource(CommonR.string.rowPage_empty),
                        subtitle = stringResource(CommonR.string.rowPage_noTitles),
                        icon = Icons.Outlined.VideoLibrary,
                    )
                }
            }
            else -> PullablePage(state.isRefreshing, viewModel::refresh, contentModifier) {
                val gridState = rememberCatalogGridState()
                // The grid keeps its first title in place, so a row of new ones read
                // by a pull would land above it, out of sight. At its top it stays there.
                DisposableEffect(state.items) {
                    if (gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0) {
                        gridState.requestScrollToItem(0)
                    }
                    onDispose {}
                }
                CatalogGrid(
                    items = state.items,
                    libraryId = args.libraryId,
                    isLoadingMore = state.isLoadingMore,
                    // A failed page waits for Retry instead of re-firing as the grid settles.
                    // A page asked for during a refresh is dropped, so the grid asks after it.
                    hasMore = state.hasMore && state.loadMoreError == null && !state.isRefreshing,
                    onItemClick = { contentId ->
                        state.items.firstOrNull { it.contentId == contentId }?.let(onItemClick)
                    },
                    onLoadMore = viewModel::loadMore,
                    bottomContentInset = if (state.loadMoreError != null) LoadMoreRetryBarInset else 0.dp,
                    gridState = gridState,
                    modifier = Modifier.fillMaxSize(),
                )
                if (state.loadMoreError != null) {
                    LoadMoreRetryBar(
                        onRetry = viewModel::loadMore,
                        // loadMore turns a page away while the row is being read again.
                        enabled = !state.isRefreshing,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(16.dp),
                    )
                }
            }
        }
    }
}

/** Room a grid leaves at its end for [LoadMoreRetryBar], so its last row can scroll clear of it. */
internal val LoadMoreRetryBarInset = 72.dp

/** Sits over the end of a grid whose next page failed, with the titles already loaded behind it. */
@Composable
internal fun LoadMoreRetryBar(onRetry: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(CommonR.string.rowPage_loadMoreFailed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                // Wraps in a narrow window, so Retry always has room.
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetry, enabled = enabled) { Text(stringResource(CommonR.string.common_retry)) }
        }
    }
}
