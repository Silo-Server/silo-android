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
        assertFalse(recovery.resumed(2, 354.0, 1))
        recovery.onFrame(2)
        assertFalse(recovery.resumed(2, 352.2, 1))
        assertFalse(recovery.resumed(2, 355.0, 1))
        assertFalse(recovery.resumed(2, Double.NaN, 1))
        assertEquals(362.2, recovery.nextStart("a", original, false, 0.0, 352.3, 1330.0))
        recovery.expectMount(3)
        assertFalse(recovery.resumed(3, 363.0, 1))
        recovery.onFrame(3)
        assertFalse(recovery.resumed(3, 362.9, 17))
        assertFalse(recovery.resumed(3, 363.0, 17))
        assertFalse(recovery.resumed(3, 363.1, null))
        assertFalse(recovery.resumed(3, 363.2, 1))
        assertFalse(recovery.resumed(3, 363.3, 1))
        assertTrue(recovery.resumed(3, 363.4, 5))
        assertFalse(recovery.resumed(3, 364.0, 1))
        // The budget escalates 5, 10, 20, 40, 80 s instead of stopping after two skips.
        assertEquals(367.2, next())
        recovery.expectMount(4)
        assertEquals(407.2, recovery.nextStart("a", original, false, 367.2, 367.2, 1330.0))
        assertEquals(487.2, recovery.nextStart("a", original, false, 407.2, 407.2, 1330.0))
        assertNull(recovery.nextStart("a", original, false, 487.2, 487.2, 1330.0))
        assertEquals(352.2, next("b"))
    }

    @Test
    fun escalatingSkipsCrossAMinuteLongHoleInTheFile() {
        // A dropped-block download leaves zero runs across roughly a minute of video. A flat
        // 5 s + 10 s budget landed inside the same hole and stopped playback there.
        var position = 1086.0
        val targets = mutableListOf<Double>()
        while (true) {
            val next = recovery.nextStart("a", original, false, position, position, 1441.0) ?: break
            targets.add(next)
            val mount = targets.size.toLong()
            recovery.expectMount(mount)
            recovery.onFrame(mount)
            position = next
        }
        assertEquals(listOf(1091.0, 1101.0, 1121.0, 1161.0, 1241.0), targets)
        assertTrue(targets.last() > 1155.0)
    }

    @Test
    fun finalFrameCanConfirmRecoveryBeforeTheFirstPositionTick() {
        assertEquals(25.0, recovery.nextStart("a", original, false, 20.0, 20.0, 26.1))
        recovery.expectMount(2)
        recovery.onFrame(2, 4)
        assertFalse(recovery.resumed(1, 26.1, 30))
        assertTrue(recovery.resumed(2, 26.1, 29))
        assertFalse(recovery.pending(2))
    }

    @Test
    fun explicitSeekCancelsTheNoticeAndTheOldTargetButKeepsTheLimit() {
        assertEquals(352.2, recovery.nextStart("a", original, false, 343.3, 347.2, 1330.0))
        recovery.expectMount(2)
        recovery.onFrame(2)
        recovery.cancelPending()
        assertFalse(recovery.resumed(2, 400.0, 1))
        assertEquals(410.0, recovery.nextStart("a", original, false, 400.0, null, 1330.0))
        assertEquals(430.0, recovery.nextStart("a", original, false, 410.0, null, 1330.0))
        assertEquals(470.0, recovery.nextStart("a", original, false, 430.0, null, 1330.0))
        assertEquals(550.0, recovery.nextStart("a", original, false, 470.0, null, 1330.0))
        assertNull(recovery.nextStart("a", original, false, 550.0, null, 1330.0))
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
