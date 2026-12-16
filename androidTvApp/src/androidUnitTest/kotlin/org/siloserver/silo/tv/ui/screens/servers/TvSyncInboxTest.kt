package org.siloserver.silo.tv.ui.screens.servers

import org.siloserver.silo.tv.ui.screens.settings.TvSyncStatus
import org.siloserver.silo.tv.ui.screens.settings.tvSyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TvSyncInboxTest {
    @Test
    fun settingsShowsPendingInvitationsBeforePairingStatus() {
        assertEquals(TvSyncStatus.Invitations, tvSyncStatus(hasInvitations = true, hasLivePairing = true))
        assertEquals(TvSyncStatus.Invitations, tvSyncStatus(hasInvitations = true, hasLivePairing = false))
        assertEquals(TvSyncStatus.Paired, tvSyncStatus(hasInvitations = false, hasLivePairing = true))
        assertEquals(TvSyncStatus.Unpaired, tvSyncStatus(hasInvitations = false, hasLivePairing = false))
    }

    @Test
    fun aRemovedInvitationYieldsFocusToTheNextThenPreviousThenSetup() {
        val before = listOf("a", "b", "c")
        assertEquals("c", removedInvitationTarget("b", before, listOf("a", "c")))
        assertEquals("b", removedInvitationTarget("c", before, listOf("a", "b")))
        assertEquals(SyncPairingKey, removedInvitationTarget("a", before, emptyList()))
    }

    @Test
    fun refreshingTheInboxNeverStealsFocusFromASurvivingRowOrAnAccount() {
        val before = listOf("a", "b")
        assertNull(removedInvitationTarget("b", before, listOf("new", "b")))
        assertNull(removedInvitationTarget("account/c", before, listOf("new")))
        assertNull(removedInvitationTarget(null, before, emptyList()))
    }
}
