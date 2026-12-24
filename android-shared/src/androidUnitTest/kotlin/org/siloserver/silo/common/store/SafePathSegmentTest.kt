package org.siloserver.silo.common.store

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SafePathSegmentTest {

    @Test
    fun `unsafe identity segment is encoded without path separators`() {
        val encoded = safePathSegment("../other")

        assertEquals("~Li4vb3RoZXI", encoded)
        assertNotEquals("../other", encoded)
        assertTrue(encoded.startsWith("~"))
        assertTrue('/' !in encoded)
        assertTrue('\\' !in encoded)
        assertNotEquals(".", safePathSegment("."))
        assertNotEquals("..", safePathSegment(".."))
    }
}
