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

        // New epoch starts advancing: commit epoch seamlessly and withhold timestamps until
        // the new epoch confirms past the rebound ambiguity window.
        nowNs += 5 * msToNs
        assertEquals(345, filter.filterHeadPosition(105, isPlaying = true))
        assertNull(filter.filterTimestamp(105L))
        // Stale timestamp from the pre-reset epoch must be rejected.
        assertNull(filter.filterTimestamp(1_047_359L))

        nowNs += 32 * msToNs
        assertEquals(1_881, filter.filterHeadPosition(1_641, isPlaying = true))

        // Once the new epoch advances monotonically past the 200 ms confirmation window,
        // hardware timestamps resume cleanly and stale pre-reset timestamps remain rejected.
        nowNs += 200 * msToNs
        assertEquals(11_481, filter.filterHeadPosition(11_241, isPlaying = true))
        assertEquals(11_481L, filter.filterTimestamp(11_241L))
        assertNull(filter.filterTimestamp(1_047_359L))
    }

    @Test
    fun rapidDoubleSeekAndDelayedFirstPollStayCappedBelow250msBuffer() {
        var nowNs = 0L
        val immediateFilter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        immediateFilter.onPlay()
        nowNs += 5 * msToNs
        assertEquals(0, immediateFilter.filterHeadPosition(14_400, isPlaying = true))
        assertTrue(immediateFilter.consumePendingAnomaly() != null)

        // Even if the first head poll is delayed 400 ms after play(), maxInitial remains capped
        // at 200 ms (9,600 frames at 48 kHz), below Media3's 250 ms minimum passthrough buffer.
        var delayedNs = 0L
        val delayedFilter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { delayedNs },
        )
        delayedFilter.onPlay()
        delayedNs += 400 * msToNs
        assertEquals(0, delayedFilter.filterHeadPosition(14_400, isPlaying = true))
        assertTrue(delayedFilter.consumePendingAnomaly() != null)
    }

    @Test
    fun transientZeroGlitchDirectAndStagedReboundsDoNotDoubleCountFrames() {
        var nowNs = 0L
        val directReboundFilter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        directReboundFilter.onPlay()
        nowNs += 100 * msToNs
        assertEquals(4_800, directReboundFilter.filterHeadPosition(4_800, isPlaying = true))

        // Direct drop to 0 followed by rebound to 4_800: no double-counting.
        nowNs += 5 * msToNs
        assertEquals(4_800, directReboundFilter.filterHeadPosition(0, isPlaying = true))
        assertNull(directReboundFilter.filterTimestamp(0L))

        nowNs += 5 * msToNs
        assertEquals(4_800, directReboundFilter.filterHeadPosition(4_800, isPlaying = true))
        assertEquals(4_800L, directReboundFilter.filterTimestamp(4_800L))

        nowNs += 5 * msToNs
        assertEquals(5_040, directReboundFilter.filterHeadPosition(5_040, isPlaying = true))

        // Staged recovery (4_800 -> 0 -> 240 -> 5_040) reconciles onto the pre-reset timeline
        // instead of double-counting into 9_840, even when the final poll is delayed 60 ms,
        // and withholds stale old-epoch timestamps while the epoch is ambiguous.
        for (finalPollDelayMs in longArrayOf(5L, 60L)) {
            var stagedNs = 0L
            val stagedFilter = DirectPassthroughHeadPositionFilter(
                sampleRate = sampleRate,
                passThroughZeroWhilePlaying = false,
                nanoClock = NanoClock { stagedNs },
            )
            stagedFilter.onPlay()
            stagedNs += 100 * msToNs
            assertEquals(4_800, stagedFilter.filterHeadPosition(4_800, isPlaying = true))
            stagedNs += 5 * msToNs
            assertEquals(4_800, stagedFilter.filterHeadPosition(0, isPlaying = true))
            stagedNs += 5 * msToNs
            assertEquals(5_040, stagedFilter.filterHeadPosition(240, isPlaying = true))
            // Old-epoch timestamp (4_800) must not be shifted by +4_800 into 9_600 while both
            // epochs remain plausible.
            assertNull(stagedFilter.filterTimestamp(4_800L))
            stagedNs += finalPollDelayMs * msToNs
            assertEquals(5_040, stagedFilter.filterHeadPosition(5_040, isPlaying = true))
            assertEquals(5_040L, stagedFilter.filterTimestamp(5_040L))
        }

        // Genuine HAL reset that advances steadily past the old pre-reset value (4_800) must
        // keep counting in the new epoch without snapping back.
        var realResetNs = 0L
        val realResetFilter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { realResetNs },
        )
        realResetFilter.onPlay()
        realResetNs += 100 * msToNs
        assertEquals(4_800, realResetFilter.filterHeadPosition(4_800, isPlaying = true))
        realResetNs += 5 * msToNs
        assertEquals(4_800, realResetFilter.filterHeadPosition(0, isPlaying = true))
        realResetNs += 5 * msToNs
        assertEquals(5_040, realResetFilter.filterHeadPosition(240, isPlaying = true))
        realResetNs += 32 * msToNs
        assertEquals(6_576, realResetFilter.filterHeadPosition(1_776, isPlaying = true))
        realResetNs += 32 * msToNs
        assertEquals(8_112, realResetFilter.filterHeadPosition(3_312, isPlaying = true))
        realResetNs += 32 * msToNs
        assertEquals(9_648, realResetFilter.filterHeadPosition(4_848, isPlaying = true))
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
        // Pre-reset timestamp leads head (9_800 > 4_800) so we can verify the monotonic guard
        // even after the new epoch confirms past reboundRaw (4_800).
        assertEquals(9_800L, filter.filterTimestamp(9_800L))

        // HAL resets to 0 then starts advancing at 105 (reported=4_905, offset=+4_800).
        nowNs += 10 * msToNs
        assertEquals(4_800, filter.filterHeadPosition(0, isPlaying = true))
        nowNs += 10 * msToNs
        assertEquals(4_905, filter.filterHeadPosition(105, isPlaying = true))
        assertNull(filter.filterTimestamp(105L))

        // Advance steadily past reboundRaw (4_800) so the new epoch confirms, while adjusted
        // position (9_648) is still below lastReportedTimestampFrames (9_800): monotonic guard
        // must still withhold rather than feeding a decreasing value into AudioTimestampWrapper.
        nowNs += 40 * msToNs
        assertEquals(6_825, filter.filterHeadPosition(2_025, isPlaying = true))
        nowNs += 60 * msToNs
        assertEquals(9_648, filter.filterHeadPosition(4_848, isPlaying = true))
        assertNull(filter.filterTimestamp(4_848L))

        // Once new-epoch timestamp catches up past 9_800, timestamps resume cleanly.
        nowNs += 20 * msToNs
        assertEquals(10_000, filter.filterHeadPosition(5_200, isPlaying = true))
        assertEquals(10_000L, filter.filterTimestamp(5_200L))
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
    fun genuine32BitWrapReanchorsCleanlyAndStartupErrorCodeDoesNotWrap() {
        var nowNs = 0L
        val filter = DirectPassthroughHeadPositionFilter(
            sampleRate = sampleRate,
            passThroughZeroWhilePlaying = false,
            nanoClock = NanoClock { nowNs },
        )
        filter.onPlay()

        // Reject bogus +2^32 timestamp on an unwrapped track.
        assertEquals(105, filter.filterHeadPosition(105, isPlaying = true))
        assertNull(filter.filterTimestamp((1L shl 32) + 105L))

        // Advance cleanly near 2^32 after 24.85 hours of active playback.
        val nearTop = 0xFFFF_F000L
        nowNs += (nearTop * 1_000_000_000L) / sampleRate
        assertEquals(nearTop.toInt(), filter.filterHeadPosition(nearTop.toInt(), isPlaying = true))
        assertEquals(nearTop, filter.filterTimestamp(nearTop))

        // Hardware wraps across 2^32 (0xFFFF_F000 -> 704 -> 1_664 -> 11_264): generic hold-then-advance
        // path keeps reportedFrames monotonic across 2^32 without a dedicated wrap branch.
        nowNs += 100 * msToNs
        assertEquals(nearTop.toInt(), filter.filterHeadPosition(704, isPlaying = true))
        nowNs += 20 * msToNs
        assertEquals((nearTop + 960).toInt(), filter.filterHeadPosition(1_664, isPlaying = true))
        nowNs += 200 * msToNs
        val expectedPostWrap = (nearTop + 960 + 9_600) and 0xFFFFFFFFL
        assertEquals(expectedPostWrap.toInt(), filter.filterHeadPosition(11_264, isPlaying = true))
        // 32-bit wrapped timestamp shifts cleanly past 2^32 once the post-wrap epoch confirms.
        assertEquals(nearTop + 960 + 9_600, filter.filterTimestamp(11_264L))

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
