package org.siloserver.silo.tv.ui.screens.profiles

import org.siloserver.silo.common.sync.TvProfileFace
import org.siloserver.silo.common.sync.TvProfileResult
import org.siloserver.silo.common.sync.TvProfilePicker
import org.siloserver.silo.tv.profiles.TvActiveProfileReset
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.ui.marquee.SignInHandoff
import org.siloserver.silo.model.auth.isPasswordChangeRequired
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.authorizedProfileToken
import org.siloserver.silo.model.profile.householdPrimary
import org.siloserver.silo.model.server.CachedProfile
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.AccountProfilesRefresher
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.ProfileCommitResult
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.ProfileVerificationRecovery
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences

data class TvProfileSelectionUiState(
    val profiles: List<Profile> = emptyList(),
    val faces: List<TvProfileFace> = emptyList(),
    val choosingServer: TvProfileFace? = null,
    val canManageProfiles: Boolean = false,
    val isLoading: Boolean = true,
    val error: UiText? = null,
    val selectedProfileId: String? = null,
    // Manage mode: tapping a profile opens edit, plus a delete affordance shows.
    val isManageMode: Boolean = false,
    // PIN entry flow.
    val pinProfile: Profile? = null,
    /** The open PIN prompt is the primary profile's, unlocking manage mode rather than selecting it. */
    val pinForManagement: Boolean = false,
    val isVerifyingPin: Boolean = false,
    val pinError: UiText? = null,
    // Profile pending delete confirmation (manage mode).
    val deleteCandidate: Profile? = null,
    val isDeleting: Boolean = false,
    /** Manage mode just started for "Add profile"; the screen opens the add form and consumes this. */
    val openAddProfile: Boolean = false,
    /** The signed-in account's username, shown under the title; null until read. */
    val accountName: String? = null,
    /** A one-profile household is being opened straight after sign-in; the picker stays hidden. */
    val openingOnlyProfile: Boolean = false,
    /** The profile just picked on a new TV, while the TV asks whether to open it automatically. */
    val rememberOffer: Profile? = null,
    val activeServerId: String? = null,
    /** "Add" asked what to add: a profile, an account, or a server. */
    val showAddChoice: Boolean = false,
    /** Where the screen goes next; consumed by [TvProfileSelectionViewModel.onNavigationConsumed]. */
    val navigation: TvPickerNavigation? = null,
) {
    val tiles: List<Profile> get() {
        if (isManageMode || faces.isEmpty()) return profiles
        val shared = faces.map { it.tile.syncId }.toSet()
        return faces.map { it.tile } + profiles.filter { it.syncId !in shared }
    }
}

// The ordinary list arrives after the shared refresh. A detached or replaced
// member must not leave its old face in the grid under the same focus key.
private fun List<TvProfileFace>.currentFaces(activeAccount: String?, profiles: List<Profile>) = filter { face ->
    val active = face.members.firstOrNull { it.account.accountId == activeAccount }
    if (active == null) profiles.none { it.id == face.tile.id || it.syncId == face.tile.syncId }
    else profiles.any { it.id == active.profile.id && it.syncId == face.tile.syncId }
}

private fun List<Profile>.deletable(id: String?) =
    singleOrNull { it.id == id }?.takeUnless { it.isPrimary || it.syncId != null }

/** Screens the picker hands off to. */
sealed interface TvPickerNavigation {
    /** Change Account; [addAccountOn] starts on that server's "Add an account" card. */
    data class ChangeAccount(val addAccountOn: String? = null) : TvPickerNavigation

    /** The existing server setup flow. */
    data object AddServer : TvPickerNavigation

    /**
     * No account is open here (signed out, or waiting to sign in again): the
     * picker has nothing to show, so the navigator picks the account root.
     */
    data object NoAccountOpen : TvPickerNavigation
}

