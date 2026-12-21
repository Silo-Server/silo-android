package org.siloserver.silo.common.remote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.apiv2.RemoteStart
import kotlin.test.Test
import kotlin.test.assertEquals

class RemotePresentationTest {
    @Test fun leaseLossExitsOnlyTheUnconfirmedAttempt() = runTest {
        val start = RemoteStart("command", "attempt", "movie", 42, 0.0, true, null, null)
        val loading = RemoteOutput(
            "movie", 42, "first", 0.0, 90.0, true, null, null,
            presented = false, failed = false, attempt = start.attempt, eligible = true,
        )
        val output = MutableStateFlow(loading)
        var exits = 0
        fun waitForPicture() = launch(start = CoroutineStart.UNDISPATCHED) {
            start.presentOrExit(output, exit = { exits++ }) { awaitCancellation() }
        }
        waitForPicture().cancelAndJoin()
        assertEquals(1, exits)
        val old = waitForPicture()
        output.value = loading.copy(session = "next", attempt = "replacement")
        old.cancelAndJoin()
        assertEquals(1, exits)
        output.value = loading.copy(presented = true)
        assertEquals(output.value, start.presentOrExit(output, exit = { exits++ }) { output.value })
        assertEquals(1, exits)
    }
}
