package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.overlays.OverlayData
import org.siloserver.silo.overlays.OverlayDataExtractor
import org.siloserver.silo.tv.ui.util.visibleOnTv
import org.siloserver.silo.common.i18n.LocaleFormat

/** One On Deck card on the Up Next overlay (tvOS `nextUpCarouselItems` parity). */
data class TvOnDeckItem(
    val contentId: String,
    /** The section item's type, so a pick opens the right player (audiobooks too). */
    val type: String,
    val title: String,
    /** The episode's title for an episode (shown after its [seasonNumber]·[episodeNumber] code), else the year. */
    val subtitle: String?,
    /** The release year of a title that isn't an episode, formatted when drawn (D77); [subtitle] keeps it as digits. */
    val year: Int? = null,
    val artUrl: String?,
    val artThumbhash: String?,
    val progressFraction: Float?,
    val userState: MediaItemUserState?,
    val overlay: OverlayData,
    /** An episode the profile has not started; spoiler protection may hide [artUrl]. */
    val unwatchedEpisode: Boolean = false,
    /** Whether [artUrl] is the episode's own still (null when the server doesn't say). */
    val artIsEpisodeStill: Boolean? = null,
    /** An episode's series backdrop for the full-screen Up Next background; never a still. */
    val seriesBackdropUrl: String? = null,
    val seriesBackdropThumbhash: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    /** The series' `episode_labels`; "air_date" (sports) shows [airDate] in place of the numbers. */
    val episodeLabels: String? = null,
    /** The episode's air date, YYYY-MM-DD. */
    val airDate: String? = null,
    val runtimeMinutes: Int = 0,
)

/**
 * The phone's On Deck projection: home continue-watching pools minus the
 * current item and its series, deduped, capped at 12, and only items with
 * 16:9 art. Items TV hides (see visibleOnTv) are dropped first, as on TV Home.
 */
internal fun List<ResolvedSection>.toTvOnDeckItems(contentId: String, seriesId: String?): List<TvOnDeckItem> {
    return this
        .visibleOnTv()
        .filter { it.sectionType in setOf("continue_watching", "in_progress", "next_up") }
        .flatMap { it.items }
        .filter { item ->
            item.contentId != contentId &&
                (seriesId == null || item.seriesId != seriesId)
        }
        .filter { !it.backdropUrl.isNullOrBlank() }
        .distinctBy { it.contentId }
        .take(12)
        .map { item ->
            val progress = item.positionSeconds?.let { pos ->
                item.durationSeconds?.takeIf { it > 0 }?.let { dur ->
                    (pos / dur).toFloat().coerceIn(0f, 1f)
                }
            }
            val seriesBackdrop = item.seriesHeroBackdrop()
            TvOnDeckItem(
                contentId = item.contentId,
                type = item.type,
                title = item.seriesTitle ?: item.title,
                subtitle = when {
                    item.seasonNumber != null && item.episodeNumber != null -> item.title.takeIf { it.isNotBlank() }
                    item.year > 0 -> item.year.toString()
                    else -> null
                },
                year = item.year.takeIf { it > 0 && (item.seasonNumber == null || item.episodeNumber == null) },
                seasonNumber = item.seasonNumber.takeIf { item.episodeNumber != null },
                episodeNumber = item.episodeNumber.takeIf { item.seasonNumber != null },
                episodeLabels = item.episodeLabels,
                airDate = item.airDate,
                runtimeMinutes = item.runtime ?: item.durationSeconds?.let { (it / 60).toInt() } ?: 0,
                artUrl = item.backdropUrl,
                artThumbhash = item.backdropThumbhash,
                progressFraction = progress,
                userState = item.userState,
                overlay = OverlayDataExtractor.fromSectionItem(item),
                unwatchedEpisode = item.type.equals("episode", ignoreCase = true) &&
                    EpisodeSpoilers.isUnwatched(item),
                artIsEpisodeStill = item.backdropIsEpisodeStill,
                seriesBackdropUrl = seriesBackdrop?.url,
                seriesBackdropThumbhash = seriesBackdrop?.thumbhash,
            )
        }
}
