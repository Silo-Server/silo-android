package org.siloserver.silo.common.remote

import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteOperation
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupTransportQueueTest {
    private val self = RemoteDevice("a", "A", "android", "local", groupId = "rooms")
    private val leader = self.copy(id = "b", sessionId = "playing", leader = true)
    private val roster = RemoteSnapshot(self.id, 5, 100, listOf(self, leader))

    @Test fun aPhoneThatControlsTheGroupWithoutPlayingKeepsItsLatestTaps() {
        val phone = RemoteDevice("phone", "Phone", "android")
        val seen = roster.copy(selfId = phone.id, devices = roster.devices + phone)
        val queue = GroupTransportQueue()
        queue.offer(phone, leader, queue.toggleAction(phone, leader, paused = false), null)
        checkNotNull(queue.next(seen, settled = true))
        assertEquals("pause", queue.playbackIntent?.action)
        assertEquals("play", queue.toggleAction(phone, leader, paused = false))
        queue.offer(phone, leader, "seek", 60.0)
        assertNull(queue.next(seen, settled = true, held = { true }), "screens are leaving")
        assertNull(queue.playbackIntent)
        assertEquals(60.0, queue.next(seen, settled = true)?.position)
        queue.offer(phone, leader, "seek", 90.0)
        assertNull(queue.next(seen.copy(devices = listOf(phone)), settled = true))
    }

    @Test fun aStaleLeaderReportCannotResumeTheFollowerWhilePauseIsPending() {
        val queue = GroupTransportQueue()
        queue.offer(self, leader, "pause", null)
        assertEquals("pause", queue.requestedPlayback(self, leader))
        checkNotNull(queue.next(roster, settled = true))
        queue.next(roster, settled = false)
        assertEquals("pause", queue.requestedPlayback(self, leader))
        assertNull(queue.requestedPlayback(self.copy(sessionId = "new"), leader))
        queue.next(roster, settled = true)
        assertNull(queue.requestedPlayback(self, leader))
    }

    @Test fun rapidSkipsUseTheNewestTargetForTheCurrentGroup() {
        val queue = GroupTransportQueue()
        val pending = RemoteOperation("first", "seek", leader.id, leader.sessionId, position = 130.0)
        queue.submitted(self, leader, pending)
        fun skip(delta: Double) {
            val target = checkNotNull(queue.requestedSeek(self, leader, pending, unsettled = null)) + delta
            assertTrue(queue.offer(self, leader, "seek", target))
        }
        skip(30.0)
        assertEquals(160.0, queue.requestedSeek(self, leader, pending, unsettled = null))
        queue.offer(self, leader, "pause", null)
        skip(-10.0)
        assertNull(queue.requestedSeek(self, leader.copy(contentId = "another title"), pending, unsettled = null))
        assertEquals("pause", queue.next(roster, settled = true)?.action)
        assertEquals(150.0, queue.next(roster, settled = true)?.position)
    }

    @Test fun anAcknowledgedSkipRemainsTheOriginUntilItLandsOrIsReplaced() {
        val queue = GroupTransportQueue()
        val seek = RemoteOperation("first", "seek", leader.id, leader.sessionId, position = 130.0)
        for (replacement in listOf(null, 70.0)) {
            queue.submitted(self, leader, seek)
            queue.next(roster, settled = true)
            assertEquals(130.0, queue.requestedSeek(self, leader, pending = null, unsettled = 130.0))
            assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = replacement))
            assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = 130.0))
        }
        queue.submitted(self, leader, seek)
        queue.next(roster, settled = true, failedId = seek.id)
        assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = 130.0))
    }

    @Test fun rapidTogglesFollowTheLatestPlaybackIntentAcrossASeek() {
        val queue = GroupTransportQueue()
        queue.submitted(self, leader, RemoteOperation("first", "pause", leader.id, leader.sessionId))
        fun toggle(): String {
            val action = queue.toggleAction(self, leader, paused = false)
            assertTrue(queue.offer(self, leader, action, null))
            return action
        }
        assertEquals("play", toggle())
        queue.offer(self, leader, "seek", 42.0)
        assertEquals("pause", toggle())
        assertEquals("play", toggle())
        assertEquals("seek", queue.next(roster, settled = true)?.action)
        assertEquals("play", queue.next(roster, settled = true)?.action)
        assertEquals("pause", queue.toggleAction(self, leader, paused = false))
    }

    @Test fun pendingAddKeepsTheLatestTransportAndSeekInTapOrder() {
        val queue = GroupTransportQueue()
        assertTrue(queue.offer(self, leader, "play", null))
        assertTrue(queue.offer(self, leader, "seek", 10.0))
        assertTrue(queue.offer(self, leader, "pause", null))
        assertTrue(queue.offer(self, leader, "seek", 28.5))
        assertNull(queue.next(roster, settled = false))
        assertEquals("pause", queue.next(roster, settled = true)?.action)
        assertNull(queue.next(roster, settled = false))
        val jump = checkNotNull(queue.next(roster, settled = true))
        assertEquals("seek", jump.action)
        assertEquals(28.5, jump.position)
        assertEquals("playing", jump.sessionId)
        assertNull(queue.next(roster, settled = true))
    }

    @Test fun losingEitherSeatOrGroupRetiresQueuedControlsEvenIfTheOldRosterReturns() {
        for (changed in listOf(
            roster.copy(selfId = "other"),
            roster.copy(devices = listOf(self.copy(sessionId = "new"), leader)),
            roster.copy(devices = listOf(self, leader.copy(contentId = "another title"))),
            roster.copy(devices = roster.devices.map { it.copy(groupId = "other") }),
        )) {
            val queue = GroupTransportQueue()
            queue.submitted(self, leader, RemoteOperation("first", "pause", leader.id, leader.sessionId))
            queue.submitted(self, leader, RemoteOperation("seek", "seek", leader.id, leader.sessionId, position = 40.0))
            queue.offer(self, leader, "pause", null)
            queue.offer(self, leader, "seek", 44.0)
            assertNull(queue.next(changed, settled = false))
            assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = 40.0))
            assertEquals("pause", queue.toggleAction(self, leader, paused = false))
            assertNull(queue.next(roster, settled = true))
        }
    }

    @Test fun aControlGoesToWhicheverScreenLeadsThePlaybackNow() {
        val solo = RemoteDevice("phone", "Phone", "android", "alone", "film")
        val tv = RemoteDevice("tv", "TV", "android_tv", "tv-session", "film", groupId = "rooms", leader = true)
        val alone = RemoteSnapshot(solo.id, 1, 1, listOf(solo))
        val queue = GroupTransportQueue()
        queue.offer(solo, solo, "pause", null)
        queue.offer(solo, solo, "seek", 40.0)
        assertNull(queue.next(alone, settled = true, held = { true }))
        // A TV joined and took the lead before the taps were sent.
        val joined = alone.copy(devices = listOf(solo.copy(groupId = "rooms"), tv))
        val pause = checkNotNull(queue.next(joined, settled = true))
        assertEquals(listOf("pause", "tv", "tv-session"), listOf(pause.action, pause.sourceId, pause.sessionId))
        assertEquals("tv", queue.playbackIntent?.sourceId, "the picker still shows the tap")
        // It restarted, and then another one led.
        val other = joined.copy(devices = listOf(solo.copy(groupId = "rooms"), tv.copy(leader = false), tv.copy(id = "den", sessionId = "den-session")))
        assertNull(queue.next(other, settled = false))
        assertEquals("den", queue.playbackIntent?.sourceId)
        assertEquals("den-session", queue.next(other, settled = true)?.sessionId)
    }
}
