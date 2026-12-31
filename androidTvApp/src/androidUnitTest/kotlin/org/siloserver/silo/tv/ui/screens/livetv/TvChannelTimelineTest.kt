package org.siloserver.silo.tv.ui.screens.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.common.livetv.LiveSkipLimit
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.withRecentChannel
import org.siloserver.silo.model.livetv.TvProgram

class TvChannelTimelineTest {
    private val program = OnNowProgram(
        TvProgram(id = "p", title = "Film", startAt = "", endAt = ""), null, startMs = 0L, endMs = 3_600_000L,
    )

    @Test
    fun theTimelineCoversTheProgramAndFollowsAViewerBeforeItsStart() {
        // Ten minutes into the program, with half an hour to go back through.
        val atLive = LiveSpan(start = 1_000.0, live = 2_800.0, position = 2_800.0)
        assertEquals(TvChannelStretch(2_200.0, 5_800.0), tvChannelStretch(atLive, program, 600_000L))
        assertEquals(1_500.0, tvChannelStretch(atLive.copy(position = 1_500.0), program, 600_000L).start)
        assertEquals(TvChannelStretch(1_000.0, 2_800.0), tvChannelStretch(atLive, null, 600_000L))
    }

    @Test
    fun skipsStopAtLiveAndAtTheOldestMoment() {
        val span = LiveSpan(start = 0.0, live = 100.0, position = 60.0, room = 10.0)
        assertNull(span.limit(30.0))
        assertEquals(LiveSkipLimit.Live, span.limit(35.0))
        assertNull(span.limit(-30.0))
        assertEquals(LiveSkipLimit.Oldest, span.copy(position = 10.0).limit(-10.0))
        assertFalse(span.copy(position = 10.0).canSkip(-10.0))
        // Part of the way is a move, and still says where it stopped.
        assertEquals(LiveSkipLimit.Oldest, span.copy(position = 20.0).limit(-30.0))
        assertTrue(span.copy(position = 20.0).canSkip(-30.0))
        assertEquals(10.0, span.clamped(-5.0))
        assertTrue(span.isBehind)
        assertFalse(span.copy(position = 96.0).isBehind)
    }

    @Test
    fun aChannelWatchedAgainMovesToTheFrontOfTheRecentOnes() {
        assertEquals(listOf("b", "a", "c"), withRecentChannel(listOf("a", "b", "c"), "b"))
        assertEquals(20, withRecentChannel((1..20).map { "$it" }, "new").size)
    }
}
