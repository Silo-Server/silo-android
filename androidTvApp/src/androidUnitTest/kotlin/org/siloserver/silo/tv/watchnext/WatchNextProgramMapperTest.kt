package org.siloserver.silo.tv.watchnext

import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.settings.EpisodeSpoilerPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchNextProgramMapperTest {
    @Test
    fun `protected episode uses explicit series artwork and never publishes the still`() {
        val episode = sectionItem(type = "episode").copy(backdropIsEpisodeStill = true, posterIsEpisodeStill = false)
        val prefs = EpisodeSpoilerPrefs(hideImages = true)
        assertEquals(episode.posterUrl, WatchNextProgramMapper.map(episode, "next_up", prefs)?.posterArtUri)
        assertEquals(WatchNextProgramMapper.ASPECT_RATIO_2_3,
            WatchNextProgramMapper.map(episode, "next_up", prefs)?.posterArtAspectRatio)
        val noSafeSlot = episode.copy(posterIsEpisodeStill = true)
        assertNull(WatchNextProgramMapper.map(noSafeSlot, "next_up", prefs))
        val series = ItemDetail(contentId = "series", type = "series", title = "Series", backdropUrl = "safe-series")
        assertEquals("safe-series", WatchNextProgramMapper.map(noSafeSlot, "next_up", prefs, series)?.posterArtUri)
        assertNull(WatchNextProgramMapper.map(noSafeSlot, "next_up", prefs, series.copy(type = "episode")))
    }

    @Test
    fun `protected episode uses its card's series backdrop without a series lookup`() {
        val episode = sectionItem(type = "episode").copy(
            backdropIsEpisodeStill = true, posterIsEpisodeStill = true,
            seriesBackdropUrl = "card-series-backdrop", seriesPosterUrl = "card-series-poster",
        )
        val prefs = EpisodeSpoilerPrefs(hideImages = true)
        val mapped = WatchNextProgramMapper.map(episode, "next_up", prefs)
        assertEquals("card-series-backdrop", mapped?.posterArtUri)
        assertEquals(WatchNextProgramMapper.ASPECT_RATIO_16_9, mapped?.posterArtAspectRatio)
        assertEquals("card-series-poster",
            WatchNextProgramMapper.map(episode.copy(seriesBackdropUrl = null), "next_up", prefs)?.posterArtUri)
        // Unprotected tiles keep the card's own artwork.
        assertEquals(episode.backdropUrl, WatchNextProgramMapper.map(episode, "next_up")?.posterArtUri)
    }

    @Test
    fun `legacy protected artwork is replaced but watched and in progress stills remain`() {
        val episode = sectionItem(type = "episode")
        val prefs = EpisodeSpoilerPrefs(hideImages = true)
        assertNull(WatchNextProgramMapper.map(episode, "next_up", prefs))
        assertEquals(episode.backdropUrl,
            WatchNextProgramMapper.map(episode.copy(userState = MediaItemUserState(played = true)), "next_up", prefs)?.posterArtUri)
        assertEquals(episode.backdropUrl,
            WatchNextProgramMapper.map(episode.copy(positionSeconds = 1.0), "continue_watching", prefs)?.posterArtUri)
    }

    private fun sectionItem(
        id: String = "tt1234",
        title: String = "Test Item",
        type: String = "movie",
        posterUrl: String? = "https://example.com/poster.jpg",
        backdropUrl: String? = "https://example.com/backdrop.jpg",
        progressUpdatedAt: String? = null,
    ) = SectionItem(
        contentId = id,
        title = title,
        type = type,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        progressUpdatedAt = progressUpdatedAt,
    )

    @Test
    fun `continue_watching section maps to CONTINUE type with play URI`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(id = "abc"),
            sectionType = "continue_watching",
        )
        assertEquals(WatchNextProgramMapper.WATCH_NEXT_TYPE_CONTINUE, fields?.watchNextType)
        assertEquals("silo://play/abc?type=movie", fields?.intentUri)
        assertEquals("continue_watching:abc", fields?.externalId)
    }

    @Test
    fun `next_up section maps to NEXT type with item URI`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(id = "xyz"),
            sectionType = "next_up",
        )
        assertEquals(WatchNextProgramMapper.WATCH_NEXT_TYPE_NEXT, fields?.watchNextType)
        assertEquals("silo://item/xyz", fields?.intentUri)
    }

    @Test
    fun `unknown sectionType returns null`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(),
            sectionType = "random_recommendations",
        )
        assertNull(fields)
    }

    @Test
    fun `prefers backdrop URL over poster URL`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(posterUrl = "P", backdropUrl = "B"),
            sectionType = "continue_watching",
        )
        assertEquals("B", fields?.posterArtUri)
    }

    @Test
    fun `falls back to poster when backdrop missing`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(posterUrl = "P", backdropUrl = null),
            sectionType = "continue_watching",
        )
        assertEquals("P", fields?.posterArtUri)
    }

    @Test
    fun `returns null when both poster and backdrop missing`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(posterUrl = null, backdropUrl = null),
            sectionType = "continue_watching",
        )
        assertNull(fields)
    }

    @Test
    fun `parses ISO-8601 progressUpdatedAt into lastEngagementTimeMs`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(progressUpdatedAt = "2026-01-01T00:00:00Z"),
            sectionType = "continue_watching",
        )
        // 2026-01-01T00:00:00Z = 1767225600000 ms
        assertEquals(1_767_225_600_000L, fields?.lastEngagementTimeMs)
    }

    @Test
    fun `leaves lastEngagementTimeMs null when progressUpdatedAt missing`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(progressUpdatedAt = null),
            sectionType = "continue_watching",
        )
        // Never re-stamped to "now" — the provider keeps any prior value.
        assertNull(fields?.lastEngagementTimeMs)
    }

    @Test
    fun `leaves lastEngagementTimeMs null when progressUpdatedAt unparseable`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(progressUpdatedAt = "not-a-date"),
            sectionType = "continue_watching",
        )
        assertNull(fields?.lastEngagementTimeMs)
    }

    @Test
    fun `movie type maps to PROGRAM_TYPE_MOVIE with 16-9 art`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(type = "movie"),
            sectionType = "continue_watching",
        )
        assertEquals(WatchNextProgramMapper.PROGRAM_TYPE_MOVIE, fields?.programType)
        assertEquals(WatchNextProgramMapper.ASPECT_RATIO_16_9, fields?.posterArtAspectRatio)
    }

    @Test
    fun `episode type maps to PROGRAM_TYPE_TV_EPISODE`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(type = "episode"),
            sectionType = "next_up",
        )
        assertEquals(WatchNextProgramMapper.PROGRAM_TYPE_TV_EPISODE, fields?.programType)
    }

    @Test
    fun `audiobook type maps to PROGRAM_TYPE_ALBUM with square art`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(type = "audiobook"),
            sectionType = "continue_watching",
        )
        assertEquals(WatchNextProgramMapper.PROGRAM_TYPE_ALBUM, fields?.programType)
        assertEquals(WatchNextProgramMapper.ASPECT_RATIO_1_1, fields?.posterArtAspectRatio)
    }

    @Test
    fun `play intent carries url-encoded item type for deep-link routing`() {
        val fields = WatchNextProgramMapper.map(
            sectionItem(id = "bk1", type = "audiobook"),
            sectionType = "continue_watching",
        )
        assertEquals("silo://play/bk1?type=audiobook", fields?.intentUri)
    }

    private fun episodeItem() = sectionItem(title = "Pilot", type = "episode")
        .copy(seriesTitle = "Example Series", seasonNumber = 2, episodeNumber = 7)

    private fun joined(first: UiText, second: UiText) =
        UiText.Key(SharedString.EpisodeCardTitle, listOf(first, second))

    @Test
    fun `episode names its series and carries its own title and numbers`() {
        val next = WatchNextProgramMapper.map(episodeItem(), "next_up")
        assertEquals(UiText.Raw("Example Series"), next?.title)
        assertEquals(UiText.Raw("Pilot"), next?.episodeTitle)
        assertEquals(2, next?.seasonNumber)
        assertEquals(7, next?.episodeNumber)
        // Some launchers put no numbers under a started episode and others add
        // the columns to the title, so the title states them and the columns don't.
        val started = WatchNextProgramMapper.map(episodeItem(), "continue_watching")
        assertEquals(joined(UiText.Raw("Example Series"), EpisodeLabel.code(2, 7)), started?.title)
        assertNull(started?.seasonNumber)
        assertNull(started?.episodeNumber)
    }

    @Test
    fun `date-labeled episode shows its air date instead of its made-up numbers`() {
        val game = episodeItem().copy(episodeLabels = "air_date", airDate = "2026-11-20")
        val date = UiText.CalendarDate(2026, 11, 20)
        val fields = WatchNextProgramMapper.map(game, "continue_watching")
        assertEquals(joined(date, UiText.Raw("Pilot")), fields?.title)
        assertNull(fields?.seasonNumber)
        assertNull(fields?.episodeNumber)
        assertEquals(
            joined(date, UiText.Raw("Example Series")),
            WatchNextProgramMapper.map(game.copy(title = ""), "next_up")?.title,
        )
        // An undated one keeps its numbers, as everywhere else.
        assertEquals(7, WatchNextProgramMapper.map(game.copy(airDate = null), "next_up")?.episodeNumber)
    }

    @Test
    fun `episode without a series title keeps its own title`() {
        val fields = WatchNextProgramMapper.map(episodeItem().copy(seriesTitle = null), "continue_watching")
        assertEquals(UiText.Raw("Pilot"), fields?.title)
        assertNull(fields?.episodeTitle)
    }

    @Test
    fun `only continue watching carries progress, kept within the length`() {
        val item = sectionItem().copy(positionSeconds = 90.5, durationSeconds = 3600.0)
        val fields = WatchNextProgramMapper.map(item, "continue_watching")
        assertEquals(3_600_000, fields?.durationMs)
        assertEquals(90_500, fields?.lastPlaybackPositionMs)
        val past = WatchNextProgramMapper.map(item.copy(positionSeconds = 4000.0), "continue_watching")
        assertEquals(3_600_000, past?.lastPlaybackPositionMs)
        assertNull(WatchNextProgramMapper.map(item, "next_up")?.durationMs)
        assertNull(WatchNextProgramMapper.map(item.copy(durationSeconds = 0.0), "continue_watching")?.lastPlaybackPositionMs)
    }
}
