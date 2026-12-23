package org.siloserver.silo.tv.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * When a repeated Play is dropped: only while the entry that exact request
 * created is still on top. Too loose starts a second session, too strict makes
 * Play do nothing.
 */
class TvItemDetailNavigationTest {

    @Test
    fun `the identical request on the same entry is suppressed`() {
        val destination = TvRoute.Player(contentId = "movie-a").route
        assertEquals(
            TvPlaybackNavAction.Suppress,
            tvPlaybackNavAction(
                currentRoute = TvRoute.Player.ROUTE,
                currentEntryId = "entry-1",
                lastPlaybackNavigation = TvPlaybackNavigation(destination, "entry-1"),
                destination = destination,
            ),
            "a double Select must not start a second session on the same title",
        )
    }

    /**
     * The case that broke every weaker key: cast and auto-advance navigate
     * without going through the helper, and can put up the SAME title with
     * different arguments (an auto-advance handoff, another file). Keying on
     * route + content id suppressed the user's real request; keying on the entry
     * the request produced does not, because those paths pop and push, so the id
     * differs. (Watch Together used to belong on this list; it now routes
     * through the helper precisely because it single-topped the player entry in
     * place, preserving the id.)
     */
    @Test
    fun `a bypass path putting up the same title does not suppress`() {
        val destination = TvRoute.Player(contentId = "movie-a").route
        assertEquals(
            TvPlaybackNavAction.ReplaceCurrentPlayer,
            tvPlaybackNavAction(
                currentRoute = TvRoute.Player.ROUTE,
                // A cast launch replaced our entry with its own for the same title.
                currentEntryId = "entry-2",
                lastPlaybackNavigation = TvPlaybackNavigation(destination, "entry-1"),
                destination = destination,
            ),
        )
    }

    /**
     * The case that made the previous key unsound: replacing a Watch Together
     * player for the SAME title with a solo request, where the navigation is
     * dropped during teardown. Confirming arrival on route + content id alone
     * would adopt the untouched Watch Together entry as ours, and the retry
     * would then be suppressed — the user presses Play and nothing happens.
     */
    @Test
    fun `a dropped navigation records nothing even when the same title is up`() {
        assertNull(
            tvRecordedPlaybackNavigation(
                destination = TvRoute.Player(contentId = "movie-a").route,
                contentId = "movie-a",
                entryIdBefore = "entry-1",
                // Unchanged: navigate() was dropped.
                arrivedEntryId = "entry-1",
                arrivedContentId = "movie-a",
            ),
        )
    }
}
