package org.siloserver.silo.common.player

import kotlin.test.Test
import kotlin.test.assertEquals

class TrackSelectionSettleTest {
    private var now = 10_000L
    private val settle = TrackSelectionSettle(settleMs = 1_500L, nowMs = { now })

    @Test
    fun `the first application and a speed-only change apply at once`() {
        assertEquals(0L, settle.waitMs(routeInputs = "hdmi", applied = false))
        now += 5_000L
        assertEquals(0L, settle.waitMs(routeInputs = "hdmi", applied = true))
    }

    @Test
    fun `a route change waits for the route to settle`() {
        settle.waitMs(routeInputs = "hdmi", applied = false)
        assertEquals(1_500L, settle.waitMs(routeInputs = "bluetooth", applied = true))
    }

    @Test
    fun `a speed change during a settle waits out the rest of it`() {
        settle.waitMs(routeInputs = "hdmi", applied = false)
        settle.waitMs(routeInputs = "bluetooth", applied = true)
        now += 500L
        assertEquals(1_000L, settle.waitMs(routeInputs = "bluetooth", applied = true))
    }
}
