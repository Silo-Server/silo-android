package org.siloserver.silo.android.ui.screens.collections

import org.siloserver.silo.common.i18n.text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.outlined.CollectionsBookmark
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.LoadingIndicator
import org.siloserver.silo.android.ui.components.LocalCollectionCardPicker
import org.siloserver.silo.android.ui.components.MediaGridDefaults
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.metadata.MetadataTarget
import org.siloserver.silo.android.ui.navigation.rememberDetailGridState
import org.siloserver.silo.android.ui.screens.browse.LoadMoreRetryBar
import org.siloserver.silo.android.ui.screens.browse.LoadMoreRetryBarInset
import org.siloserver.silo.android.ui.screens.personal.MediaGridItem
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.repository.PinnableCollection
import org.siloserver.silo.viewmodel.CollectionPlacementArgs
import org.siloserver.silo.common.R as CommonR

@Composable
fun CollectionDetailScreen(
    collectionId: String,
    onBackClick: () -> Unit,
    onItemClick: (String) -> Unit,
    // Plays the first pick of a shuffle started from the top bar.
    onShuffleStarted: (org.siloserver.silo.model.shuffle.Shuffle) -> Unit = {},
    viewModel: CollectionDetailViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val gridState = rememberDetailGridState()
    val shuffleLauncher = org.siloserver.silo.android.ui.screens.shuffle.rememberShuffleLauncher(onShuffleStarted)
    val shuffleKind = viewModel.shuffleScopeKind

    LaunchedEffect(viewModel, collectionId) {
        viewModel.initialize(collectionId)
    }

    LaunchedEffect(state.deleted) {
        if (state.deleted) onBackClick()
    }

    ManageCollectionDialog(state, viewModel)

    var pickerItem by remember(viewModel, collectionId) { mutableStateOf<MetadataTarget?>(null) }
    pickerItem?.let { item ->
        AddToCollectionDialog(
            contentId = item.id,
            title = item.title,
            onDismiss = { pickerItem = null },
            onMembershipChanged = viewModel::onMembershipChanged,
        )
    }

    val shouldLoadMore by remember(gridState, viewModel) {
        derivedStateOf {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            state.hasMore && !state.isLoading && !state.isLoadingMore && !state.isRefreshing &&
                state.error == null && state.loadMoreError == null && lastVisible >= state.items.size - 8
        }
    }

    LaunchedEffect(shouldLoadMore, state.items.size) {
        if (shouldLoadMore) viewModel.loadMore()
    }

    val placement = CollectionPlacementArgs(
        collection = PinnableCollection(collectionId, viewModel.isUserCollection),
        libraryId = viewModel.libraryId,
        offersSharing = true,
    )

    Scaffold(
        topBar = {
            SiloTopBar(
                title = state.title ?: stringResource(CommonR.string.collections_collection),
                onBackClick = onBackClick,
                actions = {
                    if (!state.isLoading && state.error == null) {
                        val refreshLabel = stringResource(CommonR.string.states_refresh)
                        IconButton(
                            onClick = viewModel::refresh,
                            enabled = !state.isRefreshing,
                            modifier = Modifier.semantics { contentDescription = refreshLabel },
                        ) {
                            if (state.isRefreshing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(Icons.Filled.Refresh, contentDescription = null)
                            }
                        }
                    }
                    if (shuffleKind != null && state.items.isNotEmpty() && shuffleLauncher.supports(shuffleKind)) {
                        IconButton(
                            onClick = { shuffleLauncher.start(shuffleKind, collectionId) },
                            enabled = !shuffleLauncher.isStarting,
                        ) {
                            Icon(Icons.Filled.Shuffle, contentDescription = stringResource(CommonR.string.shuffle_action))
                        }
                    }
                    if (state.canManage) ManageCollectionMenu(viewModel::openDialog)
                },
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        when {
            state.isLoading -> {
                LoadingIndicator(modifier = Modifier.padding(padding))
            }
            state.error != null -> {
                ErrorView(
                    message = state.error?.text() ?: stringResource(CommonR.string.catalog_error_unknown),
                    onRetry = viewModel::refresh,
                    modifier = Modifier.padding(padding),
                )
            }
            state.items.isEmpty() && !state.isLoading -> {
                Column(Modifier.padding(padding)) {
                    CollectionPlacementControls(placement, state.title, Modifier.padding(16.dp))
                    EmptyStateView(
                        title = stringResource(CommonR.string.collections_emptyItemsTitle),
                        subtitle = stringResource(CommonR.string.collections_emptyItemsBody),
                        icon = Icons.Outlined.CollectionsBookmark,
                    )
                }
            }
            else -> {
                CompositionLocalProvider(LocalCollectionCardPicker provides { pickerItem = it }) {
                    DeferImagePresentationWhileScrolling(gridState) {
                        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(MediaGridDefaults.scaledPosterGridMinWidth),
                                modifier = Modifier.fillMaxSize(),
                                state = gridState,
                                contentPadding = PaddingValues(
                                    start = 16.dp,
                                    top = 16.dp,
                                    end = 16.dp,
                                    bottom = 16.dp + if (state.loadMoreError != null) LoadMoreRetryBarInset else 0.dp,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(MediaGridDefaults.PosterGridHorizontalSpacing),
                                verticalArrangement = Arrangement.spacedBy(MediaGridDefaults.PosterGridVerticalSpacing),
                            ) {
                                item(key = "placement", span = { GridItemSpan(maxLineSpan) }) {
                                    CollectionPlacementControls(placement, state.title)
                                }
                                items(
                                    items = state.items,
                                    key = { it.contentId },
                                ) { item ->
                                    MediaGridItem(
                                        item = item,
                                        onClick = { onItemClick(item.contentId) },
                                    )
                                }

                                if (state.isLoadingMore) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(24.dp),
                                                strokeWidth = 2.dp,
                                            )
                                        }
                                    }
                                }
                            }
                            if (state.loadMoreError != null) {
                                LoadMoreRetryBar(
                                    onRetry = viewModel::loadMore,
                                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
