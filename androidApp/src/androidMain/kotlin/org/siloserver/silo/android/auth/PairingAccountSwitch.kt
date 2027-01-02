package org.siloserver.silo.android.auth

import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.repository.AuthRepository

/**
 * Opens [accountId] on [serverId] for Sign in a TV, when it can't approve
 * where it is, and returns the route to show, or null when it couldn't be
 * opened. Null [accountId] is a new account.
 *
 * Its remembered profile closes, as Change Account does, so a protected one
 * asks for its PIN. [signInAgain]: the server turned the account down, so the
 * sign-in page comes before any of its cached profiles. The saved session
 * stays: a 401 can also come from a proxy or a failed refresh, and signing in
 * replaces it anyway.
 */
internal suspend fun openAccountForPairing(
    serverId: String,
    accountId: String?,
    signInAgain: Boolean,
    authRepository: AuthRepository,
    serverRegistry: ServerRegistry,
    tokenManager: TokenManager,
    activeProfileReset: ActiveProfileReset,
): String? {
    authRepository.switchToAccount(serverId, accountId)
    if (serverRegistry.activeServerId.value != serverId || serverRegistry.activeAccountId.value != accountId) return null
    // Read before closing: until something reads it after a switch, the token
    // storage can still be on the account before, and would close its profile.
    val signedIn = !tokenManager.getAccessToken().isNullOrBlank()
    if (signedIn || signInAgain) activeProfileReset.clearActiveProfile()
    return if (signInAgain || !signedIn) Route.Login.route else Route.ProfileSelection.route
}
