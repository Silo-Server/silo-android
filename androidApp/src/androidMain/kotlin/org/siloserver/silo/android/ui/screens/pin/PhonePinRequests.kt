package org.siloserver.silo.android.ui.screens.pin

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import org.siloserver.silo.android.ui.navigation.PhonePinLink
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.common.pairing.CompanionPairingTarget
import org.siloserver.silo.common.pairing.CompanionServerIdentitySource
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.SiloAuthUnavailableException
import org.siloserver.silo.network.api.PinRequestApi
import org.siloserver.silo.network.api.PinRequestStatus
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.network.api.ServerIdentityProbe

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
    private val identitySource: CompanionServerIdentitySource,
    private val identityTransitions: IdentityTransitionBarrier,
    /** The address of the saved server a link is for, or null when this phone doesn't have it. */
    private val savedServerUrl: suspend (PhonePinLink) -> String?,
) {
    /** Addresses whose server answered that it has no identity, so it isn't asked every few seconds. */
    private val withoutIdentity = mutableSetOf<String>()

    /** Discovery starts anew: a server may have been updated since. */
    fun startOver() = withoutIdentity.clear()

    /**
     * Whether an account on one of [servers] may answer [target]. Only the
     * account that asked can read the request, so each one saved for that
     * server is tried, at every address it is saved under. The record itself
     * is never trusted for a name.
     */
    suspend fun check(target: CompanionPairingTarget, servers: List<CompanionPairingServer>): PhonePinCheck {
        val serverId = target.serverIdentity?.takeIf { target.isPinTv } ?: return PhonePinCheck.Refused
        val requestId = target.requestId ?: return PhonePinCheck.Refused
        var unanswered = false
        // Side by side, so an address that hangs doesn't hold up one that answers.
        val decided = servers.map { server -> flow { emit(checkOn(server, serverId, requestId)) } }.merge()
            .onEach { if (it is PhonePinCheck.Unknown) unanswered = true }
            .firstOrNull { it is PhonePinCheck.Offer || it is PhonePinCheck.Refused }
        return decided ?: if (unanswered) PhonePinCheck.Unknown else PhonePinCheck.Refused
    }

    /** Null when nobody on [server] asked, whatever the other servers say. */
    private suspend fun checkOn(server: CompanionPairingServer, serverId: String, requestId: String): PhonePinCheck? {
        if (server.url in withoutIdentity) return null
        when (val identity = identitySource.probe(server)) {
            is ServerIdentityProbe.Identity -> if (identity.serverId != serverId) return null
            ServerIdentityProbe.UnsupportedServer -> return null.also { withoutIdentity += server.url }
            ServerIdentityProbe.Unreachable -> return PhonePinCheck.Unknown
        }
        var unanswered = false
        for (some in server.approvableAccounts.chunked(ACCOUNTS_AT_ONCE)) {
            val requests = some.map { AccountRequest(server.id, server.url, it.id, requestId) }
            val answers = coroutineScope { requests.map { async { it to it.lookup() } }.awaitAll() }
            for ((request, answer) in answers) {
                if (answer is ApiResult.Success) return judge(answer.data, request)
                if (answer.isSignedOut || answer.isUnanswered) unanswered = true
            }
        }
        return if (unanswered) PhonePinCheck.Unknown else null
    }

    /**
     * Whether [offer], which is on screen, still stands. Only the account it
     * was made with can say. Network trouble leaves it up; an account that is
     * signed out here can't answer it any more.
     */
    suspend fun checkAgain(offer: PhonePinOffer): PhonePinCheck {
        val answer = offer.request.lookup()
        return when {
            answer is ApiResult.Success -> judge(answer.data, offer.request)
            answer.isSignedOut -> PhonePinCheck.Unknown
            answer.isUnanswered -> PhonePinCheck.Offer(offer)
            else -> PhonePinCheck.Refused
        }
    }

    private fun judge(summary: PinRequestSummary, request: PhonePinRequest): PhonePinCheck =
        if (summary.status == PinRequestStatus.PENDING) PhonePinCheck.Offer(PhonePinOffer(summary, request)) else PhonePinCheck.Refused

    /** The account's session is over here, or couldn't be renewed just now: the server never looked. */
    private val ApiResult<*>.isSignedOut: Boolean
        get() = when (this) {
            is ApiResult.Success -> false
            is ApiResult.Error -> code == 401
            is ApiResult.NetworkError ->
                exception is SiloAuthUnavailableException && !SiloAuthUnavailableException.isProviderUnavailable(exception)
        }

    private val ApiResult<*>.isUnanswered: Boolean
        get() = this is ApiResult.NetworkError || this is ApiResult.Error && (code == 429 || code >= 500)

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
