package org.siloserver.silo.android.cast

import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.catalog.ArtworkRef
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository

/** Artwork resolved locally from the content identity in Remote Control state. */
data class SiloCastArtwork(
    val posterUrl: String? = null,
    val posterThumbhash: String? = null,
    val backdropUrl: String? = null,
    val backdropThumbhash: String? = null,
    /** The item's display title (see [castDisplayTitle]), for one the TV has not reported yet. */
    val title: String? = null,
    val isEpisode: Boolean = false,
    /** False when an episode has no series or season poster, so [posterUrl] can only be its 16:9 still. */
    val hasPortraitPoster: Boolean = false,
    /** The series or movie on its own line. An episode has its own code and title below it. */
    val heading: String? = null,
    val episodeCode: UiText? = null,
    val episodeTitle: String? = null,
    /** Seconds by file ID. */
    val durations: Map<String, Double> = emptyMap(),
) {
    // Keep the wide placeholder when the profile hides the only episode still.
    val wideForeground: Boolean get() = !hasPortraitPoster && (isEpisode || backdropUrl != null)
}

private fun artworkRef(url: String?, thumbhash: String?): ArtworkRef? =
    url?.trim()?.takeIf { it.isNotEmpty() }?.let { ArtworkRef(it, thumbhash) }

/** Resolve the poster for the mini card and full remote, and the wide artwork behind the remote. */
internal suspend fun resolveCastArtwork(
    repository: CatalogRepository,
    contentId: String,
    prefs: EpisodeSpoilerPrefs,
): SiloCastArtwork {
    val owner = repository.captureWatchAuthority() ?: return SiloCastArtwork()
    val detail = repository.detailOrNull(contentId) ?: return SiloCastArtwork()
    val episode = detail.type.equals("episode", ignoreCase = true)
    val unwatched = episode && EpisodeSpoilers.isUnwatched(detail.userData)
    // Filter each still together with its placeholder before considering fallbacks.
    val itemPoster = artworkRef(detail.posterUrl, detail.posterThumbhash)
        ?.takeUnless { prefs.hidesImage(unwatched, detail.posterIsEpisodeStill) }
    val itemBackdrop = artworkRef(detail.backdropUrl, detail.backdropThumbhash)
        ?.takeUnless { prefs.hidesImage(unwatched, detail.backdropIsEpisodeStill) }
    val seriesPoster = if (episode) artworkRef(detail.seriesPosterUrl, detail.seriesPosterThumbhash) else null
    // A backdrop explicitly marked as parent art can already carry the show's image.
    val preferredBackdrop = itemBackdrop?.takeIf { !episode || detail.backdropIsEpisodeStill == false }
        ?: detail.seriesHeroBackdrop()
    val series = if (episode && (seriesPoster == null || preferredBackdrop == null)) {
        detail.seriesId?.takeIf { it.isNotBlank() }?.let { repository.detailOrNull(it) }
    } else null
    if (!repository.isWatchAuthorityCurrent(owner)) return SiloCastArtwork()

    val parentPoster = seriesPoster ?: series?.let { artworkRef(it.posterUrl, it.posterThumbhash) }
    val poster = parentPoster ?: itemPoster
    val backdrop = preferredBackdrop ?: series?.let { artworkRef(it.backdropUrl, it.backdropThumbhash) }
        ?: itemBackdrop ?: itemPoster?.takeIf { episode }
    return SiloCastArtwork(
        posterUrl = poster?.url,
        posterThumbhash = poster?.thumbhash,
        backdropUrl = backdrop?.url,
        backdropThumbhash = backdrop?.thumbhash,
        title = castDisplayTitle(detail),
        isEpisode = episode,
        hasPortraitPoster = parentPoster != null ||
            (itemPoster != null && (!episode || detail.posterIsEpisodeStill == false)),
        heading = (detail.seriesTitle?.takeIf { episode && it.isNotBlank() } ?: detail.title).takeIf { it.isNotBlank() },
        episodeCode = if (episode) detail.episodeCode() else null,
        episodeTitle = detail.title.takeIf { episode && it.isNotBlank() },
        durations = detail.versions.filter { it.duration > 0 }.associate { it.fileId.toString() to it.duration },
    )
}

/**
 * One line naming an item that is starting on a TV. An episode reads
 * "Series · S1 · E2", the TV player's own subtitle, since its bare title is
 * often ambiguous ("Pilot").
 */
internal fun castDisplayTitle(detail: ItemDetail): String? {
    val series = detail.seriesTitle?.takeIf { detail.type == "episode" && it.isNotBlank() }
        ?: return detail.title.takeIf { it.isNotBlank() }
    val season = detail.seasonNumber
    val episode = detail.episodeNumber
    // A date-labeled series (sports) names the game by its air date, as the TV does.
    val code = if (season != null && episode != null) {
        listOf(EpisodeLabel.englishText(season, episode, detail.episodeLabels, detail.airDate, EpisodeCodeStyle.Spaced))
    } else {
        listOfNotNull(season?.let { "S$it" }, episode?.let { "E$it" })
    }
    return (listOf(series) + code).joinToString(" · ")
}

private fun ItemDetail.episodeCode(): UiText? {
    val season = seasonNumber ?: return null
    val episode = episodeNumber ?: return null
    return EpisodeLabel.text(season, episode, episodeLabels, airDate, EpisodeCodeStyle.Spaced)
}

private suspend fun CatalogRepository.detailOrNull(contentId: String): ItemDetail? =
    getCachedItemDetail(contentId)
        ?: (getItemDetail(contentId) as? ApiResult.Success)?.data
