package org.siloserver.silo.tv.ui.screens.detail

import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.ItemVideo
import org.siloserver.silo.model.catalog.trailerRailEntries
import kotlin.test.Test
import kotlin.test.assertEquals

class TvDetailMetadataTest {
    @Test
    fun trailerEntriesDeduplicateProviderKeysUsedByTheRail() {
        // The key is the LazyRow item key: a duplicate crashes the page.
        val duplicate = ItemVideo(kind = "trailer", site = "youtube", siteKey = "abc")
        val detail = ItemDetail(
            contentId = "m1",
            type = "movie",
            title = "Movie",
            videos = listOf(duplicate, duplicate.copy(name = "Duplicate")),
        )

        assertEquals(
            listOf("remote:youtube:abc"),
            trailerRailEntries(detail).map { it.key },
        )
    }
}
