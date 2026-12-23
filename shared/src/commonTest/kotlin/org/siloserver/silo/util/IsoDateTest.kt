package org.siloserver.silo.util

import kotlin.test.Test
import kotlin.test.assertEquals

class IsoDateTest {

    @Test
    fun `plusDays crosses month leap and year boundaries`() {
        assertEquals("2024-02-29", IsoDate.plusDays("2024-02-28", 1))
        assertEquals("2026-01-05", IsoDate.plusDays("2025-12-29", 7))
        assertEquals("2025-12-29", IsoDate.plusDays("2026-01-05", -7))
    }
}
