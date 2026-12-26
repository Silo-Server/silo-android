package org.siloserver.silo.tv.watchnext

import org.siloserver.silo.model.book.bookId
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.siloserver.silo.model.settings.EpisodeSpoilers
import java.net.URLEncoder
import java.time.Instant
import java.time.format.DateTimeParseException

data class WatchNextProgramFields(
    val externalId: String,
    /** Resolved in the app language, as [episodeTitle] is, when the row is written. */
    val title: UiText,
    val episodeTitle: UiText? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val durationMs: Int? = null,
    val lastPlaybackPositionMs: Int? = null,
    val watchNextType: Int,
    val programType: Int,
    val posterArtUri: String,
    val posterArtAspectRatio: Int,
    // Null when the item has no usable engagement timestamp and nothing newer
    // comes before it (withEngagementTimes): the repository then keeps the
    // time the row has, or stamps a new row once.
    val lastEngagementTimeMs: Long?,
    val intentUri: String,
)

object WatchNextProgramMapper {

    fun map(
        item: SectionItem,
        sectionType: String,
        spoilerPrefs: EpisodeSpoilerPrefs = EpisodeSpoilerPrefs.NONE,
        seriesArtwork: ItemDetail? = null,
    ): WatchNextProgramFields? {
        // A tile plays at once, and TV has nothing to read an ebook with.
        if (isBookItemType(item.type) || isBookLikeItemType(item.type)) return null
        val isEpisode = item.type.equals("episode", ignoreCase = true)
        val protect = isEpisode && spoilerPrefs.hidesImage(EpisodeSpoilers.isUnwatched(item))
        val backdrop = item.backdropUrl?.takeIf { it.isNotBlank() && (!protect || item.backdropIsEpisodeStill == false) }
        val portrait = item.posterUrl?.takeIf { it.isNotBlank() && (!protect || item.posterIsEpisodeStill == false) }
        // Safe series art: the card's own when the server sends it, else the
        // fetched series detail's.
        val fetchedSeries = seriesArtwork?.takeIf { it.type == "series" }
        val seriesBackdrop = item.seriesHeroBackdrop()?.url
            ?: fetchedSeries?.backdropUrl?.takeIf { it.isNotBlank() }
        val seriesPoster = item.seriesPosterUrl?.takeIf { isEpisode && it.isNotBlank() }
            ?: fetchedSeries?.posterUrl?.takeIf { it.isNotBlank() }
        val poster = backdrop ?: seriesBackdrop ?: portrait ?: seriesPoster ?: return null
        val watchNextType = when (sectionType) {
            // The server lists next-up episodes in this row too. The launcher
            // says "Resume watching" under a CONTINUE card, so an episode
            // nobody has started is a NEXT one.
            "continue_watching" ->
                if (isEpisode && (item.positionSeconds ?: 0.0) <= 0.0) WATCH_NEXT_TYPE_NEXT else WATCH_NEXT_TYPE_CONTINUE
            "next_up" -> WATCH_NEXT_TYPE_NEXT
            else -> return null
        }
        val isAudiobook = isAudiobookItemType(item.type)
        val programType = when {
            item.type == "movie" -> PROGRAM_TYPE_MOVIE
            // tvprovider 1.0.0 has no dedicated audiobook program type; ALBUM
            // (a bounded, cover-arted, multi-track work) is the closest analog.
            isAudiobook -> PROGRAM_TYPE_ALBUM
            else -> PROGRAM_TYPE_TV_EPISODE
        }
        // Safe parent posters keep their portrait aspect ratio.
        val aspectRatio = when {
            isAudiobook -> if (item.bookId == null) ASPECT_RATIO_1_1 else ASPECT_RATIO_2_3
            protect && backdrop == null && seriesBackdrop == null -> ASPECT_RATIO_2_3
            else -> ASPECT_RATIO_16_9
        }
        val intentUri = when (sectionType) {
            // Contract with the deep-link handler: tag the play intent with the
            // item type (URL-encoded) so it can route audiobooks to the audio
            // player instead of the video player.
            "continue_watching" ->
                "silo://play/${item.contentId}?type=" + URLEncoder.encode(item.type, Charsets.UTF_8.name())
            else -> "silo://item/${item.contentId}"
        }
        val seriesTitle = item.seriesTitle?.takeIf { isEpisode && it.isNotBlank() }
        // A date-labeled series (sports) has made-up numbers, so its date stands in for them.
        val airDate = EpisodeLabel.airDate(item.episodeLabels, item.airDate).takeIf { isEpisode }
        val season = item.seasonNumber.takeIf { isEpisode && airDate == null }
        val episode = item.episodeNumber.takeIf { isEpisode && airDate == null }
        // The Android TV launcher says only "Resume watching" under a started
        // episode, so its title carries the number. Google TV adds the number
        // columns to the title itself, so such a card leaves them empty.
        val numberInTitle = watchNextType == WATCH_NEXT_TYPE_CONTINUE &&
            seriesTitle != null && season != null && episode != null
        val title = when {
            seriesTitle == null -> UiText.Raw(item.title)
            airDate != null -> joined(airDate, UiText.Raw(item.title.trim().ifEmpty { seriesTitle }))
            numberInTitle -> joined(UiText.Raw(seriesTitle), EpisodeLabel.code(season, episode))
            else -> UiText.Raw(seriesTitle)
        }
        val durationSeconds = item.durationSeconds
            ?.takeIf { watchNextType == WATCH_NEXT_TYPE_CONTINUE && it > 0 }
        return WatchNextProgramFields(
            externalId = "$sectionType:${item.contentId}",
            title = title,
            episodeTitle = seriesTitle?.let { if (airDate != null) title else UiText.Raw(item.title) },
            seasonNumber = season.takeUnless { numberInTitle },
            episodeNumber = episode.takeUnless { numberInTitle },
            durationMs = durationSeconds?.toMillis(),
            lastPlaybackPositionMs = durationSeconds?.let { duration ->
                item.positionSeconds?.coerceIn(0.0, duration)?.toMillis()
            },
            watchNextType = watchNextType,
            programType = programType,
            posterArtUri = poster,
            posterArtAspectRatio = aspectRatio,
            // Never re-stamp to "now": an item with no parseable progress time
            // gets a null engagement time so a never-started tile can't
            // perpetually outrank genuinely recent content on every sync.
            lastEngagementTimeMs = parseProgressTimestamp(item.progressUpdatedAt),
            intentUri = intentUri,
        )
    }

