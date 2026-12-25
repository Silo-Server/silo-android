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
