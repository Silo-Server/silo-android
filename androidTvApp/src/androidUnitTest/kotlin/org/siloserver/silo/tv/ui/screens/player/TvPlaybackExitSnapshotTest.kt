package org.siloserver.silo.tv.ui.screens.player

import org.siloserver.silo.model.playback.PlaybackTimeline
import kotlin.test.Test
import kotlin.test.assertEquals

class TvPlaybackExitSnapshotTest {
    @Test
    fun finalPlayerSampleRetainsReanchoredSourceCoordinates() {
        val snapshot = resolveTvPlaybackExitSnapshot(
            currentPositionSeconds = 3_001.0,
            currentDurationSeconds = 3_600.0,
            positionMs = 5_000,
            durationMs = 600_000,
            timeline = PlaybackTimeline(timelineOffsetSeconds = 3_000.0),
            serverDurationSeconds = 3_600.0,
        )

        assertEquals(TvPlaybackExitSnapshot(3_005.0, 3_600.0), snapshot)
    }

    @Test
    fun protocolV3DoesNotSubstitutePlayerDurationWhenSourceDurationIsUnknown() {
        val snapshot = resolveTvPlaybackExitSnapshot(
            currentPositionSeconds = 3_001.0,
            currentDurationSeconds = 0.0,
            positionMs = 5_000,
            durationMs = 600_000,
            timeline = PlaybackTimeline(timelineOffsetSeconds = 3_000.0),
            serverDurationSeconds = 0.0,
            allowPlayerDuration = false,
        )

        assertEquals(TvPlaybackExitSnapshot(3_005.0, 0.0), snapshot)
    }

    @Test
    fun afterAFailureTheLastTitlePositionStandsAndTheStreamsClockIsIgnored() {
        val snapshot = resolveTvPlaybackExitSnapshot(
            currentPositionSeconds = 2_520.0,
            currentDurationSeconds = 7_200.0,
            // The failed stream began at 40 minutes, and its plan went with the failure.
            positionMs = 120_000,
            durationMs = 4_800_000,
            timeline = null,
            serverDurationSeconds = 7_200.0,
            failed = true,
        )

        assertEquals(TvPlaybackExitSnapshot(2_520.0, 7_200.0), snapshot)
    }
}
