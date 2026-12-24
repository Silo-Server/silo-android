package org.siloserver.silo.android.ui.screens.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.auth.isPasswordChangeRequired
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.authorizedProfileToken
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.AccountProfilesRefresher
import org.siloserver.silo.repository.ProfileRepository

/**
 * A profile chosen in the switcher, ready to open: its PIN, when it has one,
 * was accepted. [token] is that proof, and [scope] the identity it was given
 * under, which the switch must still find.
 */
class ProfileChoice(val profile: Profile, val token: String?, val scope: AuthScopeSnapshot?)

data class ProfileSwitcherUiState(
    val profiles: List<Profile> = emptyList(),
    val openProfileId: String? = null,
    /** The list could not be read and nothing is saved to show instead. */
    val error: UiText? = null,
    /** A tapped profile without a PIN is being checked, or the choice is on its way. */
    val isBusy: Boolean = false,
    val pinProfile: Profile? = null,
    val pinIsVerifying: Boolean = false,
    val pinError: UiText? = null,
    /** Bumped on each rejected PIN so the dots shake and the entry clears. */
    val pinErrorCount: Int = 0,
    val choice: ProfileChoice? = null,
    /** The account holds a temporary password, which the picker hands over to changing. */
    val requiresPasswordChange: Boolean = false,
)

/**
 * The profiles in the profile menu's switcher. The open profile stays open
 * until another choice is made and its PIN, when it has one, is accepted, so
 * a wrong PIN or a change of mind leaves everything as it was.
 */
class ProfileSwitcherViewModel(
    private val profileRepository: ProfileRepository,
    private val registry: ServerRegistry? = null,
    private val profilesRefresher: AccountProfilesRefresher? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        // The saved list draws at once, and stands in when the server can't be reached.
        ProfileSwitcherUiState(profiles = registry?.activeAccount?.value?.cachedProfiles.orEmpty().map { it.toProfile() }),
    )
    val uiState: StateFlow<ProfileSwitcherUiState> = _uiState.asStateFlow()

    /** Bumped when a PIN check starts or its prompt closes, so an answer nobody waits for is dropped. */
    private var pinAttempt = 0

    /** The identity the listed profiles belong to. A failed account switch can move it under the sheet. */
    private var listScope: AuthScopeSnapshot? = null

    init {
        viewModelScope.launch {
            listScope = profileRepository.captureIdentityScope()
            _uiState.update { it.copy(openProfileId = profileRepository.getActiveProfileId()) }
            // The saved list is on screen already, and redrawing it while the sheet moves drops frames.
            if (_uiState.value.profiles.isNotEmpty()) delay(ENTER_MS)
            loadProfiles()
        }
    }

    fun retry() {
        viewModelScope.launch { loadProfiles() }
    }

    private suspend fun loadProfiles() {
        _uiState.update { it.copy(error = null) }
        val accountId = registry?.activeAccountId?.value
        val scope = profileRepository.captureIdentityScope()
        val result = profileRepository.listProfiles()
        // Another account or profile opened meanwhile, so this list isn't its.
        if (!profileRepository.identityScopeUnchanged(scope)) return
        when (result) {
            is ApiResult.Success -> {
                profilesRefresher?.let { runCatching { it.recordActive(accountId, result.data) } }
                listScope = scope
                _uiState.update { it.copy(profiles = result.data) }
            }
            is ApiResult.Error -> if (result.isPasswordChangeRequired()) {
                _uiState.update { it.copy(requiresPasswordChange = true) }
            } else {
                _uiState.update { it.copy(error = result.errorText(CommonR.string.profiles_error_loadFailed)) }
            }
            is ApiResult.NetworkError ->
                _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_network)) }
        }
    }

    /** Any profile but the open one. */
    fun choose(profile: Profile) {
        val state = _uiState.value
        if (state.isBusy || state.pinProfile != null) return
        if (profile.hasPin) {
            askForPin(profile)
            return
        }
        _uiState.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            // The server isn't asked again before a profile without a PIN
            // opens, so a PIN added since the list was read must show here.
            // Offline, or when the server takes too long, the saved list still opens it.
            withTimeoutOrNull(RECHECK_LIMIT_MS) { loadProfiles() }
            if (!profileRepository.identityScopeUnchanged(listScope)) {
                // Another account is active and its list could not be read: these profiles are not its.
                _uiState.update { it.copy(profiles = emptyList(), isBusy = false) }
                return@launch
            }
            val latest = _uiState.value
            val current = latest.profiles.firstOrNull { it.id == profile.id }
            when {
                latest.requiresPasswordChange -> Unit
                current == null -> _uiState.update { it.copy(isBusy = false) }
                current.hasPin -> {
                    _uiState.update { it.copy(isBusy = false) }
                    askForPin(current)
                }
                else -> _uiState.update { it.copy(choice = ProfileChoice(current, token = null, scope = listScope)) }
            }
        }
    }

    private fun askForPin(profile: Profile) {
        _uiState.update { it.copy(pinProfile = profile, pinIsVerifying = false, pinError = null) }
    }

    fun closePin() {
        pinAttempt++
        _uiState.update { it.copy(pinProfile = null, pinIsVerifying = false, pinError = null) }
    }

    fun onPinEntered(pin: String) {
        val profile = _uiState.value.pinProfile ?: return
        if (_uiState.value.pinIsVerifying || _uiState.value.isBusy) return
        _uiState.update { it.copy(pinIsVerifying = true, pinError = null) }
        val attempt = ++pinAttempt
        viewModelScope.launch {
            val scope = profileRepository.captureIdentityScope()
            val result = profileRepository.verifyPin(profile.id, pin)
            if (attempt != pinAttempt) return@launch
            val token = (result as? ApiResult.Success)?.data?.authorizedProfileToken()
            when {
                token != null -> _uiState.update { it.copy(isBusy = true, choice = ProfileChoice(profile, token, scope)) }
                result.isPasswordChangeRequired() -> _uiState.update { it.copy(requiresPasswordChange = true) }
                else -> {
                    val message = when (result) {
                        is ApiResult.Success -> UiText.Res(CommonR.string.pin_wrong)
                        is ApiResult.Error -> result.errorText(CommonR.string.pin_error_verification)
                        is ApiResult.NetworkError -> UiText.Res(CommonR.string.profiles_error_networkShort)
                    }
                    _uiState.update {
                        it.copy(pinIsVerifying = false, pinError = message, pinErrorCount = it.pinErrorCount + 1)
                    }
                }
            }
        }
    }

    private companion object {
        /** Longer than the sheet takes to open. */
        const val ENTER_MS = 600L

        /** The sheet can't be left while a choice is checked, so a silent server mustn't hold it. */
        const val RECHECK_LIMIT_MS = 4_000L
    }
}
