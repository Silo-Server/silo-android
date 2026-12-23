package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PostResumeVideoStallDetectorTest {
    @Test
    fun performsBoundedSeekThenReprepareWhenClockAdvancesWithoutFrames() {
        val detector = PostResumeVideoStallDetector(1_000, 1_000, 500, 2_000)
        val counters = Any()
        detector.onMounted("session")
        detector.onFirstFrameRendered()
        detector.onIsPlayingChanged("session", isPlaying = false, playWhenReady = false)
        detector.onIsPlayingChanged("session", isPlaying = true, playWhenReady = true)

        assertNull(detector.sample("session", 100, true, true, true, 10_000, 60_000, 20, counters))
        assertNull(detector.sample("session", 500, true, true, true, 10_600, 60_000, 20, counters))
        assertEquals(
            PostResumeVideoStallDetector.Signal.SeekBack,
            detector.sample("session", 1_100, true, true, true, 11_100, 60_000, 20, counters),
        )
        assertEquals(
            PostResumeVideoStallDetector.Signal.Reprepare,
            detector.sample("session", 2_100, true, true, true, 12_000, 60_000, 20, counters),
        )
        assertEquals(
            PostResumeVideoStallDetector.Signal.Failed("client_surface_recovery_v1"),
            detector.sample("session", 3_100, true, true, true, 13_000, 60_000, 20, counters),
        )
        assertNull(detector.sample("session", 4_100, true, true, true, 14_000, 60_000, 20, counters))
    }

    @Test
    fun briefRebufferWhilePlayWhenReadyDoesNotArmDetector() {
        val detector = PostResumeVideoStallDetector(1_000, 1_000, 500, 2_000)
        val counters = Any()
        detector.onMounted("session")
        detector.onFirstFrameRendered()

        // Mid-playback rebuffer: isPlaying drops to false while playWhenReady stays true and unsuppressed.
        detector.onIsPlayingChanged("session", isPlaying = false, playWhenReady = true, isSuppressed = false)
        detector.onIsPlayingChanged("session", isPlaying = true, playWhenReady = true, isSuppressed = false)

        assertNull(detector.sample("session", 100, true, true, true, 10_000, 60_000, 20, counters))
        assertNull(detector.sample("session", 2_000, true, true, true, 12_000, 60_000, 20, counters))
        assertNull(detector.sample("session", 5_000, true, true, true, 15_000, 60_000, 20, counters))
    }

    @Test
    fun counterInstanceReplacementRebaselinesEvenWhenNewCountIsHigher() {
        val detector = PostResumeVideoStallDetector(1_000, 1_000, 500, 2_000)
        val firstCounters = Any()
        val replacementCounters = Any()
        detector.onMounted("session")
        detector.onFirstFrameRendered()
        detector.onIsPlayingChanged("session", isPlaying = false, playWhenReady = false)
        detector.onIsPlayingChanged("session", isPlaying = true, playWhenReady = true)

        assertNull(detector.sample("session", 100, true, true, true, 10_000, 60_000, 1, firstCounters))
        assertEquals(
            PostResumeVideoStallDetector.Signal.SeekBack,
            detector.sample("session", 1_100, true, true, true, 11_100, 60_000, 1, firstCounters),
        )
        // Fresh DecoderCounters already observed at count 2 (higher than old count 1) must
        // re-baseline rather than immediately declaring recovery on a wedged replacement decoder.
        assertNull(detector.sample("session", 1_500, true, true, true, 11_500, 60_000, 2, replacementCounters))
        assertEquals(
            PostResumeVideoStallDetector.Signal.Reprepare,
            detector.sample("session", 2_500, true, true, true, 12_500, 60_000, 2, replacementCounters),
        )
    }
}
