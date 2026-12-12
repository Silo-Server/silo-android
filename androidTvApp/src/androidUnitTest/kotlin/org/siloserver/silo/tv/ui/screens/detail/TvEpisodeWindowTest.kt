package org.siloserver.silo.tv.ui.screens.detail

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.Season

class TvEpisodeWindowTest {
    private fun seasons(count: Int) = (1..count).map { Season("season-$it", it) }
    private fun episodes(season: Int, count: Int = 2) =
        (1..count).map { EpisodeListItem("$season-$it", season, it) }

    @Test
    fun episodeBoundaryDirectionFollowsLayoutDirection() {
        assertEquals(-1, episodeCarouselDirection(Key.DirectionLeft, LayoutDirection.Ltr))
        assertEquals(1, episodeCarouselDirection(Key.DirectionRight, LayoutDirection.Ltr))
        assertEquals(1, episodeCarouselDirection(Key.DirectionLeft, LayoutDirection.Rtl))
        assertEquals(-1, episodeCarouselDirection(Key.DirectionRight, LayoutDirection.Rtl))
        assertEquals(0, episodeCarouselDirection(Key.DirectionUp, LayoutDirection.Rtl))
    }

    @Test
    fun adjacentPagesPrependWithoutChangingEpisodeIdentities() {
        val window = TvEpisodeWindow()
        window.put(2, episodes(2))
        window.put(3, episodes(3))
        assertEquals(listOf("2-1", "2-2", "3-1", "3-2"), window.snapshot(seasons(3), 2).episodes.map { it.contentId })
        window.put(1, episodes(1).reversed())
        val snapshot = window.snapshot(seasons(3), 2)
        assertEquals((1..3).flatMap { episodes(it) }, snapshot.episodes)
        assertNull(snapshot.previousSeason)
        assertNull(snapshot.nextSeason)
    }

    @Test
    fun missingSeasonIsAnEdgeUntilItLoadsEvenAfterDistantJump() {
        val window = TvEpisodeWindow()
        window.put(1, episodes(1))
        window.put(3, episodes(3))
        assertEquals(episodes(1), window.snapshot(seasons(3), 1).episodes)
        assertEquals(2, window.snapshot(seasons(3), 1).nextSeason)
        assertEquals(episodes(3), window.snapshot(seasons(3), 3).episodes)
        assertEquals(2, window.snapshot(seasons(3), 3).previousSeason)
        window.put(2, emptyList())
        assertEquals(episodes(1) + episodes(3), window.snapshot(seasons(3), 3).episodes)
    }

    @Test
    fun specialsPrecedeRegularSeasonsRegardlessOfInputOrder() {
        val window = TvEpisodeWindow()
        val seasons = seasons(2).reversed() + Season("special", 0, isSpecials = true)
        (0..2).forEach { window.put(it, episodes(it)) }
        assertEquals(listOf(0, 1, 2), window.orderedSeasons(seasons))
        assertEquals(episodes(0) + episodes(1) + episodes(2), window.snapshot(seasons, 2).episodes)
    }

    @Test
    fun specialsAloneAreThePreviousSeasonOfSeasonOne() {
        val window = TvEpisodeWindow()
        val seasons = listOf(Season("special", 0, isSpecials = true)) + seasons(2)
        window.put(1, episodes(1))
        val snapshot = window.snapshot(seasons, 1)
        assertEquals(episodes(1), snapshot.episodes)
        assertEquals(0, snapshot.previousSeason)
        assertEquals(2, snapshot.nextSeason)
    }

    @Test
    fun thousandsOfEpisodesKeepAtMostFiveLoadedPages() {
        val window = TvEpisodeWindow()
        val seasons = seasons(100)
        for (season in 1..100) {
            window.put(season, episodes(season, 100))
            window.retainNear(seasons, season)
        }
        assertEquals(500, window.snapshot(seasons, 100).episodes.size)
        assertNull(window.get(1))
        assertEquals(episodes(100, 100), window.get(100))
    }

    @Test
    fun emptySeasonsDoNotBreakTheWindowOrEvictTheActivePage() {
        val window = TvEpisodeWindow()
        window.put(1, episodes(1))
        (2..9).forEach { window.put(it, emptyList()) }
        window.put(10, episodes(10))
        window.retainNear(seasons(10), 1)
        assertEquals(episodes(1) + episodes(10), window.snapshot(seasons(10), 1).episodes)
    }

    @Test
    fun anEdgeJumpReLandsOnALateGapAfterTheViewModelClearsIt() {
        val landing = TvEpisodeJumpLanding()
        val jump = TvEpisodeCarouselJump("2-2", revision = 1, requestFocus = true, direction = 1)
        // The jump lands on the season's first playable episode and takes focus.
        assertEquals(jump, landing.active(jump, rememberedKey = null))
        assertEquals(true, landing.land(jump, "2-2", rememberedKey = null, focusedKey = "1-9"))
        // Focusing it clears the published jump; the rail keeps it while the viewer stays.
        assertEquals(jump, landing.active(null, rememberedKey = "2-2"))
        // The season's leading gap arrives: re-land there with focus.
        assertEquals(true, landing.land(jump, "gap-2-1", rememberedKey = "2-2", focusedKey = "2-2"))
        // The rail now remembers the gap, and focus is still on its way: the
        // landing stays active, so its focus request isn't cancelled.
        assertEquals(jump, landing.active(null, rememberedKey = "gap-2-1"))
        // Landed there already: nothing more to do.
        assertNull(landing.land(jump, "gap-2-1", rememberedKey = "gap-2-1", focusedKey = "gap-2-1"))
        // Once focus reaches the gap, the jump is done.
        landing.focused("gap-2-1")
        assertNull(landing.active(null, rememberedKey = "gap-2-1"))
    }

