package org.siloserver.silo.model.book

import org.siloserver.silo.audiobook.buildAudiobookTimeline
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import kotlinx.serialization.json.jsonObject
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
    private val cards: List<BrowseItem> =
        ApiV2Fixtures.decode<CatalogPageWireV2>(ApiV2Fixtures.bodyObject("list_catalog_items_books")).items
    private val card = cards.first()

    @Test
    fun `a card of a book opens its edition and keeps its state on the book`() {
        assertEquals("book-ol-27448", card.contentId)
        assertEquals(OpenTarget("1840000000000000001", "audiobook"), card.openTarget)
        assertEquals("book-ol-27448", card.stateId)

        // Last open as an ebook. Without a reader, or among audiobooks, it is the audiobook it names beside that.
        val read = cards[1]
        assertEquals(OpenTarget("1840000000000000005", "ebook"), read.openTarget)
        assertEquals(OpenTarget("1840000000000000004", "audiobook"), read.asAudiobook().openTarget)
        assertEquals(28_800 to 0.1, read.asAudiobook().bookCard?.let { it.durationSeconds to it.progressRatio })
        assertEquals(card, card.asAudiobook())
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

    /** Such an ID is no title: nothing can be opened or saved with it. */
    @Test
    fun `an audiobook in an older server's work stands for itself`() {
        val body = """{"content_id":"audio-1","type":"audiobook","title":"Book","work_id":"work-1","work_title":"Book"}"""
        val card = SiloJson.decodeFromString<BrowseItem>(body)
        assertEquals("audio-1", card.stateId)
        assertNull(card.bookCard)
        assertEquals("audio-1", SiloJson.decodeFromString<SectionItem>(body).stateId)
        val detail = """{"content_id":"audio-1","type":"audiobook","title":"Book","work_id":"work-1","work_title":"Book","cast":[],"crew":[],"subtitles":[],"versions":[]}"""
        assertEquals("audio-1", ApiV2Fixtures.decode<ItemDetailReadV2>(SiloJson.parseToJsonElement(detail).jsonObject).toDomain().stateId)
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

    /** On a Continue Reading card the position is a share of a duration of 1, not seconds. */
    @Test
    fun `a Continue card tells its own length and progress`() {
        val listening = SectionItem("a", "audiobook", "Book", workId = "w", positionSeconds = 420.0, durationSeconds = 1_000.0)
        assertEquals(BookCard(listOf("audiobook"), "audiobook", durationSeconds = 1_000, progressRatio = 0.42), listening.bookCard)
        val reading = SectionItem("e", "ebook", "Book", workId = "w", positionSeconds = 0.33, durationSeconds = 1.0)
        assertEquals(BookCard(listOf("ebook"), "ebook", progressRatio = 0.33), reading.bookCard)
        assertNull(SectionItem("m", "movie", "Film").bookCard)
    }

    @Test
    fun `hiding audiobooks takes Continue Listening away and leaves everything else`() {
        fun row(type: String, vararg items: SectionItem) = ResolvedSection(type + items.size, type, "Row", items = items.toList())
        val audiobook = SectionItem("a", "audiobook", "Book", workId = "w")
        val movie = SectionItem("m", "movie", "Film")
        val book = SectionItem("w", "book", "Book")
        val rows = listOf(row("continue_watching", audiobook), row("continue_watching", audiobook, movie), row("recently_added", book))
        assertEquals(listOf(listOf("m"), listOf("w")), rows.withoutContinueListening().map { section -> section.items.map { it.contentId } })
    }
}
