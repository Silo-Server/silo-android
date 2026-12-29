package org.siloserver.silo.model.book

import kotlinx.serialization.Serializable
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem

/*
 * The one place that decides which ID a call about a title gets.
 *
 * | Call | ID |
 * | --- | --- |
 * | a player, the reader, a download, a progress call | [OpenTarget.contentId]: an edition's |
 * | favorites, watchlist, rating, collections, Not Interested, the title's page | [stateId]: the book's |
 * | watched and finished | the `contentId` of what is marked: a card's own, on a book's page the selected edition's |
 *
 * For a title that is no book, all three are its own ID.
 */

/** Something with files: what a player, the reader, a download or a progress call works on. Never a book. */
data class OpenTarget(val contentId: String, val type: String) {
    val isAudiobook: Boolean get() = isAudiobookItemType(type)
    /** Opens in the reader, which only phones and tablets have. */
    val isReading: Boolean get() = isBookLikeItemType(type)
    /** Belongs in the video player. */
    val isVideo: Boolean get() = !isAudiobook && !isReading
}

/**
 * What a title opens as. A book opens as the edition [playContentId] names.
 * Null when it names none the viewer may open: there is nothing to play, and
 * its own ID must never be used instead.
 */
fun openTarget(contentId: String, type: String, playContentId: String?, bookFormat: String?): OpenTarget? {
    if (!isBookItemType(type)) return OpenTarget(contentId, type)
    val edition = playContentId?.takeIf { it.isNotBlank() && it != contentId } ?: return null
    val format = bookFormat?.takeIf { it == BookFormats.AUDIOBOOK || it == BookFormats.EBOOK } ?: return null
    return OpenTarget(edition, format)
}

val BrowseItem.openTarget: OpenTarget? get() = openTarget(contentId, type, playContentId, book?.format)
val SectionItem.openTarget: OpenTarget? get() = openTarget(contentId, type, playContentId, book?.format)

/**
 * The ID a title's own state is kept under. A Continue card is an edition: it
 * plays by its own ID, while its favorite, watchlist entry and page are its
 * book's.
 */
val BrowseItem.stateId: String get() = bookId ?: contentId
val SectionItem.stateId: String get() = bookId ?: contentId
val ItemDetail.stateId: String get() = workId ?: contentId

/**
 * The book an audiobook or ebook belongs to. An older server groups them in
 * works of its own, which nothing can be saved for or opened by: it sends the
 * work's title beside such an ID.
 */
val BrowseItem.bookId: String? get() = bookId(workId, workTitle)
val SectionItem.bookId: String? get() = bookId(workId, workTitle)
internal fun bookId(workId: String?, workTitle: String?): String? = workId?.takeIf { it.isNotBlank() && workTitle == null }

/** What a card says of the whole book it marks finished or unread. */
@Serializable
data class MarkedBook(
    /**
     * The library it is shown in: the server may keep its versions to that one.
     * Older servers refuse this, but they have no books either.
     */
    val libraryId: Int? = null,
    /** The ebook it opens: a page of it that still waits to be sent goes with an unread mark. */
    val ebookId: String? = null,
)

/** This card as the mark of a book, shown in [libraryId]; null for anything else, also for an edition. */
fun BrowseItem.markedBook(libraryId: Int?): MarkedBook? = markedBook(type, openTarget, libraryId)

/** The card of [itemId] in these rows, as the mark of a book. */
fun List<ResolvedSection>.markedBook(itemId: String, libraryId: Int? = null): MarkedBook? =
    firstNotNullOfOrNull { row -> row.items.firstOrNull { it.contentId == itemId } }?.let { markedBook(it.type, it.openTarget, libraryId) }

private fun markedBook(type: String, opens: OpenTarget?, libraryId: Int?): MarkedBook? =
    if (isBookItemType(type)) MarkedBook(libraryId, opens?.takeIf { it.isReading }?.contentId) else null
