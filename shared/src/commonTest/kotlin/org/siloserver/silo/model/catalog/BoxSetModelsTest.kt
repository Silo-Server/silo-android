package org.siloserver.silo.model.catalog

import kotlin.test.*

class BoxSetModelsTest {
    private val boxSet = CatalogBoxSet("1241", "3", "Harry Potter Collection", movieCount = 8, firstYear = 2001, lastYear = 2011)

    /** Search lists key their cards by content id, so two equal ids crash the grid. */
    @Test fun searchCardsOfOneCollectionInTwoLibrariesStayDistinct() {
        val first = boxSet.toSearchCard()
        val second = boxSet.copy(libraryId = "9").toSearchCard()
        assertNotEquals(first.contentId, second.contentId)
        assertEquals(boxSet, first.boxSetCard)
        assertEquals(BOX_SET_TYPE, first.type)
    }
}
