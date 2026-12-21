package org.siloserver.silo.common.player.video

import kotlin.test.Test
import kotlin.test.assertEquals

/** The starters' Watch Party flag, which keeps a room's start and replans away from Silo Direct. */
class WatchPartyStartTest {
    @Test
    fun `a start with a room context or a room ID is a Watch Party start`() {
        assertEquals(true, isWatchPartyStart(hasRoomContext = true, roomId = null))
        // A member's start with no preparation still names its room.
        assertEquals(true, isWatchPartyStart(hasRoomContext = false, roomId = "room-1"))
        assertEquals(false, isWatchPartyStart(hasRoomContext = false, roomId = null))
        assertEquals(false, isWatchPartyStart(hasRoomContext = false, roomId = " "))
    }
}
