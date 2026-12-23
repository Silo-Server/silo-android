package org.siloserver.silo.watchtogether

import org.siloserver.silo.model.watchtogether.PartyTransition
import org.siloserver.silo.model.watchtogether.GuestControlPolicy
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.RoomPhase
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomTransportAuthorityTest {

    /** A guest the policy lets play and pause. */
    private val guest = RoomSnapshot(
        roomId = "room-1",
        phase = RoomPhase.Playing,
        guestControlPolicy = GuestControlPolicy.GuestPlayPause,
        selfRole = MemberRole.Guest,
        selfCanControlTransport = true,
    )

    @Test
    fun guestPlayPausePolicyAllowsPlayPauseButNotSeek() {
        assertTrue(roomTransportAuthorized(guest, RoomTransportIntent.PlayPause))
        assertFalse(roomTransportAuthorized(guest, RoomTransportIntent.Seek))
    }

    @Test
    fun explicitGrantCoversBothMarkerButtonsAndRevocation() {
        val allowed = guest.copy(selfCanSeek = true)
        for (intent in listOf(RoomTransportIntent.Seek, RoomTransportIntent.SkipIntro, RoomTransportIntent.SkipRecap)) {
            assertTrue(roomTransportAuthorized(allowed, intent))
            assertFalse(roomTransportAuthorized(allowed.copy(selfCanSeek = false), intent))
        }
        val pending = allowed.copy(upNext = PartyTransition("pending", "2026-12-15T00:00:00Z"))
        assertTrue(RoomTransportIntent.entries.none { roomTransportAuthorized(pending, it) })
    }
}
