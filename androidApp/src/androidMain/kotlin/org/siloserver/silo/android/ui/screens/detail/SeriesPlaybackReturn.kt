package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.network.IdentityTransitionBarrier

/**
 * The series episode the player was on when it closed, for the series page to
 * land on: the same episode after a partial watch, the next one after a
 * finished one (iOS `SeriesPlaybackReturn`).
 */
data class SeriesPlaybackReturn(
    val seriesId: String,
    val episode: Episode,
    /** Playback reached the episode's closing credits or its end. */
    val finished: Boolean,
    /** The episode the player would play next; null when it had found none. */
    val next: Episode? = null,
) {
    data class Episode(val contentId: String, val seasonNumber: Int?)

    /**
     * The episode to select. A finished episode whose next one the player had
     * not found falls back to the row after it in [seasonEpisodes], its own
     * season's list, and stays put when there is none.
     */
    fun target(seasonEpisodes: List<EpisodeListItem>): Episode {
        if (!finished) return episode
        if (next != null) return next
        val row = EpisodeRange.rowIdFor(seasonEpisodes, episode.contentId)
        val index = seasonEpisodes.indexOfFirst { it.contentId == row }
        val following = if (index >= 0) seasonEpisodes.getOrNull(index + 1) else null
        return following?.let { Episode(it.contentId, it.seasonNumber) } ?: episode
    }
}

/**
 * Holds the latest player's [SeriesPlaybackReturn] until its series page takes
 * it. A return belongs to the identity its player was opened under.
 */
class SeriesPlaybackReturns(private val identityTransitions: IdentityTransitionBarrier) {
    private var pending: SeriesPlaybackReturn? = null
    private var pendingGeneration = 0L

    /** The identity a player opened now belongs to; it passes this back to [record]. */
    val identityGeneration: Long get() = identityTransitions.generation.value

    /** Null when the player was not on a series episode, which drops an older return. */
    @Synchronized
    fun record(playback: SeriesPlaybackReturn?, openedUnder: Long) {
        if (openedUnder != identityGeneration) return
        pending = playback
        pendingGeneration = openedUnder
    }

    /** Returns [seriesId]'s pending return once. */
    @Synchronized
    fun take(seriesId: String): SeriesPlaybackReturn? =
        pending?.takeIf { it.seriesId == seriesId }
            ?.also { pending = null }
            ?.takeIf { pendingGeneration == identityGeneration }
}