    /**
     * "Series · S01E02", or for a date-labeled series "Nov 20, 2026 · Lakers vs Kings"
     * (silo-apple's Top Shelf labels). Each part is isolated in a right-to-left language.
     */
    private fun joined(first: UiText, second: UiText): UiText =
        UiText.Key(SharedString.EpisodeCardTitle, listOf(first, second))

    private fun Double.toMillis(): Int = (this * 1000).toInt()

    private fun parseProgressTimestamp(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            Instant.parse(iso).toEpochMilli()
        } catch (e: DateTimeParseException) {
            null
        }
    }

    const val WATCH_NEXT_TYPE_CONTINUE = 0
    const val WATCH_NEXT_TYPE_NEXT = 1
    const val PROGRAM_TYPE_MOVIE = 0
    const val PROGRAM_TYPE_TV_EPISODE = 3
    // Mirrors TvContractCompat.PreviewPrograms.TYPE_ALBUM (no AUDIOBOOK type exists).
    const val PROGRAM_TYPE_ALBUM = 8
    const val ASPECT_RATIO_16_9 = 0
    const val ASPECT_RATIO_1_1 = 3
    // Mirrors TvContractCompat.WatchNextPrograms.ASPECT_RATIO_2_3.
    const val ASPECT_RATIO_2_3 = 4
}
