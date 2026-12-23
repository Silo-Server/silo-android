package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.isSpecialsForDisplay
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
     * Where the page lands. A finished episode whose next one the player had
     * not found falls back to the row after it in [playedSeason], its own
     * season's list, then to the next regular season in [seasons], and stays
     * put when there is neither.
     */
    fun target(playedSeason: List<EpisodeListItem>, seasons: List<Season>): Target {
        val stay = Target(episode.seasonNumber, episode.contentId)
        if (!finished) return stay
        if (next != null) return Target(next.seasonNumber, next.contentId)
        val index = rowIndex(playedSeason)
        if (index < 0) return stay
        playedSeason.getOrNull(index + 1)?.let { return Target(it.seasonNumber, it.contentId) }
        val finale = playedSeason[index].seasonNumber
        return seasons
            .filter { it.seasonNumber > finale && it.episodeCount > 0 && !it.isSpecialsForDisplay() }
            .minByOrNull { it.seasonNumber }
            ?.let { Target(it.seasonNumber, contentId = null) }
            ?: stay
    }

    /** False while [target] can still change: what follows depends on [playedSeason], which lacks the episode. */
    fun isSettledBy(playedSeason: List<EpisodeListItem>): Boolean =
        !finished || next != null || rowIndex(playedSeason) >= 0

    private fun rowIndex(playedSeason: List<EpisodeListItem>): Int {
        val row = EpisodeRange.rowIdFor(playedSeason, episode.contentId)
        return playedSeason.indexOfFirst { it.contentId == row }
    }

    /** A null [contentId] is the season's first episode. */
    data class Target(val seasonNumber: Int?, val contentId: String?)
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