    @Test
    fun aGapArrivingBeforeFocusReachedTheLandingStillTakesFocus() {
        val landing = TvEpisodeJumpLanding()
        val jump = TvEpisodeCarouselJump("2-2", revision = 1, requestFocus = true, direction = 1)
        landing.land(jump, "2-2", rememberedKey = null, focusedKey = "1-9")
        assertEquals(jump, landing.active(jump, rememberedKey = "2-2"))
        assertEquals(true, landing.land(jump, "gap-2-1", rememberedKey = "2-2", focusedKey = "1-9"))
    }

    @Test
    fun anEdgeJumpForgetsItselfOnceTheViewerMovesAndNeverPullsFocusBack() {
        val jump = TvEpisodeCarouselJump("2-2", revision = 1, requestFocus = true, direction = 1)
        val moved = TvEpisodeJumpLanding().apply { land(jump, "2-2", null, "2-2") }
        moved.focused("2-3")
        assertNull(moved.active(null, rememberedKey = "2-3"))
        assertNull(moved.land(jump, "gap-2-1", rememberedKey = "2-3", focusedKey = "2-3"))
        // Back on the landing when the season's leading gap arrives: the jump stays spent.
        moved.focused("2-2")
        assertNull(moved.active(null, rememberedKey = "2-2"))
        assertNull(moved.land(jump, "gap-2-1", rememberedKey = "2-2", focusedKey = "2-2"))

        // Up to the hero: the rail still remembers the card but no longer holds focus.
        val up = TvEpisodeJumpLanding().apply { land(jump, "2-2", null, "2-2") }
        assertEquals(jump, up.active(null, rememberedKey = "2-2"))
        assertEquals(false, up.land(jump, "gap-2-1", rememberedKey = "2-2", focusedKey = null))

        // A plain jump (no season edge) isn't kept once it's cleared.
        val plain = TvEpisodeCarouselJump("2-2", revision = 2, requestFocus = true)
        val kept = TvEpisodeJumpLanding().apply { land(plain, "2-2", null, "2-2") }
        assertNull(kept.active(null, rememberedKey = "2-2"))
    }

    @Test
    fun aMoveAwayAndBackBetweenFramesStillSpendsTheJump() {
        val jump = TvEpisodeCarouselJump("2-2", revision = 1, requestFocus = true, direction = 1)
        // Right then Left before a frame commits: the rail only ever sees the landing remembered.
        val quick = TvEpisodeJumpLanding().apply { land(jump, "2-2", null, "2-2") }
        quick.focused("2-3")
        quick.focused("2-2")
        assertNull(quick.active(null, rememberedKey = "2-2"))
        assertNull(quick.land(jump, "gap-2-1", rememberedKey = "2-2", focusedKey = "2-2"))

        // Landed without focus: focus reaching the landing, leaving and coming back spends it too.
        val late = TvEpisodeJumpLanding().apply { land(jump, "2-2", null, null) }
        late.focused("2-2")
        late.focused("2-1")
        late.focused("2-2")
        assertNull(late.active(null, rememberedKey = "2-2"))
    }

    @Test
    fun unfoldingAStackAnEdgeJumpLandedOnNeverMovesFocus() {
        val jump = TvEpisodeCarouselJump("2-9", revision = 1, requestFocus = true, direction = -1)
        // The season's gaps were in place: the backward jump lands on its trailing stack.
        val onStack = TvEpisodeJumpLanding().apply { land(jump, "gap-run:2-10", null, "3-1") }
        // The view model clears the jump once focus reaches the stack.
        onStack.focused("gap-run:2-10")
        assertNull(onStack.active(null, rememberedKey = "gap-run:2-10"))
        // Unfolding it makes the run's end Fold the season's last entry: focus stays put.
        assertNull(onStack.land(jump, "gap-run:2-10:end", rememberedKey = "gap-run:2-10", focusedKey = "gap-run:2-10"))

        // The same once a late stack took the landing from the episode.
        val relanded = TvEpisodeJumpLanding().apply {
            land(jump, "2-9", null, "3-1")
            land(jump, "gap-run:2-10", rememberedKey = "2-9", focusedKey = "2-9")
            // Unfolding takes an OK press on the stack, so focus reached it first.
            focused("gap-run:2-10")
        }
        assertNull(relanded.land(jump, "gap-run:2-10:end", rememberedKey = "gap-run:2-10", focusedKey = "gap-run:2-10"))
    }
}
