package org.siloserver.silo.model.book

import org.siloserver.silo.audiobook.buildAudiobookTimeline
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.apiv2.ApiV2Fixtures
import org.siloserver.silo.network.apiv2.CatalogPageWireV2
import org.siloserver.silo.network.apiv2.ItemDetailReadV2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A book has no files. Its own ID in a player, the reader, a download or a
 * progress call plays nothing or, on Android TV, opens the video player.
 * The bodies are the server's own fixtures.
 */
class BookIdsTest {
    private val page: ItemDetail =
        ApiV2Fixtures.decode<ItemDetailReadV2>(ApiV2Fixtures.bodyObject("get_catalog_item_book")).toDomain()
    private val card: BrowseItem =
        ApiV2Fixtures.decode<CatalogPageWireV2>(ApiV2Fixtures.bodyObject("list_catalog_items_books")).items.single()

    @Test
    fun `a card of a book opens its edition and keeps its state on the book`() {
        assertEquals("book-ol-27448", card.contentId)
        assertEquals(OpenTarget("1840000000000000001", "audiobook"), card.openTarget)
        assertEquals("book-ol-27448", card.stateId)
    }

    @Test
    fun `a book that names no edition opens nothing, never itself`() {
        assertNull(card.copy(playContentId = null).openTarget)
        assertNull(card.copy(playContentId = "").openTarget)
        assertNull(card.copy(playContentId = card.contentId).openTarget)
        // An edition of an unknown kind has no player to go to.
        assertNull(card.copy(book = null).openTarget)
        assertNull(card.copy(book = BookCard(formats = listOf("scroll"), format = "scroll")).openTarget)
    }

    @Test
    fun `a Continue card plays by its own ID and is favorited as its book`() {
        val edition = SectionItem("1840000000000000001", "audiobook", "The Long Road", workId = "book-ol-27448")
        assertEquals(OpenTarget("1840000000000000001", "audiobook"), edition.openTarget)
        assertEquals("book-ol-27448", edition.stateId)
    }

    @Test
    fun `other titles keep one ID for everything`() {
        val movie = SectionItem("film-1", "movie", "Film")
        assertEquals(OpenTarget("film-1", "movie"), movie.openTarget)
        assertEquals("film-1", movie.stateId)
    }

    @Test
    fun `an edition's page carries the edition's ID to play and the book's for its state`() {
        val edition = page.asEdition(assertNotNull(page.edition("1840000000000000003")))
        assertEquals("1840000000000000003", edition.contentId)
        assertEquals("audiobook", edition.type)
        assertEquals("book-ol-27448", edition.stateId)
        assertEquals(5760.0, edition.userData?.positionSeconds)
        assertEquals(listOf(303), edition.versions.map { it.fileId })
        assertEquals(listOf("Sam Okoro"), edition.audiobook?.narrators?.map { it.name })

        val ebook = page.asEdition(assertNotNull(page.edition("1840000000000000002")))
        assertEquals("ebook", ebook.type)
        assertEquals(listOf("epub", "mobi"), ebook.versions.map { it.container })
        assertNull(ebook.audiobook)
    }

    @Test
    fun `an edition that is gone is not replaced for an action, only for showing the page`() {
        assertNull(page.edition("gone"))
        assertEquals("1840000000000000001", page.shownEdition("gone")?.contentId)
        assertEquals("1840000000000000002", page.shownEdition("1840000000000000002")?.contentId)
    }

    /** Chapter times count over all files; the player's timeline adds each file's start itself. */
    @Test
    fun `chapters of a second file land where the server put them`() {
        val edition = page.asEdition(assertNotNull(page.edition("1840000000000000001")))
        val timeline = assertNotNull(
            buildAudiobookTimeline(edition.versions, edition.audiobook?.totalDurationSeconds?.toDouble()),
        )
        assertEquals(listOf(0.0, 18000.0), timeline.tracks.map { it.startOffsetSeconds })
        assertEquals(listOf(0.0, 8400.0, 18000.0), timeline.chapters.map { it.startSeconds })
        assertEquals(36000.0, timeline.totalSeconds)
    }

    /** The saved page is what an offline phone opens. */
    @Test
    fun `a saved page keeps its editions and files`() {
        val saved = SiloJson.decodeFromString<ItemDetail>(SiloJson.encodeToString(ItemDetail.serializer(), page))
        assertEquals(page.book, saved.book)
        assertEquals(page.playContentId, saved.playContentId)
    }
}
