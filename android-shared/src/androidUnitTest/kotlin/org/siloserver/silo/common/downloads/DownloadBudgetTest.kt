package org.siloserver.silo.common.downloads

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadBudgetTest {
    @Test
    fun concurrentDownloadsShareSpaceAndCountResumedBytesOnce() {
        val budget = DownloadBudget()
        val first = budget.Transfer()
        val next = budget.Transfer()
        assertTrue(first.allows(100, 60, 20, 0) { 40 })
        assertFalse(next.allows(100, 21, 0, 0) { 40 })
        first.didWrite(35)
        assertTrue(next.allows(100, 20, 0, 0) { 55 })
        first.close()
        assertTrue(next.allows(100, 20, 0, 20) { 80 })
    }
}
