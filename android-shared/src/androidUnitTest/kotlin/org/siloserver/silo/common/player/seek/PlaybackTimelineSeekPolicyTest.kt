package org.siloserver.silo.common.player.seek

import org.siloserver.silo.model.playback.PlaybackTimeline
import org.siloserver.silo.model.playback.PlaybackTimelineV3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlaybackTimelineSeekPolicyTest {
    @Test
    fun `replan remount restores current source position on reused transport timeline`() {
        val timeline = PlaybackTimelineV3(
            sourceStartSeconds = 4_946.708,
            playerStartSeconds = 0.001,
            timelineOffsetSeconds = 4_946.708,
        )

        val mount = timeline.replanMountPositionForSource(5_103.58)

        assertEquals(156.872, mount.playerPositionSeconds, absoluteTolerance = 0.000_001)
        assertEquals(5_103.58, mount.sourcePositionSeconds)
    }

    @Test
    fun completeWindowAllowsNativeSeekForSourceRestoredTransport() {
        val decision = PlaybackTimeline(
            timelineOffsetSeconds = 120.0,
            canSeekAnywhere = false,
            seekWindowStartSeconds = 120.0,
            seekWindowEndSeconds = 180.0,
            seekRestoration = "source_position",
        ).decideSeek(150.0)

        val native = assertIs<PlaybackSeekDecision.NativeSeek>(decision)
        assertEquals(30.0, native.targetPlayerPositionSeconds)
        assertEquals(PlaybackSeekRestoration.SourcePosition, native.restoration)
    }

    @Test
    fun targetOutsideKnownWindowRequiresServerReanchor() {
        val decision = PlaybackTimeline(
            timelineOffsetSeconds = 120.0,
            canSeekAnywhere = true,
            seekWindowStartSeconds = 120.0,
            seekWindowEndSeconds = 180.0,
            seekRestoration = "source_position",
        ).decideSeek(200.0)

        val reanchor = assertIs<PlaybackSeekDecision.ServerReanchor>(decision)
        assertEquals(200.0, reanchor.targetSourcePositionSeconds)
        assertEquals(ServerReanchorReason.OutsideSeekWindow, reanchor.reason)
    }

    @Test
    fun partialWindowDoesNotProveNativeSeekability() {
        val decision = PlaybackTimeline(
            canSeekAnywhere = false,
            seekWindowStartSeconds = 120.0,
            seekRestoration = "source_position",
        ).decideSeek(150.0)

        val reanchor = assertIs<PlaybackSeekDecision.ServerReanchor>(decision)
        assertEquals(ServerReanchorReason.UnknownSeekWindow, reanchor.reason)
    }

    /** An open server window cannot override a proven mounted extent: targets inside it seek natively. */
    @Test
    fun mountedExtentHintAllowsNativeSeekInsideAnOpenWindow() {
        val decision = PlaybackTimeline(
            timelineOffsetSeconds = 120.0,
            canSeekAnywhere = false,
            seekWindowStartSeconds = 120.0,
            seekRestoration = "source_position",
        ).decideSeek(150.0, mountedSeekableSourceRange = 120.0..240.0)

        val native = assertIs<PlaybackSeekDecision.NativeSeek>(decision)
        assertEquals(30.0, native.targetPlayerPositionSeconds)
        assertEquals(PlaybackSeekRestoration.SourcePosition, native.restoration)
    }

    @Test
    fun openEndedStreamReachesNothingWithoutTheServer() {
        val timeline = PlaybackTimeline(
            timelineOffsetSeconds = 120.0,
            canSeekAnywhere = false,
            seekWindowStartSeconds = 120.0,
            seekRestoration = "source_position",
        )

        assertFalse(timeline.reaches(150.0))
        assertTrue(timeline.copy(seekWindowEndSeconds = 180.0).reaches(150.0))
        assertFalse(timeline.copy(seekWindowEndSeconds = 180.0).reaches(181.0))
    }
}
