package org.siloserver.silo.android.ui.screens.servers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.model.server.AccountCard
import org.siloserver.silo.model.server.AccountServerGroup
import org.siloserver.silo.model.server.buildAccountGroups
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.repository.AccountProfilesRefresher
import org.siloserver.silo.repository.AuthRepository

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

    /** Sign-in over this screen, for another account beside the open one. */
    AddAccount,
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
    private val tokenManager: TokenManager,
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
                buildAccountGroups(entries, accounts, activeServerId, open)
            }.collect { groups ->
                _uiState.update { it.copy(groups = groups) }
            }
        }
        viewModelScope.launch {
            // The saved counts are on screen already, and redrawing them while the screen or sheet opens drops frames.
            delay(ENTER_MS)
            runCatching { profilesRefresher.refreshAll() }
        }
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

    /**
     * "Add an account" / "Sign in on {server}": the server becomes active with
     * no account, and sign-in adds one. An account open there stays open until
     * another signs in, so leaving sign-in returns to it.
     */
    fun onAddAccount(serverId: String) {
        if (!registry.hasOpenAccountOn(serverId)) {
            switchTo(serverId, accountId = null)
        } else if (!_uiState.value.isWorking && !accountSwitch.isLocked) {
            _uiState.update { it.copy(isWorking = true) }
            viewModelScope.launch {
                flushBeforeAddingAccount(flushPendingSettings)
                _uiState.update { it.copy(isWorking = false, destination = ChangeAccountDestination.AddAccount) }
            }
        }
    }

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
                        SignInHandoff.skipsSingleProfilePicker = true
                        _uiState.update { it.copy(destination = ChangeAccountDestination.Picker) }
                    }
                }
                if (!switched) _uiState.update { it.copy(failedSwitch = FailedAccountSwitch(serverId, accountId)) }
            } catch (cancel: CancellationException) {
                // The screen closed, but the switch itself finishes.
                throw cancel
            } catch (_: Exception) {
                _uiState.update { it.copy(failedSwitch = FailedAccountSwitch(serverId, accountId)) }
            } finally {
                _uiState.update { it.copy(isWorking = false) }
            }
        }
    }

    fun onDestinationConsumed() {
        _uiState.update { it.copy(destination = null) }
    }
}

/** [serverId] is the active server and an account is open there: signing in to another needs no switch first. */
internal fun ServerRegistry.hasOpenAccountOn(serverId: String): Boolean =
    activeServerId.value == serverId && activeAccount.value?.needsSignIn == false

/**
 * Pushes the open account's settings that still wait to sync, within
 * [ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS]: once another account signs in they have
 * nowhere to go. A failed push doesn't keep anyone from signing in.
 */
internal suspend fun flushBeforeAddingAccount(flushPendingSettings: suspend () -> Unit) {
    try {
        withTimeoutOrNull(ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS) { flushPendingSettings() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // Best effort, like the timeout.
    }
}

// Settings and the picker can have different view model instances.
private val accountSwitch = Mutex()

/**
 * Makes [serverId]'s [accountId] (null: no account, so sign-in adds one)
 * active, as Change Account and Settings › Accounts do. Settings still
 * waiting to sync are pushed first, within [ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS],
 * and the previous identity's per-profile caches are dropped after. The
 * account opens with no profile, so its picker asks. Returns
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

/** Longer than Change Account or the profile switcher takes to open. */
private const val ENTER_MS = 600L

private const val ACCOUNT_SWITCH_FLUSH_TIMEOUT_MS = 5_000L
