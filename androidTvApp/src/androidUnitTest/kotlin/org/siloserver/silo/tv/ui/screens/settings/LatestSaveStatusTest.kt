package org.siloserver.silo.tv.ui.screens.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LatestSaveStatusTest {

    private fun TestScope.status(onFailed: (Boolean) -> Unit) =
        LatestSaveStatus(scope = backgroundScope, setFailed = onFailed)

    @Test
    fun `an older write failing after a newer one succeeded shows no error`() = runTest(UnconfinedTestDispatcher()) {
        var failed = false
        val saves = status { failed = it }
        val older = CompletableDeferred<Unit>()

        saves.save { older.await() }
        saves.save { }
        older.completeExceptionally(IOException("disk full"))

        assertFalse(failed)
    }

    @Test
    fun `the newest write failing shows the error and the next change clears it`() = runTest(UnconfinedTestDispatcher()) {
        var failed = false
        val saves = status { failed = it }
        val newer = CompletableDeferred<Unit>()

        saves.save { }
        saves.save { newer.await() }
        newer.completeExceptionally(IOException("disk full"))
        assertTrue(failed)

        saves.save { }
        assertFalse(failed)
    }
}
