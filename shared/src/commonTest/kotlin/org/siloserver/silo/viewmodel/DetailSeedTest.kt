package org.siloserver.silo.viewmodel

import org.siloserver.silo.model.catalog.BrowseItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DetailSeedTest {
    @AfterTest
    fun clearPendingTap() {
        DetailSeeds.take("")
    }

    @Test
    fun aTapMadeBeforeAnIdentityChangeSeedsNothing() {
        val generation = MutableStateFlow(1L)
        DetailSeeds.bindIdentity(generation)
        DetailSeeds.offer(BrowseItem(contentId = "movie-1", type = "movie", title = "Prometheus"))
        generation.value = 2L
        assertNull(DetailSeeds.take("movie-1"))

        DetailSeeds.offer(BrowseItem(contentId = "movie-1", type = "movie", title = "Prometheus"))
        assertEquals("Prometheus", DetailSeeds.take("movie-1")?.title)
    }
}
