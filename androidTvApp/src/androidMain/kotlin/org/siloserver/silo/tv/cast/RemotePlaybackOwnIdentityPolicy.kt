package org.siloserver.silo.tv.cast

import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.AuthScopeSnapshot

/**
 * Decides when a phone's handoff offer can skip the server-mediated profile
 * exchange because the TV is already signed in as the offered profile on the
 * same server. Mirrors silo-apple's `RemotePlaybackOwnIdentityPolicy`.
 *
 * The fast path never grants authorization: [authorizedAtHello] must already
 * hold, so a cross-server controller always takes the full handoff.
 */
internal object RemotePlaybackOwnIdentityPolicy {
    fun accepts(
        /** The controller's hello matched this TV's own server. */
        authorizedAtHello: Boolean,
        /** A phone's temporary identity is installed, or still being ended. */
        holdsTemporaryIdentity: Boolean,
        signedIn: Boolean,
        ownServerId: String?,
        ownProfileId: String?,
        offerServerId: String,
        offerProfileId: String,
        ownServerIdentity: String? = null,
        offerServerIdentity: String? = null,
    ): Boolean =
        authorizedAtHello &&
            !holdsTemporaryIdentity &&
            signedIn &&
            !ownServerId.isNullOrBlank() &&
            offerServerId.isNotBlank() &&
            AndroidServerRegistry.serversMatch(ownServerId, ownServerIdentity, offerServerId, offerServerIdentity) &&
            !ownProfileId.isNullOrBlank() &&
            ownProfileId == offerProfileId

    /** Keep the TV's local identity, without keeping any of its tokens. */
    class Approval(scope: AuthScopeSnapshot, private val revision: Long) {
        private val serverId = scope.serverId
        private val accountId = scope.accountId
        private val profileId = scope.profileId
        private val credentialEpoch = scope.credentialEpoch

        fun matches(current: AuthScopeSnapshot?, currentRevision: Long): Boolean =
            revision == currentRevision && current != null &&
                current.credentialGenerationId == null &&
                serverId == current.serverId && accountId == current.accountId &&
                profileId == current.profileId && credentialEpoch == current.credentialEpoch
    }
}
