package org.siloserver.silo.common.plus

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.withWatched
import org.siloserver.silo.network.ApiResult

/**
 * Silo+: several titles in a library grid (phone and TV) picked at once, as in Plex and
 * Emby, to mark them all watched or unwatched. Long-press a card › Select
 * several starts it; taps then pick and unpick, and Back or Cancel ends it.
 * Silo's app API has no way to delete media, so there is no Delete here (the
 * Emby, Jellyfin and Plex screens have one).
 */
class CatalogSelection {
    var active by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    val picked = mutableStateMapOf<String, BrowseItem>()
    /** Watched states this selection just wrote, shown until the list catches up. */
    val written = mutableStateMapOf<String, Boolean>()

    fun start(first: BrowseItem? = null) {
        active = true
        first?.let { picked[it.contentId] = it }
    }

    fun end() {
        active = false
        picked.clear()
    }

    fun toggle(item: BrowseItem) {
        if (picked.remove(item.contentId) == null) picked[item.contentId] = item
    }

    /** Picks every title loaded, or none when they all are. */
    fun toggleAll(loaded: List<BrowseItem>) {
        if (loaded.isNotEmpty() && loaded.all { it.contentId in picked }) {
            picked.clear()
        } else {
            loaded.forEach { picked[it.contentId] = it }
        }
    }

    /** The title as this selection last left it. */
    fun shown(item: BrowseItem): BrowseItem = written[item.contentId]?.let { item.withWatchedState(it) } ?: item

    /**
     * Marks every picked title watched or unwatched on the Silo server, then
     * stops picking. Returns what to tell the viewer, or null when nothing
     * was picked.
     */
    suspend fun mark(coordinator: MediaActionsCoordinator, watched: Boolean): String? {
        val items = picked.values.toList()
        if (items.isEmpty() || busy) return null
        busy = true
        var failed = 0
        try {
            for (item in items) {
                if (coordinator.setWatched(item.contentId, watched) is ApiResult.Success) {
                    written[item.contentId] = watched
                } else {
                    failed++
                }
            }
        } finally {
            busy = false
        }
        end()
        val done = items.size - failed
        val what = if (watched) "watched" else "unwatched"
        val n = if (done == 1) "1 title" else "$done titles"
        return if (failed == 0) "Marked $n as $what" else "Marked $n as $what; $failed couldn't be changed"
    }

    /** "3 selected", for the bar or banner. */
    val countLabel: String
        get() = when (picked.size) {
            0 -> "Pick titles"
            1 -> "1 selected"
            else -> "${picked.size} selected"
        }
}

private fun BrowseItem.withWatchedState(watched: Boolean): BrowseItem =
    if ((userState?.played == true) == watched) this else withWatched(watched)
