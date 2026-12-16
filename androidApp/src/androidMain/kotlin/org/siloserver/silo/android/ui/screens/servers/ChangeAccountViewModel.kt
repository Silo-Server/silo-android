package org.siloserver.silo.android.ui.screens.servers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.common.sync.ProfileAccess
import org.siloserver.silo.common.sync.ProfileFace
import org.siloserver.silo.common.sync.groupVerifiedServers
import org.siloserver.silo.common.sync.useProfileAccess
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.model.server.AccountCard
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.AccountServerGroup
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.model.server.buildAccountGroups
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.PairedProfileChoice
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.repository.AccountProfilesRefresher
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.toCached

/** Where Change Account sends the person once a choice has been applied. */
enum class ChangeAccountDestination {
    /**
     * An account was opened (another one, or the open one while no profile
     * is): its "Who's watching?", waiting for a choice.
     */
    Picker,

    /** The open account was chosen: back to its picker. */
    CurrentPicker,

    /** Sign-in on the now-active server: a new account, or an expired one with its username filled in. */
    SignIn,
}

data class FailedAccountSwitch(val serverId: String, val accountId: String?)

data class ChangeAccountUiState(
    /** Saved servers, the active one first and then by last use, each with its accounts. */
    val groups: List<AccountServerGroup> = emptyList(),
    /** A switch is running: rows ignore taps. */
    val isWorking: Boolean = false,
    val destination: ChangeAccountDestination? = null,
    val failedSwitch: FailedAccountSwitch? = null,
)

/**
 * Change Account (owner decision 2026-11-02, Roku spec §7.5): every saved
 * server's accounts with their profile counts, to open another account, sign
 * one in again, or add an account or a server. Profile counts come from each
 * account's cached list, refreshed while the screen is open. It is also what
 * Profile Selection shows in the picker's place when several accounts are
 * saved.
 */
class ChangeAccountViewModel(
    private val registry: ServerRegistry,
    private val authRepository: AuthRepository,
    private val tokenManager: EncryptedTokenManagerImpl,
    private val profileApi: ProfileApi,
    private val profileRepository: ProfileRepository,
    private val profilesRefresher: AccountProfilesRefresher,
    /** Pushes settings still waiting to sync while the account they were made on is active. */
    private val flushPendingSettings: suspend () -> Unit,
    /** Drops the per-profile caches once another account is active, as a server switch does. */
    private val clearProfileCaches: () -> Unit,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChangeAccountUiState())
    val uiState: StateFlow<ChangeAccountUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(registry.entries, registry.accounts, registry.activeServerId, registry.activeAccountId) {
                    entries, accounts, activeServerId, activeAccountId ->
                // An account counts as open only while it has a session.
                val open = activeAccountId?.takeIf { !tokenManager.getAccessToken().isNullOrBlank() }
                buildAccountGroups(entries, accounts, activeServerId, open).groupVerifiedServers()
            }.collect { groups ->
                _uiState.update { it.copy(groups = groups) }
            }
        }
        viewModelScope.launch { runCatching { profilesRefresher.refreshAll() } }
    }

    /**
     * An account row. The open one returns to its picker; one that needs to
     * sign in again opens sign-in with its username filled in; any other
     * becomes active on its server and shows its picker, which waits for a
     * choice (a single profile without a PIN still opens).
     *
     * [noProfileOpen]: this screen is the root in the picker's place
     * (Profile Selection asked with several accounts saved), so the open
     * account is chosen like any other.
     */
    fun onAccount(card: AccountCard, noProfileOpen: Boolean = false) {
        if (_uiState.value.isWorking || accountSwitch.isLocked) return
        val account = card.account
        if (card.isCurrent && !account.needsSignIn) {
            val destination = if (noProfileOpen) {
                SignInHandoff.skipsSingleProfilePicker = true
                ChangeAccountDestination.Picker
            } else {
                ChangeAccountDestination.CurrentPicker
            }
            _uiState.update { it.copy(destination = destination) }
            return
        }
        switchTo(account.serverId, account.localAccountId)
    }

    /** "Add an account" / "Sign in on {server}": the server becomes active with no account, and sign-in adds one. */
    fun onAddAccount(serverId: String) = switchTo(serverId, accountId = null)

    fun dismissSwitchFailure() {
        _uiState.update { it.copy(failedSwitch = null) }
    }

    fun retrySwitch() {
        val failed = _uiState.value.failedSwitch ?: return
        switchTo(failed.serverId, failed.accountId)
    }

    private fun switchTo(serverId: String, accountId: String?) {
        if (_uiState.value.isWorking || accountSwitch.isLocked) return
        _uiState.update { it.copy(isWorking = true, failedSwitch = null) }
        viewModelScope.launch {
            try {
                val switched = switchActiveAccount(
                    registry, authRepository, serverId, accountId, flushPendingSettings, clearProfileCaches,
                ) {
                    val signedIn = accountId != null && !tokenManager.getAccessToken().isNullOrBlank()
                    if (!signedIn) {
                        _uiState.update { it.copy(destination = ChangeAccountDestination.SignIn) }
                    } else {
                        // Ask for a PIN again when opening a remembered protected profile.
                        profileRepository.clearProfile()
                        SignInHandoff.skipsSingleProfilePicker = true
                        _uiState.update { it.copy(destination = ChangeAccountDestination.Picker) }
                    }
                }
                if (!switched) _uiState.update { it.copy(failedSwitch = FailedAccountSwitch(serverId, accountId)) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                _uiState.update { it.copy(failedSwitch = FailedAccountSwitch(serverId, accountId)) }
            } finally {
                _uiState.update { it.copy(isWorking = false) }
            }
        }
    }

    suspend fun openSharedProfile(sync: PhoneSync, face: ProfileFace, access: ProfileAccess, opened: () -> Unit) {
        check(!_uiState.value.isWorking && _uiState.value.destination == null)
        check(tryAccountSwitch {
            try {
                _uiState.update { it.copy(isWorking = true) }
                val expected = requireNotNull(tokenManager.snapshotCurrentScope())
                require(expected.credentialGenerationId == null)
                val destination = sharedProfileDestination(
                    registry.entries.value, registry.accounts.value, access.account.serverId, access.account.accountId,
                    expected.identityGeneration,
                ) { scope -> tokenManager.getAccessTokenForScope(scope)?.let(access::matchesSession) == true }
                val account = requireNotNull(destination.accountId)
                val login = requireNotNull(tokenManager.savedLoginId(destination.serverId, account))
                if (account != expected.accountId) {
                    withTimeoutOrNull(ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS) { flushPendingSettings() }
                }
                // Read under the saved login. The original account stays active until the
                // destination, its profile and its PIN proof can be committed together.
                val response = profileApi.listProfiles(destination)
                require(response is ApiResult.Success)
                val profiles = response.data.profiles
                require(profiles.single { it.id == access.id }.syncId == face.id)
                require(tokenManager.cachePairedProfiles(expected, destination.serverId, account, login, profiles.map { it.toCached() }))
                val caller = currentCoroutineContext()
                sync.useProfileAccess(face, access) { id, proof ->
                    require(tokenManager.getAccessTokenForScope(destination)?.let(access::matchesSession) == true)
                    val choice = PairedProfileChoice(destination.serverId, account, login, face.id, id, proof)
                    require(tokenManager.commitPairedProfiles(expected, listOf(choice), account) { caller.isActive })
                }
                val selected = requireNotNull(tokenManager.snapshotCurrentScope())
                require(selected.identityGeneration == expected.identityGeneration + 1 && selected.credentialGenerationId == null &&
                    selected.serverId == destination.serverId && selected.accountId == account && selected.profileId == access.id)
                if (account != expected.accountId) clearProfileCaches()
                profileRepository.profileSelectionCommitted()
                opened()
            } finally {
                _uiState.update { it.copy(isWorking = false) }
            }
        })
    }

    fun onDestinationConsumed() {
        _uiState.update { it.copy(destination = null) }
    }
}

