package org.siloserver.silo.tv.ui.screens.people

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import org.siloserver.silo.tv.ui.components.TvLoadMoreRetryFooter
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.request.PersonMissingTitle
import androidx.compose.material3.CircularProgressIndicator
import org.siloserver.silo.tv.ui.screens.requests.TvRequestCard
import org.siloserver.silo.viewmodel.PersonMissingTitlesState
import org.siloserver.silo.common.R as CommonR

/**
 * The Not in library filmography: request cards with the person's roles.
 * Pressing a requestable card requests it, as its focused "Request" label
 * says, once requests are known to be on; the others show their request state
 * and do nothing on press.
 * Like [org.siloserver.silo.tv.ui.components.TvCatalogGrid], the next page
 * loads when focus comes within [loadMoreThreshold] cards of the end, and a
 * failed page leaves the cards and offers a focusable retry at the tail.
 */
@Composable
internal fun TvPersonMissingGrid(
    state: PersonMissingTitlesState,
    columns: Int,
    contentPadding: PaddingValues,
    horizontalSpacing: Dp,
    verticalSpacing: Dp,
    onRequest: (PersonMissingTitle) -> Unit,
    onLoadMore: () -> Unit,
    onRetryMore: () -> Unit,
    header: @Composable () -> Unit,
    loadMoreThreshold: Int = 6,
) {
    val requestLabel = stringResource(CommonR.string.requests_action_request)
    val requestingLabel = stringResource(CommonR.string.requests_action_requesting)
    val gridState = rememberLazyGridState()
    val showsCards = !state.isLoading && !state.failed && state.tmdbLinked == true
    val canLoadMore = showsCards && state.hasMore && !state.isLoadingMore && !state.pagingFailed
    val shouldLoadMore by remember(state.items.size, canLoadMore) {
        derivedStateOf {
            if (!canLoadMore || state.items.isEmpty()) return@derivedStateOf false
            // The header is one slot ahead of the cards.
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
            lastVisible - 1 >= state.items.size - loadMoreThreshold
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) onLoadMore()
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }, contentType = "header") { header() }
        if (showsCards) {
            items(state.items, key = { PersonMissingTitlesState.key(it) }, contentType = { "missing-title" }) { item ->
                val requesting = PersonMissingTitlesState.key(item) in state.requesting
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    TvRequestCard(
                        result = item.result,
                        onClick = { onRequest(item) },
                        width = maxWidth,
                        detail = item.rolesLine,
                        focusedAction = when {
                            requesting -> requestingLabel
                            state.requestsOn && item.result.request.requestable -> requestLabel
                            else -> null
                        },
                    )
                }
            }
            if (state.pagingFailed) {
                item(span = { GridItemSpan(maxLineSpan) }, contentType = "paging-retry") {
                    TvLoadMoreRetryFooter(onRetry = onRetryMore)
                }
            }
            if (state.isLoadingMore) {
                item(span = { GridItemSpan(maxLineSpan) }, contentType = "paging-loading") {
                    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }
}

/** What stands in for the cards, under the chips: loading, the error with retry, empty or unlinked, and the notes. */
@Composable
internal fun TvPersonMissingStatus(state: PersonMissingTitlesState, onRetry: () -> Unit) {
    val linked = state.tmdbLinked
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            state.isLoading || (linked == null && !state.failed) -> CircularProgressIndicator(modifier = Modifier.size(36.dp))
            state.failed -> {
                StatusText(stringResource(CommonR.string.person_missing_error))
                Button(onClick = onRetry, contentPadding = PaddingValues(horizontal = 32.dp, vertical = 12.dp)) {
                    Text(stringResource(CommonR.string.common_retry), style = MaterialTheme.typography.labelLarge)
                }
            }
            linked == false -> StatusText(stringResource(CommonR.string.person_missing_unlinked))
            state.items.isEmpty() -> StatusText(stringResource(CommonR.string.person_missing_empty))
            else -> {
                if (state.requestsOff) StatusText(stringResource(CommonR.string.person_missing_requestsOff))
                state.actionMessage?.let { StatusText(it.text.text()) }
            }
        }
    }
}

@Composable
private fun StatusText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
        color = Color.White.copy(alpha = 0.62f),
    )
}
