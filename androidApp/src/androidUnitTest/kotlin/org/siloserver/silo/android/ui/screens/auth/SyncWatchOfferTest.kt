package org.siloserver.silo.android.ui.screens.auth

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.sync.PhoneSyncState
import org.siloserver.silo.common.sync.SavedSyncLogin
import org.siloserver.silo.common.sync.SyncAccount

class SyncWatchOfferTest {
    @Test
    fun offerRequiresAnAdultAndAnEligibleLoginWithNoExistingList() {
        val eligible = PhoneSyncState(canEnroll = true, savedLogins = listOf(SavedSyncLogin("one", "Alex", "Studio")))
        assertTrue(eligible.canOfferSync(false))
        assertFalse(eligible.canOfferSync(null))
        assertFalse(eligible.canOfferSync(true))
        assertFalse(eligible.copy(enabled = true).canOfferSync(false))
        assertFalse(eligible.copy(canEnroll = false).canOfferSync(false))
        assertFalse(eligible.copy(savedLogins = emptyList()).canOfferSync(false))
        assertFalse(eligible.copy(pending = true).canOfferSync(false))
        assertFalse(eligible.copy(accounts = listOf(SyncAccount("home", "sam", "Home", "Sam"))).canOfferSync(false))
    }
}
