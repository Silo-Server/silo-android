package org.siloserver.silo.common.player.probe

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.domain.player.SpeedTestMeter
import org.siloserver.silo.domain.player.SpeedTestMode
import org.siloserver.silo.domain.player.SpeedTestResult
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.ParallelProbeDownload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The timed download. The window arithmetic itself is the spec's
 * `probe_cases`, which `BandwidthProbeVectorsTest` replays.
 */
class BandwidthProbeTest {

    private fun TestScope.probe() = BandwidthProbe(clock = { currentTime })

    @Test
    fun aSilentWindowClosesOnTheClockAndCountsAsNothing() = runTest {
        // 25 MB to 2400 ms after the first byte, then nothing.
        var chunks = 25
        val body = BandwidthProbeResponseV2.Body {
            if (chunks-- == 0) awaitCancellation()
            delay(100)
            1_000_000
        }
        val result = probe().measure(SpeedTestMode.QUICK, targetKbps = null) { read -> read(body) }
        assertEquals(3_100L, currentTime)
        // Window 4 had 5 MB; window 5 was silent.
        assertEquals(BandwidthProbeResult.Measured(SpeedTestResult(40_000, lowerBound = false, bytes = 5_000_000, durationMs = 1_000)), result)
    }

    @Test
    fun aProbeWithoutAFirstByteIsAbandonedAtTheDeadline() = runTest {
        val result = probe().measure(SpeedTestMode.QUICK, null) { _ -> awaitCancellation() }
        assertEquals(SpeedTestMeter.FIRST_BYTE_DEADLINE_MS, currentTime)
        assertIs<ProbeFirstByteTimeout>(assertIs<BandwidthProbeResult.NetworkError>(result).cause)
    }

    @Test
    fun aRefusedMemberCancelsTheWholeGroupAndPreservesRetryAfter() = runTest {
        var opened = 0
        var closed = 0
        val parallel = ParallelProbeDownload { _, consume ->
            opened++
            try {
                if (opened == 4) consume(BandwidthProbeResponseV2.RateLimited(17))
                else consume(BandwidthProbeResponseV2.Body { awaitCancellation() })
            } finally {
                closed++
            }
        }
        val result = probe().measureParallel(parallel)
        assertEquals(BandwidthProbeResult.RateLimited(17), result)
        assertEquals(4, closed)
    }
}
