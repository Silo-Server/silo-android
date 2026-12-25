package org.siloserver.silo.tv.ui.components

import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.model.catalog.isBookItemType
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.withWatched
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.repository.withMembership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * TV-side counterpart to
 * [org.siloserver.silo.android.ui.components.rememberBrowseItemCardActions].
 * Builds a [TvMediaCardActions] backed by [MediaActionsCoordinator] for grids
 * (catalog, library detail, search) whose ViewModels don't manage these
 * actions directly. Optimistic state is held in Compose; a failed watched
 * write rolls back, and [org.siloserver.silo.common.ui.FailedChangeToasts] says so.
 */
@Composable
fun rememberTvBrowseItemCardActions(
    item: BrowseItem,
    /** The library whose page shows the card, if one does. */
    libraryId: Int? = null,
): Triple<TvMediaCardActions, MediaItemUserState, Double?> {
    val coordinator: MediaActionsCoordinator = koinInject()
    val scope = rememberCoroutineScope()

    // Key on userState too (phone parity): when refreshed data re-emits with a
    // changed userState, the card must reflect new watched/favorite/watchlist
    // badges instead of keeping the stale snapshot.
    var state by remember(item.contentId, item.userState, item.positionSeconds) {
        mutableStateOf(item)
    }

    val actions = remember(item.contentId, item.userState, item.positionSeconds, coordinator, scope, libraryId) {
        // The state before the latest watched change, put back if its write fails.
        var previous = state
        coordinator.tvCardActions(
            contentId = item.contentId,
            stateId = item.stateId,
            bookLibraryId = libraryId.takeIf { isBookItemType(item.type) },
            scope = scope,
            onWatchedChanged = { watched ->
                previous = state
                state = state.withWatched(watched)
            },
            onWatchedWriteFailed = { state = previous },
        )
    }

    val membershipActions by coordinator.memberships.actions.collectAsState()
    val displayed = coordinator.withMembershipChanges(item.stateId, state.userState, membershipActions)
    return Triple(actions, displayed, state.positionSeconds)
}

/** [userState] with the favorite and watchlist changes still current for [contentId]. */
fun MediaActionsCoordinator.withMembershipChanges(
    contentId: String,
    userState: MediaItemUserState?,
    membershipActions: Map<MembershipActions.Key, MembershipActions.Action>,
): MediaItemUserState {
    var displayed = userState ?: MediaItemUserState()
    membershipActions.values.filter { it.intent.key.itemId == contentId && it.baseline != null && memberships.current(it.intent) }.forEach {
        displayed = displayed.withMembership(it.intent.key.kind, it.baseline!!.present)
    }
    return displayed
}

/**
 * Card actions for a row whose screen keeps the items' watched state itself,
 * such as a box set's movies: [onWatchedChanged] moves it at once and
 * [onWatchedWriteFailed] puts it back when the write fails.
 */
fun MediaActionsCoordinator.tvCardActions(
    contentId: String,
    scope: CoroutineScope,
    onWatchedChanged: (watched: Boolean) -> Unit,
    onWatchedWriteFailed: () -> Unit,
    /** The latest watched write succeeded. */
    onWatchedWriteSucceeded: () -> Unit = {},
    /** What a favorite and the watchlist keep; an edition's card names its book. */
    stateId: String = contentId,
    /** The library a book is marked in; see [org.siloserver.silo.repository.port.PersonalWrite.Watched]. */
    bookLibraryId: Int? = null,
): TvMediaCardActions = TvMediaCardActions(
    onSetWatched = { watched ->
        val writeIntent = beginWatched(contentId, watched, bookLibraryId)
        onWatchedChanged(watched)
        scope.launch {
            val result = performPersonalWrite(writeIntent)
            if (!isCurrent(writeIntent)) return@launch
            if (result is ApiResult.Success) {
                onWatchedWriteSucceeded()
            } else {
                onWatchedWriteFailed()
            }
        }
    },
    onToggleFavorite = { favorite ->
        val intent = memberships.begin(stateId, MembershipPort.Kind.FAVORITE, favorite)
        scope.launch { memberships.perform(intent) }
    },
    onToggleWatchlist = { inWatchlist ->
        val intent = memberships.begin(stateId, MembershipPort.Kind.WATCHLIST, inWatchlist)
        scope.launch { memberships.perform(intent) }
    },
)
