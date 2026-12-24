package org.siloserver.silo.catalog

import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.network.ApiResult
import kotlin.test.*

class LibraryMediaScopeTest {
    private val movies = (1..20).map { SectionItem("film-$it", "movie", "Film $it") }

    /** Recently Added/Released report `total_count = len(items)` after `LIMIT item_limit`; a full slice proves nothing. */
    @Test fun fullInlineSliceRefillsEvenWhenTotalCountEqualsItsSize() = runTest {
        val row = ResolvedSection("recent", "recently_added", "Recent", itemLimit = 20, totalCount = 20, items = movies)
        var loads = 0
        val result = scopeLibrarySection(row, "series") {
            loads++
            ApiResult.Success(CatalogResponse(items = movies.map { BrowseItem(it.contentId, it.type, it.title) } +
                BrowseItem("show", "series", "Show")))
        }
        assertEquals(1, loads)
        assertEquals(listOf("show"), result.section.items.map { it.contentId })
        assertFalse(result.incomplete)
    }
}
