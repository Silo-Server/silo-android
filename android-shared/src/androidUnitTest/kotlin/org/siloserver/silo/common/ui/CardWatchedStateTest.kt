package org.siloserver.silo.common.ui

import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.MediaItemUserState
import kotlin.test.Test
import kotlin.test.assertEquals

class CardWatchedStateTest {
    private val unwatched = BrowseItem(
        contentId = "episode",
        type = "episode",
        title = "Episode",
        userState = MediaItemUserState(played = false),
    )
    private val card = CardWatchedState(unwatched)
    private val played get() = card.shown.userState?.played

    @Test
    fun twoFailedChangesGoBackToTheServersState() {
        card.onChanged(true)
        card.onChanged(false)
        // The first write fails while the second is current, so only that one reports.
        card.onLatestWriteFailed()
        assertEquals(false, played)
        assertEquals(unwatched, card.shown)
    }

    @Test
    fun aFailedChangeGoesBackToAnEarlierOneThatSucceededBeforeOrAfterIt() {
        card.onChanged(true)
        card.onChanged(false)
        card.onLatestWriteFailed()
        card.onWriteSucceeded(true)
        assertEquals(true, played)

        card.onChanged(false)
        assertEquals(false, played)
        card.onLatestWriteFailed()
        assertEquals(true, played)
    }
}
