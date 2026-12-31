package org.siloserver.silo.common.livetv

import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What Media3 is told while a live channel waits for video. The picture stopped at [STALL], [AT] into its playlist, a minute after an earlier stall. */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class LiveLoadControlTest {
    private var now = STALL
    private var earlier: Long? = STALL - 60_000
    private val control = LiveLoadControl({ now }) { earlier }.apply {
        rewinds = true
        onPrepared(PlayerId.UNSET)
    }

    /** Six seconds from live, as most channels are: Media3 then resumes with two, and never asks for more than three. */
    private fun asked(loadedMs: Long, stalled: Boolean = true, playlistMs: Long = AT + loadedMs): LoadControl.Parameters {
        val timeline = SinglePeriodTimeline(playlistMs * 1_000, true, true, true, null, MediaItem.EMPTY)
        val period = MediaPeriodId(timeline.getUidOfPeriod(0))
        return LoadControl.Parameters(
            PlayerId.UNSET, timeline, period, AT * 1_000, loadedMs * 1_000, 1f, true, stalled, 6_000_000, if (stalled) STALL else 0,
        )
    }

    private fun goesOn(loadedMs: Long, playlistMs: Long = AT + loadedMs) =
        control.shouldStartPlayback(asked(loadedMs, playlistMs = playlistMs))

    @Test
    fun onlyAStallSoonAfterAnotherIsHeld() {
        now = STALL + 1_000
        earlier = null
        assertTrue(goesOn(2_000))
        earlier = STALL - 5 * 60_000 - 1
        assertTrue(goesOn(2_000))
        assertEquals(STALL, control.standsStillSince(STALL))
        earlier = STALL - 5 * 60_000
        assertFalse(goesOn(2_000))
    }

    @Test
    fun aStallEndsWithFiveSecondsLoadedOrFiveSecondsLater() {
        now = STALL + 1_000
        assertFalse(goesOn(4_900))
        assertTrue(goesOn(5_000))

        now = STALL + 4_900
        assertFalse(goesOn(3_000))
        now = STALL + 5_000
        assertTrue(goesOn(1_000))
        // Too little to go on with, however long it takes.
        now = STALL + 60_000
        assertFalse(goesOn(900))
    }

    @Test
    fun whatTheViewerDoesIsNotHeld() {
        now = STALL + 1_000
        assertFalse(goesOn(2_000))
        // Play after a pause, a seek and a start all ask like this.
        assertTrue(control.shouldStartPlayback(asked(1_000, stalled = false)))
        assertEquals(now, control.standsStillSince(now))
    }

    @Test
    fun aChannelWithoutRewindIsNotHeldOnceItIsFarBehind() {
        control.rewinds = false
        now = STALL + 1_000
        assertFalse(goesOn(2_000, playlistMs = AT + 14_000))
        assertTrue(goesOn(2_000, playlistMs = AT + 14_001))
        control.rewinds = true
        assertFalse(goesOn(2_000, playlistMs = AT + 14_001))
    }

    @Test
    fun givingUpCountsFromWhenThePictureWouldHaveRunOutUnheld() {
        // Media3 alone would wait as well.
        now = STALL + 1_000
        assertFalse(goesOn(1_500))
        assertEquals(STALL, control.standsStillSince(STALL))

        assertFalse(goesOn(2_000))
        now = STALL + 2_000
        assertFalse(goesOn(2_000))
        assertEquals(STALL + 3_000, control.standsStillSince(STALL))
        // Media3 mentions what it loaded here first. The main thread may look before it asks again.
        control.shouldContinueLoading(asked(4_000))
        assertEquals(STALL + 3_000, control.standsStillSince(STALL))
        assertFalse(goesOn(4_000))
        assertEquals(STALL + 6_000, control.standsStillSince(STALL))

        // Nothing more came by the time that is played, so the next stall is the same trouble still.
        now = STALL + 5_000
        assertTrue(goesOn(4_000))
        control.shouldContinueLoading(asked(4_000))
        assertEquals(STALL + 6_000, control.standsStillSince(STALL + 9_000))
        // Not after a long pause.
        assertEquals(STALL + 60_000, control.standsStillSince(STALL + 60_000))
        control.shouldContinueLoading(asked(6_000))
        assertEquals(STALL + 9_000, control.standsStillSince(STALL + 9_000))
    }

    private companion object {
        const val STALL = 100_000L
        const val AT = 60_000L
    }
}
