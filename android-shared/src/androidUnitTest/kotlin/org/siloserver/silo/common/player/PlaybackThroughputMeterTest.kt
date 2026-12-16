package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlaybackThroughputMeterTest {
    private var now = 0L
    private val meter = PlaybackThroughputMeter(clock = { now })
    private val spec = DataSpec(Uri.parse("https://silo.example/media"))

    private class Source : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 0
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }

    private fun bytes(source: DataSource, atMs: Long, count: Int, isNetwork: Boolean = true) {
        now = atMs
        meter.onBytesTransferred(source, spec, isNetwork, count)
    }

    private fun end(source: DataSource, atMs: Long) {
        now = atMs
        meter.onTransferEnd(source, spec, true)
    }

    @Test
    fun theFirstReadStartsTheClockAndDoesNotCount() {
        val segment = Source()
        bytes(segment, 1_000, 4_000_000)
        bytes(segment, 1_500, 1_000_000)
        bytes(segment, 3_000, 4_000_000)
        end(segment, 3_000)
        // 5 MB over the 2 s from the first byte: 20 Mbps.
        assertEquals(20_000, meter.takeKbps())
    }

    @Test
    fun parallelPlaybackSignalsActivityWithoutRaisingTheNextEstimate() {
        val listener = meter.activityOnly()
        val source = Source()
        listener.onBytesTransferred(source, spec, true, 1024)
        now = 2500
        listener.onBytesTransferred(source, spec, true, 2_000_000)
        listener.onTransferEnd(source, spec, true)
        assertEquals(now, meter.lastByteAtMs())
        assertNull(meter.takeKbps())
    }

    @Test
    fun overlappingRequestsCountTheirTimeOnce() {
        val video = Source()
        val audio = Source()
        bytes(video, 0, 1)
        bytes(audio, 500, 1)
        bytes(video, 1_000, 2_000_000)
        end(video, 1_000)
        bytes(audio, 1_500, 500_000)
        end(audio, 2_000)
        // 2.5 MB over 0 to 1,500 ms, the last byte.
        assertEquals(13_333, meter.takeKbps())
    }

    @Test
    fun idleTimeBetweenRequestsAndAfterTheLastByteDoesNotCount() {
        val first = Source()
        bytes(first, 0, 1)
        bytes(first, 1_000, 1_000_000)
        end(first, 9_000)
        val second = Source()
        bytes(second, 20_000, 1)
        bytes(second, 21_000, 1_000_000)
        end(second, 21_000)
        assertEquals(8_000, meter.takeKbps())
    }

    @Test
    fun aPeekLeavesTheCountAndEachTakeStartsOver() {
        val progressive = Source()
        bytes(progressive, 0, 1)
        bytes(progressive, 2_000, 2_000_000)
        assertEquals(8_000, meter.peekKbps())
        assertEquals(8_000, meter.takeKbps())
        bytes(progressive, 3_000, 2_000_000)
        end(progressive, 3_000)
        assertEquals(16_000, meter.takeKbps())
        assertNull(meter.takeKbps())
    }

    @Test
    fun aCountThatSawTheNetworkChangeGivesNothing() {
        var network: Long? = 1L
        val meter = PlaybackThroughputMeter(clock = { now }, networkId = { network })
        val progressive = Source()
        fun bytes(atMs: Long, count: Int) { now = atMs; meter.onBytesTransferred(progressive, spec, true, count) }

        // Wi-Fi to cellular and back while the plan plays: the rate is two networks'.
        bytes(0, 1)
        bytes(1_000, 1_000_000)
        network = 2L
        bytes(2_000, 1_000_000)
        network = 1L
        bytes(3_000, 1_000_000)
        assertNull(meter.takeKbps())

        // The next count is this network's alone.
        bytes(5_000, 2_000_000)
        assertEquals(8_000, meter.takeKbps())
    }

    @Test
    fun shortRequestsDoNotCountEvenWhenTheyAddUp() {
        // Three segments, each 4 MB in 500 ms: the burst rate, 64 Mbps.
        for (start in listOf(0L, 2_000L, 4_000L)) {
            val segment = Source()
            bytes(segment, start, 8)
            bytes(segment, start + 500, 4_000_000)
            end(segment, start + 500)
        }
        assertNull(meter.takeKbps())
    }

    @Test
    fun onlyLongRequestsCount() {
        val progressive = Source()
        bytes(progressive, 0, 1)
        bytes(progressive, 2_000, 2_000_000)
        end(progressive, 2_000)
        val segment = Source()
        bytes(segment, 1_500, 8)
        bytes(segment, 1_900, 10_000_000)
        end(segment, 1_900)
        // The segment's 10 MB and its time are left out: 2 MB over 2 s.
        assertEquals(8_000, meter.takeKbps())
    }

    @Test
    fun aRateUnderTheEstimatesFloorGivesNothing() {
        val progressive = Source()
        bytes(progressive, 0, 1)
        // 20 kB over 2 s: 80 kbps.
        bytes(progressive, 2_000, 20_000)
        end(progressive, 2_000)
        assertNull(meter.takeKbps())
    }

    @Test
    fun localFilesAndShortReceivingGiveNothing() {
        val file = Source()
        bytes(file, 0, 1, isNetwork = false)
        bytes(file, 5_000, 10_000_000, isNetwork = false)
        val segment = Source()
        bytes(segment, 10_000, 1)
        bytes(segment, 10_999, 1_000_000)
        end(segment, 10_999)
        assertNull(meter.takeKbps())
    }

    @Test
    fun `headroom requires two clean minutes and eight qualifying completed segments`() {
        repeat(8) { i ->
            val endAt = 1_000L + i * 200L
            meter.recordCompletedMediaLoad(bytesLoaded = 375_000L, loadDurationMs = 30L, completedAtMs = endAt)
        }
        assertNull(meter.takePlanMeasurements(cleanPlayedMs = 119_999L).headroomKbps)

        repeat(8) { i ->
            val endAt = 10_000L + i * 200L
            meter.recordCompletedMediaLoad(bytesLoaded = 375_000L, loadDurationMs = 30L, completedAtMs = endAt)
        }
        // 8 x 375,000 bytes over 240 ms union span = 100,000 kbps raw -> 40,000 kbps at 0.4x.
        val measured = meter.takePlanMeasurements(cleanPlayedMs = 120_000L)
        assertNull(measured.throughputKbps)
        assertEquals(40_000, measured.headroomKbps)
    }

    @Test
    fun `resetRecovery discards pre-stall bytes and segments while keeping full-plan throughput`() {
        val stream = Source()
        bytes(stream, 0, 1)
        bytes(stream, 2_000, 20_000_000) // 80,000 kbps before stall
        repeat(8) { i ->
            meter.recordCompletedMediaLoad(bytesLoaded = 500_000L, loadDurationMs = 20L, completedAtMs = 2_500L + i * 100L)
        }
        now = 5_000L
        meter.resetRecovery()
        // A load that began before the stall reset does not count toward post-stall headroom.
        meter.recordCompletedMediaLoad(bytesLoaded = 500_000L, loadDurationMs = 200L, completedAtMs = 5_100L)
        // Same progressive source resumes slowly post-stall: first read re-anchors clean window,
        // next 2 MB over 2,000 ms = 8,000 kbps clean sustained.
        bytes(stream, 6_000, 64_000)
        bytes(stream, 8_000, 2_000_000)
        end(stream, 8_000)

        val measured = meter.takePlanMeasurements(cleanPlayedMs = 120_000L)
        assertEquals(8_000, measured.headroomKbps)
        // Full-plan throughput covers [0, 8000] with 22,064,000 bytes -> 22,064 kbps.
        assertEquals(22_064, measured.throughputKbps)
    }

    @Test
    fun `takePlanMeasurements fences out loads that started under the previous plan`() {
        now = 10_000L
        assertNull(meter.takePlanMeasurements(cleanPlayedMs = 0L).headroomKbps)

        // Started before the plan reset (9,900..10,100) and finished after: must not count for the new plan.
        meter.recordCompletedMediaLoad(bytesLoaded = 500_000L, loadDurationMs = 200L, completedAtMs = 10_100L)
        repeat(7) { i ->
            val endAt = 10_500L + i * 200L
            meter.recordCompletedMediaLoad(bytesLoaded = 375_000L, loadDurationMs = 30L, completedAtMs = endAt)
        }
        assertNull(meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)

        // With 8 qualifying post-reset loads, a fast load straddling the plan reset must not inflate headroom.
        now = 20_000L
        assertNull(meter.takePlanMeasurements(cleanPlayedMs = 0L).headroomKbps)
        meter.recordCompletedMediaLoad(bytesLoaded = 5_000_000L, loadDurationMs = 50L, completedAtMs = 20_025L)
        repeat(8) { i ->
            val endAt = 21_000L + i * 200L
            meter.recordCompletedMediaLoad(bytesLoaded = 375_000L, loadDurationMs = 30L, completedAtMs = endAt)
        }
        // 8 x 375,000 bytes over 240 ms union span = 100,000 kbps raw -> 40,000 kbps at 0.4x.
        assertEquals(40_000, meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)
    }

    @Test
    fun `a segment that took under ten milliseconds does not count toward headroom`() {
        // Seven that count and one of 9 ms: seven segments give no headroom.
        repeat(7) { i -> meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 30L, completedAtMs = 1_000L + i * 200L) }
        meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 9L, completedAtMs = 3_000L)
        assertNull(meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)

        repeat(7) { i -> meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 30L, completedAtMs = 10_000L + i * 200L) }
        meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 10L, completedAtMs = 12_000L)
        // 3,000,000 bytes over 7 × 30 + 10 = 220 ms: floor(0.4 × 24,000,000 / 220) = 43,636.
        assertEquals(43_636, meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)
    }

    @Test
    fun `headroom needs the segments to take a hundred milliseconds between them`() {
        // Eight segments of 12 ms, overlapping in pairs: 4 × 12 = 48 ms between them.
        repeat(8) { i -> meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 12L, completedAtMs = 1_000L + (i / 2) * 100L) }
        assertNull(meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)

        // Eight of 12.5 ms on average, 100 ms between them: exactly enough.
        repeat(4) { i -> meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 12L, completedAtMs = 10_000L + i * 100L) }
        repeat(4) { i -> meter.recordCompletedMediaLoad(375_000L, loadDurationMs = 13L, completedAtMs = 20_000L + i * 100L) }
        // floor(0.4 × 3,000,000 × 8 / 100) = 96,000.
        assertEquals(96_000, meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)
    }

    @Test
    fun `headroom is the exact floor of four tenths of the segment rate`() {
        // 8 × 262,154 bytes over 8 × 30 = 240 ms: 0.4 × 16,777,856 / 240 = 27,963.09..., where
        // flooring the rate first (69,907) and then taking 0.4 gives 27,962.
        repeat(8) { i -> meter.recordCompletedMediaLoad(262_154L, loadDurationMs = 30L, completedAtMs = 1_000L + i * 100L) }
        assertEquals(27_963, meter.takePlanMeasurements(cleanPlayedMs = 120_000L).headroomKbps)
    }
}
