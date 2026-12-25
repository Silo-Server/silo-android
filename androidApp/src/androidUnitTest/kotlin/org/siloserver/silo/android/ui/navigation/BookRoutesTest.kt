package org.siloserver.silo.android.ui.navigation

import org.siloserver.silo.model.section.SectionItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BookRoutesTest {
    @Test
    fun `a Continue card of an edition opens its book on that edition`() {
        val edition = SectionItem(contentId = "edition-1", type = "audiobook", title = "Book", workId = "book-1")

        assertEquals(
            Route.ItemDetail("book-1", libraryId = 4, edition = "edition-1").route,
            continueWatchingDetailRoute(edition, libraryId = 4),
        )
        // An older server names no book: the audiobook has its own page.
        assertEquals(Route.ItemDetail("edition-1").route, continueWatchingDetailRoute(edition.copy(workId = null)))
    }

    @Test
    fun `only a play link to a known video opens the video player`() {
        assertEquals(Route.AudiobookPlayer("edition-1").route, otherPlayRoute("edition-1", "audiobook"))
        for (type in listOf("book", "ebook", null)) {
            assertEquals(Route.ItemDetail("title-1").route, otherPlayRoute("title-1", type))
        }
        for (type in listOf("movie", "episode")) assertNull(otherPlayRoute("title-1", type))
    }
}
