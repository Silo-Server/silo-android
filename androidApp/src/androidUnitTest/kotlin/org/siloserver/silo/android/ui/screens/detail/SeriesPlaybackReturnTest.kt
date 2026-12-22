package org.siloserver.silo.android.ui.screens.detail

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.EpisodeListItem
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
        assertEquals("e1", playback("e1", finished = false, next = nextSeason).target(season).contentId)
        assertEquals(nextSeason, playback("e2", finished = true, next = nextSeason).target(season))
        // The player found no next episode, as when it plays offline.
        assertEquals("e2", playback("e1", finished = true).target(season).contentId)
        assertEquals("e2", playback("e2", finished = true).target(season).contentId)
        assertEquals("unknown", playback("unknown", finished = true).target(season).contentId)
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
