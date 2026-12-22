package org.siloserver.silo.android.ui.screens.detail

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SeriesPlaybackReturnTest {
    private val season = listOf(1, 2).map { EpisodeListItem("e$it", seasonNumber = 1, episodeNumber = it) }

    private fun playback(episode: String, finished: Boolean, next: SeriesPlaybackReturn.Episode? = null) =
        SeriesPlaybackReturn("series", SeriesPlaybackReturn.Episode(episode, 1), finished, next)

    @Test
    fun anUnfinishedEpisodeStaysAndAFinishedOneMovesOn() {
        val nextSeason = SeriesPlaybackReturn.Episode("s2e1", 2)
        fun SeriesPlaybackReturn.lands(seasons: List<Season> = emptyList()) =
            target(season, seasons).let { it.seasonNumber to it.contentId }

        assertEquals(1 to "e1", playback("e1", finished = false, next = nextSeason).lands())
        assertEquals(2 to "s2e1", playback("e2", finished = true, next = nextSeason).lands())
        // The player found no next episode, as when it plays offline.
        assertEquals(1 to "e2", playback("e1", finished = true).lands())
        assertEquals(1 to "e2", playback("e2", finished = true).lands())
        assertEquals(1 to "unknown", playback("unknown", finished = true).lands())
        // After a finale: the next season that has episodes, never the specials.
        val seasons = listOf(0 to 3, 1 to 2, 2 to 0, 4 to 5, 3 to 5)
            .map { (number, episodes) -> Season("s$number", seasonNumber = number, episodeCount = episodes) }
        assertEquals(3 to null, playback("e2", finished = true).lands(seasons))
    }

    @Test
    fun aReturnIsTakenOnceByItsOwnSeriesUnderTheSameIdentity() = runTest {
        val identity = DefaultIdentityTransitionBarrier()
        val returns = SeriesPlaybackReturns(identity)
        val openedUnder = returns.identityGeneration

        returns.record(playback("e1", finished = false), openedUnder)
        assertNull(returns.take("another series"))
        assertEquals("e1", returns.take("series")?.episode?.contentId)
        assertNull(returns.take("series"))

        returns.record(playback("e1", finished = false), openedUnder)
        identity.changing(IdentityTransitionKind.PROFILE_SWITCH) {}
        assertNull(returns.take("series"))
        returns.record(playback("e1", finished = false), openedUnder)
        assertNull(returns.take("series"))
    }
}