// Settings and the picker can have different view model instances.
private val accountSwitch = Mutex()

internal suspend fun tryAccountSwitch(block: suspend () -> Unit): Boolean {
    if (!accountSwitch.tryLock()) return false
    try {
        block()
        return true
    } finally {
        accountSwitch.unlock()
    }
}

internal suspend fun sharedProfileDestination(
    entries: List<ServerEntry>,
    accounts: List<AccountEntry>,
    serverId: String,
    userId: String,
    generation: Long,
    matches: suspend (AuthScopeSnapshot) -> Boolean,
): AuthScopeSnapshot {
    val servers = entries.filter { it.verifiedServerId == serverId }.associateBy { it.id }
    for (account in accounts.sortedBy { it.localAccountId }) {
        if (account.needsSignIn || account.serverUserId != userId) continue
        val server = servers[account.serverId] ?: continue
        val scope = AuthScopeSnapshot.profileless(server.id, server.url, generation, account.localAccountId)
        if (matches(scope)) return scope
    }
    error("Shared profile session changed")
}

/**
 * Makes [serverId]'s [accountId] (null: no account, so sign-in adds one)
 * active, as Change Account and Settings › Accounts do. Settings still
 * waiting to sync are pushed first, within [ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS],
 * and the previous identity's per-profile caches are dropped after. Returns
 * false when the switch did not take (another switch won meanwhile).
 * Even matching registry IDs can represent a previously interrupted activation.
 */
internal suspend fun switchActiveAccount(
    registry: ServerRegistry,
    authRepository: AuthRepository,
    serverId: String,
    accountId: String?,
    flushPendingSettings: suspend () -> Unit,
    clearProfileCaches: () -> Unit,
    switched: suspend () -> Unit = {},
): Boolean {
    accountSwitch.lock()
    try {
        val previousServer = registry.activeServerId.value
        val previousAccount = registry.activeAccountId.value
        if (previousServer != serverId || previousAccount != accountId) {
            withTimeoutOrNull(ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS) { flushPendingSettings() }
        }
        try {
            // AuthRepository continues activation in its own scope if the caller leaves.
            // Keep the lock until that activation hands back control.
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { authRepository.switchToAccount(serverId, accountId) }
        } finally {
            if (registry.activeServerId.value != previousServer || registry.activeAccountId.value != previousAccount) {
                clearProfileCaches()
            }
        }
        currentCoroutineContext().ensureActive()
        if (registry.activeServerId.value != serverId || registry.activeAccountId.value != accountId) return false
        switched()
        return true
    } finally {
        accountSwitch.unlock()
    }
}

private const val ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS = 5_000L
