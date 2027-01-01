package org.siloserver.silo.repository

import org.siloserver.silo.model.auth.InvitationLookupResponse
import kotlin.concurrent.Volatile
import org.siloserver.silo.model.auth.InvitationClaimResult
import org.siloserver.silo.model.auth.LoginResponse
import org.siloserver.silo.model.auth.LoginRequest
import org.siloserver.silo.model.auth.SecondFactorAnswer
import org.siloserver.silo.model.auth.SetupStatusResponse
import org.siloserver.silo.model.auth.SignupRequest
import org.siloserver.silo.model.auth.SignupStatusResponse
import org.siloserver.silo.model.auth.PasswordRequirements
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.apiv2.ApiV2Probe
import org.siloserver.silo.network.apiv2.ApiV2ProbeResult
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.AccountSessionExpectation
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.AccountSessionChangedException
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.api.BrandingApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.apiv2.identityChanged
import org.siloserver.silo.network.getOrNull
import org.siloserver.silo.network.map
import org.siloserver.silo.viewmodel.TemporaryPasswordAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.model.auth.SESSION_NOT_SAVED

/**
 * How long [AuthRepository.switchToServer] waits for the contract probe before
 * returning with the stored verdict untouched. Matches the launch-path bound
 * in [AuthRepository.awaitContractRefreshIfUnsettled].
 */
private const val SWITCH_PROBE_TIMEOUT_MS = 3_000L

/** How long a sign-in waits to hear whether the server knows two-step sign-in before going on without it. */
private const val SECOND_FACTOR_CAPABILITY_TIMEOUT_MS = 1_000L

/** The same after a refusal that only this answer explains. */
private const val SECOND_FACTOR_REREAD_TIMEOUT_MS = 10_000L

