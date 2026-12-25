package org.siloserver.silo.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.port.PersonalWriteIntent

/**
 * Watched changes made on a page's cards, one at a time per title.
 *
 * The latest change shows on the card at once. One made while an earlier one is
 * still on its way waits for that answer, so a change that fails falls back to
 * the last one the server saved, not to how the title was before both.
 */
class WatchedChanges(
    private val scope: CoroutineScope,
    private val mediaActions: MediaActionsCoordinator,
    /** Everything asked for a title has been answered, and the server saved at least one change. */
    private val onSettled: () -> Unit = {},
    /** The server saved this change, and no other page has changed the title since. */
    private val onSaved: (itemId: String, watched: Boolean) -> Unit,
) {
    data class Change(val intent: PersonalWriteIntent, val watched: Boolean)

    private val _pending = MutableStateFlow<Map<String, Change>>(emptyMap())

    /** The latest change per title that the server has not answered yet, oldest first. */
    val pending: StateFlow<Map<String, Change>> = _pending.asStateFlow()

    /** [bookLibraryId] as in [org.siloserver.silo.repository.port.PersonalWrite.Watched]. */
    fun set(itemId: String, watched: Boolean, bookLibraryId: Int? = null) {
        val isSending = itemId in _pending.value
        // Removed first, so a title changed again moves to the end.
        _pending.update { it - itemId + (itemId to Change(mediaActions.beginWatched(itemId, watched, bookLibraryId), watched)) }
        if (!isSending) scope.launch { send(itemId) }
    }

    private suspend fun send(itemId: String) {
        var savedAny = false
        do {
            val change = _pending.value.getValue(itemId)
            // Not sent if another page changed the title while it waited: that change is newer.
            val saved = mediaActions.isCurrent(change.intent) &&
                mediaActions.performPersonalWrite(change.intent) is ApiResult.Success
            val latest = _pending.value.getValue(itemId)
            if (saved && mediaActions.isCurrent(latest.intent)) {
                savedAny = true
                onSaved(itemId, change.watched)
            }
        } while (latest != change)
        if (savedAny) onSettled()
        _pending.update { it - itemId }
    }
}
