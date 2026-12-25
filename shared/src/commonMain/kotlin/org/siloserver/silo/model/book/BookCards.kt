package org.siloserver.silo.model.book

import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.model.section.PLAYBACK_SECTION_TYPES
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.section.showsWholeList

/**
 * What a card says about its book, or null when it stands for none. A Continue
 * card is an edition with its book's title and cover: it tells its own length
 * and progress.
 */
val SectionItem.bookCard: BookCard? get() = book ?: editionCard(type, workId, positionSeconds, durationSeconds)
val BrowseItem.bookCard: BookCard? get() = book ?: editionCard(type, workId, positionSeconds, durationSeconds)

/**
 * The type that gives a card its shape. Books have upright covers, and so has
 * an edition in a Continue row, which shows its book's.
 */
val SectionItem.artworkType: String get() = if (bookCard != null) "book" else type
val BrowseItem.artworkType: String get() = if (bookCard != null) "book" else type

/**
 * This card for a device without a reader, or a list of audiobooks: that of a
 * book last open as an ebook plays and describes its audiobook instead.
 */
fun BrowseItem.asAudiobook(): BrowseItem =
    book?.audiobook?.let { copy(playContentId = it.contentId, book = book.describing(it)) } ?: this
fun SectionItem.asAudiobook(): SectionItem =
    book?.audiobook?.let { copy(playContentId = it.contentId, book = book.describing(it)) } ?: this

/** These cards in a list of one [mediaType]: among audiobooks a book is its audiobook. */
fun List<BrowseItem>.inListOf(mediaType: String?): List<BrowseItem> =
    if (mediaType == BookFormats.AUDIOBOOK) map { it.asAudiobook() } else this

private fun BookCard.describing(audiobook: BookCardAudiobook): BookCard = copy(
    format = BookFormats.AUDIOBOOK,
    durationSeconds = audiobook.durationSeconds,
    pageCount = null,
    progressRatio = audiobook.progressRatio,
    audiobook = null,
)

/** The card without anyone's place in the book: it was marked finished, or not. */
fun BookCard.withoutProgress(): BookCard = copy(progressRatio = null, audiobook = audiobook?.copy(progressRatio = null))

/** On a Continue Reading card the position is a share of a duration of 1. */
private fun editionCard(type: String, workId: String?, position: Double?, duration: Double?): BookCard? {
    if (workId.isNullOrBlank()) return null
    val format = when {
        isAudiobookItemType(type) -> BookFormats.AUDIOBOOK
        isBookLikeItemType(type) -> BookFormats.EBOOK
        else -> return null
    }
    val length = duration?.takeIf { it > 0 }
    return BookCard(
        formats = listOf(format),
        format = format,
        durationSeconds = length?.toInt()?.takeIf { format == BookFormats.AUDIOBOOK },
        progressRatio = if (length == null) null else position?.takeIf { it > 0 }?.let { (it / length).coerceIn(0.0, 1.0) },
    )
}

/**
 * These rows with Show Audiobooks off: nothing left to listen to in the rows of
 * what someone is in the middle of. A row left empty goes.
 */
fun List<ResolvedSection>.withoutContinueListening(): List<ResolvedSection> = mapNotNull { section ->
    if (section.sectionType !in PLAYBACK_SECTION_TYPES) return@mapNotNull section
    val kept = section.items.filterNot { isAudiobookItemType(it.type) }
    when {
        kept.size == section.items.size -> section
        kept.isEmpty() -> null
        else -> section.copy(items = kept, totalCount = if (section.showsWholeList) kept.size else section.totalCount)
    }
}
