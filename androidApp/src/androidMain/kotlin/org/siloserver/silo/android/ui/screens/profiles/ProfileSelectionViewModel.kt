package org.siloserver.silo.android.ui.screens.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.downloads.OtherDownloads
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.auth.isPasswordChangeRequired
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.authorizedProfileToken
import org.siloserver.silo.model.profile.householdPrimary
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ProfileCommitResult
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.ProfileVerificationRecovery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.model.server.CachedProfile
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.repository.AccountProfilesRefresher

data class ProfileSelectionUiState(
    val profiles: List<Profile> = emptyList(),
    val canManageProfiles: Boolean = false,
    val isLoading: Boolean = false,
    val error: UiText? = null,
    val isManageMode: Boolean = false,
    /** Non-null when a PIN-protected profile was tapped and the dialog should show. */
    val pinDialogProfile: Profile? = null,
    /** The open PIN prompt is the primary profile's, unlocking manage mode rather than selecting it. */
    val pinForManagement: Boolean = false,
    val pinIsVerifying: Boolean = false,
    val pinError: UiText? = null,
    /** Bumped on each rejected PIN so the dots shake and the entry clears. */
    val pinErrorCount: Int = 0,
    /** The signed-in account's username, shown under the title; null until read. */
    val accountName: String? = null,
    /** A one-profile household is being opened straight after sign-in; the picker stays hidden. */
    val openingOnlyProfile: Boolean = false,
    /** Set after a profile is successfully selected. */
    val selectedProfileId: String? = null,
    /** Non-null when a delete was requested and the confirm dialog should show. */
    val deleteDialogProfile: Profile? = null,
    /** That profile has downloads on this device, which go with it. */
    val deleteDialogHasDownloads: Boolean = false,
    /** The profile this session is signed in as — deleting it needs a
     *  stronger warning and clears the local selection first. */
    val activeProfileId: String? = null,
    /** Manage mode just started for "Add profile"; the screen opens the add form and consumes this. */
    val openAddProfile: Boolean = false,
    /**
     * The open account's last profile list (the registry's cache), drawn
     * when the live load fails, so the picker still works when the server
     * can't be reached.
     */
    val cachedProfiles: List<Profile> = emptyList(),
    /**
     * The open account's sign-in expired: its cached profiles are not
     * offered (they would open an account with no session); the screen sends
     * the person to sign in again.
     */
    val signInRequired: Boolean = false,
    /**
     * The latest load found a temporary password, so the server refuses
     * profiles until it is replaced: the visible picker hands over to "Choose
     * a new password" and consumes this, keeping its loading state meanwhile.
     * Every load derives it afresh, so a picker shown again (which reloads)
     * hands off again or shows the grid; it never waits on an earlier answer.
     */
    val requiresPasswordChange: Boolean = false,
) {
    /** The live grid, or the cached one when the live load failed. */
    val shownProfiles: List<Profile>
        get() = profiles.ifEmpty { if (isLoading) emptyList() else cachedProfiles }
}

