package org.siloserver.silo.playback

import org.siloserver.silo.model.catalog.EpisodeListItem
import kotlin.test.Test
import kotlin.test.assertEquals

class NextEpisodeResolverTest {
    private fun ep(season: Int, episode: Int) =
        EpisodeListItem(contentId = "s${season}e$episode", seasonNumber = season, episodeNumber = episode)

    private val s1 = listOf(ep(1, 1), ep(1, 2), ep(1, 3))
    private val s1s2 = s1 + listOf(ep(2, 1), ep(2, 2))

    @Test fun regularEpisodeNeverAdvancesIntoSpecials() {
        // Season 0 (specials) sorts before season 1, so from S1E3 the next is
        // S2E1, never a season-0 special.
        val withSpecials = listOf(ep(0, 1), ep(0, 2)) + s1s2
        assertEquals("s2e1", nextEpisodeAfter(withSpecials, currentSeasonNumber = 1, currentEpisodeNumber = 3)?.contentId)
    }

    @Test fun fromSpecialAdvancesWithinSpecialsThenIntoRegular() {
        val withSpecials = listOf(ep(0, 1), ep(0, 2)) + s1
        assertEquals("s0e2", nextEpisodeAfter(withSpecials, currentSeasonNumber = 0, currentEpisodeNumber = 1)?.contentId)
        assertEquals("s1e1", nextEpisodeAfter(withSpecials, currentSeasonNumber = 0, currentEpisodeNumber = 2)?.contentId)
    }
}
