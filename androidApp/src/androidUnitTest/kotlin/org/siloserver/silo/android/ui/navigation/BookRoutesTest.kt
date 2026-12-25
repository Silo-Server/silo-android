package org.siloserver.silo.android.ui.navigation

import org.siloserver.silo.android.ui.screens.home.sectionCardActions
import org.siloserver.silo.model.section.SectionItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BookRoutesTest {
    @Test
    fun `a Continue card of an edition opens its book on that edition`() {
        val edition = SectionItem(contentId = "edition-1", type = "audiobook", title = "Book", workId = "book-1")

        val route = continueWatchingDetailRoute(edition, libraryId = 4)
        assertEquals("book-1", route.substringAfter('/').substringBefore('?'))
        assertEquals(setOf("libraryId=4", "edition=edition-1"), route.substringAfter('?').split('&').toSet())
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

    @Test
    fun `the menu of a Continue card favorites its book and finishes its edition`() {
        val edition = SectionItem(contentId = "edition-1", type = "audiobook", title = "Book", workId = "book-1")
        val saved = mutableListOf<Pair<String, String>>()
        val menu = sectionCardActions(
            edition,
            libraryId = null,
            onSetWatched = { id, _ -> saved += "finished" to id },
            onToggleFavorite = { id, _ -> saved += "favorite" to id },
            onToggleWatchlist = { id, _ -> saved += "watchlist" to id },
            onRemoveFromHome = null,
        )

        menu.onToggleFavorite?.invoke(true)
        menu.onToggleWatchlist?.invoke(true)
        menu.onSetWatched?.invoke(true)

        assertEquals(listOf("favorite" to "book-1", "watchlist" to "book-1", "finished" to "edition-1"), saved)
    }
}