class ProfileSelectionViewModel(
    private val profileRepository: ProfileRepository,
    private val authRepository: AuthRepository? = null,
    private val consumeSkipsSingleProfile: () -> Boolean = SignInHandoff::consumeSkipsSingleProfilePicker,
    private val profileVerificationRecovery: ProfileVerificationRecovery? = null,
    private val registry: ServerRegistry? = null,
    private val tokenManager: TokenManager? = null,
    private val profilesRefresher: AccountProfilesRefresher? = null,
    private val rearmSkipsSingleProfile: () -> Unit = { SignInHandoff.skipsSingleProfilePicker = true },
    private val otherDownloads: OtherDownloads? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProfileSelectionUiState())
    val uiState: StateFlow<ProfileSelectionUiState> = _uiState.asStateFlow()

    /** Monotonic generation for PIN verification; see [onPinEntered]. */
    private var pinAttempt: Int = 0

    /** Monotonic generation for profile-list loads; see [loadProfiles]. */
    private var loadAttempt: Int = 0

    /**
     * Read once, on the first load: a sign-in that just finished asked to
     * skip a one-person picker (see [SignInHandoff]).
     */
    private var skipsSingleProfile: Boolean? = null

    /** "Add profile" asked for manage mode; open the add form once it starts. */
    private var addAfterUnlock = false

    init {
        loadProfiles()
        reloadWhenUpdateRequiredLifts()
        reloadWhenStaleProfileCleared()
        leaveManageModeWhenSessionEnds()
        followOpenAccount()
    }

    /**
     * Keeps the open account's cached profile list (drawn when the server
     * can't be reached) and reloads the live grid when another account
     * becomes active.
     */
    private fun followOpenAccount() {
        val registry = registry ?: return
        viewModelScope.launch {
            registry.activeAccount
                .map { account ->
                    val expired = account?.needsSignIn == true
                    expired to if (account == null || expired) emptyList() else account.cachedProfiles.map { it.toProfile() }
                }
                .distinctUntilChanged()
                .collect { (expired, cached) ->
                    _uiState.update { it.copy(cachedProfiles = cached, signInRequired = expired) }
                }
        }
        viewModelScope.launch {
            combine(registry.activeServerId, registry.activeAccountId) { server, account -> server to account }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    // The previous account's grid is not this one's: clear it
                    // before the reload, so it is never drawn or tapped meanwhile.
                    // A PIN check still in flight belongs to that grid too, and
                    // so does the household manager it may have unlocked.
                    pinAttempt++
                    addAfterUnlock = false
                    profileRepository.householdManagement.end()
                    _uiState.update {
                        it.copy(
                            profiles = emptyList(),
                            pinDialogProfile = null,
                            pinForManagement = false,
                            pinIsVerifying = false,
                            pinError = null,
                            deleteDialogProfile = null,
                            isManageMode = false,
                            openAddProfile = false,
                        )
                    }
                    loadProfiles()
                }
        }
    }

    /**
     * A load sent with a profile token the server no longer accepts fails with
     * `profile_verification_required`. The recovery then clears that profile,
     * and the grid reloads without it instead of leaving the error up.
     */
    private fun reloadWhenStaleProfileCleared() {
        val recovery = profileVerificationRecovery ?: return
        viewModelScope.launch {
            recovery.profileCleared.collect { loadProfiles() }
        }
    }

    /** Cancel on a re-prompt for the primary's PIN ends the session; manage mode goes with it. */
    private fun leaveManageModeWhenSessionEnds() {
        viewModelScope.launch {
            profileRepository.householdManagement.isActive.collect { active ->
                if (!active && _uiState.value.isManageMode) {
                    _uiState.update { it.copy(isManageMode = false, deleteDialogProfile = null) }
                }
            }
        }
    }

    /**
     * The account and profile lookups in [loadProfiles] are gated v2 calls.
     * On launch the stored verdict can be a stale UPDATE_REQUIRED (server
     * upgraded since), which the gate rejects without a request; once the
     * launch probe records V2 the grid must be reloaded so the manage
     * affordances match the real answer.
     */
    private fun reloadWhenUpdateRequiredLifts() {
        val contracts = authRepository?.activeServerContractFlow ?: return
        viewModelScope.launch {
            var previous: ServerContract? = null
            contracts.collect { contract ->
                if (previous == ServerContract.UPDATE_REQUIRED && contract == ServerContract.V2) {
                    loadProfiles()
                }
                previous = contract
            }
        }
    }

    /**
     * The identity the displayed grid was fetched under.
     *
     * Every selection is qualified with it, protected or not. Passing null for
     * unprotected picks disabled the guard for exactly the case with no PIN
     * round trip to re-establish scope — so if another account became active
     * between the grid being accepted and the commit entering the barrier, one
     * account's profile id was written into the other's token slot.
     */
    private var gridScope: AuthScopeSnapshot? = null

    /**
     * @param clearError false keeps an existing error banner (e.g. a failed
     * delete's explanation) visible across the follow-up list refresh, which
     * would otherwise silently swallow it.
     */
    fun loadProfiles(clearError: Boolean = true) {
        val load = ++loadAttempt
        viewModelScope.launch {
            // No signed-in account is active (signed out, an expired account,
            // or a sign-in for a new one): nothing is asked of the server.
            if (tokenManager != null && tokenManager.getAccessToken().isNullOrBlank()) {
                if (load != loadAttempt) return@launch
                gridScope = null
                profileRepository.householdManagement.end()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = null,
                        profiles = emptyList(),
                        canManageProfiles = false,
                        isManageMode = false,
                        deleteDialogProfile = null,
                        requiresPasswordChange = false,
                    )
                }
                return@launch
            }
            _uiState.update {
                it.copy(isLoading = true, error = if (clearError) null else it.error, requiresPasswordChange = false)
            }

            val loadAccountId = registry?.activeAccountId?.value
            val scope = profileRepository.captureIdentityScope()
            val activeId = profileRepository.getActiveProfileId()
            val skipSingle = skipsSingleProfile ?: consumeSkipsSingleProfile().also { skipsSingleProfile = it }
            val user = (authRepository?.getCurrentUser() as? ApiResult.Success)?.data
            val result = profileRepository.listProfiles()
            // Two separate reasons to drop this response: a newer load
            // superseded it, or the identity it was fetched under is gone.
            // The second is the one that matters — a stale grid lets the user
            // pick a profile from a session the app no longer holds.
            if (load != loadAttempt) return@launch
            if (!profileRepository.identityScopeUnchanged(scope)) {
                // The displayed grid is gone, so its scope must go with it.
                // Leaving a scope behind for an empty grid is stale metadata
                // that a later selection could be qualified against.
                gridScope = null
                profileRepository.householdManagement.end()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        profiles = emptyList(),
                        canManageProfiles = false,
                        isManageMode = false,
                        deleteDialogProfile = null,
                    )
                }
                return@launch
            }

            when (result) {
                is ApiResult.Success -> {
                    // The scope moves with the grid, and ONLY with it. Assigning
                    // it before this point meant a reload that failed under a
                    // NEW identity left the OLD grid on screen qualified by the
                    // NEW scope — so picking a profile from the old session was
                    // accepted as belonging to the new one. That is worse than
                    // the unguarded commit this was meant to fix.
                    gridScope = scope
                    // A household with one profile and no PIN doesn't need a
                    // picker after signing in: open it, once.
                    val only = result.data.singleOrNull()?.takeIf { skipSingle && !it.hasPin }
                    skipsSingleProfile = false
                    // The picker's offline copy of this account's profiles.
                    profilesRefresher?.let { runCatching { it.recordActive(loadAccountId, result.data) } }
                    // The server lets the household's verified primary profile
                    // manage it, whatever the account role, so any household
                    // with a primary can.
                    val canManage = result.data.householdPrimary() != null
                    if (!canManage) profileRepository.householdManagement.end()
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            openingOnlyProfile = only != null,
                            accountName = user?.username ?: it.accountName,
                            profiles = result.data,
                            activeProfileId = activeId,
                            canManageProfiles = canManage,
                            isManageMode = if (canManage) it.isManageMode else false,
                            deleteDialogProfile = if (canManage) it.deleteDialogProfile else null,
                        )
                    }
                    if (only != null) onProfileTapped(only)
                }

                is ApiResult.Error -> if (result.isPasswordChangeRequired()) {
                    // The picker after the new password still skips a
                    // one-person household when this sign-in asked to.
                    if (skipSingle) rearmSkipsSingleProfile()
                    skipsSingleProfile = false
                    _uiState.update { it.copy(requiresPasswordChange = true) }
                } else {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = result.errorText(CommonR.string.profiles_error_loadFailed),
                        )
                    }
                }

                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(isLoading = false, error = UiText.Res(CommonR.string.profiles_error_network))
                    }
                }
            }
        }
    }

    /**
     * Entering manage mode acts as the household's primary profile, the only
     * one the server lets manage the others, whichever profile this device
     * last used. A PIN-locked primary is verified first; Cancel there leaves
     * manage mode off. The primary is never selected or remembered.
     */
    fun toggleManageMode() {
        val state = _uiState.value
        if (!state.canManageProfiles) return
        if (state.isManageMode) {
            profileRepository.householdManagement.end()
            _uiState.update { it.copy(isManageMode = false) }
            return
        }
        enterManageMode(thenAdd = false)
    }

    /**
     * "Add profile" creates a household profile, so it needs the same primary
     * profile step as Manage; the add form opens once manage mode is on.
     */
    fun requestAddProfile() {
        val state = _uiState.value
        if (!state.canManageProfiles) return
        if (state.isManageMode && profileRepository.householdManagement.isActive.value) {
            _uiState.update { it.copy(openAddProfile = true) }
        } else {
            enterManageMode(thenAdd = true)
        }
    }

    fun onAddProfileConsumed() {
        _uiState.update { it.copy(openAddProfile = false) }
    }

    private fun enterManageMode(thenAdd: Boolean) {
        val primary = _uiState.value.profiles.householdPrimary()
        if (primary == null) {
            _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_noPrimary)) }
            return
        }
        pinAttempt++
        addAfterUnlock = thenAdd
        if (primary.hasPin) {
            _uiState.update {
                it.copy(pinDialogProfile = primary, pinForManagement = true, pinIsVerifying = false, pinError = null)
            }
            return
        }
        profileRepository.householdManagement.begin(primary, profileToken = null, scope = gridScope)
        onManageModeStarted()
    }

    private fun onManageModeStarted() {
        val add = addAfterUnlock
        addAfterUnlock = false
        _uiState.update { it.copy(isManageMode = true, openAddProfile = add) }
    }

    override fun onCleared() {
        profileRepository.householdManagement.end()
        super.onCleared()
    }

    /**
     * Called when the user taps on a profile card.
     * If the profile has a PIN, opens the PIN dialog.
     * Otherwise, selects the profile immediately.
     */
    fun onProfileTapped(profile: Profile) {
        if (_uiState.value.isManageMode) {
            // In manage mode, tapping opens edit -- handled by the screen composable.
            return
        }
        // A click can already be queued when a scope mismatch clears the grid.
        // gridScope is null then, and passing it through would disable the
        // repository guard. Accept only profiles in the grid that is still
        // displayed; use the id because refreshed model instances need not be
        // referentially identical to the card's captured value.
        if (_uiState.value.profiles.none { it.id == profile.id }) return

        // Bump before branching: ANY accepted selection supersedes a
        // verification still in flight, including picking an unprotected
        // profile while a protected one is mid-verify.
        pinAttempt++

        if (profile.hasPin) {
            _uiState.update {
                it.copy(
                    pinDialogProfile = profile,
                    pinForManagement = false,
                    pinIsVerifying = false,
                    pinError = null,
                )
            }
        } else {
            // Qualified by the grid's scope. An unprotected pick has no PIN
            // round trip to re-establish identity, so without this it was the
            // one path that committed unguarded.
            selectProfile(profile.id, expectedScope = gridScope)
        }
    }

    /**
     * Verifies the entered PIN against the server for the profile in the dialog.
     */
    fun onPinEntered(pin: String) {
        val profile = _uiState.value.pinDialogProfile ?: return
        val forManagement = _uiState.value.pinForManagement
        val attempt = ++pinAttempt

        viewModelScope.launch {
            _uiState.update { it.copy(pinIsVerifying = true, pinError = null) }

            // Pin the answer to the identity that was asked, not just to the
            // dialog target: the active scope can move underneath us.
            val scope = profileRepository.captureIdentityScope()
            val result = profileRepository.verifyPin(profile.id, pin)
            // The user can cancel (or tap a different profile) while the round
            // trip is in flight. Intent proven before a suspension point is not
            // intent after it, so re-check ownership before acting: committing
            // unconditionally meant Cancel still entered the profile.
            if (attempt != pinAttempt) return@launch

            when (result) {
                is ApiResult.Success -> {
                    val token = result.data.authorizedProfileToken()
                    if (token != null && forManagement) {
                        // An account or server change during the round trip
                        // voids this answer; the reload shows the new identity.
                        if (!profileRepository.identityScopeUnchanged(scope)) {
                            dismissPinDialog()
                            loadProfiles()
                            return@launch
                        }
                        // Kept for manage mode only; the device's selection is untouched.
                        profileRepository.householdManagement.begin(profile, token, scope)
                        _uiState.update { it.copy(pinIsVerifying = false, pinDialogProfile = null, pinForManagement = false) }
                        onManageModeStarted()
                    } else if (token != null) {
                        _uiState.update { it.copy(pinIsVerifying = false, pinDialogProfile = null) }
                        selectProfile(profile.id, token, scope)
                    } else {
                        _uiState.update {
                            it.copy(pinIsVerifying = false, pinError = UiText.Res(CommonR.string.pin_wrong), pinErrorCount = it.pinErrorCount + 1)
                        }
                    }
                }

                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            pinIsVerifying = false,
                            pinError = result.errorText(CommonR.string.pin_error_verification),
                            pinErrorCount = it.pinErrorCount + 1,
                        )
                    }
                }

                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(pinIsVerifying = false, pinError = UiText.Res(CommonR.string.profiles_error_networkShort), pinErrorCount = it.pinErrorCount + 1)
                    }
                }
            }
        }
    }

    fun dismissPinDialog() {
        addAfterUnlock = false
        // Bump the generation so an in-flight verification for the dismissed
        // profile can no longer commit.
        pinAttempt++
        _uiState.update {
            it.copy(pinDialogProfile = null, pinForManagement = false, pinIsVerifying = false, pinError = null)
        }
    }

    /** Manage-mode delete tap — opens the confirmation dialog. */
    fun requestDeleteProfile(profile: Profile) {
        if (!_uiState.value.canManageProfiles) return
        val account = openAccount()
        viewModelScope.launch {
            val hasDownloads = account != null && otherDownloads?.hasAny(account.first, account.second, profile.id) == true
            _uiState.update {
                if (it.canManageProfiles && openAccount() == account) {
                    it.copy(deleteDialogProfile = profile, deleteDialogHasDownloads = hasDownloads)
                } else {
                    it
                }
            }
        }
    }

    /** The open server and account, which every profile in the grid belongs to. */
    private fun openAccount(): Pair<String, String>? =
        registry?.activeServerId?.value?.let { it to registry.activeAccountId.value.orEmpty() }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(deleteDialogProfile = null) }
    }

    fun confirmDeleteProfile() {
        val profile = _uiState.value.deleteDialogProfile ?: return
        _uiState.update { it.copy(deleteDialogProfile = null) }
        val account = openAccount()
        viewModelScope.launch {
            // Order matters: the DELETE is authorized by the household
            // manager's (primary profile's) headers, but the signed-in
            // profile's credentials stay intact until the server has
            // answered. Only after a successful delete of the signed-in
            // profile do we clear the local
            // selection — BEFORE reloading, so the list refresh doesn't ride
            // the now-invalidated profile token (previously that errored and
            // rendered an empty list — "all profiles gone").
            when (val result = profileRepository.deleteProfile(profile.id)) {
                is ApiResult.Success -> {
                    if (profile.id == _uiState.value.activeProfileId) {
                        profileRepository.clearProfile()
                        _uiState.update { it.copy(activeProfileId = null) }
                    }
                    loadProfiles()
                    // Nobody can open them any more.
                    account?.let { (serverId, accountId) -> otherDownloads?.removeProfile(serverId, accountId, profile.id) }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(error = result.errorText(CommonR.string.profiles_error_deleteFailed))
                    }
                    loadProfiles(clearError = false)
                }
                is ApiResult.NetworkError -> {
                    _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_networkShort)) }
                }
            }
        }
    }

    /**
     * A profile of the open account as drawn: from the live grid through
     * [onProfileTapped] (PIN and all), or from the cached list while the
     * server can't be reached.
     */
    fun onShownProfileTapped(profile: Profile) {
        val state = _uiState.value
        if (state.isManageMode) return
        val live = state.profiles.firstOrNull { it.id == profile.id }
        when {
            live != null -> onProfileTapped(live)
            state.cachedProfiles.any { it.id == profile.id } -> openCachedProfile(profile)
        }
    }

    /**
     * A profile of the open account that is in the cached list but not in
     * the live grid: the live load failed (the server can't be reached).
     * Selecting it works offline, as at launch; a PIN still needs the server.
     */
    private fun openCachedProfile(profile: Profile) {
        // The tile is the open account's cached copy: act on it only under
        // that account. The drawn list can lag a switch, and the scope is read
        // after this tap, so check the account on both sides of that read.
        val accountId = registry?.activeAccountId?.value
        val openAccountCached = registry?.activeAccount?.value?.cachedProfiles
        if (registry != null && openAccountCached.orEmpty().none { it.id == profile.id }) return
        pinAttempt++
        if (profile.hasPin) {
            _uiState.update {
                it.copy(pinDialogProfile = profile, pinForManagement = false, pinIsVerifying = false, pinError = null)
            }
            return
        }
        viewModelScope.launch {
            val scope = profileRepository.captureIdentityScope()
            if (registry?.activeAccountId?.value != accountId) return@launch
            selectProfile(profile.id, expectedScope = scope)
        }
    }

    fun onPasswordChangeConsumed() {
        _uiState.update { it.copy(requiresPasswordChange = false) }
    }

    /** Resets after the UI has navigated away. */
    fun onProfileSelectedConsumed() {
        _uiState.update { it.copy(selectedProfileId = null) }
    }

    private fun selectProfile(
        profileId: String,
        profileToken: String? = null,
        expectedScope: AuthScopeSnapshot? = null,
    ) {
        viewModelScope.launch {
            val result = profileRepository.selectProfile(profileId, profileToken, expectedScope)
            if (result != ProfileCommitResult.Committed) _uiState.update { it.copy(openingOnlyProfile = false) }
            if (result == ProfileCommitResult.ScopeChanged) {
                // Someone else owns the identity now. Drop everything bound to
                // the identity we no longer have — a retained grid would let
                // the user pick a profile belonging to the previous session,
                // and that commit carries no scope to reject it.
                _uiState.update {
                    it.copy(
                        profiles = emptyList(),
                        activeProfileId = null,
                        selectedProfileId = null,
                        pinDialogProfile = null,
                        pinIsVerifying = false,
                        pinError = null,
                        deleteDialogProfile = null,
                    )
                }
                loadProfiles()
                return@launch
            }
            _uiState.update { it.copy(selectedProfileId = profileId) }
        }
    }
}

/** A cached profile, in the shape the grid and the PIN prompt draw. */
internal fun CachedProfile.toProfile() = Profile(
    id = id,
    name = name,
    avatar = avatar,
    avatarUrl = avatarUrl,
    isPrimary = isPrimary,
    hasPin = hasPin,
    isChild = isChild,
)
