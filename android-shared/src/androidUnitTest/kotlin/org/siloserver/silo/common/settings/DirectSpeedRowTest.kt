package org.siloserver.silo.common.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.common.direct.DirectSpeedComparison
import org.siloserver.silo.common.direct.DirectSpeedReading
import org.siloserver.silo.common.player.probe.DirectDrop
import org.siloserver.silo.common.player.probe.DirectLegOutcome

/** Settings → Playback → Connection's Direct connection speed row. */
class DirectSpeedRowTest {
    private val held = DirectSpeedComparison(
        direct = DirectSpeedReading(kbps = 90_000, lowerBound = true, startedUnixMs = 5_000, ageSeconds = 120),
        regular = DirectSpeedReading(kbps = 40_000, lowerBound = false, startedUnixMs = 1_000, ageSeconds = 600),
    )

    @Test
    fun `the row exists only with a Direct client`() {
        assertNull(directSpeedRow(hasClient = false, leg = DirectLegOutcome.Unavailable, comparison = held, readAtEpochMs = NOW))
        assertEquals(DirectSpeedRow(), directSpeedRow(hasClient = true, leg = null, comparison = null, readAtEpochMs = NOW))
    }

    @Test
    fun `it shows the bundle's direct reading with its own time, and the network its leg ran on`() {
        val row = directSpeedRow(true, DirectLegOutcome.Measured(5_000, "ethernet"), held, NOW)
        assertEquals(DirectSpeedRow(ConnectionSpeedReading(90_000, NOW - 120_000, "ethernet", lowerBound = true)), row)
        // A reading this process's leg did not take names no network.
        val older = directSpeedRow(true, DirectLegOutcome.Measured(9_999, "ethernet"), held, NOW)
        assertEquals(ConnectionSpeedReading(90_000, NOW - 120_000, null, lowerBound = true), older?.reading)
    }

    @Test
    fun `a leg that found no direct connection says Direct unavailable`() {
        assertEquals(DirectSpeedRow(unavailable = true), directSpeedRow(true, DirectLegOutcome.Unavailable, held, NOW))
    }

    @Test
    fun `a reading from before a leg that found no direct connection is not shown, one from after it is`() {
        // The leg's outcome is gone (another network), not the drop.
        assertEquals(DirectSpeedRow(), directSpeedRow(true, null, held, NOW, DirectDrop(beforeUnixMs = 5_001)))
        assertEquals(90_000, directSpeedRow(true, null, held, NOW, DirectDrop(beforeUnixMs = 5_000))?.reading?.kbps)
    }

    @Test
    fun `of the readings dated before the drop, only the one a leg measured since is shown`() {
        // The clock was set back: the leg measured after the drop began at 5 000, before it by the clock.
        val kept = DirectDrop(beforeUnixMs = 9_000, keptStartedUnixMs = 5_000)
        assertEquals(90_000, directSpeedRow(true, DirectLegOutcome.Measured(5_000, "wifi"), held, NOW, kept)?.reading?.kbps)
        assertEquals(90_000, directSpeedRow(true, null, held, NOW, kept)?.reading?.kbps, "also once the leg is forgotten")
        // That leg's reading never reached the bundle, which still holds an older one: it stays dropped.
        val other = DirectDrop(beforeUnixMs = 9_000, keptStartedUnixMs = 3_000)
        assertEquals(DirectSpeedRow(), directSpeedRow(true, DirectLegOutcome.Measured(3_000, "wifi"), held, NOW, other))
        assertEquals(DirectSpeedRow(), directSpeedRow(true, null, held, NOW, other))
    }

    private companion object {
        const val NOW = 1_760_000_000_000L
    }
}
