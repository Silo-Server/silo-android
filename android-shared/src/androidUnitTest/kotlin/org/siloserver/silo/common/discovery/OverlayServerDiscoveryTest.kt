package org.siloserver.silo.common.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.discovery.OverlayServerDiscovery.Companion.SETTLE_MS
import org.siloserver.silo.common.network.SecureOriginResolver.OverlayServer

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayServerDiscoveryTest {
    /** Nobody typed these names, so a café network must never be asked for them. */
    @Test
    fun onlyAPrivateNetworkIsAskedForServerNames() {
        val dispatcher = StandardTestDispatcher()
        val changes = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 8).apply { tryEmit(Unit) }
        var onOverlay = false
        var lookups = 0
        val discovery = OverlayServerDiscovery(
            resolve = { name ->
                lookups++
                OverlayServer("https://silo.tailnet.example", "srv").takeIf { name == "silo" }
            },
            fetchName = { "Den" },
            onOverlay = { onOverlay },
            networkChanges = changes,
            dispatcher = dispatcher,
        )
        runTest(dispatcher) {
            // The lookups repeat, so a failed check that left them running would never end the test.
            try {
                discovery.start()
                advanceTimeBy(LanServerDiscovery.REFRESH_INTERVAL_MS * 3)
                assertEquals(0, lookups)

                onOverlay = true
                changes.emit(Unit)
                advanceTimeBy(SETTLE_MS + 1_000)
                assertEquals(listOf("https://silo.tailnet.example"), discovery.servers.value.map { it.url })
                val asked = lookups

                onOverlay = false
                changes.emit(Unit)
                advanceTimeBy(LanServerDiscovery.REFRESH_INTERVAL_MS * 3)
                assertEquals(asked, lookups)
            } finally {
                discovery.stop()
            }
        }
    }
}
