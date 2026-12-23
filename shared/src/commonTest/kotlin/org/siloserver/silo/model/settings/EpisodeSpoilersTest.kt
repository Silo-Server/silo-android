package org.siloserver.silo.model.settings

import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.LeafItemUserData
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EpisodeSpoilersTest {

    @Test
    fun browsePostersAndDetailHandoffsUseSelectedArtworkProvenance() {
        val prefs = EpisodeSpoilerPrefs(hideImages = true)
        val episode = BrowseItem("episode", "episode", "Episode", posterUrl = "still",
            posterIsEpisodeStill = true, backdropUrl = "series", backdropIsEpisodeStill = false)
        assertTrue(EpisodeSpoilers.hidesBrowseArtwork(episode, prefs))
        assertFalse(EpisodeSpoilers.hidesBrowseArtwork(episode, prefs, selectBackdrop = true))
        assertTrue(EpisodeSpoilers.hidesBrowseArtwork(episode.copy(backdropIsEpisodeStill = true), prefs, selectBackdrop = true))
        assertTrue(EpisodeSpoilers.hidesBrowseArtwork(episode.copy(posterIsEpisodeStill = null), prefs))
        assertFalse(EpisodeSpoilers.hidesBrowseArtwork(episode.copy(posterIsEpisodeStill = false), prefs))
        assertFalse(EpisodeSpoilers.hidesBrowseArtwork(episode, prefs, played = true))
        assertFalse(EpisodeSpoilers.hidesBrowseArtwork(episode.copy(positionSeconds = 2.0), prefs))
        assertFalse(EpisodeSpoilers.hidesBrowseArtwork(episode.copy(type = "series"), prefs))
        assertFalse(EpisodeSpoilers.hidesBrowseArtwork(episode, EpisodeSpoilerPrefs.NONE))
    }

    @Test
    fun missingWatchStateCountsAsUnwatched() {
        assertTrue(EpisodeSpoilers.isUnwatched(userData = null))
        assertTrue(EpisodeSpoilers.isUnwatched(LeafItemUserData()))
        assertTrue(EpisodeSpoilers.isUnwatched(LeafItemUserData(positionSeconds = 0.0)))
    }
}
