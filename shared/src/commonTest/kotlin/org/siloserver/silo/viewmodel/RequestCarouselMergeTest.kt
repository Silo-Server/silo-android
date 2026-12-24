package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.request.RequestDiscoverySection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Mirrors silo-apple's RequestCarouselMerge — Apple is authoritative. */
class RequestCarouselMergeTest {

    private fun page(totalPages: Int, nextPage: Int? = null) =
        RequestDiscoverySection(key = "r", title = "R", totalPages = totalPages, nextPage = nextPage)

    @Test
    fun seeAllPagesFollowTheServersCursor() {
        // Numbered pages up to the total.
        assertEquals(2, nextDiscoverRowPage(page(3), lastPage = 1))
        assertNull(nextDiscoverRowPage(page(3), lastPage = 3))
        // A cursor jumps past pages the server already read.
        assertEquals(4, nextDiscoverRowPage(page(40, nextPage = 4), lastPage = 1))
        // A page that read one source page, after cursor pages: page + 1.
        assertEquals(10, nextDiscoverRowPage(page(40), lastPage = 9))
        // A cursor past the last page: the read used the row up.
        assertNull(nextDiscoverRowPage(page(2, nextPage = 3), lastPage = 1))
    }
}
