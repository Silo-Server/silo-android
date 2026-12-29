package org.siloserver.silo.tv.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Everything TV plays from a card, a launcher tile, a link or On Deck gets its route here. */
class TvBookPlayRoutingTest {
    @Test
    fun `a book's ID opens its page and never a player`() {
        for (type in listOf("book", "BOOK", "ebook", "manga")) {
            assertEquals(
                TvRoute.ItemDetail("book-ol-27448", libraryId = 3).route,
                tvPlayDestinationFor(
                    itemType = type, contentId = "book-ol-27448", fileId = null, resumePositionSeconds = 9000.0, libraryId = 3,
                ),
            )
        }
    }

    @Test
    fun `its audiobook edition opens the audiobook player`() {
        assertEquals(
            TvRoute.AudiobookPlayer("1840000000000000001").route,
            tvPlayDestinationFor(itemType = "audiobook", contentId = "1840000000000000001", fileId = null),
        )
    }

    /** Otherwise the link would be sent again and again until the attempts run out. */
    @Test
    fun `a play link to a book has arrived on the book's page`() {
        assertTrue(
            tvPlaybackDeepLinkArrived(
                currentRoute = TvRoute.ItemDetail.ROUTE,
                currentContentId = "book-ol-27448",
                currentFileId = null, currentQuality = null, currentAudioTrackIndex = null, currentSubtitleTrackIndex = null,
                itemType = "book",
                contentId = "book-ol-27448",
                requested = TvPlaybackDeepLinkArgs(),
            ),
        )
    }
}
