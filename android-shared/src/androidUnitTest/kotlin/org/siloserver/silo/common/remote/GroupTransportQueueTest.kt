package org.siloserver.silo.common.remote

import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupTransportQueueTest {
    private val self = RemoteDevice("a", "A", "android", "local", groupId = "rooms")
    private val leader = self.copy(id = "b", sessionId = "playing", leader = true)
    private val roster = RemoteSnapshot(self.id, 5, 100, listOf(self, leader))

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
            queue.offer(self, leader, "pause", null)
            queue.offer(self, leader, "seek", 44.0)
            assertNull(queue.next(changed, settled = false))
            assertNull(queue.next(roster, settled = true))
        }
    }
}
