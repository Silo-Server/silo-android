package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.model.playback.PlaybackTimeline
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchPartyPlayerSupportTest {
    // A transcode whose player timeline starts at source 600 s.
    private val offsetTimeline = PlaybackTimeline(timelineOffsetSeconds = 600.0)

    @Test
    fun bufferedTargetMapsSourceTimeOntoThePlayerTimeline() {
        // Player at 10 s (source 610), buffered to player 40 s (source 640).
        assertTrue(roomTargetBufferedLocally(offsetTimeline, 630.0, playerPositionSeconds = 10.0, bufferedPlayerSeconds = 40.0))
        assertTrue(roomTargetBufferedLocally(offsetTimeline, 609.5, playerPositionSeconds = 10.0, bufferedPlayerSeconds = 40.0))
        // Past the buffer, or more than a second behind the playhead, needs new media.
        assertFalse(roomTargetBufferedLocally(offsetTimeline, 641.0, playerPositionSeconds = 10.0, bufferedPlayerSeconds = 40.0))
        assertFalse(roomTargetBufferedLocally(offsetTimeline, 608.0, playerPositionSeconds = 10.0, bufferedPlayerSeconds = 40.0))
        // Before this stream's origin: only a re-anchor reaches it.
        assertFalse(roomTargetBufferedLocally(offsetTimeline, 30.0, playerPositionSeconds = 10.0, bufferedPlayerSeconds = 40.0))
    }
}
