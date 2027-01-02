package org.siloserver.silo.tv.cast

import android.app.Application
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.AuthScopeSnapshot

/**
 * The same-profile fast path skips the server's profile exchange, so every
 * condition must hold; failing any one sends the offer down the full handoff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemotePlaybackOwnIdentityPolicyTest {

    @Test fun differentAddressesRequireTheSameVerifiedDeployment() {
        assertTrue(accepts(ownServerId = OTHER_SERVER_ID, ownIdentity = "home", offerIdentity = "home"))
        assertFalse(accepts(ownServerId = OTHER_SERVER_ID, ownIdentity = "home", offerIdentity = "away"))
        assertFalse(accepts(ownServerId = OTHER_SERVER_ID, ownIdentity = "home"))
        assertFalse(accepts(ownServerId = null, ownIdentity = "home", offerIdentity = "home"))
    }

    @Test fun approvalCannotFollowAProfileIdToAnotherAccountOrLogin() {
        val scope = AuthScopeSnapshot(
            serverId = SERVER_ID,
            serverUrl = "https://media.example.test",
            profileId = "profile-1",
            profileToken = null,
            credentialEpoch = 1,
            accountId = "account-1",
        )
        val approval = RemotePlaybackOwnIdentityPolicy.Approval(scope, 3)
        assertTrue(approval.matches(scope, 3))
        assertFalse(approval.matches(scope.copy(serverId = OTHER_SERVER_ID), 3))
        assertFalse(approval.matches(scope.copy(accountId = "account-2"), 3))
        assertFalse(approval.matches(scope.copy(credentialEpoch = 2), 3))
        assertFalse(approval.matches(scope.copy(profileId = "profile-2"), 3))
        assertFalse(approval.matches(scope.copy(credentialGenerationId = "borrowed"), 3))
        assertFalse(approval.matches(scope, 4))
    }

    @Test fun refusesEachMissingCondition() {
        assertTrue(accepts(), "the TV's own profile on its own server")
        assertFalse(accepts(authorizedAtHello = false), "a controller not authorized at hello")
        assertFalse(accepts(holdsTemporaryIdentity = true), "a phone's identity installed or ending")
        assertFalse(accepts(signedIn = false), "a TV that is signed out")
        assertFalse(accepts(ownServerId = OTHER_SERVER_ID), "a different server")
        assertFalse(accepts(ownServerId = null), "no active server")
        assertFalse(accepts(ownProfileId = "profile-2"), "a different profile")
        assertFalse(accepts(ownProfileId = null), "no active profile")
        assertFalse(accepts(ownProfileId = ""), "a blank profile")
    }

    @Test fun theProfileEveryOlderAccountHasNeedsTheSameAccountToo() {
        fun legacy(ownUserId: String?, offerUserId: String?) =
            accepts(ownProfileId = "default", offerProfileId = "default", ownUserId = ownUserId, offerUserId = offerUserId)
        assertTrue(legacy("1", "1"))
        assertFalse(legacy("1", "2"))
        assertFalse(legacy("1", null), "an older phone doesn't say whose profile it is")
        assertFalse(legacy(null, "1"))
        assertTrue(accepts(ownUserId = "1"), "any other profile ID belongs to one account")
        assertFalse(accepts(ownUserId = "1", offerUserId = "2"))
    }

    private fun accepts(
        authorizedAtHello: Boolean = true,
        holdsTemporaryIdentity: Boolean = false,
        signedIn: Boolean = true,
        ownServerId: String? = SERVER_ID,
        ownProfileId: String? = "profile-1",
        ownIdentity: String? = null,
        offerIdentity: String? = null,
        offerProfileId: String = "profile-1",
        ownUserId: String? = null,
        offerUserId: String? = null,
    ) = RemotePlaybackOwnIdentityPolicy.accepts(
        authorizedAtHello = authorizedAtHello,
        holdsTemporaryIdentity = holdsTemporaryIdentity,
        signedIn = signedIn,
        ownServerId = ownServerId,
        ownProfileId = ownProfileId,
        offerServerId = SERVER_ID,
        offerProfileId = offerProfileId,
        ownServerIdentity = ownIdentity,
        offerServerIdentity = offerIdentity,
        ownUserId = ownUserId,
        offerUserId = offerUserId,
    )

    private companion object {
        val SERVER_ID = AndroidServerRegistry.idFor("https://media.example.test")
        val OTHER_SERVER_ID = AndroidServerRegistry.idFor("https://other.example.test")
    }
}
