package org.siloserver.silo.tv.ui.util

import org.siloserver.silo.catalog.needsReader
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.navigation.holdsEbooks
import org.siloserver.silo.model.navigation.holdsAudiobooks
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.book.openTarget
import org.siloserver.silo.model.book.bookCard
import org.siloserver.silo.model.book.asAudiobook
import org.siloserver.silo.model.book.OpenTarget
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.navigation.isAudiobookLikeLibraryType
import org.siloserver.silo.model.navigation.isEbookLikeLibraryType
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.viewmodel.ItemCollectionsRow
import kotlin.jvm.JvmName

/**
 * TV hides ebook-like content (no reader on TV) but keeps audiobooks.
 * Both predicates delegate to the shared reading taxonomy in MediaMode.kt
 * so the type sets cannot drift between platforms; only the TV-specific
 * hide/keep decision lives here.
 */
fun isTvHiddenMediaType(type: String?): Boolean = isEbookLikeLibraryType(type)

fun isAudiobookMediaType(type: String?): Boolean = isAudiobookLikeLibraryType(type)

/** An audiobook, or a book, which TV shows for its audiobooks alone: what Show Audiobooks turns off. */
fun isTvListeningType(type: String?): Boolean = isAudiobookMediaType(type) || isBookItemType(type)

val BrowseItem.isHiddenOnTv: Boolean get() = needsReader
val SectionItem.isHiddenOnTv: Boolean get() = needsReader
val UserLibrary.isHiddenOnTv: Boolean get() = holdsEbooks && !holdsAudiobooks

/** What a page of a library may be narrowed to: a mixed library's movies or series, or a books library's audiobooks. */
fun tvMediaScope(value: String?): String? = value?.takeIf { it in setOf("movie", "series", BookFormats.AUDIOBOOK) }

/** What a card says of its audiobook, also when its book was last open as an ebook. */
val BrowseItem.audiobookCard: BookCard? get() = asAudiobook().bookCard?.takeIf { it.format == BookFormats.AUDIOBOOK }
val SectionItem.audiobookCard: BookCard? get() = asAudiobook().bookCard?.takeIf { it.format == BookFormats.AUDIOBOOK }

/** What the remote's Play starts: of a book, its audiobook. A card that names none opens the page. */
val BrowseItem.tvPlayTarget: OpenTarget get() = asAudiobook().openTarget?.takeUnless { it.isReading } ?: OpenTarget(contentId, type)
val SectionItem.tvPlayTarget: OpenTarget get() = asAudiobook().openTarget?.takeUnless { it.isReading } ?: OpenTarget(contentId, type)

fun tvArtworkAspectRatioForMediaType(type: String?): Float? =
    if (isAudiobookMediaType(type)) 1f else null

@JvmName("browseItemsVisibleOnTv")
fun Iterable<BrowseItem>.visibleOnTv(): List<BrowseItem> =
    filterNot { it.isHiddenOnTv }

@JvmName("userLibrariesVisibleOnTv")
fun Iterable<UserLibrary>.visibleOnTv(): List<UserLibrary> =
    filterNot { it.isHiddenOnTv }

/**
 * Rows with something TV shows. A row of collections keeps its cards: they
 * name no media type, and Home drops ebook libraries' cards where it knows the
 * library's type.
 */
@JvmName("resolvedSectionsVisibleOnTv")
fun Iterable<ResolvedSection>.visibleOnTv(): List<ResolvedSection> =
    mapNotNull { section ->
        if (section.isCollectionRow) return@mapNotNull section.takeIf { it.collections.isNotEmpty() }
        val visibleItems = section.items.filterNot { it.isHiddenOnTv }
        section.takeIf { visibleItems.isNotEmpty() }?.copy(items = visibleItems)
    }

/**
 * Catalog `mediaType` to request when browsing a library of [type]. Returns
 * null for types that don't map to a known catalog media type (e.g. music/
 * audio) so the browse is scoped by `libraryId` alone instead of being wrongly
 * forced to "movie" — which previously hid every item in a music library.
 */
fun tvCatalogMediaTypeFor(type: String): String? = when (type.lowercase()) {
    "movie", "movies" -> "movie"
    "series", "shows", "tv" -> "series"
    // A books library can also hold ebooks, which stay out.
    "audiobook", "audiobooks", "books" -> "audiobook"
    else -> null
}

/**
 * A title page's collections row as TV shows it: a preview without reading
 * titles. A preview left with nothing shows its collection's card under
 * "Also in", so the collection can still be opened.
 */
fun ItemCollectionsRow.visibleOnTv(): ItemCollectionsRow = when (this) {
    is ItemCollectionsRow.AlsoIn -> this
    is ItemCollectionsRow.Preview -> {
        val shown = items.visibleOnTv()
        if (shown.isEmpty()) ItemCollectionsRow.AlsoIn(listOf(collection)) else copy(items = shown)
    }
}

/**
 * The collections row with only the server collections whose library TV
 * shows ([shownLibraryIds]; never an ebook library), as Home keeps them.
 * Personal collections always stay. Null when none is left.
 */
fun ItemCollectionsRow.withTvShownCollections(shownLibraryIds: Set<Int>): ItemCollectionsRow? {
    fun org.siloserver.silo.model.section.SectionCollectionCard.shown() =
        isUserCollection || libraryIdInt in shownLibraryIds
    return when (this) {
        is ItemCollectionsRow.Preview -> takeIf { collection.shown() }
        is ItemCollectionsRow.AlsoIn -> cards.filter { it.shown() }.takeIf { it.isNotEmpty() }?.let(ItemCollectionsRow::AlsoIn)
    }
}
