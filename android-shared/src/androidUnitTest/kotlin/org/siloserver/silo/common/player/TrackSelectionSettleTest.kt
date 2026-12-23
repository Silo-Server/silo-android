package org.siloserver.silo.common.player

import kotlin.test.Test
import kotlin.test.assertEquals

class TrackSelectionSettleTest {
    private var now = 10_000L
    private val settle = TrackSelectionSettle(settleMs = 1_500L, nowMs = { now })

    @Test
    fun `a speed change during a settle waits out the rest of it`() {
        settle.waitMs(routeInputs = "hdmi", applied = false)
        settle.waitMs(routeInputs = "bluetooth", applied = true)
        now += 500L
        assertEquals(1_000L, settle.waitMs(routeInputs = "bluetooth", applied = true))
    }
}
