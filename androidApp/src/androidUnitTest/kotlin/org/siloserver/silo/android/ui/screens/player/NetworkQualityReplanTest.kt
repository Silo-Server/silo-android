package org.siloserver.silo.android.ui.screens.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkQualityReplanTest {
    @Test
    fun `picks held for a move that is cancelled or cleared are dropped`() = runTest {
        val picks = PicksDuringNetworkMove()
        val applied = mutableListOf<String>()
        val cancelled = launch { CompletableDeferred<Unit>().await() }
        picks.holdUntilDone(cancelled)
        picks.applyAfterMove { applied += "720p" }
        cancelled.cancel()
        runCurrent()

        val cleared = launch { CompletableDeferred<Unit>().await() }
        picks.holdUntilDone(cleared)
        picks.applyAfterMove { applied += "480p" }
        picks.clear()
        cleared.cancel()
        runCurrent()

        assertEquals(emptyList(), applied)
    }
}
