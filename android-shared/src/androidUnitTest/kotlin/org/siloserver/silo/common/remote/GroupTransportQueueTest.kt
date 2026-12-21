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
        queue.submitted(phone, checkNotNull(queue.next(seen, settled = true)))
        assertEquals("pause", queue.playbackIntent?.action)
        assertEquals("play", queue.toggleAction(phone, leader, paused = false))
        queue.offer(phone, leader, "seek", 60.0)
        assertNull(queue.next(seen, settled = true, held = true), "screens are leaving")
        assertNull(queue.playbackIntent)
        assertEquals(60.0, queue.next(seen, settled = true)?.position)
        queue.offer(phone, leader, "seek", 90.0)
        assertNull(queue.next(seen.copy(devices = listOf(phone, leader.copy(leader = false))), settled = true))
    }

    @Test fun aStaleLeaderReportCannotResumeTheFollowerWhilePauseIsPending() {
        val queue = GroupTransportQueue()
        queue.offer(self, leader, "pause", null)
        assertEquals("pause", queue.requestedPlayback(self, leader))
        queue.submitted(self, checkNotNull(queue.next(roster, settled = true)))
        queue.next(roster, settled = false)
        assertEquals("pause", queue.requestedPlayback(self, leader))
        assertNull(queue.requestedPlayback(self.copy(sessionId = "new"), leader))
        queue.next(roster, settled = true)
        assertNull(queue.requestedPlayback(self, leader))
    }

    @Test fun rapidSkipsUseTheNewestTargetForTheCurrentGroup() {
        val queue = GroupTransportQueue()
        val pending = RemoteOperation("first", "seek", leader.id, leader.sessionId, position = 130.0)
        queue.submitted(self, pending)
        fun skip(delta: Double) {
            val target = checkNotNull(queue.requestedSeek(self, leader, pending, unsettled = null)) + delta
            assertTrue(queue.offer(self, leader, "seek", target))
        }
        skip(30.0)
        assertEquals(160.0, queue.requestedSeek(self, leader, pending, unsettled = null))
        queue.offer(self, leader, "pause", null)
        skip(-10.0)
        assertNull(queue.requestedSeek(self, leader.copy(sessionId = "new"), pending, unsettled = null))
        assertEquals("pause", queue.next(roster, settled = true)?.action)
        assertEquals(150.0, queue.next(roster, settled = true)?.position)
    }

    @Test fun anAcknowledgedSkipRemainsTheOriginUntilItLandsOrIsReplaced() {
        val queue = GroupTransportQueue()
        val seek = RemoteOperation("first", "seek", leader.id, leader.sessionId, position = 130.0)
        for (replacement in listOf(null, 70.0)) {
            queue.submitted(self, seek)
            queue.next(roster, settled = true)
            assertEquals(130.0, queue.requestedSeek(self, leader, pending = null, unsettled = 130.0))
            assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = replacement))
            assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = 130.0))
        }
        queue.submitted(self, seek)
        queue.next(roster, settled = true, failedId = seek.id)
        assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = 130.0))
    }

    @Test fun rapidTogglesFollowTheLatestPlaybackIntentAcrossASeek() {
        val queue = GroupTransportQueue()
        queue.submitted(self, RemoteOperation("first", "pause", leader.id, leader.sessionId))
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
            roster.copy(devices = listOf(self, leader.copy(sessionId = "new"))),
            roster.copy(devices = roster.devices.map { it.copy(groupId = "other") }),
            roster.copy(devices = listOf(self.copy(leader = true), leader.copy(leader = false))),
        )) {
            val queue = GroupTransportQueue()
            queue.submitted(self, RemoteOperation("first", "pause", leader.id, leader.sessionId))
            queue.submitted(self, RemoteOperation("seek", "seek", leader.id, leader.sessionId, position = 40.0))
            queue.offer(self, leader, "pause", null)
            queue.offer(self, leader, "seek", 44.0)
            assertNull(queue.next(changed, settled = false))
            assertNull(queue.requestedSeek(self, leader, pending = null, unsettled = 40.0))
            assertEquals("pause", queue.toggleAction(self, leader, paused = false))
            assertNull(queue.next(roster, settled = true))
        }
    }
}
