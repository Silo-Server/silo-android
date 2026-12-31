package org.siloserver.silo.common.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.withWatched

/**
 * The item a card shows while its watched changes are saved: the latest choice
 * at once, and after that one failed, the last state the server confirmed.
 * Going back to what the card showed before is not enough, because that can be
 * an earlier choice that failed too.
 */
class CardWatchedState(item: BrowseItem) {
    var shown: BrowseItem by mutableStateOf(item)
        private set
    private var confirmed = item
    private var confirmedSequence = 0L
    private var latestFailed = false

    fun onChanged(watched: Boolean) {
        latestFailed = false
        shown = shown.withWatched(watched)
    }

    /**
     * Any write succeeded, also one a newer choice has replaced. Answers can
     * arrive out of order, so one older than the last confirmed says nothing new.
     */
    fun onWriteSucceeded(watched: Boolean, sequence: Long) {
        if (sequence < confirmedSequence) return
        confirmedSequence = sequence
        confirmed = confirmed.withWatched(watched)
        if (latestFailed) shown = confirmed
    }

    fun onLatestWriteFailed() {
        latestFailed = true
        shown = confirmed
    }
}
