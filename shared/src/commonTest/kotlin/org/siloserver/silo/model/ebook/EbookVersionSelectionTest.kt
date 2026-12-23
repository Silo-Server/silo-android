package org.siloserver.silo.model.ebook

import org.siloserver.silo.model.catalog.FileVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EbookVersionSelectionTest {
    @Test
    fun choosesRequestedSupportedFileFirst() {
        val versions = listOf(
            FileVersion(fileId = 1, fileName = "book.pdf", container = "pdf"),
            FileVersion(fileId = 2, fileName = "book.epub", container = "epub"),
        )

        assertEquals(1, chooseEbookVersion(versions, requestedFileId = 1)?.fileId)
    }

    @Test
    fun externalOnlyEbookFormatsAreNotChosenForInAppReading() {
        val versions = listOf(
            FileVersion(fileId = 1, fileName = "book.mobi", container = "mobi"),
            FileVersion(fileId = 2, fileName = "book.cbr", container = "cbr"),
            FileVersion(fileId = 3, fileName = "book.azw3", container = "azw3"),
        )

        assertNull(chooseEbookVersion(versions, requestedFileId = null))
        assertNull(chooseEbookVersion(versions, requestedFileId = 2))
    }
}
