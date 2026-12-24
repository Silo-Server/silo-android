package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NextUpTransitionGateTest {
    @Test
    fun `queued predecessor frame cannot complete successor recovery mount`() {
        val gate = NextUpTransitionGate()

        assertTrue(gate.begin("episode-b"))
        assertTrue(gate.expectMount("episode-b", 10L))
        assertTrue(gate.expectMount("episode-b", 11L))
        assertFalse(gate.completeOnFirstFrame(10L))
        assertTrue(gate.isActive)
        assertTrue(gate.completeOnFirstFrame(11L))
        assertFalse(gate.isActive)
    }
}
