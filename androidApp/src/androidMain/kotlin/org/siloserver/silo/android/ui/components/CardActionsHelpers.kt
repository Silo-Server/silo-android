package org.siloserver.silo.android.ui.components

import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.android.ui.metadata.MetadataTarget
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.withWatched
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.repository.withMembership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Returns actions, current optimistic user state, and resume position.
 * Watched changes clear progress together; failed writes restore the snapshot.
 *
 * Use this for grid screens (search, catalog, library, person detail) whose
 * ViewModels don't yet manage these actions. The Home screen wires actions
 * through [org.siloserver.silo.viewmodel.HomeViewModel] instead so that
 * dismissing from Continue Watching mutates the resolved sections list.
 */
@Composable
fun rememberBrowseItemCardActions(
    item: BrowseItem,
    /** The library whose page shows the card, if one does. */
    libraryId: Int? = null,
    /**
     * A watched write failed while it was still the latest one for the item,
     * after the card put its own state back. For a screen that also showed
     * the change elsewhere, such as a box set's hero.
     */
    onWatchedWriteFailed: () -> Unit = {},
    /** The latest watched write for the item succeeded. */
    onWatchedWriteSucceeded: () -> Unit = {},
    /**
     * Where the writes run. A screen that follows them in its own state passes
     * one that outlives the card, so a write still reports back after its card
     * scrolls away or the grid reflows.
     */
    scope: CoroutineScope = rememberCoroutineScope(),
): Triple<MediaCardActions, MediaItemUserState, Double?> {
    val coordinator: MediaActionsCoordinator = koinInject()
    val currentOnWatchedWriteFailed by rememberUpdatedState(onWatchedWriteFailed)
    val currentOnWatchedWriteSucceeded by rememberUpdatedState(onWatchedWriteSucceeded)

    // Re-key on userState too: when the list re-emits with an overlaid userState
    // (local watched/favorite applied), the card must pick it up — keying on
    // contentId alone kept the stale state and hid the overlay. The card's own
    // optimistic toggles mutate `state` (not item.userState), so they aren't reset.
    var state by remember(item.contentId, item.userState, item.positionSeconds) {
        mutableStateOf(item)
    }

    val actions = remember(item.contentId, item.type, item.title, item.userState, item.positionSeconds, coordinator, scope, libraryId) {
        MediaCardActions(
            metadata = MetadataTarget(item.contentId, item.type, item.title, card = true),
            onSetWatched = { watched ->
                val writeIntent = coordinator.beginWatched(item.contentId, watched, libraryId.takeIf { isBookItemType(item.type) })
                val previous = state
                // The callbacks for this item: by the time the write ends, the
                // card may show another one.
                val onFailed = currentOnWatchedWriteFailed
                val onSucceeded = currentOnWatchedWriteSucceeded
                state = state.withWatched(watched)
                scope.launch {
                    val failed = coordinator.performPersonalWrite(writeIntent).isFailure()
                    if (!coordinator.isCurrent(writeIntent)) return@launch
                    if (failed) {
                        state = previous
                        onFailed()
                    } else {
                        onSucceeded()
                    }
                }
            },
            onToggleFavorite = { favorite ->
                val intent = coordinator.memberships.begin(item.stateId, org.siloserver.silo.repository.port.MembershipPort.Kind.FAVORITE, favorite)
                scope.launch { coordinator.memberships.perform(intent) }
            },
            onToggleWatchlist = { inWatchlist ->
                val intent = coordinator.memberships.begin(item.stateId, org.siloserver.silo.repository.port.MembershipPort.Kind.WATCHLIST, inWatchlist)
                scope.launch { coordinator.memberships.perform(intent) }
            },
        )
    }

    val membershipActions by coordinator.memberships.actions.collectAsState()
    var displayed = state.userState ?: MediaItemUserState()
    membershipActions.values.filter { it.intent.key.itemId == item.stateId && it.baseline != null && coordinator.memberships.current(it.intent) }.forEach {
        displayed = displayed.withMembership(it.intent.key.kind, it.baseline!!.present)
    }
    return Triple(actions, displayed, state.positionSeconds)
}

private fun org.siloserver.silo.network.ApiResult<Unit>.isFailure(): Boolean =
    this !is org.siloserver.silo.network.ApiResult.Success
