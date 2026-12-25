package org.siloserver.silo.repository.port

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EbookLocalProgressTest {
    /** Reading resumes from the newer of the two places, so what was read elsewhere since is not lost. */
    @Test
    fun `a place read here counts only while the server has none that is newer`() {
        val readHere = EbookLocalProgress(location = "page:3", progress = 0.3, readAtMs = 1_767_225_600_000) // 2026-01-01T00:00:00Z

        assertTrue(readHere.isNewerThan("2025-12-31T23:59:59Z"))
        assertTrue(readHere.isNewerThan(null))
        assertFalse(readHere.isNewerThan("2026-01-01T00:00:01Z"))
        // Saved before this device kept the time.
        assertFalse(readHere.copy(readAtMs = 0).isNewerThan("2020-01-01T00:00:00Z"))
    }
}
