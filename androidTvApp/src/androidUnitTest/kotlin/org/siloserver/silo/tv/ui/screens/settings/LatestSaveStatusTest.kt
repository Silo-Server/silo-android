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
        LatestSaveStatus<String>(scope = backgroundScope, setFailed = onFailed)

    @Test
    fun `an older write failing after a newer write of the same setting succeeded shows no error`() =
        runTest(UnconfinedTestDispatcher()) {
            var failed = false
            val saves = status { failed = it }
            val older = CompletableDeferred<Unit>()

            saves.save("sdr") { older.await() }
            saves.save("sdr") { }
            older.completeExceptionally(IOException("disk full"))

            assertFalse(failed)
        }

    @Test
    fun `a newer write of another setting does not hide a failed write`() = runTest(UnconfinedTestDispatcher()) {
        var failed = false
        val saves = status { failed = it }
        val sdr = CompletableDeferred<Unit>()

        saves.save("sdr") { sdr.await() }
        saves.save("hdr") { }
        sdr.completeExceptionally(IOException("disk full"))
        assertTrue(failed)

        saves.save("hdr") { }
        assertTrue(failed)

        saves.save("sdr") { }
        assertFalse(failed)
    }

    @Test
    fun `a successful reset clears the failures it overwrote`() = runTest(UnconfinedTestDispatcher()) {
        var failed = false
        val saves = status { failed = it }

        saves.save("sdr") { throw IOException("disk full") }
        assertTrue(failed)

        saves.save("reset", overwrites = setOf("sdr", "hdr")) { }
        assertFalse(failed)
    }

    @Test
    fun `settling a failed reset clears it and ignores its in-flight retry failing`() =
        runTest(UnconfinedTestDispatcher()) {
            var failed = false
            val saves = status { failed = it }

            saves.save("reset", overwrites = setOf("sdr")) { throw IOException("disk full") }
            saves.save("sdr") { }
            assertTrue(failed)

            saves.settle("reset")
            assertFalse(failed)

            val retry = CompletableDeferred<Unit>()
            saves.save("reset", overwrites = setOf("sdr")) { retry.await() }
            saves.settle("reset")
            retry.completeExceptionally(IOException("disk full"))
            assertFalse(failed)
        }
}
