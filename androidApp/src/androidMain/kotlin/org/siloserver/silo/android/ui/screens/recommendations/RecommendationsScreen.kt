package org.siloserver.silo.android.ui.screens.recommendations

import org.siloserver.silo.android.ui.navigation.OnTabReselected
import org.siloserver.silo.android.ui.navigation.ReportBottomNavPageTop
import org.siloserver.silo.android.ui.components.ReportTabHeaderScrim
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.siloserver.silo.android.ui.screens.personal.FavoritesGridContent
import org.siloserver.silo.android.ui.screens.personal.WatchlistGridContent
import org.siloserver.silo.android.ui.screens.personal.PersonalListControlsRow
import org.siloserver.silo.android.ui.screens.personal.PersonalListSource
import org.siloserver.silo.android.ui.screens.personal.rememberPersonalListControls
import org.siloserver.silo.viewmodel.PersonalListUiState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.screens.home.HomeSectionRow
import org.siloserver.silo.viewmodel.RecommendationsViewModel
import org.siloserver.silo.android.ui.components.MediaRowsSkeleton
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.common.diagnostics.DiagnosticsListLogger
import org.siloserver.silo.common.diagnostics.DiagnosticsListSnapshot
import org.siloserver.silo.common.diagnostics.DiagnosticsListSurface
import org.siloserver.silo.android.ui.screens.personal.currentQuery
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text

/** The toolbar selects a page and one media type shared across all three pages. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecommendationsScreen(
    onItemClick: (String) -> Unit,
    menu: ForYouMenuState,
    contentTopPadding: Dp,
    viewModel: RecommendationsViewModel,
) {
    val state by viewModel.uiState.collectAsState()
    OnTabReselected(menu.scrollToTop)
    val sections = remember(state.sections, menu.media) {
        if (menu.media == ForYouMedia.All) state.sections else state.sections.mapNotNull { section ->
            val items = section.items.filter { menu.media.includes(it.type) }
            if (items.isEmpty()) null else section.copy(items = items)
        }
    }
    val diagnosticsListSnapshot = remember(sections) {
        DiagnosticsListSnapshot.fromKeys(
            keys = sections.map { it.id },
            rowKeys = sections.map { section -> section.items.map { it.contentId } },
        )
    }
    LaunchedEffect(diagnosticsListSnapshot, state.isLoading) {
        if (!state.isLoading && sections.isNotEmpty()) {
            DiagnosticsListLogger.snapshot(
                DiagnosticsListSurface.PHONE_FOR_YOU,
                diagnosticsListSnapshot,
            )
        }
    }

    // Self-heal the "For You" fallback. The shared VM loads only in init{} and
    // survives tab switches (saveState/restoreState), so an empty server
    // response would otherwise leave the tab dead until a profile switch or
    // restart. Re-load on ON_RESUME whenever the feed is still empty — returning
    // to the tab after watching something re-fetches without any user action.
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentState by rememberUpdatedState(state)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                currentState.sections.isEmpty() &&
                !currentState.isLoading &&
                !currentState.isRefreshing
            ) {
                viewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    when {
        menu.page != ForYouPage.Recommendations -> SavedListGrid(
            menu = menu,
            onItemClick = onItemClick,
            contentTopPadding = contentTopPadding,
            onRetry = viewModel::refresh,
        )

        state.isLoading && state.sections.isEmpty() -> {
            Box(Modifier.fillMaxSize().padding(top = contentTopPadding)) {
                MediaRowsSkeleton(rowCount = 3)
            }
        }

        state.error != null && state.sections.isEmpty() -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = contentTopPadding + 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = state.error?.text() ?: stringResource(CommonR.string.home_forYou_loadFailed),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(CommonR.string.home_forYou_loadFailedBody),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(onClick = { viewModel.loadRecommendations() }) {
                    Text(stringResource(CommonR.string.common_retry))
                }
            }
        }

        sections.isEmpty() -> {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(menu.media.icon, contentDescription = null)
                Text(stringResource(CommonR.string.forYou_empty), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = viewModel::refresh, enabled = !state.isRefreshing) {
                    Text(stringResource(CommonR.string.home_forYou_checkAgain))
                }
            }
        }

        else -> PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            ReportTabHeaderScrim(menu.feed)
            ReportBottomNavPageTop(menu.feed)
            DeferImagePresentationWhileScrolling(menu.feed) {
                LazyColumn(
                    state = menu.feed,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = contentTopPadding,
                        bottom = 24.dp + LocalBottomChromeInset.current,
                    ),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    items(sections, key = { it.id }) { section ->
                        HomeSectionRow(
                            section = section,
                            onItemClick = onItemClick,
                            onSetWatched = viewModel::setWatched,
                            onToggleFavorite = viewModel::toggleFavorite,
                            onToggleWatchlist = viewModel::toggleWatchlist,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SavedListGrid(
    menu: ForYouMenuState,
    onItemClick: (String) -> Unit,
    contentTopPadding: Dp,
    onRetry: () -> Unit,
) {
    val contentPadding = PaddingValues(
        top = contentTopPadding,
        bottom = 24.dp + LocalBottomChromeInset.current,
    )
    // Sort/filter controls (TV parity), shared with the standalone
    // Watchlist / Favorites screens through the activity-scoped holder.
    val watchlist = menu.page == ForYouPage.Watchlist
    val source = if (watchlist) PersonalListSource.Watchlist else PersonalListSource.Favorites
    val controls = rememberPersonalListControls(source)
    val query = controls.currentQuery().copy(mediaType = menu.media.catalogType)
    val gridHeader: @Composable (PersonalListUiState) -> Unit = { state ->
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (menu.showingFallback) {
                Text(
                    text = stringResource(CommonR.string.home_forYou_savedFallback),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onRetry) {
                    Text(stringResource(CommonR.string.home_forYou_checkAgain))
                }
            }
            PersonalListControlsRow(controls = controls, total = state.total)
        }
    }
    if (watchlist) {
        WatchlistGridContent(
            onItemClick = onItemClick,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
            query = query,
            header = gridHeader,
            showMediaSelector = false,
            gridState = menu.grid,
        )
    } else {
        FavoritesGridContent(
            onItemClick = onItemClick,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
            query = query,
            header = gridHeader,
            showMediaSelector = false,
            gridState = menu.grid,
        )
    }
}