class AuthRepository(
    private val authApi: AuthApi,
    private val tokenManager: TokenManager,
    private val serverRegistry: ServerRegistry? = null,
    private val healthApi: HealthApi? = null,
    private val brandingApi: BrandingApi? = null,
    private val apiV2Probe: ApiV2Probe? = null,
    /**
     * Process-lifetime scope for fire-and-forget work the caller must not wait
     * on (the display-name refresh after a server switch). When null that
     * work runs inline instead — single-server hosts and tests.
     */
    private val backgroundScope: CoroutineScope? = null,
) : TemporaryPasswordAccount {
    /** The latest read of whether [serverUrl] knows two-step sign-in; [answer] is null when it didn't say. */
    private class SecondFactorSupport(val serverUrl: String) {
        val answer = CompletableDeferred<Boolean?>()
    }

    @Volatile
    private var secondFactorSupport: SecondFactorSupport? = null

    /**
     * Persists a successful auth response's tokens into the active server's
     * scope and unwraps the [User] — the shared tail of every path that ends
     * a signed-out state (login, signup, setup, invitation claim). Once the
     * tokens are stored, [onSessionCommitted] refreshes the server's v2
     * contract verdict.
     */
    private suspend fun persistSession(
        result: ApiResult<LoginResponse>,
        targetServerId: String? = null,
        targetServerUrl: String? = null,
        expectedIdentity: AccountSessionExpectation? = null,
    ): ApiResult<User> {
        return when (result) {
            is ApiResult.Success -> {
                val data = result.data
                val serverId = targetServerId ?: tokenManager.getCurrentServerId()
                try {
                    tokenManager.replaceAccountSession(
                    serverId = serverId,
                    serverUrl = targetServerUrl,
                    accessToken = data.accessToken,
                    refreshToken = data.refreshToken,
                    expiresIn = data.expiresIn,
                    expectedIdentity = expectedIdentity,
                    account = accountSignIn(serverId, data.user),
                    )
                } catch (_: AccountSessionChangedException) {
                    return staleSession()
                }
                onSessionCommitted(serverId)
                if (expectedIdentity != null && tokenManager.captureAccountSessionExpectation()?.generation != expectedIdentity.generation + 1) return staleSession()
                ApiResult.Success(data.user)
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * Who a sign-in on [serverId] is for: the server user it returned, and the
     * active account when it is waiting to be signed in again (its tile's
     * Sign in again leads here), so the same person refreshes that account.
     */
    fun accountSignIn(serverId: String?, user: User?): AccountSignIn {
        val reauth = serverRegistry?.activeAccount?.value
            ?.takeIf { it.needsSignIn && it.serverId == (serverId ?: serverRegistry.activeServerId.value) }
        return AccountSignIn(
            serverUserId = user?.id?.takeIf(String::isNotBlank),
            username = user?.username?.takeIf(String::isNotBlank),
            reauthAccountId = reauth?.localAccountId,
        )
    }

    /**
     * [backfillAccountIdentities] on [backgroundScope], for a caller that must
     * not wait on servers (a pairing commit the companion times out on).
     * Without a scope it is skipped; the next launch's backfill fills it in.
     */
    fun backfillAccountIdentitiesInBackground() {
        backgroundScope?.launch { runCatching { backfillAccountIdentities() } }
    }

    /**
     * Fills in the server user id and username of saved accounts that lack
     * them (accounts migrated from the one-account-per-server layout) from a
     * verified `/me` under each account's own credentials. Best effort: an
     * unreachable server is tried again next time.
     */
    suspend fun backfillAccountIdentities() {
        val registry = serverRegistry ?: return
        for (account in registry.accounts.value) {
            if (account.needsSignIn || (account.serverUserId != null && account.username != null)) continue
            val url = registry.entries.value.firstOrNull { it.id == account.serverId }?.url ?: continue
            val scope = AuthScopeSnapshot.profileless(
                serverId = account.serverId,
                serverUrl = url,
                identityGeneration = runCatching { tokenManager.captureAccountSessionExpectation() }.getOrNull()?.generation ?: continue,
                accountId = account.localAccountId,
            )
            val me = authApi.getMe(scope) as? ApiResult.Success ?: continue
            registry.setAccountIdentity(account.localAccountId, me.data.id, me.data.username)
        }
    }

    /**
     * Signs out of [accountId] on [serverId] while another account stays
     * active: ends its session on the server with a request pinned to that
     * account (best effort; an expired account has none to end), then deletes
     * the account on this device ([TokenManager.signOutAccount]). False when
     * it is the active account, which signs out through [logout].
     */
    suspend fun signOutAccount(serverId: String, accountId: String): Boolean {
        val registry = serverRegistry ?: return false
        if (registry.activeServerId.value == serverId && registry.activeAccountId.value == accountId) return false
        val account = registry.accounts.value.firstOrNull { it.localAccountId == accountId && it.serverId == serverId }
            ?: return false
        val url = registry.entries.value.firstOrNull { it.id == serverId }?.url
        val generation = runCatching { tokenManager.captureAccountSessionExpectation() }.getOrNull()?.generation
        if (!account.needsSignIn && url != null && generation != null) {
            try {
                authApi.logout(AuthScopeSnapshot.profileless(serverId, url, generation, accountId))
            } catch (cancelled: CancellationException) {
                // A cancelled caller must not go on to delete the account here.
                throw cancelled
            } catch (_: Exception) {
                // Best effort: an unreachable server must not block local sign-out.
            }
        }
        return tokenManager.signOutAccount(serverId, accountId)
    }

    /**
     * Re-establishes the v2 contract verdict of [serverId] (the active server
     * when null) after a session was committed on it. A successful login proves
     * nothing about v2, but the stored verdict can be stale — the server may
     * have been upgraded while the sign-in screen stayed open — and without
     * a fresh probe an old UPDATE_REQUIRED would keep the gate rejecting
     * every v2 call for the whole session.
     *
     * Launched on [backgroundScope] so sign-in never waits on the probe: the
     * gate already passes UNKNOWN and V2, and a stale UPDATE_REQUIRED clears
     * as soon as the probe answers. Without a scope the same sequence runs
     * inline in the caller. No-op without a registry or probe (single-server
     * hosts, tests). Every path that commits tokens outside
     * [persistSession] (the TV credential and QR sign-ins) must call this
     * after its commit.
     */
    suspend fun onSessionCommitted(serverId: String? = null) {
        val registry = serverRegistry ?: return
        if (apiV2Probe == null) return
        val committedId = serverId ?: registry.activeServerId.value ?: return
        val scope = backgroundScope
        if (scope == null) {
            if (registry.activeServerId.value != committedId) return
            probeContractWithFallback(committedId) {}
            return
        }
        scope.launch {
            if (registry.activeServerId.value == committedId) {
                probeContractWithFallback(committedId) {}
            }
        }
    }

    /**
     * Reject stale session completion without changing the newly active identity.
     */
    private fun staleSession() = ApiResult.Error(0, "identity_changed", "The account or server changed. Start sign-in again.")

    /**
     * [serverId] is the saved server the credentials are meant for. Nothing is
     * sent when another one is active by now. Null: whichever is active.
     */
    private suspend fun authenticate(
        serverId: String? = null,
        installationAllowed: () -> Boolean = { true },
        call: suspend (AccountSessionExpectation) -> ApiResult<LoginResponse>,
    ): ApiResult<User> {
        val expected = tokenManager.captureAccountSessionExpectation()?.copy(installationAllowed = installationAllowed)
            ?: return staleSession()
        if (serverId != null && (expected.serverId ?: serverRegistry?.activeServerId?.value ?: serverId) != serverId) return staleSession()
        return persistSession(call(expected), expected.serverId, expected.serverUrl.takeIf { expected.serverId == null }, expected)
    }

    /** Signs in on [serverId], the saved server the person typed this for, as [authenticate] says. */
    suspend fun login(username: String, password: String, serverId: String? = null): ApiResult<User> = authenticate(serverId) {
        passwordLogin(username, password, it.serverUrl)
    }

    /**
     * Answers a [login] that asked for a code; the session is saved as
     * [login]'s is, and only while [stillWanted] says the person is still on
     * the step.
     */
    suspend fun completeSecondFactor(
        answer: SecondFactorAnswer,
        serverId: String? = null,
        stillWanted: () -> Boolean = { true },
    ): ApiResult<User> = try {
        authenticate(serverId, stillWanted) { authApi.completeLoginSecondFactor(answer, it.serverUrl) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The server took the code; only this device's storage can throw here.
        ApiResult.Error(0, SESSION_NOT_SAVED, "The session could not be saved.")
    }

    /**
     * Reads whether [serverUrl] knows two-step sign-in. A sign-in screen asks
     * when it opens, so a password doesn't have to wait for the answer.
     */
    suspend fun prepareSecondFactor(serverUrl: String) {
        readSecondFactorSupport(serverUrl)
    }

    /** Null when the server didn't say, which the next password asks again. */
    private suspend fun readSecondFactorSupport(serverUrl: String): Boolean? {
        val read = SecondFactorSupport(serverUrl.trimEnd('/')).also { secondFactorSupport = it }
        return try {
            val result = authApi.secondFactorCapability(serverUrl)
            when {
                result is ApiResult.Success -> result.data.signIn
                result is ApiResult.Error && result.code == 404 -> false
                else -> null
            }.also(read.answer::complete)
        } finally {
            // Cancelled: whoever joined this read isn't left waiting.
            read.answer.complete(null)
        }
    }

    /**
     * `login`, saying that this app can ask for a code when the server knows
     * two-step sign-in. A server that doesn't, or doesn't say in time, gets
     * the request it always got: it would refuse the member.
     *
     * Such a server may be refusing the missing member with
     * `local_login_disabled`, so that is no answer about passwords until the
     * server says whether it knows two-step sign-in.
     */
    private suspend fun passwordLogin(username: String, password: String, serverUrl: String): ApiResult<LoginResponse> {
        suspend fun login(asksForCode: Boolean) =
            authApi.login(LoginRequest(username, password, secondFactor = true.takeIf { asksForCode }), serverUrl)

        val supported = withTimeoutOrNull(SECOND_FACTOR_CAPABILITY_TIMEOUT_MS) {
            val running = secondFactorSupport?.takeIf { it.serverUrl == serverUrl.trimEnd('/') }
            running?.answer?.await() ?: readSecondFactorSupport(serverUrl)
        }
        val result = login(asksForCode = supported == true)
        if (supported != null || result !is ApiResult.Error || result.error != "local_login_disabled") return result
        return when (withTimeoutOrNull(SECOND_FACTOR_REREAD_TIMEOUT_MS) { readSecondFactorSupport(serverUrl) }) {
            true -> login(asksForCode = true)
            false -> result
            null -> ApiResult.NetworkError(IllegalStateException("The server didn't say whether it knows two-step sign-in."))
        }
    }

    /**
     * Signs in with another operation that answers `login`'s token pair, such
     * as the network identity sign-in (silo-server `docs/auth-api.md`,
     * "External sign-in"). [exchange] runs against the active server's saved
     * base URL it is given, and the session lands exactly like a password
     * sign-in's. [serverId] as in [login].
     */
    suspend fun signInWith(
        serverId: String? = null,
        exchange: suspend (serverUrl: String) -> ApiResult<LoginResponse>,
    ): ApiResult<User> = authenticate(serverId) { exchange(it.serverUrl) }

    /**
     * Signs in with the one-time code a native OAuth flow returned to the app
     * (silo-server `docs/auth-api.md`, "OAuth sign-in flows"). The flow must
     * still belong to [serverId], the saved server the app started it for and
     * the active one, or nothing is redeemed. [redeem] spends the code at the
     * saved base URL it is given (the caller checks it is still the origin the
     * flow started on), and the session lands on that server exactly like a
     * password sign-in. The saved server keeps its address and id.
     */
    suspend fun completeNativeOAuthLogin(
        serverId: String,
        redeem: suspend (serverUrl: String) -> ApiResult<LoginResponse>,
    ): ApiResult<User> = authenticate { expected ->
        if ((expected.serverId ?: serverRegistry?.activeServerId?.value) != serverId) staleSession() else redeem(expected.serverUrl)
    }

    suspend fun loginForTokens(username: String, password: String, expected: AccountSessionExpectation? = null): ApiResult<LoginResponse> =
        tokensFor(expected) { serverUrl -> passwordLogin(username, password, serverUrl) }

    /** [completeSecondFactor] without saving the session; [expected] is the one the login was made under. */
    suspend fun completeSecondFactorForTokens(
        answer: SecondFactorAnswer,
        expected: AccountSessionExpectation,
    ): ApiResult<LoginResponse> = tokensFor(expected) { serverUrl -> authApi.completeLoginSecondFactor(answer, serverUrl) }

    /** `verifySecondFactor`: see [RecentSecondFactor]. */
    suspend fun verifySecondFactor(scope: AuthScopeSnapshot, answer: SecondFactorAnswer): ApiResult<Unit> =
        authApi.verifySecondFactor(scope, answer)

    /**
     * [loginForTokens] for another operation that answers `login`'s token
     * pair: the tokens, not yet saved, from [exchange] run against the saved
     * base URL of the sign-in context [expected] (the current one when null),
     * and only while that context still holds.
     */
    suspend fun tokensFor(
        expected: AccountSessionExpectation? = null,
        exchange: suspend (serverUrl: String) -> ApiResult<LoginResponse>,
    ): ApiResult<LoginResponse> {
        val captured = expected ?: tokenManager.captureAccountSessionExpectation() ?: return staleSession()
        val result = exchange(captured.serverUrl)
        return if (captured.isSameSession(tokenManager.captureAccountSessionExpectation())) result else staleSession()
    }

    suspend fun signup(username: String, email: String, password: String, inviteCode: String): ApiResult<User> = authenticate {
        authApi.signup(SignupRequest(username, email, password, inviteCode), it.serverUrl)
    }

    /** Creates the first account on [serverId], as in [login]. */
    suspend fun setup(
        username: String,
        email: String,
        password: String,
        serverId: String? = null,
    ): ApiResult<User> = authenticate(serverId) {
        authApi.setup(username, email, password, it.serverUrl)
    }

    /** Checks whether the server requires initial setup. */
    suspend fun getSetupStatus(): ApiResult<SetupStatusResponse> =
        authApi.getSetupStatus()

    suspend fun getSetupStatus(serverUrl: String): ApiResult<SetupStatusResponse> =
        authApi.getSetupStatus(serverUrl)

    /**
     * Resolves an emailed-invitation claim token against a server the app is
     * not signed into yet.
     */
    suspend fun lookupInvitation(
        serverUrl: String,
        token: String,
    ): ApiResult<InvitationLookupResponse> {
        val tokenInBody = when (val capability = authApi.invitationCapabilities(serverUrl)) {
            is ApiResult.Error -> return capability
            is ApiResult.NetworkError -> return capability
            is ApiResult.Success -> {
                if (capability.data.state != "available" ||
                    (!capability.data.defaultProfile && !capability.data.profileless)) {
                    return ApiResult.Error(409, "capability_unavailable", "Invitation acceptance is unavailable on this server.")
                }
                capability.data.tokenInBody
            }
        }
        return authApi.lookupInvitation(serverUrl, token, tokenInBody).map { it.copy(tokenInBody = tokenInBody) }
    }

    /**
     * A committed invitation may require ordinary sign-in without adopting its
     * server. Pass the [InvitationLookupResponse.tokenInBody] of the lookup.
     */
    suspend fun acceptInvitation(
        serverUrl: String,
        token: String,
        password: String,
        tokenInBody: Boolean,
        installationAllowed: () -> Boolean = { true },
    ): ApiResult<InvitationClaimResult> {
        val captured = tokenManager.captureAccountSessionExpectation() ?: return staleSession()
        val expected = captured.copy(installationAllowed = installationAllowed)
        if (!installationAllowed()) return staleSession()
        val result = authApi.acceptInvitation(serverUrl, token, password, tokenInBody)
        if (result is ApiResult.Error) return result
        if (result is ApiResult.NetworkError) return result
        val accepted = (result as ApiResult.Success).data
        if (!installationAllowed()) return staleSession()
        val tokens = accepted.tokens ?: return ApiResult.Success(InvitationClaimResult(accepted.username, false))
        val targetServerId = serverRegistry?.addOrUpdate(serverUrl)
        val persisted = persistSession(
            result = ApiResult.Success(tokens),
            targetServerId = targetServerId,
            targetServerUrl = serverUrl.takeIf { serverRegistry == null },
            expectedIdentity = expected,
        )
        if (persisted is ApiResult.Success) {
            serverRegistry?.activeServerId?.value?.let { refreshActiveServerDisplayName(it) }
        }
        return persisted.map { InvitationClaimResult(accepted.username, true) }
    }

    /** Checks whether public signups are enabled. */
    suspend fun getSignupStatus(): ApiResult<SignupStatusResponse> =
        authApi.getSignupStatus()

    suspend fun getSignupStatus(serverUrl: String): ApiResult<SignupStatusResponse> =
        authApi.getSignupStatus(serverUrl)

    /**
     * Whether sign-in on [serverUrl] can offer "Forgot password?": false on a
     * server without resets, null when it couldn't say right now.
     */
    suspend fun passwordResetAvailable(serverUrl: String): Boolean? =
        when (val result = authApi.passwordResetAvailable(serverUrl)) {
            is ApiResult.Success -> result.data
            is ApiResult.Error -> if (result.code >= 500 || result.code == 429) null else false
            is ApiResult.NetworkError -> null
        }

    /** Asks the server at [serverUrl] to email a reset link to the account [login] names. */
    suspend fun requestPasswordReset(login: String, serverUrl: String): ApiResult<Unit> =
        authApi.requestPasswordReset(login, serverUrl)

    /** Fetches the currently authenticated user. */
    suspend fun getCurrentUser(): ApiResult<User> =
        authApi.getMe()

    /** Fetches the account signed in on [scope]'s server. */
    suspend fun getCurrentUser(scope: org.siloserver.silo.network.AuthScopeSnapshot): ApiResult<User> =
        authApi.getMe(scope)

    // Temporary password: account-scoped calls on the active account, with no
    // profile declared, which the server allows while the password is temporary.

    override suspend fun readAccount(): ApiResult<User> {
        val scope = tokenManager.snapshotCurrentScope() ?: return identityChanged()
        return authApi.getAccount(scope)
    }

    override suspend fun passwordRequirements(): PasswordRequirements {
        val scope = tokenManager.snapshotCurrentScope() ?: return PasswordRequirements.ServerDefault
        val capability = authApi.passwordCapability(scope).getOrNull() ?: return PasswordRequirements.ServerDefault
        return PasswordRequirements.from(capability)
    }

    override suspend fun changePassword(current: String, new: String): ApiResult<Unit> {
        val scope = tokenManager.snapshotCurrentScope() ?: return identityChanged()
        return authApi.changePassword(scope, current, new)
    }

    /**
     * Swaps the access token that changed a temporary password for one the
     * server no longer restricts, through the shared refresh. True only when
     * the same account's token rotated.
     */
    override suspend fun refreshSessionAfterPasswordChange(): Boolean {
        val scope = tokenManager.snapshotCurrentScope() ?: return false
        val before = tokenManager.getAccessTokenForScope(scope) ?: return false
        authApi.refreshAccountSession(scope)
        if (!scope.isSameIdentityAs(tokenManager.snapshotCurrentScope())) return false
        val after = tokenManager.getAccessTokenForScope(scope)
        return after != null && after != before
    }

    /**
     * Logs out by clearing all persisted tokens and profile state for the
     * **currently active** server. The [ServerRegistry] entry is kept so the
     * user can sign back in without re-typing the URL — full removal goes
     * through [ServerRegistry.remove] instead.
     */
    suspend fun logout() {
        logout(captureSignOutTarget())
    }

    /** The server and login a sign-out is leaving, captured before it waits on anything. */
    suspend fun captureSignOutTarget(): SignOutTarget {
        val scope = tokenManager.snapshotCurrentScope()
        val loginId = scope?.serverId?.let { tokenManager.loginSessionId(it) }
        // The two reads take separate locks. Never pair an earlier scope
        // with the login ID of a replacement, even on the same account.
        val valid = if (scope == null) {
            serverRegistry == null // Only a single-server manager may sign out without a pinned scope.
        } else {
            scope.credentialGenerationId == null && scope == tokenManager.snapshotCurrentScope()
        }
        return SignOutTarget(scope, loginId, valid)
    }

    /** A replacement login can have the same server, account and profile. */
    suspend fun isSignOutLoginUnchanged(
        target: SignOutTarget,
        serverId: String? = target.scope?.serverId,
        accountId: String? = target.scope?.accountId,
    ): Boolean {
        if (!target.valid) return false
        if (target.scope == null) return true
        return serverId != null && target.isSavedLogin(serverId, accountId, tokenManager.loginSessionId(serverId))
    }

    /**
     * True means the local credentials were removed. The request to end
     * [target]'s login (including its Direct enrollments) is best effort.
     * Offline, the closed Direct client cannot renew its ten-minute lease.
     * Retain no credentials for a retry. A later device withdrawal could
     * remove an enrollment belonging to a new login.
     */
    suspend fun logout(target: SignOutTarget): Boolean {
        if (!isSignOutLoginUnchanged(target)) return false
        var signedOut = false
        try {
            authApi.logout(target.scope)
        } finally {
            signedOut = tokenManager.signOutServer(target.scope?.serverId, target.loginId)
        }
        return signedOut
    }

    /** Returns the currently configured server URL. */
    suspend fun getServerUrl(): String =
        tokenManager.getServerUrl()

    /**
     * Updates the target server URL.
     *
     * When a [ServerRegistry] is wired in, this upserts the URL into the
     * registry and switches to it (creating a new entry the first time, or
     * reactivating an existing one). The auth/token state, but no profile, for that
     * server (if any) is restored automatically.
     *
     * Returns once the server is active. Its display name (branding, then
     * health) follows in [backgroundScope] and is never awaited; without a
     * scope it is read inline.
     */
    suspend fun setServerUrl(url: String, contract: ServerContract? = null) {
        if (serverRegistry != null) {
            val id = serverRegistry.addOrUpdate(url)
            serverRegistry.switchTo(id)
            tokenManager.switchActiveServer(id)
            // The connect path already probed the candidate; record that
            // verdict instead of probing twice. Other callers probe now.
            if (contract != null) recordServerContract(id, contract) else refreshServerContract()
            val scope = backgroundScope
            if (scope == null) refreshActiveServerDisplayName(id) else scope.launch { refreshActiveServerDisplayName(id) }
        } else {
            tokenManager.setServerUrl(url)
        }
    }

    /**
     * The single entry point for activating an already-registered server:
     * switches the registry and the token scope, then re-establishes the
     * server's v2 contract verdict. Every "switch to server" UI path must go
     * through here so a server saved by an older build gets probed. No-op
     * without a registry.
     *
     * Callers await this behind a spinner, so they are released once the
     * registry and token scope have switched and the probe has its bounded
     * verdict: the probe waits at most [SWITCH_PROBE_TIMEOUT_MS], so a server
     * that accepts the socket but never answers leaves the stored verdict
     * alone (the gate still passes UNKNOWN and V2). When the bounded probe
     * yields no verdict — the bound cancelled it or it failed (connection
     * error, 5xx) — and a [backgroundScope] is wired in, a replacement
     * unbounded probe (the client's own timeouts still apply) follows for
     * [serverId], so a stale UPDATE_REQUIRED on a since-upgraded or briefly
     * unreachable server is corrected once it answers instead of gating v2
     * calls until the next launch; the active-id guard in
     * [recordServerContract] drops the result if the user switched again
     * meanwhile. Without a scope the verdict stays as stored until the next
     * switch or launch re-probes. The display-name refresh (branding, then
     * health) is never awaited.
     *
     * With [backgroundScope] wired in, the whole activation — registry
     * switch, token switch, bounded probe, replacement probe, display-name
     * refresh — runs as one job there, started before the caller begins
     * waiting. Callers usually run in a UI scope (a server-list
     * `viewModelScope`) that dies when the user presses Back; that cancels
     * only this call's wait, never the activation, so the registry and token
     * scope cannot land on the new server without its probe handoff. A
     * background scope torn down mid-activation releases the caller too.
     * Without a scope everything runs inline in the caller and is cancelled
     * with it.
     *
     * [keepsProfile] as in [ServerRegistry.switchToAccount].
     */
    suspend fun switchToServer(serverId: String, keepsProfile: Boolean = false) =
        activateServer(serverId) { it.switchTo(serverId, keepsProfile) }

    /**
     * [switchToServer] for one saved account on [serverId] (a picker tile), or
     * for no account when [accountId] is null (a sign-in for a new account).
     */
    suspend fun switchToAccount(serverId: String, accountId: String?, keepsProfile: Boolean = false) =
        activateServer(serverId) { it.switchToAccount(serverId, accountId, keepsProfile) }

    private suspend fun activateServer(serverId: String, select: suspend (ServerRegistry) -> Unit) {
        val registry = serverRegistry ?: return
        val scope = backgroundScope
        if (scope == null) {
            select(registry)
            tokenManager.switchActiveServer(serverId)
            refreshServerContractWithFallback(serverId)
            if (registry.activeServerId.value != serverId) return
            refreshActiveServerDisplayName(serverId)
            return
        }
        val ready = CompletableDeferred<Unit>()
        val job = scope.launch {
            try {
                select(registry)
                tokenManager.switchActiveServer(serverId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                // This job outlives the picker. Deliver a failed activation to its waiting caller.
                ready.completeExceptionally(failure)
                return@launch
            }
            probeContractWithFallback(serverId) {
                // Launch before releasing the caller so a test joining the
                // scope's children after the switch returns sees this job.
                if (registry.activeServerId.value == serverId) {
                    scope.launch { refreshActiveServerDisplayName(serverId) }
                }
                ready.complete(Unit)
            }
        }
        // Cancellation before activation finishes must not release the picker as a success.
        // A completed verdict is unaffected by later background cancellation.
        job.invokeOnCompletion { failure ->
            if (failure != null) ready.completeExceptionally(failure)
        }
        ready.await()
    }

    /**
     * The contract half of every "this server just became active" path
     * ([switchToServer], pairing): runs [refreshServerContractBounded] and,
     * when that yields no verdict (bound elapsed, or the probe failed), a
     * replacement unbounded probe pinned to [serverId], so a stale
     * UPDATE_REQUIRED stops gating the session once the server answers.
     * Returns the bounded result; null means the stored verdict was left
     * alone (and, with a scope and a probe wired in, that a replacement is
     * now in flight). The replacement is skipped when [serverId] is no longer
     * active by the time the bound returns.
     *
     * With [backgroundScope] wired in, the whole sequence is launched there
     * before the caller starts waiting, and the caller only awaits the bounded
     * verdict for at most [SWITCH_PROBE_TIMEOUT_MS]. Callers usually run in a
     * UI scope (a server-list `viewModelScope`) that dies when the user
     * presses Back during the bound; that cancels only this call's wait, not
     * the probe, so the switched-to server does not stay UNKNOWN or stale
     * UPDATE_REQUIRED for the session. Without a scope everything runs inline
     * in the caller and is cancelled with it.
     */
    suspend fun refreshServerContractWithFallback(serverId: String): ServerContract? {
        val scope = backgroundScope
        if (scope == null || apiV2Probe == null) return refreshServerContractBounded()
        val bounded = CompletableDeferred<ServerContract?>()
        val job = scope.launch { probeContractWithFallback(serverId) { bounded.complete(it) } }
        // A scope torn down mid-probe must not leave the caller waiting out
        // the bound on its own; completing after a verdict is a no-op.
        job.invokeOnCompletion { bounded.complete(null) }
        return withTimeoutOrNull(SWITCH_PROBE_TIMEOUT_MS) { bounded.await() }
    }

    /**
     * The probe sequence shared by [switchToServer] and
     * [refreshServerContractWithFallback], run in the calling coroutine:
     * the bounded probe, then [onBoundedVerdict] with its result (null when
     * the stored verdict was left alone), then — only for null — the
     * replacement unbounded probe pinned to [serverId].
     */
    private suspend fun probeContractWithFallback(
        serverId: String,
        onBoundedVerdict: (ServerContract?) -> Unit,
    ) {
        val verdict = refreshServerContractBounded()
        onBoundedVerdict(verdict)
        if (verdict == null) refreshServerContractFor(serverId)
    }

    /**
     * Unbounded contract probe pinned to [serverId]: skipped if it is no
     * longer active by the time this runs, and its verdict is dropped by
     * [recordServerContract] if the active server changed while in flight.
     */
    private suspend fun refreshServerContractFor(serverId: String) {
        val probe = apiV2Probe ?: return
        val registry = serverRegistry ?: return
        if (registry.activeServerId.value != serverId) return
        recordServerContract(serverId, probe.probe().toServerContract())
    }

    /**
     * Best-effort: (re)establish the active server's v2 contract verdict, then
     * read the native branding identity and update the active registry
     * entry's fetched name. Health is a fallback for older servers without the
     * branding endpoint. Quietly no-ops if no usable name can be resolved —
     * this is purely for nicer UX in the server list.
     *
     * [knownContract] lets the connect path pass the verdict it already has
     * instead of probing twice; every other caller probes now. Both the
     * contract and the name are dropped if the active server changed while
     * the request was in flight, so a slow answer from one server never
     * relabels another.
     */
    suspend fun refreshActiveServerName(knownContract: ServerContract? = null) {
        val registry = serverRegistry ?: return
        val activeId = registry.activeServerId.value ?: return
        if (knownContract != null) recordServerContract(activeId, knownContract) else refreshServerContract()
        refreshActiveServerDisplayName(activeId)
    }

    /**
     * The name half of [refreshActiveServerName]: branding, then health as a
     * fallback, recorded only while [activeId] is still the active server.
     */
    private suspend fun refreshActiveServerDisplayName(activeId: String) {
        val registry = serverRegistry ?: return
        if (registry.activeServerId.value != activeId) return
        val branding = brandingApi?.getBranding()
        if (registry.activeServerId.value != activeId) return
        if (branding is ApiResult.NetworkError || (branding is ApiResult.Error && branding.code != 404)) return
        val brandingName = (branding as? ApiResult.Success)
            ?.data
            ?.serverName
            .usableServerName()
        val resolvedName = brandingName ?: (healthApi?.checkHealth() as? ApiResult.Success)
            ?.data
            ?.serverName
            .usableServerName()
        if (resolvedName != null && registry.activeServerId.value == activeId) {
            registry.setFetchedName(activeId, resolvedName)
        }
    }

    private fun String?.usableServerName(): String? = this?.trim()?.takeIf { it.isNotBlank() }

    /** The active server's learned [ServerContract]; [ServerContract.UNKNOWN] without a registry. */
    fun activeServerContract(): ServerContract =
        serverRegistry?.activeEntry?.value?.contract ?: ServerContract.UNKNOWN

    /**
     * [activeServerContract] as a stream, so a consumer whose gated v2 call
     * failed on a stale [ServerContract.UPDATE_REQUIRED] can re-run it once
     * the launch probe records the real verdict. Emits the current value
     * first; a single [ServerContract.UNKNOWN] without a registry.
     */
    val activeServerContractFlow: Flow<ServerContract> =
        serverRegistry?.activeEntry
            ?.map { it?.contract ?: ServerContract.UNKNOWN }
            ?.distinctUntilChanged()
            ?: flowOf(ServerContract.UNKNOWN)

    /**
     * Launch-time guard for the stored verdict. Only a settled
     * [ServerContract.V2] is safe to route on immediately. A stored
     * [ServerContract.UPDATE_REQUIRED] may be stale (server upgraded since)
     * and would gate the whole session; a stored [ServerContract.UNKNOWN]
     * (every entry saved by a build before the v2 migration) passes
     * [org.siloserver.silo.network.apiv2.ApiV2Gate], so authenticated startup
     * consumers would race the background probe and could receive raw v2
     * 404s from a v1-only server before UPDATE_REQUIRED is recorded — and
     * those one-shot loads do not retry. Both unsettled states probe now and
     * wait at most [timeoutMs] so startup consumers see a real verdict.
     * Returns the recorded verdict, or null when nothing was recorded
     * (stored V2, no probe wired in, timed out, or the probe failed) — pass
     * it to [refreshActiveServerName] as `knownContract`: a verdict avoids a
     * second probe, while null makes that call probe again so a briefly
     * unreachable server is retried.
     */
    suspend fun awaitContractRefreshIfUnsettled(timeoutMs: Long = SWITCH_PROBE_TIMEOUT_MS): ServerContract? {
        if (activeServerContract() == ServerContract.V2) return null
        return refreshServerContractBounded(timeoutMs)
    }

    /**
     * [refreshServerContract] with a wall-clock bound. Every path that awaits
     * the probe before letting the user (or a peer, in pairing) proceed goes
     * through here so the bound lives in one place. Returns a real verdict
     * ([ServerContract.V2] or [ServerContract.UPDATE_REQUIRED]) only; null
     * means nothing was recorded — no probe wired in, the server did not
     * answer within [timeoutMs], or the probe failed (connection error, 5xx)
     * — and the stored verdict is left alone. "No verdict" is uniform so
     * callers re-probe on null instead of treating a transient failure as
     * settled, which would otherwise leave a stale UPDATE_REQUIRED gating the
     * whole session.
     */
    suspend fun refreshServerContractBounded(timeoutMs: Long = SWITCH_PROBE_TIMEOUT_MS): ServerContract? =
        withTimeoutOrNull(timeoutMs) { refreshServerContract() }
            ?.toServerContract()
            ?.takeUnless { it == ServerContract.UNKNOWN }

    /**
     * Runs the v2 contract probe against [serverUrl] (a candidate the app is
     * not connected to yet) without recording anything, bounded to
     * [timeoutMs]. Null when no probe is wired in (single-server hosts,
     * tests) or the candidate accepted the socket but did not answer within
     * the bound — "no verdict", which the connect path treats the same as a
     * [ApiV2ProbeResult.Failure]: it moves on to the setup call, whose own
     * client timeout decides reachability. Unbounded, a stalled candidate
     * held the setup spinner for the client's ~60 s timeout per candidate
     * (HTTPS then HTTP for a bare host) before the setup call waited again.
     */
    suspend fun probeServerContract(
        serverUrl: String,
        timeoutMs: Long = SWITCH_PROBE_TIMEOUT_MS,
    ): ApiV2ProbeResult? {
        val probe = apiV2Probe ?: return null
        return withTimeoutOrNull(timeoutMs) { probe.probe(serverUrl) }
    }

    /**
     * Records [contract] on the active registry entry when it is a verdict
     * ([ServerContract.V2] or [ServerContract.UPDATE_REQUIRED]); an
     * [ServerContract.UNKNOWN] result leaves the stored state alone, because a
     * transport, TLS, auth, rate-limit, or server error says nothing about
     * the contract.
     */
    suspend fun recordServerContract(contract: ServerContract) {
        val activeId = serverRegistry?.activeServerId?.value ?: return
        recordServerContract(activeId, contract)
    }

    /**
     * Records [contract] for [serverId] only while it is still the active
     * server, so a probe answer that arrives after a switch cannot overwrite
     * the newer server's state.
     */
    private suspend fun recordServerContract(serverId: String, contract: ServerContract) {
        if (contract == ServerContract.UNKNOWN) return
        val registry = serverRegistry ?: return
        if (registry.activeServerId.value != serverId) return
        registry.setContract(serverId, contract)
    }

    /**
     * Runs the v2 contract probe once against the active server and records
     * the verdict. Called when a connection is established, restored on
     * launch, switched to, or its identity is refreshed — never per request.
     * A failure records nothing (the stored state stays as it was), and a
     * result for a server that is no longer active is dropped.
     */
    suspend fun refreshServerContract(): ApiV2ProbeResult? {
        val probe = apiV2Probe ?: return null
        val activeId = serverRegistry?.activeServerId?.value
        val result = probe.probe()
        if (activeId != null) recordServerContract(activeId, result.toServerContract())
        return result
    }
}

/**
 * The verdict to record once a v2 operation (the connect path's
 * `/api/v2/system/setup` call) has succeeded against a candidate: that answer
 * is itself proof of v2, whatever the earlier bounded candidate probe said. A
 * probe [ApiV2ProbeResult.Failure] or timeout is no verdict and must not be
 * mapped through [toServerContract] into a non-null [ServerContract.UNKNOWN]
 * here — [AuthRepository.refreshActiveServerName] neither records UNKNOWN
 * nor re-probes when handed a known contract, so a stale UPDATE_REQUIRED
 * would survive a successful v2 connection. Only the probe's
 * [ApiV2ProbeResult.UpdateServer] is acted on, before the setup call.
 */
val CONTRACT_PROVEN_BY_V2_RESPONSE: ServerContract = ServerContract.V2

/** Maps a probe outcome to the stored state; failures are [ServerContract.UNKNOWN] (no verdict). */
fun ApiV2ProbeResult.toServerContract(): ServerContract = when (this) {
    is ApiV2ProbeResult.V2 -> ServerContract.V2
    ApiV2ProbeResult.UpdateServer -> ServerContract.UPDATE_REQUIRED
    ApiV2ProbeResult.JellyfinCompatEndpoint,
    is ApiV2ProbeResult.Failure,
    -> ServerContract.UNKNOWN
}

/** See [AuthRepository.captureSignOutTarget]. */
class SignOutTarget internal constructor(
    internal val scope: AuthScopeSnapshot?,
    internal val loginId: String?,
    internal val valid: Boolean,
) {
    private fun isSavedAccount(serverId: String, accountId: String?): Boolean =
        valid && scope?.serverId == serverId && scope.accountId == accountId

    /** True only for the saved account and login that requested this sign-out. */
    fun isSavedLogin(serverId: String, accountId: String?, loginId: String?): Boolean =
        isSavedAccount(serverId, accountId) && this.loginId == loginId

    /** True only for another durable login on the saved account that requested this sign-out. */
    fun isReplacementLogin(serverId: String, accountId: String?, loginId: String): Boolean =
        isSavedAccount(serverId, accountId) && this.loginId != loginId

    override fun toString(): String = "SignOutTarget(<redacted>)"
}
