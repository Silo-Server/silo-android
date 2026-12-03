package org.siloserver.silo.common.player.audio

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutputProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@UnstableApi
class DirectPassthroughHeadPositionFilterTest {
    private val sampleRate = 48_000
    private val msToNs = 1_000_000L

    @Test
    fun normalMonotonicPlaybackPassesHeadAndTimestampThroughUnchanged() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        assertEquals(0, filter.filterHeadPosition(0, isPlaying = true))
        assertEquals(0L, filter.filterTimestamp(0L))

        nowNs += 50 * msToNs
        assertEquals(2_400, filter.filterHeadPosition(2_400, isPlaying = true))
        assertEquals(2_200L, filter.filterTimestamp(2_200L))

        nowNs += 100 * msToNs
        assertEquals(7_200, filter.filterHeadPosition(7_200, isPlaying = true))
        assertEquals(7_000L, filter.filterTimestamp(7_000L))
    }

    @Test
    fun staleInitialCounterThenHalResetStaysMonotonicWithoutWrapping() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        // New track inherits a 21.8s stale counter from the reused direct output.
        assertEquals(0, filter.filterHeadPosition(1_047_119, isPlaying = true))
        assertTrue(filter.consumePendingAnomaly() != null)
        assertEquals(0L, filter.filterTimestamp(1_047_119L))

        // Old direct output keeps ticking briefly before AudioFlinger flushes it.
        nowNs += 5 * msToNs
        assertEquals(240, filter.filterHeadPosition(1_047_359, isPlaying = true))
        assertEquals(240L, filter.filterTimestamp(1_047_359L))

        // HAL resets to 0: hold reported position and withhold timestamps until new epoch advances.
        nowNs += 5 * msToNs
        assertEquals(240, filter.filterHeadPosition(0, isPlaying = true))
        assertTrue(filter.consumePendingAnomaly() != null)
        assertNull(filter.filterTimestamp(0L))
        assertNull(filter.filterTimestamp(1_047_359L))

        // New epoch starts advancing: commit epoch seamlessly and align timestamps.
        nowNs += 5 * msToNs
        assertEquals(345, filter.filterHeadPosition(105, isPlaying = true))
        assertEquals(345L, filter.filterTimestamp(105L))
        // Stale timestamp from the pre-reset epoch must be rejected.
        assertNull(filter.filterTimestamp(1_047_359L))

        nowNs += 32 * msToNs
        assertEquals(1_881, filter.filterHeadPosition(1_641, isPlaying = true))
        assertEquals(1_881L, filter.filterTimestamp(1_641L))
    }

    @Test
    fun rapidDoubleSeekStaleCounterAbove250msBufferIsAbsorbed() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        // 300 ms stale counter (14,400 frames at 48 kHz) exceeds Media3's 250 ms E-AC-3/DTS/TrueHD
        // buffer and must be absorbed on first read rather than advancing past writtenFrames.
        nowNs += 5 * msToNs
        assertEquals(0, filter.filterHeadPosition(14_400, isPlaying = true))
        assertTrue(filter.consumePendingAnomaly() != null)
    }

    @Test
    fun transientZeroGlitchDoesNotDoubleCountFramesOnRebound() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()
        nowNs += 100 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(4_800, isPlaying = true))

        // Transient drop to 0 followed by rebound to 4_800 (or 5_040): no double-counting.
        nowNs += 5 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(0, isPlaying = true))
        assertNull(filter.filterTimestamp(0L))

        nowNs += 5 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(4_800, isPlaying = true))
        assertEquals(4_800L, filter.filterTimestamp(4_800L))

        nowNs += 5 * msToNs
        assertEquals(5_040, filter.filterHeadPosition(5_040, isPlaying = true))
    }

    @Test
    fun timestampNeverMovesBackwardsAcrossResetOrJitter() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()
        nowNs += 100 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(4_800, isPlaying = true))
        // Pre-reset timestamp slightly leads head (5,200 > 4,800).
        assertEquals(5_200L, filter.filterTimestamp(5_200L))

        // HAL resets to 0 then starts advancing at 105 (reported=4,905, offset=+4,800).
        nowNs += 10 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(0, isPlaying = true))
        nowNs += 10 * msToNs
        assertEquals(4_905, filter.filterHeadPosition(105, isPlaying = true))

        // Adjusted 4,905 < lastReportedTimestampFrames (5,200): must withhold rather than
        // feeding a decreasing value into Media3's AudioTimestampWrapper (+2^32 wrap).
        assertNull(filter.filterTimestamp(105L))

        // Once new-epoch timestamp catches up past 5,200, timestamps resume cleanly.
        nowNs += 20 * msToNs
        assertEquals(5_400, filter.filterHeadPosition(600, isPlaying = true))
        assertEquals(5_400L, filter.filterTimestamp(600L))
    }

    @Test
    fun pausedWallClockTimeDoesNotInflateForwardJumpBoundOnResume() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()
        nowNs += 100 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(4_800, isPlaying = true))

        // Pause for 10 minutes of wall-clock time.
        filter.onPauseOrStop()
        nowNs += 600_000 * msToNs
        filter.onPlay()

        // Spurious stale counter on AVR wake-up must still be absorbed despite the 10-minute pause.
        assertEquals(4_800, filter.filterHeadPosition(1_047_119, isPlaying = true))
        assertTrue(filter.consumePendingAnomaly() != null)
    }

    @Test
    fun api29ZeroPassThroughPreservesStallWorkaroundWhilePlayingButHoldsWhenPaused() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = true,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()
        nowNs += 100 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(4_800, isPlaying = true))

        // While playing on API <= 29, sustained 0 passes through so Media3's 200ms workaround fires.
        nowNs += 10 * msToNs
        assertEquals(0, filter.filterHeadPosition(0, isPlaying = true))
        nowNs += 10 * msToNs
        assertEquals(0, filter.filterHeadPosition(0, isPlaying = true))

        // While paused, 0 must be held because Media3 only guards raw==0 during PLAYSTATE_PLAYING.
        nowNs += 10 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(0, isPlaying = false))

        // If playback advances in the new epoch instead of stalling, resume above 4_800 without wrap.
        nowNs += 10 * msToNs
        assertEquals(4_905, filter.filterHeadPosition(105, isPlaying = true))
    }

    @Test
    fun genuine32BitWrapIsPreservedWhileStartupErrorCodeAndBogusTimestampsAreRejected() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        // Reject bogus +2^32 timestamp on an unwrapped track (must not mask away upper 32 bits).
        assertEquals(105, filter.filterHeadPosition(105, isPlaying = true))
        assertNull(filter.filterTimestamp((1L shl 32) + 105L))

        // Advance cleanly near 2^32 after 24.85 hours of active playback.
        val nearTop = 0xFFFF_F000L
        nowNs += (nearTop * 1_000_000_000L) / sampleRate
        assertEquals(nearTop.toInt(), filter.filterHeadPosition(nearTop.toInt(), isPlaying = true))
        assertEquals(nearTop, filter.filterTimestamp(nearTop))

        // 100 ms later, counter wraps naturally past 2^32 to 704 (wrapDelta = 4_800 frames).
        nowNs += 100 * msToNs
        val wrapped = 704
        assertEquals(wrapped, filter.filterHeadPosition(wrapped, isPlaying = true))
        assertEquals((1L shl 32) + wrapped, filter.filterTimestamp((1L shl 32) + wrapped))

        // Separate track exercising 32-bit wrapped HAL timestamps across the same 2^32 boundary.
        var nowNs32 = 0L
        val filter32 = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs32 },
        )
        filter32.onPlay()
        assertEquals(0, filter32.filterHeadPosition(0, isPlaying = true))
        nowNs32 += (nearTop * 1_000_000_000L) / sampleRate
        assertEquals(nearTop.toInt(), filter32.filterHeadPosition(nearTop.toInt(), isPlaying = true))
        assertEquals(nearTop, filter32.filterTimestamp(nearTop))
        nowNs32 += 100 * msToNs
        assertEquals(wrapped, filter32.filterHeadPosition(wrapped, isPlaying = true))
        assertEquals(wrapped.toLong(), filter32.filterTimestamp(wrapped.toLong()))

        // A subsequent HAL reset after a 32-bit wrap disables timestamps to prevent +2^32 double-count.
        nowNs32 += 10 * msToNs
        assertEquals(wrapped, filter32.filterHeadPosition(0, isPlaying = true))
        nowNs32 += 10 * msToNs
        assertEquals(wrapped + 105, filter32.filterHeadPosition(105, isPlaying = true))
        assertNull(filter32.filterTimestamp(105L))

        // Corrupt -1 (0xFFFF_FFFF) error return near startup followed by small raw must NOT wrap.
        val startupErrorFilter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        startupErrorFilter.onPlay()
        assertEquals(0, startupErrorFilter.filterHeadPosition(-1, isPlaying = true))
        nowNs += 5 * msToNs
        assertEquals(0, startupErrorFilter.filterHeadPosition(105, isPlaying = true))
        nowNs += 5 * msToNs
        assertEquals(240, startupErrorFilter.filterHeadPosition(345, isPlaying = true))
    }

    @Test
    fun nonPositiveSampleRateFallsBackWithoutFreezingHead() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = 0,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        assertEquals(0, filter.filterHeadPosition(0, isPlaying = true))
        nowNs += 10 * msToNs
        assertEquals(480, filter.filterHeadPosition(480, isPlaying = true))
    }

    @Test
    fun resetClearsEpochAndTimestampStateForNewSegment() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        assertEquals(0, filter.filterHeadPosition(1_047_119, isPlaying = true))
        filter.reset()

        assertNull(filter.filterTimestamp(100L))
        filter.onPlay()
        assertEquals(120, filter.filterHeadPosition(120, isPlaying = true))
        assertEquals(120L, filter.filterTimestamp(120L))
    }

    @Test
    fun outputProviderWrapsDirectAndTunneledPassthroughOnly() {
        fun outputConfig(
            encoding: Int,
            isTunneling: Boolean = false,
            isOffload: Boolean = false,
            virtualDeviceId: Int = C.INDEX_UNSET,
        ) = AudioOutputProvider.OutputConfig.Builder()
            .setEncoding(encoding)
            .setSampleRate(48_000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
            .setBufferSize(65_536)
            .setIsTunneling(isTunneling)
            .setIsOffload(isOffload)
            .setVirtualDeviceId(virtualDeviceId)
            .build()

        assertTrue(DirectPassthroughAudioOutputProvider.shouldWrap(outputConfig(C.ENCODING_DTS_HD)))
        assertTrue(DirectPassthroughAudioOutputProvider.shouldWrap(outputConfig(C.ENCODING_AC3)))
        assertTrue(DirectPassthroughAudioOutputProvider.shouldWrap(outputConfig(C.ENCODING_E_AC3)))
        assertTrue(DirectPassthroughAudioOutputProvider.shouldWrap(outputConfig(C.ENCODING_DOLBY_TRUEHD)))
        assertTrue(
            DirectPassthroughAudioOutputProvider.shouldWrap(
                outputConfig(C.ENCODING_DTS_HD, isTunneling = true),
            ),
        )

        assertFalse(DirectPassthroughAudioOutputProvider.shouldWrap(outputConfig(C.ENCODING_PCM_16BIT)))
        assertFalse(DirectPassthroughAudioOutputProvider.shouldWrap(outputConfig(C.ENCODING_PCM_FLOAT)))
        assertFalse(
            DirectPassthroughAudioOutputProvider.shouldWrap(
                outputConfig(C.ENCODING_DTS_HD, isOffload = true),
            ),
        )
        assertFalse(
            DirectPassthroughAudioOutputProvider.shouldWrap(
                outputConfig(C.ENCODING_DTS_HD, virtualDeviceId = 42),
            ),
        )
    }
}
