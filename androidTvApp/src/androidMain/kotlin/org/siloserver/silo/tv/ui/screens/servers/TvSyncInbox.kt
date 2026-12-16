package org.siloserver.silo.tv.ui.screens.servers

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.sync.TvInboxItem
import org.siloserver.silo.common.sync.TvInvitationResult
import org.siloserver.silo.common.sync.TvSync
import org.siloserver.silo.tv.ui.components.TvDialog
import org.siloserver.silo.tv.ui.components.TvDialogAction
import org.siloserver.silo.tv.ui.components.TvDialogActionStyle

internal const val SyncPairingKey = "sync-pairing"

/** A new invitation must not take focus from a viewer already browsing accounts. */
internal fun removedInvitationTarget(
    focused: String?,
    previous: List<String>,
    remaining: List<String>,
): String? {
    if (focused == null || focused in remaining) return null
    val index = previous.indexOf(focused)
    if (index < 0) return null
    return remaining.getOrNull(index) ?: remaining.lastOrNull() ?: SyncPairingKey
}

/** Use the validated endpoint when an older phone supplied no server name. */
internal fun TvInboxItem.rowLabel(): String {
    val account = label.substringBeforeLast('\n')
    val server = serverName?.takeIf { it.isNotBlank() } ?: label.substringAfterLast('\n')
    return "$server · $account"
}

internal class TvInboxReview {
    var selected by mutableStateOf<TvInboxItem?>(null)
    var pendingKey by mutableStateOf<String?>(null)

    fun open(entry: TvInboxItem) {
        if (pendingKey == null) selected = entry
    }
}

@Composable
internal fun rememberTvInboxReview(sync: TvSync): TvInboxReview {
    val review = remember(sync) { TvInboxReview() }
    LifecycleResumeEffect(sync) {
        sync.requestInboxRefresh()
        // The reader clears its in-memory entries on stop. Never describe
        // that lifecycle transition as withdrawal of the open invitation.
        onPauseOrDispose { review.selected = null }
    }
    return review
}

/** The activity's quiet reader owns the inbox. A dialog only acts on the exact entry the viewer opened. */
@Composable
internal fun TvInboxDialogs(sync: TvSync, entries: List<TvInboxItem>, review: TvInboxReview) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<TvInvitationResult?>(null) }
    val selected = review.selected
    val current = entries.firstOrNull { it.key == selected?.key }
    val closed = selected != null && current == null
    val dismiss = {
        review.selected = null
        error = null
    }
    if (error != null || closed) {
        val ended = error == TvInvitationResult.Ended || (closed && selected.invitation)
        TvDialog(
            title = stringResource(CommonR.string.sync_title),
            message = stringResource(if (ended) CommonR.string.siloSync_tvInviteRetry else CommonR.string.sync_retry),
            onDismissRequest = dismiss,
            actions = buildList {
                add(TvDialogAction(stringResource(CommonR.string.common_done), dismiss))
                if (!ended) {
                    add(TvDialogAction(stringResource(CommonR.string.common_tryAgain), {
                        dismiss()
                        sync.requestInboxRefresh()
                    }, TvDialogActionStyle.Primary))
                }
            },
        )
        return
    }
    if (current == null) return

    fun respond(accept: Boolean) {
        if (review.pendingKey != null) return
        review.pendingKey = current.key
        review.selected = null
        scope.launch {
            try {
                val result = when {
                    current.invitation -> sync.respondToInvitation(current, accept)
                    sync.respond(current, false) -> TvInvitationResult.Success
                    else -> TvInvitationResult.Failed
                }
                if (result != TvInvitationResult.Success) error = result
            } finally {
                review.pendingKey = null
            }
        }
    }

    TvDialog(
        title = stringResource(if (current.invitation) CommonR.string.sync_offer else CommonR.string.sync_tvRemoved),
        message = listOfNotNull(current.serverName?.takeIf { it.isNotBlank() }, current.label).joinToString("\n"),
        width = 620.dp,
        onDismissRequest = dismiss,
        actions = if (current.invitation) listOf(
            TvDialogAction(stringResource(CommonR.string.sync_tvLater), dismiss),
            TvDialogAction(stringResource(CommonR.string.accounts_addAccount), { respond(true) }, TvDialogActionStyle.Primary),
            TvDialogAction(stringResource(CommonR.string.sync_tvDecline), { respond(false) }, TvDialogActionStyle.Destructive),
        ) else listOf(TvDialogAction(stringResource(CommonR.string.common_done), { respond(false) })),
    )
}
