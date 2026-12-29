package org.siloserver.silo.model.catalog

/**
 * Predicates over [ItemDetail.type] (catalog item types, always singular)
 * so detail screens stop hand-spelling type literals. Library-level
 * taxonomy (plural forms, `reading`, mode mapping) lives in
 * model/navigation/MediaMode.kt.
 */
private val bookLikeItemTypes = setOf(
    "ebook",
    "comic",
    "manga",
)

private fun normalizedItemType(type: String?): String? =
    type?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

fun isAudiobookItemType(type: String?): Boolean =
    normalizedItemType(type) == "audiobook"

/**
 * A book: one title whose audiobooks and ebooks are its editions, items of
 * their own. It has no files, so it is neither an audiobook nor something to
 * read, and its ID never goes to a player (model/book/BookIds.kt).
 */
fun isBookItemType(type: String?): Boolean =
    normalizedItemType(type) == "book"

fun isEpisodeItemType(type: String?): Boolean =
    normalizedItemType(type) == "episode"

/** A local trailer, featurette or other extra of a movie or series. */
fun isExtraItemType(type: String?): Boolean =
    normalizedItemType(type) == "extra"

private val tvItemTypes = setOf(
    "series",
    "season",
    "episode",
)

fun isTvItemType(type: String?): Boolean =
    normalizedItemType(type) in tvItemTypes

/** Something the reader opens. A book is not: its ebook edition is. */
fun isBookLikeItemType(type: String?): Boolean =
    normalizedItemType(type) in bookLikeItemTypes

/**
 * Reading types for display only (the missing-artwork mark), which also
 * accepts the plurals some servers send. Routing stays on
 * [isBookLikeItemType], which takes the singular catalog types.
 */
private val bookDisplayTypes = bookLikeItemTypes + setOf(
    "book",
    "books",
    "ebooks",
    "comics",
)

fun isBookDisplayType(type: String?): Boolean =
    normalizedItemType(type) in bookDisplayTypes

private val podcastItemTypes = setOf(
    "podcast",
    "podcasts",
)

fun isPodcastItemType(type: String?): Boolean =
    normalizedItemType(type) in podcastItemTypes
