package org.siloserver.silo.android.ui.screens.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.profile.AssignableLibraries
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.ProfileAccessLimits
import org.siloserver.silo.model.profile.UpdateProfileRequest
import org.siloserver.silo.model.profile.canonicalProfileQualityPreference
import org.siloserver.silo.model.profile.hasProfileNamed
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

data class EditProfileUiState(
    val profileId: String = "",
    val name: String = "",
    val farmAvatarsSupported: Boolean = false,
    val originalAvatar: String? = null,
    val selectedAvatar: String? = null,
    /**
     * Server-supplied URL for the avatar this profile was LOADED with, so an
     * uploaded avatar renders in the editor preview instead of falling back to
     * initials. Cleared the moment the user picks a different avatar, because
     * the URL only describes the stored one.
     */
    val selectedAvatarUrl: String? = null,
    val access: ProfileAccessLimits = ProfileAccessLimits(),
    val libraries: AssignableLibraries = AssignableLibraries.Loading,
    val pinEnabled: Boolean = false,
    val pin: String = "",
    val qualityPreference: String? = null,
    val language: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleMode: String? = null,
    /** Null until we have both the profile and its server capabilities. */
    val requestsAllowedSupported: Boolean? = null,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val error: UiText? = null,
    val saveSuccess: Boolean = false,
)

class EditProfileViewModel(
    private val profileRepository: ProfileRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(EditProfileUiState())
    val uiState: StateFlow<EditProfileUiState> = _uiState.asStateFlow()

    /** All profiles from [loadProfile], kept for the rename duplicate check. */
    private var existingProfiles: List<Profile> = emptyList()

    /**
     * Whether the loaded profile already had a PIN. Needed to distinguish
     * "remove the existing PIN" (send an explicit empty string) from "there was
     * never a PIN" (omit the field). The shared Json uses explicitNulls=false,
     * so a null pin is dropped from the PUT and the server keeps the old value.
     */
    private var loadedHasPin: Boolean = false

    /** The loaded profile's limits; the save sends only the ones that changed. */
    private var loadedAccess = ProfileAccessLimits()
    private var libraryLoad: Job? = null

    /**
     * Loads the profile by ID. Called once from the composable via LaunchedEffect.
     * We fetch the full list and find the matching profile because the repository
     * API does not expose a getProfile(id) method.
     */
    fun loadProfile(profileId: String) {
        loadLibraries()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, profileId = profileId, requestsAllowedSupported = null, error = null) }

            when (val result = profileRepository.householdProfiles()) {
                is ApiResult.Success -> {
                    existingProfiles = result.data.profiles
                    val profile = result.data.profiles.find { it.id == profileId }
                    if (profile != null) {
                        loadedHasPin = profile.hasPin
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
                                pinEnabled = profile.hasPin,
                                qualityPreference = profile.qualityPreference,
                                language = profile.language,
                                subtitleLanguage = profile.subtitleLanguage,
                                subtitleMode = profile.subtitleMode,
                                requestsAllowedSupported = result.data.requestsAllowedSupported,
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

    fun onNameChanged(value: String) {
        _uiState.update { it.copy(name = value, error = null) }
    }

    fun onAvatarSelected(avatarRef: String) {
        // Drop the loaded avatar's URL: it points at the stored image, which is
        // no longer what the preview should show.
        _uiState.update { it.copy(selectedAvatar = avatarRef, selectedAvatarUrl = null) }
    }

    fun onChildToggled(checked: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withChild(checked), error = null) }
    }

    fun onContentRatingSelected(rating: String?) {
        _uiState.update { it.copy(access = it.access.withContentRating(rating)) }
    }

    fun onRequestsAllowedToggled(allowed: Boolean) {
        _uiState.update { if (it.isSaving) it else it.copy(access = it.access.withRequestsAllowed(allowed)) }
    }

    fun onLibraryRestrictionsToggled(enabled: Boolean) {
        _uiState.update { it.copy(access = it.access.withLibraryRestrictions(enabled), error = null) }
    }

    fun onLibraryToggled(libraryId: Int, allowed: Boolean) {
        _uiState.update { it.copy(access = it.access.withLibrary(libraryId, allowed), error = null) }
    }

    fun onPinToggled(enabled: Boolean) {
        _uiState.update { it.copy(pinEnabled = enabled, pin = if (!enabled) "" else it.pin) }
    }

    fun onPinChanged(value: String) {
        val filtered = value.filter { it.isDigit() }.take(4)
        _uiState.update { it.copy(pin = filtered, error = null) }
    }

    fun onQualitySelected(quality: String) {
        _uiState.update {
            it.copy(qualityPreference = canonicalProfileQualityPreference(quality))
        }
    }

    fun onLanguageSelected(language: String?) {
        _uiState.update { it.copy(language = language) }
    }

    fun onSubtitleLanguageSelected(language: String?) {
        _uiState.update { it.copy(subtitleLanguage = language) }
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
        if (current.pinEnabled && current.pin.isNotEmpty() && current.pin.length != 4) {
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
            !current.pinEnabled && loadedHasPin -> ""
            else -> null
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, error = null) }

            val request = UpdateProfileRequest(
                name = current.name,
                avatar = current.selectedAvatar.takeUnless { it == current.originalAvatar },
                pin = pinValue,
                qualityPreference = current.qualityPreference,
                language = current.language,
                subtitleLanguage = current.subtitleLanguage,
                subtitleMode = current.subtitleMode,
            ).withAccessLimits(
                current.access,
                loadedAccess,
                current.libraries.ids,
                requestsAllowedSupported = requestsAllowedSupported,
            )

            when (val result = profileRepository.updateProfile(current.profileId, request)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isSaving = false, saveSuccess = true) }
                }

                is ApiResult.Error -> {
                    // Surface the server's explanation (e.g. a name conflict)
                    // instead of a generic failure.
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            error = result.errorText(CommonR.string.profiles_error_updateFailed),
                        )
                    }
                }

                is ApiResult.NetworkError -> {
                    _uiState.update {
                        it.copy(isSaving = false, error = UiText.Res(CommonR.string.profiles_error_network))
                    }
                }
            }
        }
    }

    fun onSaveSuccessConsumed() {
        _uiState.update { it.copy(saveSuccess = false) }
    }
}
