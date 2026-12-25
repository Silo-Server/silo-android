package org.siloserver.silo.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.unlessSwitched
import org.siloserver.silo.network.apiv2.ApiV2ProbeResult

/** Why a saved server that answers can't be used with its saved sign-in. */
enum class ServerRecoveryReason {
    /** Silo answers, but it has no accounts yet: it was reset, or replaced by a new install. */
    NeedsSetup,

    /** Something answers at the saved address, and it isn't a Silo server. */
    NotRecognized,

    /** The server is too old for this app. */
    ServerUpdateRequired,

    /** The server no longer accepts this version of the app. */
    AppUpdateRequired,
}

sealed interface SavedServerCheck {
    /** The server accepts the saved sign-in. */
    data object Usable : SavedServerCheck

    /** The server works, and the account has no session on it. */
    data object SignInNeeded : SavedServerCheck

    /** The server with [serverId], the one that was asked, can't be used. */
    data class Recovery(val serverId: String, val reason: ServerRecoveryReason) : SavedServerCheck

    /**
     * No verdict: the server is unreachable or busy, or another server or
     * account became active meanwhile. Carry on with what is saved, so an
     * offline launch and its downloads keep working.
     */
    data object Undecided : SavedServerCheck
}

/**
 * Asks the active server whether it can still be used as saved (silo-apple
 * `RestoredSessionValidator`): its public setup status, then the account.
 * Changes nothing that is saved, except that an updated server is known as such.
 */
class SavedServerValidator(
    private val serverRegistry: ServerRegistry,
    private val tokenManager: TokenManager,
    private val authRepository: AuthRepository,
) {
    suspend fun check(): SavedServerCheck {
        val server = serverRegistry.activeEntry.value?.takeIf { it.id == serverRegistry.activeServerId.value }
            ?: return SavedServerCheck.Undecided
        return try {
            serverRegistry.unlessSwitched { judge(server) } ?: SavedServerCheck.Undecided
        } catch (_: CancellationException) {
            // A request that ran out of time can end this way too. That must
            // not end the caller, which still has a screen to show.
            currentCoroutineContext().ensureActive()
            SavedServerCheck.Undecided
        }
    }

    /** Why the active server can't be used, when that is known quickly, for a sign-in screen that waits for it. */
    suspend fun quickRecovery(): SavedServerCheck.Recovery? =
        withTimeoutOrNull(QUICK_CHECK_MS) { check() as? SavedServerCheck.Recovery }

    private suspend fun judge(server: ServerEntry): SavedServerCheck {
        when (val setup = authRepository.getSetupStatus(server.url)) {
            is ApiResult.Success -> if (setup.data.needsSetup) return server.unusable(ServerRecoveryReason.NeedsSetup)
            is ApiResult.Error -> return refused(setup, server)
            is ApiResult.NetworkError -> return unanswered(setup, server)
        }
        // Only a server that is new enough answers that. The stored verdict of
        // one that was updated since would refuse the account read.
        if (server.contract == ServerContract.UPDATE_REQUIRED) {
            serverRegistry.setContract(server.id, CONTRACT_PROVEN_BY_V2_RESPONSE)
        }
        if (tokenManager.getAccessToken().isNullOrBlank()) return SavedServerCheck.SignInNeeded
        return when (val account = authRepository.getCurrentUser()) {
            is ApiResult.Success -> SavedServerCheck.Usable
            // The shared refresh has already ended a session the server
            // rejected for good. One that is still here may only have failed
            // to renew this once.
            is ApiResult.Error -> if (account.code == 401 || account.code == 403) {
                if (tokenManager.getAccessToken().isNullOrBlank()) SavedServerCheck.SignInNeeded else SavedServerCheck.Undecided
            } else {
                refused(account, server)
            }
            is ApiResult.NetworkError -> unanswered(account, server)
        }
    }

    private fun ServerEntry.unusable(reason: ServerRecoveryReason) = SavedServerCheck.Recovery(id, reason)

    private suspend fun refused(error: ApiResult.Error, server: ServerEntry): SavedServerCheck = when {
        error.error == CLIENT_UPGRADE_REQUIRED -> server.unusable(ServerRecoveryReason.AppUpdateRequired)
        // No HTTP answer of its own, or one that passes.
        error.code <= 0 || error.code == 408 || error.code == 429 || error.code >= 500 -> SavedServerCheck.Undecided
        error.code == 404 -> notFound(authRepository.probeServerContract(server.url, PROBE_MS), server)
        else -> server.unusable(ServerRecoveryReason.NotRecognized)
    }

    /** An old Silo server and an address that isn't Silo both answer 404; [probe] tells them apart. */
    private fun notFound(probe: ApiV2ProbeResult?, server: ServerEntry): SavedServerCheck = when (probe) {
        ApiV2ProbeResult.UpdateServer -> server.unusable(ServerRecoveryReason.ServerUpdateRequired)
        // Unanswered this time, which says nothing about the server.
        null -> SavedServerCheck.Undecided
        is ApiV2ProbeResult.Failure -> when (probe.kind) {
            ApiV2ProbeResult.Kind.UNEXPECTED_STATUS, ApiV2ProbeResult.Kind.MALFORMED_RESPONSE ->
                server.unusable(ServerRecoveryReason.NotRecognized)
            else -> SavedServerCheck.Undecided
        }
        else -> server.unusable(ServerRecoveryReason.NotRecognized)
    }

    /** A page that isn't Silo's answer reads as a failed call; anything else is the network's doing. */
    private fun unanswered(failure: ApiResult.NetworkError, server: ServerEntry): SavedServerCheck =
        if (failure.exception is SerializationException) {
            server.unusable(ServerRecoveryReason.NotRecognized)
        } else {
            SavedServerCheck.Undecided
        }

    private companion object {
        /** The problem type of the 410 a server gives an app version it no longer accepts. */
        const val CLIENT_UPGRADE_REQUIRED = "client_upgrade_required"

        const val QUICK_CHECK_MS = 3_000L

        /**
         * For the two requests that tell an old server from an address that
         * isn't Silo. Longer than where someone waits: a launch doesn't, and
         * a slow server or device would never get its explanation.
         */
        const val PROBE_MS = 15_000L
    }
}
