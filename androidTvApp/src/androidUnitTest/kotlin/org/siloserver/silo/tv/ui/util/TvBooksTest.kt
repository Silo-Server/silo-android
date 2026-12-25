package org.siloserver.silo.tv.ui.util

import org.siloserver.silo.model.book.BookCardAudiobook
import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.model.book.BookDetail
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.ebook.MediaRelatedItem
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.tv.ui.navigation.TvRoute
import org.siloserver.silo.tv.ui.navigation.tvPlayDestinationFor
import org.siloserver.silo.tv.ui.screens.detail.audiobookRailItems
import org.siloserver.silo.tv.ui.screens.home.TvContinueWatchingDetailTarget
import org.siloserver.silo.tv.ui.screens.home.tvContinueWatchingDetailTarget
import org.siloserver.silo.tv.ui.shell.TvLibraryTabType
import org.siloserver.silo.tv.watchnext.WatchNextProgramMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** TV has no reader: it shows the audiobooks of a book and nothing else of it. */
class TvBooksTest {
    private fun book(vararg formats: String, opens: String = formats.first()) = SectionItem(
        contentId = "book-1",
        type = "book",
        title = "Book",
        posterUrl = "https://example.com/cover.jpg",
        playContentId = "edition-of-$opens",
        book = BookCard(formats = formats.toList(), format = opens),
    )

    private fun library(vararg formats: String) =
        UserLibrary(id = 1, name = "Library", type = "books", bookFormats = formats.toList())

    @Test
    fun `books without an audiobook stay out of every list`() {
        val shown = listOf(book("audiobook"), book("audiobook", "ebook", opens = "ebook"))
        val hidden = listOf(book("ebook"), book("ebook").copy(type = "ebook"), book("ebook").copy(book = null))

        assertEquals(shown, (shown + hidden).filterNot { it.isHiddenOnTv })
    }

    @Test
    fun `Play on a card starts its audiobook and otherwise opens the book's page`() {
        fun play(card: SectionItem) = card.tvPlayTarget.let { tvPlayDestinationFor(it.type, it.contentId, fileId = null) }

        assertEquals(TvRoute.AudiobookPlayer("edition-of-audiobook").route, play(book("audiobook", "ebook")))
        // Last open as an ebook: the card names its audiobook beside that, with its own length and progress.
        val read = book("audiobook", "ebook", opens = "ebook")
        val beside = read.copy(book = read.book?.copy(progressRatio = 0.4, audiobook = BookCardAudiobook("recording-1", 28_800, 0.1)))
        assertEquals(TvRoute.AudiobookPlayer("recording-1").route, play(beside))
        assertEquals(28_800 to 0.1, beside.audiobookCard?.let { it.durationSeconds to it.progressRatio })
        assertEquals(TvRoute.ItemDetail("book-1").route, play(read))
        assertEquals(TvRoute.ItemDetail("book-1").route, play(book("audiobook").copy(playContentId = null)))
    }

    @Test
    fun `a books library is under Audiobooks when it holds one, showing only its audiobooks`() {
        val tabs = { library: UserLibrary -> TvLibraryTabType.entries.filter { it.matches(library) } }

        assertEquals(listOf(TvLibraryTabType.Audiobooks), tabs(library("audiobook", "ebook")))
        assertEquals("audiobook", TvLibraryTabType.Audiobooks.mediaScope(library("audiobook", "ebook")))
        assertEquals(listOf(TvLibraryTabType.Audiobooks), tabs(library("audiobook")))
        assertEquals(emptyList(), tabs(library("ebook")))
        assertEquals(listOf(library("audiobook")), listOf(library("audiobook"), library("ebook")).visibleOnTv())
    }

    @Test
    fun `the rails of a book's page open books that have an audiobook`() {
        val related = listOf(
            MediaRelatedItem(contentId = "book-2", title = "Heard", durationSeconds = 3600),
            MediaRelatedItem(contentId = "book-3", title = "Read only"),
        )
        val page = ItemDetail(contentId = "edition-1", type = "audiobook", title = "Book")

        assertEquals(
            listOf("book-2" to "book"),
            audiobookRailItems(page.copy(book = BookDetail()), related).map { it.contentId to it.type },
        )
        // On an older server these are audiobooks, and their length is not known.
        assertEquals(
            listOf("book-2" to "audiobook", "book-3" to "audiobook"),
            audiobookRailItems(page, related).map { it.contentId to it.type },
        )
    }

    @Test
    fun `a Continue card opens its book on its own recording`() {
        val card = SectionItem(contentId = "edition-1", type = "audiobook", title = "Book", workId = "book-1")

        assertEquals(TvContinueWatchingDetailTarget("book-1", edition = "edition-1"), card.tvContinueWatchingDetailTarget())
        // An older server names no book: the audiobook has its own page.
        assertEquals(TvContinueWatchingDetailTarget("edition-1"), card.copy(workId = null).tvContinueWatchingDetailTarget())
    }

    @Test
    fun `the launcher gets a tile for an audiobook and none for something to read`() {
        val audiobook = SectionItem(
            contentId = "edition-1", type = "audiobook", title = "Book", workId = "book-1",
            posterUrl = "https://example.com/cover.jpg", positionSeconds = 60.0, durationSeconds = 3600.0,
        )

        assertEquals("silo://play/edition-1?type=audiobook", WatchNextProgramMapper.map(audiobook, "continue_watching")?.intentUri)
        assertNull(WatchNextProgramMapper.map(audiobook.copy(type = "ebook"), "continue_watching"))
        assertNull(WatchNextProgramMapper.map(book("audiobook"), "next_up"))
    }
}
