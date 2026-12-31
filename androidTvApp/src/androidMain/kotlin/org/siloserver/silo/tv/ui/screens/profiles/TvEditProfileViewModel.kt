package org.siloserver.silo.tv.ui.screens.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.ui.components.FarmAvatar
import org.siloserver.silo.model.profile.AdvisoryAgeSupport
import org.siloserver.silo.model.profile.AssignableLibraries
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.ProfileAccessLimits
import org.siloserver.silo.model.profile.UpdateProfileRequest
import org.siloserver.silo.model.profile.canonicalProfileQualityPreference
import org.siloserver.silo.model.profile.canHaveAllowances
import org.siloserver.silo.model.profile.hasProfileNamed
import org.siloserver.silo.model.profile.needsProfileReload
import org.siloserver.silo.model.profile.withAccessLimits
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.ProfileRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.profile.CHOOSE_A_LIBRARY_TEXT

/**
 * Mirrors the phone app's `EditProfileViewModel`. Loads an existing profile by
 * id (via [ProfileRepository.householdProfiles], since the repo exposes no
 * getProfile(id)) and saves through [ProfileRepository.updateProfile].
 */
data class TvEditProfileUiState(
    val profileId: String = "",
    val name: String = "",
    val farmAvatarsSupported: Boolean = false,
    val originalAvatar: String? = null,
    val selectedAvatar: String? = null,
    /** Server-supplied URL for the loaded [selectedAvatar]; see TvProfileFormState. */
    val selectedAvatarUrl: String? = null,
    val access: ProfileAccessLimits = ProfileAccessLimits(),
    val libraries: AssignableLibraries = AssignableLibraries.Loading,
    /** The stored profile has a limit that titles can be allowed above. */
    val canHaveAllowances: Boolean = false,
    /**
     * The stored profile has a PIN. Turning it off then puts an empty string in the
     * request, which ProfileApi sends as the null that removes it. A null pin here is
     * left out of the request, and the server keeps the PIN.
     */
    val hasPin: Boolean = false,
    val pinEnabled: Boolean = false,
    val pin: String = "",
    val qualityPreference: String? = null,
    val subtitleMode: String? = null,
    /** Null until we have both the profile and its server capabilities. */
    val requestsAllowedSupported: Boolean? = null,
    val advisoryAgeSupport: AdvisoryAgeSupport = AdvisoryAgeSupport.None,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val error: UiText? = null,
    val saveSuccess: Boolean = false,
)

