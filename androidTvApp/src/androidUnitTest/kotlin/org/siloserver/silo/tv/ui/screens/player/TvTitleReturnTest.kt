package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TvTitleReturnTest {
    private fun title(id: String, position: Double = 100.0) =
        TvTitleReturn(contentId = id, itemType = "episode", fileId = 1, libraryId = null, position = position, title = id)

    @Test
    fun aSecondWrongPickStillLeadsBackToTheFirstTitle() {
        val returns = TvTitleReturns()
        returns.picked(title("e1", 640.0), next = "e3")
        assertNull(returns.whilePlaying("e1"))
        assertEquals(640.0, returns.whilePlaying("e3")?.position)

        returns.picked(title("e3", 4.0), next = "e4")
        assertEquals(title("e1", 640.0), returns.whilePlaying("e4"))

        returns.picked(title("e4", 2.0), next = "e1")
        assertNull(returns.offer.value, "The viewer is back already")
    }

    @Test
    fun anOldOfferDoesNotTakeTheNewOneAway() {
        val returns = TvTitleReturns()
        returns.picked(title("e1"), next = "e3")
        val old = returns.offer.value!!
        returns.picked(title("e3"), next = "e4")
        returns.clear(old)
        assertEquals("e1", returns.whilePlaying("e4")?.contentId)
        returns.clear(returns.offer.value!!)
        returns.picked(title("e4"), next = "e5")
        assertEquals("e4", returns.whilePlaying("e5")?.contentId)
    }

    @Test
    fun aPickThatNeverPlayedIsNotOfferedLater() {
        var now = 0L
        val returns = TvTitleReturns(now = { now })
        returns.picked(title("e1"), next = "e2")
        now = 10 * 60_000L
        assertNull(returns.whilePlaying("e2"), "Opening that episode later is no mistake")

        returns.picked(title("e1"), next = "e2")
        now += 20_000L
        assertEquals("e1", returns.whilePlaying("e2")?.contentId)
        now += 10 * 60_000L
        assertEquals("e1", returns.whilePlaying("e2")?.contentId, "Once it plays, its own timer takes it back")
    }

    @Test
    fun anotherViewerIsNotOfferedTheWayBack() {
        var profile = "a"
        val returns = TvTitleReturns(owner = { profile })
        returns.picked(title("e1"), next = "e2")
        profile = "b"
        assertNull(returns.whilePlaying("e2"))
    }

    @Test
    fun theChaptersReadyAreTheOnesTheRowOpensWith() {
        assertEquals(0..6, chaptersOnScreen(0, 30))
        assertEquals(7..13, chaptersOnScreen(10, 30))
        assertEquals(23..29, chaptersOnScreen(29, 30))
        assertEquals(0..0, chaptersOnScreen(-1, 1))
    }
}
