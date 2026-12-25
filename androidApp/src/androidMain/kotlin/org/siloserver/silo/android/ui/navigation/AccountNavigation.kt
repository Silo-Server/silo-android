package org.siloserver.silo.android.ui.navigation

import java.io.Serializable
import org.siloserver.silo.android.push.tolerateFailure
import org.siloserver.silo.model.server.CachedProfile
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.AuthRepository

// Routing rules for several accounts (owner decision 2026-11-02, Roku spec
// §7.5): "Who's watching?" shows the open account's profiles only, and Change
// Account reaches the others. Shared by launch, sign-out and session expiry.
// When Profile Selection asks with several accounts saved, Change Account
// shows in the picker's place.

/** Another saved account, on any server, still has a session to open. */
internal fun ServerRegistry.hasOtherSession(): Boolean {
    val active = activeAccountId.value
    return accounts.value.any { it.localAccountId != active && !it.needsSignIn }
}

/** Change Account has something besides the active account: another account or another server. */
internal fun ServerRegistry.hasOtherAccountsOrServers(): Boolean {
    val active = activeAccountId.value
    return accounts.value.any { it.localAccountId != active } || entries.value.size > 1
}

/**
 * Where to go with no account open (after a sign-out or an expiry): Change
 * Account as the root while another account has a session, sign-in
 * otherwise, server setup when nothing is saved.
 */
internal fun ServerRegistry.routeAfterSignOut(): String = when {
    entries.value.isEmpty() -> Route.ServerSetup.route
    hasOtherSession() -> Route.ChangeAccount().route
    else -> Route.Login.route
}

/**
 * The account in use, and its [profileId] when that profile may open again by
 * itself: somebody opened it, and it has no PIN.
 */
internal data class IdentityInUse(val serverId: String?, val accountId: String?, val profileId: String?) : Serializable

/**
 * [profileOpen]: the screens of a profile are up. An account also remembers
 * the profile it used last, which says nothing about who holds the phone now.
 */
internal fun ServerRegistry.identityInUse(profileOpen: Boolean): IdentityInUse {
    val account = activeAccount.value?.takeIf { it.serverId == activeServerId.value }
    val profile = account?.takeIf { profileOpen && !it.needsSignIn }
        ?.cachedProfiles?.firstOrNull { it.id == account.profileId && !it.hasPin }
    return IdentityInUse(activeServerId.value, account?.localAccountId, profile?.id)
}

/**
 * What server setup found when it opened: the servers already saved, and the
 * identity in use. Read before connecting, which saves a server and makes it
 * active.
 */
internal data class BeforeServerSetup(val savedServerIds: Set<String>, val identity: IdentityInUse) : Serializable

internal fun ServerRegistry.beforeServerSetup(profileOpen: Boolean) =
    BeforeServerSetup(entries.value.mapTo(HashSet()) { it.id }, identityInUse(profileOpen))

/**
 * A sign-in that followed connecting to [serverId] in server setup. Kept with
 * the navigation entry, so it is still known after Android ended Silo's process.
 */
internal data class NewServerSignIn(val serverId: String, val before: BeforeServerSetup) : Serializable

/**
 * Leaves [signIn], and returns the screen to show. The account used before it
 * is active again, and its server is forgotten when it was new and still
 * unused (silo-apple `AppRouter.leaveSignIn`, and the TV's Change server).
 *
 * Only the profile that was open before opens again, and only without a PIN
 * ([IdentityInUse.profileId]). The account may remember another one:
 * [clearActiveProfile] closes it, and the person chooses.
 */
internal suspend fun ServerRegistry.leaveNewServer(
    authRepository: AuthRepository,
    signIn: NewServerSignIn,
    mayReopenProfile: Boolean,
    clearActiveProfile: suspend () -> Unit,
): String {
    val before = signIn.before.identity
    // Not active when a launch already opened the account before it.
    val wasActive = activeServerId.value == signIn.serverId
    val mayReopen = mayReopenProfile && before.profileId != null
    // Before the removal, which would open an account with its profile closed.
    if (wasActive && entries.value.any { it.id == before.serverId }) {
        tolerateFailure { authRepository.switchToAccount(before.serverId!!, before.accountId, keepsProfile = mayReopen) }
    }
    // Only a server this visit saved may go: removing one deletes its downloads and progress.
    if (signIn.serverId !in signIn.before.savedServerIds) {
        // A removal that can't be saved leaves the server listed in Change Account.
        tolerateFailure { removeIfUnused(signIn.serverId) }
    }
    if (wasActive && activeServerId.value != before.serverId) {
        tolerateFailure { activeServerId.value?.let { authRepository.switchToServer(it) } }
    }
    if (mayReopen && identityInUse(profileOpen = true) == before) {
        return Route.OnboardingTour.route
    }
    clearActiveProfile()
    val onlyAccountOpen = activeAccount.value?.needsSignIn == false && accounts.value.size == 1
    return if (onlyAccountOpen) Route.ProfileSelection.route else Route.ChangeAccount().route
}

/**
 * The open account's only profile, when it has no PIN: the picker never shows
 * for it. With one account saved, launch and return rules keep that profile
 * instead of asking. A launch with no profile remembered opens it when the
 * server does not answer; when it does, its current list decides (see
 * `launchOnlyProfileId`). With several saved, Profile Selection asks whose
 * account instead (see `profileSelectionPrompt`).
 */
internal fun ServerRegistry.onlyOpenTile(): CachedProfile? {
    val account = activeAccount.value ?: return null
    if (account.needsSignIn || account.serverId != activeServerId.value) return null
    return account.cachedProfiles.singleOrNull()?.takeIf { !it.hasPin }
}

/** [onlyOpenTile] exists: the open account has one profile and it has no PIN. */
internal fun ServerRegistry.hasSingleOpenTile(): Boolean = onlyOpenTile() != null
