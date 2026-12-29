package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity

/** Feeds the pinned header how far [listState] has scrolled (see [DetailScrollState]). */
@Composable
internal fun FeedDetailHeader(listState: LazyListState) {
    val detailScroll = LocalDetailScrollState.current ?: return
    val density = LocalDensity.current
    LaunchedEffect(listState, detailScroll, density) {
        snapshotFlow {
            if (listState.firstVisibleItemIndex > 0) {
                HeaderSettledDp
            } else {
                with(density) { listState.firstVisibleItemScrollOffset.toDp().value }
            }
        }.collect { detailScroll.update(it) }
    }
}
