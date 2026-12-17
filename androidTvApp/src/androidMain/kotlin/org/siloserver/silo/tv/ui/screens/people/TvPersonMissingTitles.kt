package org.siloserver.silo.tv.ui.screens.people

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.model.request.PersonMissingTitle
import org.siloserver.silo.tv.ui.components.TvLoadMoreRetryFooter
import org.siloserver.silo.tv.ui.screens.requests.TvRequestCard
import org.siloserver.silo.viewmodel.PersonMissingTitlesState
import org.siloserver.silo.common.R as CommonR

/**
 * The Not in library filmography: request cards with the person's roles.
 * Pressing a card opens its request page, where the viewer requests it, as
 * on the phone; while requests are off or not known yet, pressing does nothing.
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
    onOpen: (PersonMissingTitle) -> Unit,
    onLoadMore: () -> Unit,
    onRetryMore: () -> Unit,
    header: @Composable () -> Unit,
    /** The screen's grid state, so its Up handlers can scroll the header back into view. */
    gridState: LazyGridState,
    /** A card took focus; the screen moves focus back to the chips if the cards then go away. */
    onCardFocused: () -> Unit = {},
    /**
     * Return restoration, as [org.siloserver.silo.tv.ui.components.TvCatalogGrid]
     * takes it: the requester goes on the card at [restoreItemIndex], which
     * reports the key it is bound to, and every card reports both focus edges
     * by [PersonMissingTitlesState.key].
     */
    restoreItemIndex: Int = -1,
    restoreItemFocusRequester: FocusRequester? = null,
    onRestoreRequesterAttached: (String?) -> Unit = {},
    onItemFocusedAtIndex: (key: String, index: Int, focused: Boolean) -> Unit = { _, _, _ -> },
    loadMoreThreshold: Int = 6,
) {
    var attachedRestoreKey by remember { mutableStateOf<String?>(null) }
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
    // Keyed on pages read too: a page of titles already shown moves the cursor without adding any.
    LaunchedEffect(shouldLoadMore, state.pagesRead) {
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
            itemsIndexed(state.items, key = { _, item -> PersonMissingTitlesState.key(item) }, contentType = { _, _ -> "missing-title" }) { index, item ->
                val key = PersonMissingTitlesState.key(item)
                val isRestoreTarget = restoreItemFocusRequester != null && index == restoreItemIndex
                if (isRestoreTarget) {
                    DisposableEffect(key, onRestoreRequesterAttached) {
                        attachedRestoreKey = key
                        onRestoreRequesterAttached(key)
                        onDispose {
                            // Only if this card still owns the attachment: a successor may have attached first.
                            if (attachedRestoreKey == key) {
                                attachedRestoreKey = null
                                onRestoreRequesterAttached(null)
                            }
                        }
                    }
                }
                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        if (it.hasFocus) onCardFocused()
                        onItemFocusedAtIndex(key, index, it.hasFocus)
                    },
                ) {
                    TvRequestCard(
                        result = item.result,
                        // The request page answers 409 while requests are off,
                        // so OK opens it only once they are known on, and
                        // not while a Request for the title is out or held
                        // (the page would offer it again). The card stays
                        // focusable either way, to read it.
                        onClick = { if (state.requestsOn && !state.isRequesting(item)) onOpen(item) },
                        focusRequester = restoreItemFocusRequester.takeIf { isRestoreTarget },
                        width = maxWidth,
                        detail = item.rolesLine,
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

/**
 * Whether [TvPersonMissingStatus] has anything to show. With cards on screen
 * and no note, the header leaves it out, so its empty slot adds no gap
 * above the posters.
 */
internal fun PersonMissingTitlesState.showsTvStatus(): Boolean =
    isLoading || failed || tmdbLinked != true || items.isEmpty() || requestsCheckFailed || requestsOff

/** What stands in for the cards, under the chips: loading, the error with retry, empty or unlinked, and the notes. */
@Composable
internal fun TvPersonMissingStatus(state: PersonMissingTitlesState, onRetry: () -> Unit, onRetryRequests: () -> Unit) {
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
                // The requests status couldn't be read: the cards stay inert
                // until this retry, above them, gets an answer. It stands in
                // for the requests-off note, which may be stale.
                if (state.requestsCheckFailed) {
                    StatusText(stringResource(CommonR.string.requests_error_loadHub))
                    Button(onClick = onRetryRequests, contentPadding = PaddingValues(horizontal = 32.dp, vertical = 12.dp)) {
                        Text(stringResource(CommonR.string.common_retry), style = MaterialTheme.typography.labelLarge)
                    }
                } else if (state.requestsOff) {
                    StatusText(stringResource(CommonR.string.person_missing_requestsOff))
                }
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
