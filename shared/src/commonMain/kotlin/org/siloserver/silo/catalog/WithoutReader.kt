package org.siloserver.silo.catalog

import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogQueryRule
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.navigation.isEbookLikeLibraryType
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult

/*
 * Lists on a device without a reader, which Android TV is: they leave out what
 * only a reader could open. The server narrows a list where it can, so its
 * count is right too, and every page is checked here as well.
 */

/** Something only a reader could open: an ebook or comic, or a book without an audiobook. */
val BrowseItem.needsReader: Boolean get() = needsReader(type, book)
val SectionItem.needsReader: Boolean get() = needsReader(type, book)

private fun needsReader(type: String, book: BookCard?): Boolean =
    if (isBookItemType(type)) book?.hasAudiobook != true else isEbookLikeLibraryType(type)

/** Rules of a catalog query and how its groups combine. */
data class CatalogRules(val groups: List<CatalogQueryGroup> = emptyList(), val match: String? = null) {

    /**
     * These rules without what [needsReader] says, and without audiobooks unless
     * [listening]. Null when they can't be put into one query: "any" combines all
     * groups of a query, so a group that needs all its rules can't stay beside it.
     */
    fun withoutReader(listening: Boolean = true): CatalogRules? {
        val anyOfAll = match == "any" && groups.size > 1
        if (anyOfAll && groups.any { it.match != "any" && it.rules.size > 1 }) return null
        val own = if (anyOfAll) listOf(CatalogQueryGroup("any", groups.flatMap { it.rules })) else groups
        // These types also stand for the books that have one, except on an older server, which knows no books.
        val isAudiobook = CatalogQueryRule("type", "is", BookFormats.AUDIOBOOK)
        val isNoAudiobook = CatalogQueryRule("type", "is_not", BookFormats.AUDIOBOOK)
        val isNoEbook = CatalogQueryRule("type", "is_not", BookFormats.EBOOK)
        val books = if (listening) CatalogQueryGroup("any", listOf(isNoEbook, isAudiobook)) else CatalogQueryGroup("all", listOf(isNoEbook, isNoAudiobook))
        return CatalogRules(own + books + CatalogQueryGroup("all", listOf(CatalogQueryRule("type", "is_not", "manga"))), "all")
    }
}

/**
 * [read] from the cursor [from], and on past pages left with nothing to show: a
 * list without cards has nothing to scroll, so it would never ask for more.
 */
suspend fun <Page : Any, Cursor : Any> readPastEmptyPages(
    from: Cursor?,
    isEmpty: (Page) -> Boolean,
    next: (Page) -> Cursor?,
    read: suspend (Cursor?) -> ApiResult<Page>,
): ApiResult<Page> {
    var cursor = from
    while (true) {
        val result = read(cursor)
        val page = (result as? ApiResult.Success)?.data ?: return result
        cursor = next(page)?.takeIf { isEmpty(page) } ?: return result
    }
}
