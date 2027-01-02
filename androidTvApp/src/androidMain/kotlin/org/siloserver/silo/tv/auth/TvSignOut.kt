package org.siloserver.silo.tv.auth

import androidx.annotation.StringRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.direct.SiloDirect
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.SignOutTarget
import org.siloserver.silo.tv.profiles.noAccountOpenButAnotherSignedIn
import org.siloserver.silo.tv.ui.screens.servers.TV_REMOVE_SERVER_FAILED
import org.siloserver.silo.tv.ui.screens.servers.TvServerResolver
import org.siloserver.silo.tv.ui.screens.servers.TvServerSwitchDestination

/** How a sign-out ended. Each one is handed to the navigator once. */
sealed interface TvSignOutResult {
    /** Go to [destination]; [notice] (a string resource) says what didn't work, when something didn't. */
    data class SignedOut(val destination: TvServerSwitchDestination, @StringRes val notice: Int? = null) : TvSignOutResult

    /** Nobody was signed out; stay where you are and show [message], a string resource. */
    data class Refused(@StringRes val message: Int) : TvSignOutResult
}

/**
 * The one Android TV sign-out (silo-apple `AppRouter.requestSignOut`), behind
 * Who's Watching, the profile menu and Settings: sign out of the active
 * server's account, and with [start]'s `removeServer` forget the server too.
 *
 * It runs in [scope], which outlives the screen that asked, so leaving that
 * screen or recreating the Activity can't stop it halfway; the navigator
 * collects [result]. A second request while one runs is ignored.
 *
 * The account that leaves is the server and saved login active when it was
 * asked; if either changes before the sign-out is done, nobody is signed out.
 */