/** The account's offline copy of a profile, in the shape the tiles and PIN prompt draw. */
internal fun CachedProfile.asProfile(): Profile = Profile(
    id = id,
    name = name,
    avatar = avatar,
    avatarUrl = avatarUrl,
    isPrimary = isPrimary,
    hasPin = hasPin,
    isChild = isChild,
    syncId = syncId,
)

/**
 * The picker's refusal for an account holding a temporary password. The TV
 * has no form for it: the password is changed on a phone or the web, which
 * ends this TV's session, so Retry then leads to sign-in.
 */
internal val TV_PASSWORD_CHANGE_REQUIRED_MESSAGE: UiText =
    UiText.Res(CommonR.string.profiles_error_passwordReset)

/**
 * TV profile picker. PIN-protected profiles now work: selecting one opens a
 * [org.siloserver.silo.tv.ui.components.TvPinEntryDialog] which drives the PIN
 * flow in this ViewModel. Non-PIN profiles still route directly.
 */
class TvProfileSelectionViewModel(
    private val profileRepository: ProfileRepository,
    private val authRepository: AuthRepository? = null,
    private val consumeSkipsSingleProfile: () -> Boolean = SignInHandoff::consumeSkipsSingleProfilePicker,
    private val profileVerificationRecovery: ProfileVerificationRecovery? = null,
    private val launchPreferences: ProfileLaunchPreferences? = null,
    /** The open account; null keeps the one-account picker of old. */
    private val serverRegistry: ServerRegistry? = null,
    /** Records the open account's list, the copy shown when its server can't be reached. */
    private val profilesRefresher: AccountProfilesRefresher? = null,
    private val shared: TvProfilePicker? = null,
    private val reset: TvActiveProfileReset? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(TvProfileSelectionUiState())
    val uiState: StateFlow<TvProfileSelectionUiState> = _uiState.asStateFlow()

    /** Monotonic generation for PIN verification; see [onPinEntered]. */
    @Volatile private var pinAttempt: Int = 0
    private var sharedDestination: String? = null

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
        followActiveServer()
        loadProfiles()
        reloadWhenUpdateRequiredLifts()
        reloadWhenStaleProfileCleared()
        leaveManageModeWhenSessionEnds()
    }

    /** The active server, which "Add an account" opens Change Account on. */
    private fun followActiveServer() {
        val registry = serverRegistry ?: return
        viewModelScope.launch {
            registry.activeServerId.collect { server ->
                _uiState.update { it.copy(activeServerId = server) }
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
            recovery.profileCleared.collect {
                dropStaleRememberOffer()
                loadProfiles()
            }
        }
    }

    /**
     * Closes an open remember offer whose profile is no longer the active one
     * (cleared by recovery, or another identity took over). An offer from a
     * commit that landed after this check began stays.
     */
    private suspend fun dropStaleRememberOffer() {
        val offer = _uiState.value.rememberOffer ?: return
        if (profileRepository.getActiveProfileId() == offer.id) return
        _uiState.update { if (it.rememberOffer == offer) it.copy(rememberOffer = null) else it }
    }

    /** Cancel on a re-prompt for the primary's PIN ends the session; manage mode goes with it. */
    private fun leaveManageModeWhenSessionEnds() {
        viewModelScope.launch {
            profileRepository.householdManagement.isActive.collect { active ->
                if (!active && _uiState.value.isManageMode) {
                    _uiState.update { it.copy(isManageMode = false, deleteCandidate = null) }
                }
            }
        }
    }

    /**
     * The account and profile lookups in [loadProfiles] are gated v2 calls.
     * On launch the stored verdict can be a stale UPDATE_REQUIRED (server
     * upgraded since), which the gate rejects without a request; when the
     * launch probe outlasts its bound, routing proceeds on the stale verdict
     * and the background refresh records V2 later. The grid must then be
     * reloaded so the manage affordances match the real answer instead of
     * staying hidden for the ViewModel's lifetime.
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

    fun loadProfiles() = loadProfiles(retryRefresh = true)

    private fun loadProfiles(retryRefresh: Boolean) {
        val load = ++loadAttempt
        if (_uiState.value.faces.isNotEmpty()) {
            pinAttempt++
            sharedDestination = null
            _uiState.update { it.copy(choosingServer = null, pinProfile = null, isVerifyingPin = false, pinError = null) }
        }
        viewModelScope.launch {
            // No account open here (signed out, or waiting to sign in again):
            // nothing to fetch, and nothing for this picker to show.
            val registry = serverRegistry
            if (registry != null) {
                val active = registry.activeAccount.value
                if (registry.activeAccountId.value == null || active?.needsSignIn == true) {
                    gridScope = null
                    profileRepository.householdManagement.end()
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = null,
                            profiles = emptyList(), faces = emptyList(),
                            canManageProfiles = false,
                            isManageMode = false,
                            deleteCandidate = null,
                            navigation = TvPickerNavigation.NoAccountOpen,
                        )
                    }
                    return@launch
                }
            }
            _uiState.update { it.copy(isLoading = true, error = null) }
            val loadAccountId = serverRegistry?.activeAccountId?.value
            val scope = profileRepository.captureIdentityScope()
            val faces = shared?.refresh().orEmpty()
            val afterRefresh = profileRepository.captureIdentityScope()
            if (load != loadAttempt) return@launch
            if (scope != afterRefresh || loadAccountId != serverRegistry?.activeAccountId?.value) {
                gridScope = null
                profileRepository.householdManagement.end()
                _uiState.update { it.copy(profiles = emptyList(), faces = emptyList(), isLoading = false,
                    canManageProfiles = false, isManageMode = false, deleteCandidate = null) }
                // A confirmed profile deletion moves the generation during refresh.
                // Limit retries in case a storage failure keeps the deletion pending.
                if (retryRefresh) loadProfiles(retryRefresh = false)
                return@launch
            }
            val skipSingle = skipsSingleProfile ?: consumeSkipsSingleProfile().also { skipsSingleProfile = it }
            val user = (authRepository?.getCurrentUser() as? ApiResult.Success)?.data
            val listed = profileRepository.listProfiles()
            // Two separate reasons to drop this response: a newer load
            // superseded it, or the identity it was fetched under is gone.
            val afterList = profileRepository.captureIdentityScope()
            if (load != loadAttempt) return@launch
            if (scope != afterList) {
                // The displayed grid is gone, so its scope must go with it.
                gridScope = null
                profileRepository.householdManagement.end()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        profiles = emptyList(), faces = emptyList(),
                        canManageProfiles = false,
                        isManageMode = false,
                        deleteCandidate = null,
                    )
                }
                // A pick committed while this load was in flight also moves
                // the identity; its offer is still current.
                dropStaleRememberOffer()
                return@launch
            }
            when (val result = listed) {
                is ApiResult.Success -> {
                    // The account's offline copy (and Change Account's profile count).
                    try {
                        profilesRefresher?.recordActive(loadAccountId, result.data)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The cached tiles stay as they were.
                    }
                    // Recording suspended: a newer load or another account
                    // may have taken over meanwhile, so this grid is stale.
                    val afterRecord = profileRepository.captureIdentityScope()
                    if (load != loadAttempt) return@launch
                    val accountChanged = serverRegistry?.activeAccountId?.value != loadAccountId
                    if (accountChanged || scope != afterRecord) {
                        // Drop the old grid, as the pre-record check does.
                        // Nothing else reloads this picker on an account
                        // change, so load the open account then (or reach
                        // NoAccountOpen if it was removed). A PIN prompt or
                        // check still in flight belongs to that grid too.
                        gridScope = null
                        pinAttempt++
                        addAfterUnlock = false
                        profileRepository.householdManagement.end()
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                profiles = emptyList(), faces = emptyList(),
                                canManageProfiles = false,
                                isManageMode = false,
                                deleteCandidate = null,
                                pinProfile = null,
                                pinForManagement = false,
                                pinError = null,
                                isVerifyingPin = false,
                            )
                        }
                        dropStaleRememberOffer()
                        if (accountChanged) loadProfiles()
                        return@launch
                    }
                    // The scope moves with the grid, and ONLY with it. See the
                    // phone ViewModel: assigning it before the result meant a
                    // failed reload under a NEW identity left the OLD grid
                    // qualified by the NEW scope.
                    gridScope = scope
                    // A household with one profile and no PIN doesn't need a
                    // picker after signing in: open it, once.
                    val currentFaces = faces.currentFaces(loadAccountId ?: scope?.accountId, result.data)
                    val only = result.data.singleOrNull()?.takeIf { skipSingle && !it.hasPin && currentFaces.isEmpty() }
                    skipsSingleProfile = false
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
                            faces = currentFaces,
                            canManageProfiles = canManage,
                            isManageMode = if (canManage) it.isManageMode else false,
                            deleteCandidate = if (canManage) result.data.deletable(it.deleteCandidate?.id) else null,
                        )
                    }
                    if (only != null) onProfileSelected(only)
                }
                is ApiResult.Error -> if (result.isPasswordChangeRequired()) {
                    // The account can't use its profiles until the password is
                    // replaced, so the cached grid is not offered either.
                    _uiState.update { it.copy(isLoading = false, error = TV_PASSWORD_CHANGE_REQUIRED_MESSAGE) }
                } else {
                    showCachedProfiles(scope, faces, result.errorText(CommonR.string.profiles_error_loadFailed))
                }
                is ApiResult.NetworkError -> showCachedProfiles(scope, faces, UiText.Res(CommonR.string.profiles_error_network))
            }
        }
    }

    /**
     * The server couldn't be reached: the account's last list stands in, with
     * the error under it, so the picker still shows who is on this account.
     */
    private fun showCachedProfiles(scope: AuthScopeSnapshot?, faces: List<TvProfileFace>, error: UiText) {
        val cached = serverRegistry?.activeAccount?.value?.cachedProfiles.orEmpty()
        if (faces.isNotEmpty() || (_uiState.value.profiles.isEmpty() && cached.isNotEmpty())) {
            gridScope = scope
            _uiState.update {
                it.copy(isLoading = false, error = error, profiles = cached.map(CachedProfile::asProfile), faces = faces)
            }
        } else {
            _uiState.update { it.copy(isLoading = false, error = error) }
        }
    }

    /**
     * Entering manage mode acts as the household's primary profile, the only
     * one the server lets manage the others: the picker has no selected profile
     * on TV. A PIN-locked primary is verified first; Cancel there leaves manage
     * mode off. The primary is never selected, so watching still needs a pick.
     */
    fun toggleManageMode() {
        val state = _uiState.value
        if (!state.canManageProfiles) return
        if (state.isManageMode) {
            exitManageMode()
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
                it.copy(pinProfile = primary, pinForManagement = true, pinError = null, isVerifyingPin = false)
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

    private fun exitManageMode() {
        profileRepository.householdManagement.end()
        // Leaving manage mode clears any pending delete prompt.
        _uiState.update { it.copy(isManageMode = false, deleteCandidate = null) }
    }

    override fun onCleared() {
        profileRepository.householdManagement.end()
        super.onCleared()
    }

    /**
     * Called when a profile is activated on the selection grid. In manage mode
     * the screen routes to edit instead (it inspects [TvProfileSelectionUiState.isManageMode]),
     * so this only runs the select/PIN flow.
     */
    fun onProfileSelected(profile: Profile) {
        if (_uiState.value.isManageMode) {
            // Manage-mode taps open edit, handled by the screen composable.
            return
        }
        // Focus/Select can already be dispatched when a scope mismatch clears
        // the grid. A null gridScope deliberately means no grid metadata, but
        // it also disables the repository guard, so reject cards that are no
        // longer part of the accepted grid.
        val state = _uiState.value
        if (state.isVerifyingPin) return
        val face = state.faces.singleOrNull { it.tile == profile }
        if (face != null) {
            if (face.available.isEmpty()) {
                _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_network)) }
            } else if (face.available.size > 1) {
                _uiState.update { it.copy(choosingServer = face) }
            } else startShared(face, face.available.single().account.accountId)
            return
        }
        if (state.profiles.none { it == profile } || state.tiles.none { it == profile }) return
        // Bump before branching: ANY accepted selection supersedes a
        // verification still in flight, including choosing an unprotected
        // profile while a protected one is mid-verify.
        pinAttempt++
        sharedDestination = null

        if (profile.hasPin) {
            // Open the PIN dialog; actual selection happens in onPinEntered.
            _uiState.update {
                it.copy(pinProfile = profile, pinForManagement = false, pinError = null, isVerifyingPin = false)
            }
            return
        }
        // Qualified by the grid's scope. An unprotected pick has no PIN round
        // trip to re-establish identity, so without this it was the one path
        // that committed unguarded.
        commitSelection(profile, expectedScope = gridScope)
    }

    fun dismissServerChoice() {
        _uiState.update { it.copy(choosingServer = null) }
    }

    fun chooseServer(accountId: String) {
        val face = _uiState.value.choosingServer ?: return
        dismissServerChoice()
        if (face.available.any { it.account.accountId == accountId }) startShared(face, accountId)
    }

    private fun startShared(face: TvProfileFace, destination: String) {
        pinAttempt++
        sharedDestination = destination.takeIf { face.tile.hasPin }
        if (face.tile.hasPin) {
            _uiState.update { it.copy(pinProfile = face.tile, pinForManagement = false, pinError = null) }
        } else selectShared(face, destination, null)
    }

    private fun selectShared(face: TvProfileFace, destination: String, pin: String?) {
        val scope = gridScope ?: return
        val service = shared ?: return
        val attempt = ++pinAttempt
        _uiState.update { it.copy(isVerifyingPin = true, pinError = null, error = null) }
        viewModelScope.launch {
            val result = try {
                service.select(scope, face, destination, pin) { pinAttempt == attempt }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                TvProfileResult.Offline
            }
            if (pinAttempt != attempt) return@launch
            when (result) {
                is TvProfileResult.Selected -> {
                    val target = face.available.single { it.account.accountId == destination }
                    val active = profileRepository.captureIdentityScope()
                    if (pinAttempt != attempt) return@launch
                    if (active != result.scope || serverRegistry?.activeAccountId?.value != destination ||
                        active.profileId != target.profile.id) {
                        loadProfiles()
                        return@launch
                    }
                    profileRepository.profileSelectionCommitted()
                    reset?.clearProfileCaches()
                    sharedDestination = null
                    val offer = launchPreferences?.isRememberOfferPending == true
                    _uiState.update { it.copy(pinProfile = null, isVerifyingPin = false,
                        rememberOffer = target.profile.takeIf { offer },
                        selectedProfileId = target.profile.id.takeUnless { offer }) }
                }
                TvProfileResult.Changed -> loadProfiles()
                TvProfileResult.Locked, TvProfileResult.Offline -> {
                    val message = UiText.Res(if (result == TvProfileResult.Locked) CommonR.string.pin_wrong else CommonR.string.pin_error_network)
                    _uiState.update { it.copy(isVerifyingPin = false,
                        pinError = message.takeIf { pin != null }, error = message.takeIf { pin == null }) }
                }
            }
        }
    }

    /** "Add": in manage mode a profile in this account; otherwise asks what to add. */
    fun onAddSelected() {
        if (_uiState.value.isManageMode) {
            requestAddProfile()
            return
        }
        _uiState.update { it.copy(showAddChoice = true) }
    }

    fun onAddChoiceDismissed() {
        _uiState.update { it.copy(showAddChoice = false) }
    }

    /** "Add a profile": the household's add form, after the primary profile's step. */
    fun onAddProfileChosen() {
        _uiState.update { it.copy(showAddChoice = false) }
        requestAddProfile()
    }

    /** "Add an account": Change Account, on the active server's "Add an account". */
    fun onAddAccountChosen() {
        _uiState.update {
            it.copy(showAddChoice = false, navigation = TvPickerNavigation.ChangeAccount(addAccountOn = it.activeServerId))
        }
    }

    /** "Add a server": the existing server setup. */
    fun onAddServerChosen() {
        _uiState.update { it.copy(showAddChoice = false, navigation = TvPickerNavigation.AddServer) }
    }

    /** The footer's "Change account". */
    fun onChangeAccount() {
        _uiState.update { it.copy(navigation = TvPickerNavigation.ChangeAccount()) }
    }

    fun onNavigationConsumed() {
        _uiState.update { it.copy(navigation = null) }
    }

    fun onPinDialogDismissed() {
        sharedDestination = null
        addAfterUnlock = false
        // Abandon any in-flight verification for the dismissed profile.
        pinAttempt++
        _uiState.update {
            it.copy(pinProfile = null, pinForManagement = false, pinError = null, isVerifyingPin = false)
        }
    }

    fun onPinEntered(pin: String) {
        val profile = _uiState.value.pinProfile ?: return
        val forManagement = _uiState.value.pinForManagement
        if (!forManagement && sharedDestination != null) {
            val face = _uiState.value.faces.singleOrNull { it.tile == profile } ?: return
            if (!_uiState.value.isVerifyingPin) selectShared(face, requireNotNull(sharedDestination), pin)
            return
        }
        val attempt = ++pinAttempt
        _uiState.update { it.copy(isVerifyingPin = true, pinError = null) }
        viewModelScope.launch {
            // Pin the answer to the identity that was asked. TV can install a
            // temporary remote-playback identity mid-flight, and this profile's
            // proof must never land in that overlay.
            val scope = profileRepository.captureIdentityScope()
            val r = profileRepository.verifyPin(profile.id, pin)
            // Cancelling (or picking another profile) during the round trip
            // must abandon this answer — otherwise Back still entered the
            // profile, and on TV a "Change Server" mid-flight could land this
            // profile's token on a different server.
            if (attempt != pinAttempt) return@launch

            when (r) {
                is ApiResult.Success -> {
                    // The server returns 200 with valid=false for a wrong PIN, so
                    // gate on the issued token (matches phone) — never commit on
                    // a bare 200, nor on a valid=true carrying no proof.
                    val token = r.data.authorizedProfileToken()
                    if (token != null && forManagement) {
                        // An account or server change during the round trip
                        // voids this answer; the reload shows the new identity.
                        if (!profileRepository.identityScopeUnchanged(scope)) {
                            onPinDialogDismissed()
                            loadProfiles()
                            return@launch
                        }
                        // Kept for manage mode only; the device's selection is untouched.
                        profileRepository.householdManagement.begin(profile, token, scope)
                        _uiState.update { it.copy(pinProfile = null, pinForManagement = false, isVerifyingPin = false) }
                        onManageModeStarted()
                    } else if (token != null) {
                        commitSelection(profile, token, scope)
                        _uiState.update { it.copy(pinProfile = null, isVerifyingPin = false) }
                    } else {
                        _uiState.update { it.copy(isVerifyingPin = false, pinError = UiText.Res(CommonR.string.pin_wrong)) }
                    }
                }
                is ApiResult.Error -> _uiState.update {
                    it.copy(
                        isVerifyingPin = false,
                        pinError = r.errorText(CommonR.string.pin_error_incorrect),
                    )
                }
                is ApiResult.NetworkError -> _uiState.update {
                    it.copy(
                        isVerifyingPin = false,
                        pinError = UiText.Res(CommonR.string.pin_error_network),
                    )
                }
            }
        }
    }

    private fun commitSelection(
        profile: Profile,
        profileToken: String? = null,
        expectedScope: AuthScopeSnapshot? = null,
    ) {
        viewModelScope.launch {
            val result = profileRepository.selectProfile(profile.id, profileToken, expectedScope)
            if (result != ProfileCommitResult.Committed) _uiState.update { it.copy(openingOnlyProfile = false) }
            if (result == ProfileCommitResult.ScopeChanged) {
                // Identity moved under us — don't route into this profile, and
                // drop the grid with it. A retained grid keeps D-pad focus on
                // profiles belonging to a session we no longer hold.
                _uiState.update {
                    it.copy(
                        profiles = emptyList(), faces = emptyList(),
                        selectedProfileId = null,
                        pinProfile = null,
                        pinForManagement = false,
                        isVerifyingPin = false,
                        pinError = null,
                        deleteCandidate = null,
                        isManageMode = false,
                    )
                }
                profileRepository.householdManagement.end()
                loadProfiles()
                return@launch
            }
            if (result == ProfileCommitResult.Committed && launchPreferences?.isRememberOfferPending == true) {
                // A new TV: ask whether to open this profile automatically before Home.
                _uiState.update { it.copy(rememberOffer = profile) }
                return@launch
            }
            _uiState.update { it.copy(selectedProfileId = profile.id) }
        }
    }

    /**
     * Answers the new TV's offer and continues into the picked profile. The
     * dialog can stay up indefinitely, so an answer for a profile that is no
     * longer the active one (cleared by recovery meanwhile) neither saves nor
     * navigates; the offer stays pending for the next pick.
     */
    fun answerRememberOffer(remember: Boolean) {
        val profile = _uiState.value.rememberOffer ?: return
        _uiState.update { it.copy(rememberOffer = null) }
        viewModelScope.launch {
            if (profileRepository.getActiveProfileId() != profile.id) return@launch
            launchPreferences?.answerRememberOffer(remember)
            _uiState.update { it.copy(selectedProfileId = profile.id) }
        }
    }

    fun onSelectionConsumed() {
        _uiState.update { it.copy(selectedProfileId = null) }
    }

    /** Opens the delete confirmation for [profile] (manage mode). */
    fun requestDelete(profile: Profile) {
        if (!_uiState.value.canManageProfiles || profile.isPrimary || profile.syncId != null) return
        _uiState.update { it.copy(deleteCandidate = it.profiles.deletable(profile.id)) }
    }

    fun dismissDelete() {
        _uiState.update { it.copy(deleteCandidate = null) }
    }

    /** Confirms deletion of the pending candidate and reloads on success. */
    fun confirmDelete() {
        val state = _uiState.value
        if (state.isDeleting) return
        val profile = state.profiles.deletable(state.deleteCandidate?.id)
        if (!state.canManageProfiles || profile == null) {
            dismissDelete()
            return
        }
        _uiState.update { it.copy(isDeleting = true) }
        viewModelScope.launch {
            when (val result = profileRepository.deleteProfile(profile.id)) {
                is ApiResult.Success -> {
                    // Deleting the signed-in profile invalidates its profile
                    // token server-side; drop the local selection BEFORE the
                    // list reload so it doesn't ride dead credentials and
                    // render an empty grid ("all profiles gone").
                    if (profile.id == profileRepository.getActiveProfileId()) {
                        profileRepository.clearProfile()
                    }
                    _uiState.update { it.copy(isDeleting = false, deleteCandidate = null) }
                    loadProfiles()
                }
                is ApiResult.Error -> _uiState.update {
                    it.copy(
                        isDeleting = false,
                        deleteCandidate = null,
                        error = result.errorText(CommonR.string.profiles_error_deleteFailed),
                    )
                }
                is ApiResult.NetworkError -> _uiState.update {
                    it.copy(
                        isDeleting = false,
                        deleteCandidate = null,
                        error = UiText.Res(CommonR.string.profiles_error_network),
                    )
                }
            }
        }
    }
}
