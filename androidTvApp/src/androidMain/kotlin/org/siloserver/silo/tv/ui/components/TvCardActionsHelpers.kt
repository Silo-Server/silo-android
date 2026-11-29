package org.siloserver.silo.tv.ui.components

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.withWatched
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.withMembership
import org.siloserver.silo.model.catalog.NotInterested
import org.siloserver.silo.repository.port.MembershipPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.text

/**
 * TV-side counterpart to
 * [org.siloserver.silo.android.ui.components.rememberBrowseItemCardActions].
 * Builds a [TvMediaCardActions] backed by [MediaActionsCoordinator] for grids
 * (catalog, library detail, search) whose ViewModels don't manage these
 * actions directly. Optimistic state is held in Compose; a failed watched
 * write rolls back and says so in a toast.
 */
@Composable
fun rememberTvBrowseItemCardActions(
    item: BrowseItem,
): Triple<TvMediaCardActions, MediaItemUserState, Double?> {
    val coordinator: MediaActionsCoordinator = koinInject()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext

    // Key on userState too (phone parity): when refreshed data re-emits with a
    // changed userState, the card must reflect new watched/favorite/watchlist
    // badges instead of keeping the stale snapshot.
    var state by remember(item.contentId, item.userState, item.positionSeconds) {
        mutableStateOf(item)
    }

    val actions = remember(item.contentId, item.userState, item.positionSeconds, coordinator, context, scope) {
        // The state before the latest watched change, put back if its write fails.
        var previous = state
        coordinator.tvCardActions(
            contentId = item.contentId,
            offersNotInterested = NotInterested.canMark(item.type),
            context = context,
            scope = scope,
            onWatchedChanged = { watched ->
                previous = state
                state = state.withWatched(watched)
            },
            onWatchedWriteFailed = { state = previous },
        )
    }

    val membershipActions by coordinator.memberships.actions.collectAsState()
    val displayed = coordinator.withMembershipChanges(item.contentId, state.userState, membershipActions)
    return Triple(actions, displayed, state.positionSeconds)
}

/** [userState] with the favorite, watchlist and Not interested changes still current for [contentId]. */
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
 * [onWatchedWriteFailed] puts it back when the write fails, which a toast
 * on [context] then reports.
 */
fun MediaActionsCoordinator.tvCardActions(
    contentId: String,
    context: Context,
    scope: CoroutineScope,
    onWatchedChanged: (watched: Boolean) -> Unit,
    onWatchedWriteFailed: () -> Unit,
    /** The latest watched write succeeded. */
    onWatchedWriteSucceeded: () -> Unit = {},
    /** A movie or series, which can be marked Not interested. */
    offersNotInterested: Boolean = false,
): TvMediaCardActions = TvMediaCardActions(
    onSetWatched = { watched ->
        val writeIntent = beginWatched(contentId, watched)
        onWatchedChanged(watched)
        scope.launch {
            val result = performPersonalWrite(writeIntent)
            if (!isCurrent(writeIntent)) return@launch
            if (result is ApiResult.Success) {
                onWatchedWriteSucceeded()
            } else {
                onWatchedWriteFailed()
                showWatchedWriteFailed(context, watched, result)
            }
        }
    },
    onToggleFavorite = { favorite ->
        val intent = memberships.begin(contentId, MembershipPort.Kind.FAVORITE, favorite)
        scope.launch { memberships.perform(intent) }
    },
    onToggleWatchlist = { inWatchlist ->
        val intent = memberships.begin(contentId, MembershipPort.Kind.WATCHLIST, inWatchlist)
        scope.launch { memberships.perform(intent) }
    },
    onToggleNotInterested = if (offersNotInterested) {
        { notInterested ->
            val intent = memberships.begin(contentId, MembershipPort.Kind.NOT_INTERESTED, notInterested)
            scope.launch { memberships.perform(intent) }
        }
    } else {
        null
    },
)

// The menu has already closed, so without this the rollback is the only sign
// that the write failed.
private fun showWatchedWriteFailed(context: Context, watched: Boolean, result: ApiResult<*>) {
    val detail = result.errorText(CommonR.string.shell_card_markFailedRetry).text(context)
    Toast.makeText(
        context,
        context.getString(
            if (watched) CommonR.string.shell_card_markWatchedFailed else CommonR.string.shell_card_markUnwatchedFailed,
            detail,
        ),
        Toast.LENGTH_LONG,
    ).show()
}
