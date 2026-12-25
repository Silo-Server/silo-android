package org.siloserver.silo.catalog

import org.siloserver.silo.model.book.asAudiobook
import org.siloserver.silo.model.book.BookFormats
import kotlinx.serialization.encodeToString
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.catalog.isBookItemType
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.apiv2.CatalogContinuationV2

/** What a library page can be narrowed to; see [matchesLibraryMediaScope]. */
val LIBRARY_MEDIA_SCOPES: Set<String> = setOf("movie", "series", "audiobook", "ebook")

/**
 * Whether a title belongs to what its library is narrowed to: a mixed
 * library's `movie` or `series` side, or the `audiobook` or `ebook` format of a
 * books library, where a book counts for each format it has ([bookFormats]).
 */
private fun matchesLibraryMediaScope(type: String, scope: String?, bookFormats: List<String>): Boolean = when (scope) {
    "movie" -> type.trim().lowercase() in setOf("movie", "movies", "film")
    "series" -> type.trim().lowercase() in setOf("series", "show", "shows", "tv", "episode")
    "audiobook", "ebook" -> type.trim().lowercase() == scope || isBookItemType(type) && scope in bookFormats
    else -> true
}

fun SectionItem.matchesLibraryMediaScope(scope: String?): Boolean =
    matchesLibraryMediaScope(type, scope, book?.formats.orEmpty())

fun BrowseItem.matchesLibraryMediaScope(scope: String?): Boolean =
    matchesLibraryMediaScope(type, scope, book?.formats.orEmpty())

data class ScopedLibrarySection(
    val section: ResolvedSection,
    val incomplete: Boolean = false,
    /** [incomplete] because the server didn't answer, so asking again may fill it. */
    val refillFailed: Boolean = false,
)

/**
 * Section sources reject type overlays. Page their original order and filter locally.
 * Shelves with profile overrides keep their scoped inline slice: a refill would page the admin definition.
 */
suspend fun scopeLibrarySection(
    section: ResolvedSection,
    mediaScope: String?,
    loadPage: suspend (CatalogContinuationV2?) -> ApiResult<CatalogResponse>,
): ScopedLibrarySection {
    // A row of collections has no titles to scope: its cards are collections.
    if (mediaScope == null || section.isCollectionRow) return ScopedLibrarySection(section)
    val initial = section.items.filter { it.matchesLibraryMediaScope(mediaScope) }
    val target = (section.itemLimit.takeIf { it > 0 } ?: section.items.size.coerceAtLeast(20)).coerceAtMost(100)
    // An incomplete slice never learned how long the scoped list is, so it keeps the server's count
    // rather than claim its own cards are the whole list (which would drop a playback row's "Explore all").
    fun result(items: List<SectionItem>, incomplete: Boolean = false): ScopedLibrarySection {
        val count = if (incomplete) section.totalCount else items.size.coerceAtMost(target)
        val cards = items.take(target).let { if (mediaScope == BookFormats.AUDIOBOOK) it.map(SectionItem::asAudiobook) else it }
        return ScopedLibrarySection(section.copy(items = cards, totalCount = count), incomplete)
    }
    if (initial.size >= target) return result(initial)
    // Recently Added/Released report total_count = len(items) after LIMIT item_limit, so the count only
    // proves "more" when it exceeds the slice. Only an under-filled slice proves the shelf is exhausted.
    val exhausted = section.totalCount <= section.items.size &&
        section.itemLimit > 0 && section.items.size < section.itemLimit
    if (exhausted) return result(initial)
    // The catalog section source pages the stored admin definition, not the profile-resolved one, so a
    // customized or profile-added shelf cannot be refilled without dropping the profile's overrides.
    if (section.customized || section.isCustom) return result(initial, incomplete = true)

    val originals = section.items.associateBy { it.contentId }
    val visible = linkedMapOf<String, SectionItem>()
    var continuation: CatalogContinuationV2? = null
    repeat(8) {
        when (val page = loadPage(continuation)) {
            is ApiResult.Success -> {
                page.data.items.filter { it.matchesLibraryMediaScope(mediaScope) }.forEach { item ->
                    visible.putIfAbsent(item.contentId, originals[item.contentId]
                        ?: SiloJson.decodeFromString<SectionItem>(SiloJson.encodeToString(item)))
                }
                // Inline items come first: a changing shelf (Random) can page a sample without them, and
                // they are the start of an ordered shelf anyway, so the trim to target never evicts them.
                // They also count toward the target, so a page that completes the shelf ends the paging.
                val merged = (initial + visible.values).distinctBy { it.contentId }
                if (merged.size >= target || !page.data.hasMore) return result(merged)
                val next = page.data.continuation
                if (next == null || next === continuation || page.data.items.isEmpty())
                    return result(merged, true)
                continuation = next
            }
            else -> return result((initial + visible.values).distinctBy { it.contentId }, true).copy(refillFailed = true)
        }
    }
    return result((initial + visible.values).distinctBy { it.contentId }, true)
}
