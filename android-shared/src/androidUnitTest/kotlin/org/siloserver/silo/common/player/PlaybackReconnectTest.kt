package org.siloserver.silo.common.player

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.PlaybackReconnect.Companion.BUDGET_MS
import org.siloserver.silo.domain.player.BufferingWaitCause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PlaybackReconnectTest {
    private var streams = true
    private var paused = false
    private var inWatchParty = false
    private var losses = 0

    private fun TestScope.reconnect() = PlaybackReconnect(
        scope = backgroundScope,
        playback = { PlaybackReconnect.Playback(streams, paused, waitsForServer = false, inWatchParty) },
        onLost = { losses++ },
    )

    private fun PlaybackReconnect.drop() {
        onTransportErrorStart()
        onWaiting(BufferingWaitCause.NETWORK)
    }

    @Test
    fun `it gives up once the time is spent, which a pause and arriving data hold`() = runTest {
        val reconnect = reconnect()
        reconnect.drop()
        advanceTimeBy(BUDGET_MS / 2)
        paused = true
        reconnect.onPause(ended = false)
        advanceTimeBy(BUDGET_MS)
        paused = false
        reconnect.onWaiting(BufferingWaitCause.NETWORK)
        reconnect.onTransportErrorEnd()
        advanceTimeBy(BUDGET_MS)
        assertEquals(0, losses)

        reconnect.onTransportErrorStart()
        advanceTimeBy(BUDGET_MS / 2 - 2_000)
        assertEquals(0, losses)
        advanceTimeBy(4_000)
        assertEquals(1, losses)
    }

    @Test
    fun `a party waits without a limit and a download not at all`() = runTest {
        inWatchParty = true
        val party = reconnect()
        party.drop()
        advanceTimeBy(BUDGET_MS * 2)
        assertTrue(party.reconnecting.value)
        assertEquals(0, losses)

        streams = false
        val download = reconnect()
        download.drop()
        assertFalse(download.reconnecting.value)
    }
}