class TvEditProfileViewModel(
    private val profileRepository: ProfileRepository,
    private val profileId: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(TvEditProfileUiState(profileId = profileId))
    val uiState: StateFlow<TvEditProfileUiState> = _uiState.asStateFlow()

    /** The management session this form was opened in; it saves in no other. */
    private val managementSession = profileRepository.householdManagement.generation

    /** All profiles from [loadProfile], kept for the rename duplicate check. */
    private var existingProfiles: List<Profile> = emptyList()

    /** The loaded profile's limits; the save sends only the ones that changed. */
    private var loadedAccess = ProfileAccessLimits()
    private var libraryLoad: Job? = null

    init {
        loadProfile()
    }

    fun loadProfile() {
        loadLibraries()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, requestsAllowedSupported = null, error = null) }

            when (val result = profileRepository.householdProfiles()) {
                is ApiResult.Success -> {
                    existingProfiles = result.data.profiles
                    val profile = result.data.profiles.find { it.id == profileId }
                    if (profile != null) {
                        loadedAccess = ProfileAccessLimits.of(profile)
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                name = profile.name,
                                farmAvatarsSupported = result.data.farmAvatarsSupported,
                                originalAvatar = profile.avatar,
                                selectedAvatar = profile.avatar,
                                selectedAvatarUrl = profile.avatarUrl,
                                access = loadedAccess,
                                canHaveAllowances = profile.canHaveAllowances,
                                hasPin = profile.hasPin,
                                pinEnabled = profile.hasPin,
                                pin = "",
                                qualityPreference = profile.qualityPreference,
                                subtitleMode = profile.subtitleMode,
                                requestsAllowedSupported = result.data.requestsAllowedSupported,
                                advisoryAgeSupport = result.data.advisoryAgeSupport,
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(isLoading = false, error = UiText.Res(CommonR.string.profiles_error_notFound))
                        }
                    }
                }

                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(isLoading = false, error = UiText.Res(CommonR.string.profiles_error_loadOne))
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

    fun onNameChanged(value: String) {
        _uiState.update { it.copy(name = value, error = null) }
    }

    fun onAvatarSelected(preset: FarmAvatar?) {
        _uiState.update { it.copy(selectedAvatar = preset?.ref.orEmpty(), selectedAvatarUrl = preset?.url) }
    }

    fun loadLibraries() {
        // Retrying the profile also reloads libraries, even if their first read is still pending.
        libraryLoad?.cancel()
        _uiState.update { it.copy(libraries = it.libraries.loading()) }
        libraryLoad = viewModelScope.launch {
            val libraries = AssignableLibraries.from(profileRepository.listAssignableLibraries())
            ensureActive()
            _uiState.update { it.copy(libraries = libraries) }
        }
    }

    fun onChildToggled(checked: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withChild(checked), error = null) }
    }

    fun onContentRatingSelected(rating: String?) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withContentRating(rating)) }
    }

    fun onMaxAdvisoryAgeSelected(age: Int?) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withMaxAdvisoryAge(age)) }
    }

    fun onRequireAdvisoryAgeToggled(required: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withRequireAdvisoryAge(required)) }
    }

    fun onMaxPlaybackQualitySelected(quality: String?) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withMaxPlaybackQuality(quality)) }
    }

    fun onRequestsAllowedToggled(allowed: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withRequestsAllowed(allowed)) }
    }

    fun onLibraryRestrictionsToggled(enabled: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withLibraryRestrictions(enabled), error = null) }
    }

    fun onLibraryToggled(libraryId: Int, allowed: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withLibrary(libraryId, allowed), error = null) }
    }

    fun onPinToggled(enabled: Boolean) {
        _uiState.update { it.copy(pinEnabled = enabled, pin = if (!enabled) "" else it.pin, error = null) }
    }

    fun onPinChanged(value: String) {
        val filtered = value.filter { it.isDigit() }.take(4)
        _uiState.update {
            // This form has no switch: typing a PIN turns it on, so clearing it turns it
            // off again, unless there is a stored PIN for the empty field to keep.
            it.copy(pin = filtered, pinEnabled = it.pinEnabled && (filtered.isNotEmpty() || it.hasPin), error = null)
        }
    }

    fun onQualitySelected(quality: String) {
        _uiState.update {
            it.copy(qualityPreference = canonicalProfileQualityPreference(quality))
        }
    }

    fun onSubtitleModeSelected(mode: String) {
        _uiState.update {
            // "Off" must go over the wire as the explicit "off" value, not null:
            // explicitNulls=false drops a null subtitle_mode so the server would
            // keep the previous mode instead of switching subtitles off.
            it.copy(subtitleMode = if (mode == "Off") "off" else mode.lowercase().replace(" ", "_"))
        }
    }

    fun onSaveClick() {
        val current = _uiState.value
        if (current.isSaving) return
        val requestsAllowedSupported = current.requestsAllowedSupported ?: return

        if (current.name.isBlank()) {
            _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_nameRequired)) }
            return
        }
        if (existingProfiles.hasProfileNamed(current.name, excludeId = current.profileId)) {
            _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_nameTaken)) }
            return
        }
        // An empty field keeps the current PIN, so it needs one to keep.
        val keepsPin = current.hasPin && current.pin.isEmpty()
        if (current.pinEnabled && !keepsPin && current.pin.length != 4) {
            _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_pinLength)) }
            return
        }
        if (current.access.needsLibrary(loadedAccess, current.libraries.ids)) {
            _uiState.update { it.copy(error = CHOOSE_A_LIBRARY_TEXT) }
            return
        }

        // Map the PIN state onto the wire value the server expects:
        //  - a freshly entered 4-digit PIN sets/replaces the PIN;
        //  - turning a PIN off on a profile that had one sends an explicit ""
        //    so the server clears it (a null would be omitted and ignored);
        //  - otherwise omit the field (null) to leave the PIN unchanged.
        val pinValue = when {
            current.pinEnabled && current.pin.isNotEmpty() -> current.pin
            !current.pinEnabled && current.hasPin -> ""
            else -> null
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, error = null) }

            val request = UpdateProfileRequest(
                name = current.name,
                avatar = current.selectedAvatar.takeUnless { it == current.originalAvatar },
                pin = pinValue,
                qualityPreference = current.qualityPreference,
                subtitleMode = current.subtitleMode,
            ).withAccessLimits(
                current.access,
                loadedAccess,
                current.libraries.ids,
                requestsAllowedSupported = requestsAllowedSupported,
                advisoryAgeSupport = current.advisoryAgeSupport,
            )

            when (val result = profileRepository.updateProfile(current.profileId, request, managementSession)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isSaving = false, saveSuccess = true) }
                }

                is ApiResult.Error, is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            requestsAllowedSupported = requestsAllowedSupported.takeUnless { result.needsProfileReload() },
                            error = result.errorText(CommonR.string.profiles_error_updateFailed),
                        )
                    }
                }
            }
        }
    }

    fun onSaveSuccessConsumed() {
        _uiState.update { it.copy(saveSuccess = false) }
    }
}
