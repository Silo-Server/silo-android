package org.siloserver.silo.android.ui.screens.pin

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.siloserver.silo.android.ui.navigation.PhonePinLink
import org.siloserver.silo.common.pairing.CompanionPairingServerStore
import org.siloserver.silo.common.pairing.CompanionPairingTarget
import org.siloserver.silo.common.pairing.CompanionServerIdentitySource
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.api.PinRequestApi
import org.siloserver.silo.network.api.PinRequestStatus
import org.siloserver.silo.network.api.PinRequestSummary

/** A nearby TV's request that one of this phone's accounts may answer. */
class PhonePinOffer(val summary: PinRequestSummary, val request: PhonePinRequest)

/** What the server said about a nearby TV's request. */
sealed interface PhonePinCheck {
    class Offer(val offer: PhonePinOffer) : PhonePinCheck

    /** Not this phone's to answer, or over. Asking again changes nothing. */
    data object Refused : PhonePinCheck

    /** A server couldn't be identified, or didn't answer this account; it may later. */
    data object Unknown : PhonePinCheck
}

/** Finds the request behind a nearby TV or a link, and the server to answer it on. */
class PhonePinRequests(
    private val api: PinRequestApi,
    private val serverStore: CompanionPairingServerStore,
    private val identitySource: CompanionServerIdentitySource,
    private val identityTransitions: IdentityTransitionBarrier,
    /** The address of the saved server a link is for, or null when this phone doesn't have it. */
    private val savedServerUrl: suspend (PhonePinLink) -> String?,
) {
    /**
     * Whether an account on this phone may answer [target]. Only the account
     * that asked can read the request, so each one saved for that server is
     * tried. The record itself is never trusted for a name.
     */
    suspend fun check(target: CompanionPairingTarget): PhonePinCheck {
        val serverId = target.serverIdentity?.takeIf { target.isPinTv } ?: return PhonePinCheck.Refused
        val requestId = target.requestId ?: return PhonePinCheck.Refused
        val candidates = serverStore.snapshot().servers.filter { it.approvableAccounts.isNotEmpty() }
        val servers = identitySource.serversWithIdentity(candidates, serverId) ?: return PhonePinCheck.Unknown
        val accounts = servers
            .flatMap { server -> server.approvableAccounts.map { AccountRequest(server.id, server.url, it.id, requestId) } }
        var unanswered = false
        for (some in accounts.chunked(ACCOUNTS_AT_ONCE)) {
            val answers = coroutineScope { some.map { account -> async { account to account.lookup() } }.awaitAll() }
            for ((account, answer) in answers) {
                when (answer) {
                    is ApiResult.Success ->
                        return if (answer.data.status == PinRequestStatus.PENDING) {
                            PhonePinCheck.Offer(PhonePinOffer(answer.data, account))
                        } else {
                            PhonePinCheck.Refused
                        }
                    // 401: the account's session couldn't be renewed just now, so the server never looked.
                    is ApiResult.Error -> if (answer.code == 401 || answer.code == 429 || answer.code >= 500) unanswered = true
                    is ApiResult.NetworkError -> unanswered = true
                }
            }
        }
        return if (unanswered) PhonePinCheck.Unknown else PhonePinCheck.Refused
    }

    /** [link]'s request on the saved server it names, or null when this phone doesn't have that server. */
    suspend fun find(link: PhonePinLink): PhonePinRequest? {
        val serverUrl = savedServerUrl(link) ?: return null
        return object : PhonePinRequest {
            override suspend fun lookup() = api.lookupCodeAt(serverUrl, link.code)
            override suspend fun verify(pin: String) = api.verifyCodeAt(serverUrl, link.code, pin)
        }
    }

    private inner class AccountRequest(
        private val serverId: String,
        private val serverUrl: String,
        private val accountId: String?,
        private val requestId: String,
    ) : PhonePinRequest {
        // Read for each call: a profile switch on this phone must not end the TV's request.
        private val scope: AuthScopeSnapshot
            get() = AuthScopeSnapshot.profileless(serverId, serverUrl, identityTransitions.generation.value, accountId)

        override suspend fun lookup() = api.summary(scope, requestId)
        override suspend fun verify(pin: String) = api.verify(scope, requestId, pin)
    }

    private companion object {
        const val ACCOUNTS_AT_ONCE = 4
    }
}
