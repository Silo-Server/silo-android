package org.siloserver.silo.android.ui.screens.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.android.ui.metadata.LocalManagement
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.LoadingIndicator
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.BrowseItem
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
    viewModel: SectionBrowseViewModel = koinViewModel(
        key = "section-${args.libraryId ?: "home"}-${args.sectionId}-${args.mediaScope.orEmpty()}",
        parameters = { parametersOf(args) },
    ),
) = CompositionLocalProvider(LocalManagement provides null) {
    val state by viewModel.uiState.collectAsState()

    Scaffold(
        topBar = { SiloTopBar(title = args.title, onBackClick = onBackClick) },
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
            state.items.isEmpty() -> EmptyStateView(
                title = stringResource(CommonR.string.rowPage_empty),
                subtitle = stringResource(CommonR.string.rowPage_noTitles),
                icon = Icons.Outlined.VideoLibrary,
                modifier = contentModifier,
            )
            else -> Box(modifier = contentModifier.fillMaxSize()) {
                CatalogGrid(
                    items = state.items,
                    isLoadingMore = state.isLoadingMore,
                    // A failed page waits for Retry instead of re-firing as the grid settles.
                    hasMore = state.hasMore && state.loadMoreError == null,
                    onItemClick = { contentId ->
                        state.items.firstOrNull { it.contentId == contentId }?.let(onItemClick)
                    },
                    onLoadMore = viewModel::loadMore,
                    bottomContentInset = LocalBottomChromeInset.current,
                    modifier = Modifier.fillMaxSize(),
                )
                if (state.loadMoreError != null) {
                    LoadMoreRetryBar(
                        onRetry = viewModel::loadMore,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + LocalBottomChromeInset.current),
                    )
                }
            }
        }
    }
}

@Composable
private fun LoadMoreRetryBar(onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(CommonR.string.rowPage_loadMoreFailed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            TextButton(onClick = onRetry) { Text(stringResource(CommonR.string.common_retry)) }
        }
    }
}
