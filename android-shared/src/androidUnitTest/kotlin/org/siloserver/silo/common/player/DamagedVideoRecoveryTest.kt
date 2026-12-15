package org.siloserver.silo.common.player

import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import org.siloserver.silo.model.playback.PlaybackRouteFamily
import org.siloserver.silo.model.playback.PlaybackTimeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DamagedVideoRecoveryTest {
    private val recovery = DamagedVideoRecovery()
    private val original = PlaybackExecutionPlan(
        planId = "original",
        delivery = PlaybackDelivery.ORIGINAL_HTTP,
        routeFamily = PlaybackRouteFamily.PLATFORM_NATIVE,
    )

    @Test
    fun boundedSkipsSurviveStalePositionsAndRequireProgressOnTheNewMount() {
        fun next(session: String = "a") = recovery.nextStart(session, original, false, 346.7, 347.2, 1330.0)
        assertEquals(352.2, next())
        recovery.expectMount(2)
        recovery.onFrame(1)
        assertFalse(recovery.resumed(2, 354.0))
        recovery.onFrame(2)
        assertFalse(recovery.resumed(2, 352.2))
        assertFalse(recovery.resumed(2, Double.NaN))
        assertEquals(362.2, recovery.nextStart("a", original, false, 0.0, 352.3, 1330.0))
        recovery.expectMount(3)
        assertFalse(recovery.resumed(3, 363.0))
        recovery.onFrame(3)
        assertTrue(recovery.resumed(3, 363.0))
        assertFalse(recovery.resumed(3, 364.0))
        assertNull(next())
        assertEquals(352.2, next("b"))
    }

    @Test
    fun explicitSeekCancelsTheNoticeAndTheOldTargetButKeepsTheLimit() {
        assertEquals(352.2, recovery.nextStart("a", original, false, 343.3, 347.2, 1330.0))
        recovery.expectMount(2)
        recovery.onFrame(2)
        recovery.cancelPending()
        assertFalse(recovery.resumed(2, 400.0))
        assertEquals(410.0, recovery.nextStart("a", original, false, 400.0, null, 1330.0))
        assertNull(recovery.nextStart("a", original, false, 410.0, null, 1330.0))
    }

    @Test
    fun noSkipInRoomsOutsideTheSeekWindowOrAcrossHealthyBufferedVideo() {
        fun next(plan: PlaybackExecutionPlan = original, room: Boolean = false, sample: Double = 20.0, end: Double = 40.0) =
            recovery.nextStart("a", plan, room, 20.0, sample, end)
        assertNull(next(room = true))
        assertNull(next(original.copy(delivery = PlaybackDelivery.SERVER_TRANSCODE_HLS)))
        assertNull(next(original.copy(timeline = PlaybackTimeline(canSeekAnywhere = false))))
        assertNull(next(original.copy(timeline = PlaybackTimeline(timelineOffsetSeconds = 15.0))))
        assertNull(next(end = 25.0))
        assertNull(next(end = 0.0))
        assertNull(next(sample = 36.0))
        assertEquals(25.0, next())
    }
}
