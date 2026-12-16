package org.siloserver.silo.android.ui.screens.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SavedSyncLogin
import org.siloserver.silo.common.sync.SyncAccount
import org.siloserver.silo.model.server.AccountEntry

class SyncLoginOfferTest {
    private val account = AccountEntry("new", "server", "user", "Alex")
    private val candidate = requireNotNull(SyncLoginCandidate.from(account, setOf("old")))
    private val login = SavedSyncLogin("new", "Alex", "Studio")
    private val other = SavedSyncLogin("old", "Alex", "Studio")
    private val state = PhoneSyncState(canEnroll = true, savedLogins = listOf(other, login))

    @Test
    fun onlyANewSignedInAccountSurvivesTheProfilePicker() {
        assertNull(SyncLoginCandidate.from(account, setOf("new")))
        assertNull(SyncLoginCandidate.from(account.copy(needsSignIn = true), emptySet()))
        assertNull(SyncLoginCandidate.from(account.copy(serverUserId = null), emptySet()))
        assertTrue(candidate.matches(account.copy(profileId = "viewer")))
        assertFalse(candidate.matches(account.copy(localAccountId = "old")))
        assertFalse(candidate.matches(account.copy(serverUserId = "different")))
        assertFalse(candidate.matches(account.copy(serverId = "another")))
        assertFalse(candidate.matches(account.copy(needsSignIn = true)))
    }

    @Test
    fun offerTargetsOnlyThePersonalLoginForAnAdultWithOrWithoutAnExistingList() {
        val enabled = state.copy(enabled = true, accounts = listOf(SyncAccount("another", "user", "Studio", "Alex")))
        for (snapshot in listOf(state, enabled)) {
            assertEquals(login, candidate.review(snapshot, false))
            assertNull(candidate.review(snapshot, null))
            assertNull(candidate.review(snapshot, true))
            // Shared tablet logins and existing members are absent from savedLogins.
            assertNull(candidate.review(snapshot.copy(savedLogins = listOf(other)), false))
            assertNull(candidate.review(snapshot.copy(canEnroll = false), false))
            assertNull(candidate.review(snapshot.copy(deletePending = true), false))
            assertNull(candidate.review(snapshot.copy(recoveryPending = true), false))
            assertNull(candidate.review(snapshot.copy(unavailable = true), false))
        }
    }
}
