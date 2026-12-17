package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class TvStartInFlightTest {
    @Test
    fun `a newer load or an exit cancels the start the previous load is making`() = runTest {
        val starts = TvStartInFlight()
        val sent = mutableListOf<String>()
        val pathFound = CompletableDeferred<Unit>()
        val first = async {
            runCatching { starts.run { pathFound.await(); sent += "first" } }
        }
        runCurrent()

        starts.cancel()
        runCurrent()
        assertTrue(first.await().exceptionOrNull() is CancellationException, "the waiting start ends as cancelled")

        // The next start runs at once; the first one's wait ending later sends nothing.
        starts.run { sent += "second" }
        pathFound.complete(Unit)
        runCurrent()
        assertEquals(listOf("second"), sent)

        // Cancelling with nothing in flight is harmless.
        starts.cancel()
        assertEquals("third", starts.run { "third" })
    }
}
