package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals

class TvBufferedEndTest {
    @Test
    fun theBufferedEndStaysThroughASkipAndGoesForAFarJump() {
        val buffer = TvBufferedEnd()
        assertEquals(150.0, buffer.shown(150.0, 100.0, 0))
        // A skip forward inside it, then the player loads on.
        assertEquals(150.0, buffer.shown(130.0, 130.0, 1_000))
        assertEquals(160.0, buffer.shown(160.0, 131.0, 2_000))
        // A short way back.
        assertEquals(160.0, buffer.shown(121.0, 121.0, 3_000))
        // It doesn't stay for good.
        assertEquals(140.0, buffer.shown(140.0, 131.0, 13_000))
        // Past the end, and far back.
        assertEquals(300.0, buffer.shown(300.0, 300.0, 14_000))
        assertEquals(12.0, buffer.shown(12.0, 10.0, 15_000))
    }
}