class TvSignOut(
    private val authRepository: AuthRepository,
    private val tokenManager: TokenManager,
    private val serverRegistry: ServerRegistry,
    private val resolver: TvServerResolver,
    private val scope: CoroutineScope,
    /** Pushes device settings still waiting to sync, while the session they belong to exists. */
    private val flushPendingSettings: suspend () -> Unit,
    /** Waits for the player's queued final report and stop, which ride on a borrowed identity. */
    private val awaitPlaybackStop: suspend () -> Unit,
    /** The generation of the phone's borrowed identity that is active, if any. */
    private val borrowedIdentity: () -> String?,
    /**
     * Ends that generation through its owner, and only while it is still the
     * active one ([org.siloserver.silo.tv.cast.RemotePlaybackIdentityManager.end]).
     */
    private val endBorrowedIdentity: suspend (generationId: String) -> Boolean,
    /** Drops what this device cached for the signed-out profile. */
    private val clearProfileCaches: () -> Unit,
    /**
     * Runs the credential discard after withdrawing the account's Silo Direct
     * enrollment and closing its client
     * ([SiloDirect.signingOut]).
     */
    private val directSignOut: suspend (String, String?, SignOutTarget, suspend () -> Boolean) -> Boolean =
        SiloDirect::signingOut,
    private val playbackStopTimeoutMs: Long = PLAYBACK_STOP_TIMEOUT_MS,
    private val endBorrowedIdentityTimeoutMs: Long = END_BORROWED_IDENTITY_TIMEOUT_MS,
) {
    private val _running = MutableStateFlow(false)

    /** True while a sign-out runs; [result] then says where to go. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _result = MutableStateFlow<TvSignOutResult?>(null)
    val result: StateFlow<TvSignOutResult?> = _result.asStateFlow()

    /** Starts a sign-out; false when one is already running. */
    fun start(removeServer: Boolean): Boolean {
        if (!_running.compareAndSet(expect = false, update = true)) return false
        scope.launch {
            try {
                _result.value = try {
                    signOut(removeServer)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Anything before the logout committed: nobody was signed
                    // out. Failures after it are handled where they happen.
                    TvSignOutResult.Refused(LOCAL_SIGN_OUT_FAILED)
                }
            } finally {
                _running.value = false
            }
        }
        return true
    }

    /** The navigator has handled [handled]. */
    fun consume(handled: TvSignOutResult) {
        _result.compareAndSet(handled, null)
    }

    private suspend fun signOut(removeServer: Boolean): TvSignOutResult {
        // Captured before anything it waits on: this is the account that leaves.
        val serverId = serverRegistry.activeServerId.value ?: return TvSignOutResult.Refused(SESSION_CHANGED)
        val accountId = serverRegistry.activeAccountId.value
        val loginId = tokenManager.loginSessionId(serverId)
        suspend fun stillTheSameLogin() =
            tokenManager.loginSessionId(serverId) == loginId &&
                serverRegistry.activeServerId.value == serverId && serverRegistry.activeAccountId.value == accountId

        // A phone's borrowed identity is the current scope while it lasts, so
        // it would be the one signed out. It is not this TV's to clear: end it
        // through its owner, which tells the server and the receiver, as tvOS
        // does. Its own job, so a wait for its lock (behind a handoff) is
        // bounded without cutting its cleanup short. The generation is read
        // before anything waits: an end that runs after the timeout leaves a
        // phone's newer identity alone.
        if (tokenManager.hasTemporaryScope()) {
            val generationId = borrowedIdentity()
            withTimeoutOrNull(playbackStopTimeoutMs) { awaitPlaybackStop() }
            // None while its owner is already ending it; the check below decides.
            val ending = generationId?.let { scope.async { endBorrowedIdentity(it) } }
            if ((ending != null && withTimeoutOrNull(endBorrowedIdentityTimeoutMs) { ending.await() } == null) ||
                tokenManager.hasTemporaryScope()
            ) {
                return TvSignOutResult.Refused(REMOTE_PLAYBACK_NOT_ENDED)
            }
        }

        flushPendingSettings()
        val target = authRepository.captureSignOutTarget()
        if (!target.isSavedLogin(serverId, accountId, loginId) || !stillTheSameLogin()) {
            return TvSignOutResult.Refused(SESSION_CHANGED)
        }
        val signedOut = try {
            // Silo Direct's order: withdraw, close, then discard the credentials.
            directSignOut(serverId, accountId, target) { authRepository.logout(target) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The saved sign-in couldn't be cleared on this device.
            return TvSignOutResult.Refused(LOCAL_SIGN_OUT_FAILED)
        }
        if (!signedOut) return TvSignOutResult.Refused(SESSION_CHANGED)
        // The scoped logout cleared this login's profile; only the device's
        // caches for it are left. From here the account is signed out, so a
        // failure can't turn into a refusal.
        try {
            clearProfileCaches()
        } catch (e: Exception) {
            // Stale caches for a signed-out profile; the next sign-in replaces them.
        }

        // The server stays (multi-account spec §4.4). With another account's
        // session to go to, Change Account shows; otherwise sign-in.
        if (!removeServer) {
            val next = if (serverRegistry.noAccountOpenButAnotherSignedIn()) {
                TvServerSwitchDestination.ChangeAccount
            } else {
                TvServerSwitchDestination.Login
            }
            return TvSignOutResult.SignedOut(next)
        }
        val removal = try {
            resolver.remove(serverId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // remove() reports a failed save itself; a throw comes from working
            // out where to go next, so check whether the server went.
            if (serverRegistry.entries.value.any { it.id == serverId }) {
                TvServerResolver.Removal.Failed
            } else {
                TvServerResolver.Removal.Removed(TvServerSwitchDestination.ServerSetup)
            }
        }
        return when (removal) {
            // Signed out, but the server is still saved: its sign-in screen.
            TvServerResolver.Removal.Failed ->
                TvSignOutResult.SignedOut(TvServerSwitchDestination.Login, notice = TV_REMOVE_SERVER_FAILED)
            is TvServerResolver.Removal.Removed ->
                TvSignOutResult.SignedOut(removal.destination ?: destinationAfterRemoval())
        }
    }

    /** Where the now-active server leads; setup when that can't be worked out. */
    private suspend fun destinationAfterRemoval(): TvServerSwitchDestination = try {
        resolver.activeDestination()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TvServerSwitchDestination.ServerSetup
    }

    companion object {
        // Apple's wording (silo-apple `AppRouter.requestSignOut`).
        val SESSION_CHANGED = CommonR.string.tvSignIn_signOut_sessionChanged
        val REMOTE_PLAYBACK_NOT_ENDED = CommonR.string.tvSignIn_signOut_remotePlaybackNotEnded
        val LOCAL_SIGN_OUT_FAILED = CommonR.string.tvSignIn_signOut_localFailed

        // As the profile return rule waits for a phone-launched title's teardown.
        const val PLAYBACK_STOP_TIMEOUT_MS = 15_000L

        // The identity's own server logout is bounded at 5s; the rest is its lock.
        const val END_BORROWED_IDENTITY_TIMEOUT_MS = 10_000L
    }
}
