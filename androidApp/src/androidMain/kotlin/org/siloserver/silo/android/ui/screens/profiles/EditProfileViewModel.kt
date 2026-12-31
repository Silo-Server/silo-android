package org.siloserver.silo.android.ui.screens.profiles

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

data class EditProfileUiState(
    val profileId: String = "",
    val name: String = "",
    val farmAvatarsSupported: Boolean = false,
    val avatarUploadEnabled: Boolean = false,
    val originalAvatar: String? = null,
    val selectedAvatar: String? = null,
    /**
     * Server-supplied URL for [selectedAvatar], loaded with the profile or taken
     * from the chosen drawing or the uploaded photo. Only for showing it: a save
     * never sends it.
     */
    val selectedAvatarUrl: String? = null,
    /** A picked photo, as the JPEG a save uploads. It stands in for [selectedAvatar] until then. */
    val photo: ByteArray? = null,
    val isReadingPhoto: Boolean = false,
    val access: ProfileAccessLimits = ProfileAccessLimits(),
    val libraries: AssignableLibraries = AssignableLibraries.Loading,
    /** The stored profile has a limit that titles can be allowed above. */
    val canHaveAllowances: Boolean = false,
    /**
     * The stored profile has a PIN. Turning it off then sends an explicit empty
     * string, where a profile without one omits the field: the shared Json uses
     * explicitNulls=false, so a null pin is dropped and the server keeps the old value.
     */
    val hasPin: Boolean = false,
    val pinEnabled: Boolean = false,
    val pin: String = "",
    val qualityPreference: String? = null,
    val language: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleMode: String? = null,
    /** Null until we have both the profile and its server capabilities. */
    val requestsAllowedSupported: Boolean? = null,
    val advisoryAgeSupport: AdvisoryAgeSupport = AdvisoryAgeSupport.None,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    /** Why [name] was refused, shown under its field. */
    val nameError: UiText? = null,
    val error: UiText? = null,
    val saveSuccess: Boolean = false,
) {
    /** There is a picture to take away, which leaves the initials. */
    val canUseInitials: Boolean get() = photo != null || !selectedAvatar.isNullOrEmpty()
}

class EditProfileViewModel(
    private val profileRepository: ProfileRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(EditProfileUiState())
    val uiState: StateFlow<EditProfileUiState> = _uiState.asStateFlow()

    /** The management session this form was opened in; it saves in no other. */
    private val managementSession = profileRepository.householdManagement.generation

    /** All profiles from [loadProfile], kept for the rename duplicate check. */
    private var existingProfiles: List<Profile> = emptyList()

    /** The loaded profile's limits; the save sends only the ones that changed. */
    private var loadedAccess = ProfileAccessLimits()

    /** The form as [loadProfile] filled it in, to tell whether anything was changed. */
    private var loadedForm = EditProfileUiState()
    private var libraryLoad: Job? = null
    private var photoRead: Job? = null

    /**
     * Loads the profile by ID. Called once from the composable via LaunchedEffect.
     * We fetch the full list and find the matching profile because the repository
     * API does not expose a getProfile(id) method.
     */
    fun loadProfile(profileId: String) {
        loadLibraries()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, profileId = profileId, requestsAllowedSupported = null, photo = null, nameError = null, error = null) }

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
                                avatarUploadEnabled = result.data.avatarUploadEnabled,
                                originalAvatar = profile.avatar,
                                selectedAvatar = profile.avatar,
                                selectedAvatarUrl = profile.avatarUrl,
                                access = loadedAccess,
                                canHaveAllowances = profile.canHaveAllowances,
                                hasPin = profile.hasPin,
                                pinEnabled = profile.hasPin,
                                pin = "",
                                qualityPreference = profile.qualityPreference,
                                language = profile.language,
                                subtitleLanguage = profile.subtitleLanguage,
                                subtitleMode = profile.subtitleMode,
                                requestsAllowedSupported = result.data.requestsAllowedSupported,
                                advisoryAgeSupport = result.data.advisoryAgeSupport,
                            )
                        }
                        loadedForm = _uiState.value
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
        _uiState.update { it.copy(name = value, nameError = null, error = null) }
    }

    /** Picks a drawing, or the initials when [preset] is null. */
    fun onAvatarSelected(preset: FarmAvatar?) {
        // A save ends by showing the picture it stored, which would replace this one.
        if (_uiState.value.isSaving) return
        photoRead?.cancel()
        // Replace the loaded avatar's URL too: it points at the stored image,
        // which is no longer what the preview should show.
        _uiState.update {
            it.copy(
                selectedAvatar = preset?.ref.orEmpty(),
                selectedAvatarUrl = preset?.url,
                photo = null,
                isReadingPhoto = false,
            )
        }
    }

    /** [read] gives the picked photo as a JPEG, or null when it isn't a picture. A cloud photo can take a while. */
    fun onPhotoPicked(read: suspend () -> ByteArray?) {
        photoRead?.cancel()
        _uiState.update { it.copy(isReadingPhoto = true, error = null) }
        photoRead = viewModelScope.launch {
            val jpeg = read()
            ensureActive()
            _uiState.update {
                it.copy(
                    isReadingPhoto = false,
                    photo = jpeg ?: it.photo,
                    error = if (jpeg == null) UiText.Res(CommonR.string.profiles_edit_photoError) else it.error,
                )
            }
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

    /** Always on, with the preferred subtitle [language] it needs. */
    fun onAlwaysOnWithLanguageSelected(language: String) {
        _uiState.update { it.copy(subtitleLanguage = language, subtitleMode = "always") }
    }

    fun onSubtitleModeSelected(mode: String) {
        _uiState.update {
            // "Off" must go over the wire as the explicit "off" value, not null:
            // explicitNulls=false drops a null subtitle_mode so the server would
            // keep the previous mode instead of switching subtitles off.
            it.copy(
                subtitleMode = if (mode == "Off") "off" else mode.lowercase().replace(" ", "_"),
                // One chosen here was only for Always, so it goes with it.
                subtitleLanguage = if (mode == "Always") it.subtitleLanguage else loadedForm.subtitleLanguage,
            )
        }
    }

    fun onSaveClick() {
        val current = _uiState.value
        if (current.isSaving || current.isReadingPhoto) return
        val requestsAllowedSupported = current.requestsAllowedSupported ?: return

        if (current.name.isBlank()) {
            _uiState.update { it.copy(nameError = UiText.Res(CommonR.string.profiles_error_nameRequired)) }
            return
        }
        if (existingProfiles.hasProfileNamed(current.name, excludeId = current.profileId)) {
            _uiState.update { it.copy(nameError = UiText.Res(CommonR.string.profiles_error_nameTaken)) }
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

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, error = null) }

            val request = updateRequest(current, requestsAllowedSupported)
            // The photo goes first: a new PIN in the update can end the proof that
            // lets the manager upload it.
            if (current.photo != null) {
                if (!uploadPhoto(current.profileId, current.photo)) return@launch
                // The update carries every field, so sending it with nothing changed
                // could undo an edit made on another device since the form opened.
                if (request == updateRequest(loadedForm, requestsAllowedSupported)) {
                    _uiState.update { it.copy(isSaving = false, saveSuccess = true) }
                    return@launch
                }
            }

            when (val result = profileRepository.updateProfile(current.profileId, request, managementSession)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isSaving = false, saveSuccess = true) }
                }

                is ApiResult.Error, is ApiResult.NetworkError -> {
                    val reload = result.needsProfileReload()
                    _uiState.update {
                        it.copy(
                            isSaving = false,
                            requestsAllowedSupported = requestsAllowedSupported.takeUnless { reload },
                            error = when {
                                current.photo == null -> result.errorText(CommonR.string.profiles_error_updateFailed)
                                reload -> UiText.Res(CommonR.string.profiles_edit_photoUnconfirmed)
                                else -> UiText.Res(CommonR.string.profiles_edit_photoOnly)
                            },
                        )
                    }
                }
            }
        }
    }

    /** The update that saves [form]. A picked photo isn't part of it: that uploads on its own. */
    private fun updateRequest(form: EditProfileUiState, requestsAllowedSupported: Boolean): UpdateProfileRequest {
        // Map the PIN state onto the wire value the server expects:
        //  - a freshly entered 4-digit PIN sets/replaces the PIN;
        //  - turning a PIN off on a profile that had one sends an explicit ""
        //    so the server clears it (a null would be omitted and ignored);
        //  - otherwise omit the field (null) to leave the PIN unchanged.
        val pinValue = when {
            form.pinEnabled && form.pin.isNotEmpty() -> form.pin
            !form.pinEnabled && form.hasPin -> ""
            else -> null
        }
        return UpdateProfileRequest(
            name = form.name,
            avatar = form.selectedAvatar.takeUnless { form.photo != null || it == form.originalAvatar },
            pin = pinValue,
            qualityPreference = form.qualityPreference,
            language = form.language,
            subtitleLanguage = form.subtitleLanguage,
            subtitleMode = form.subtitleMode,
        ).withAccessLimits(
            form.access,
            loadedAccess,
            form.libraries.ids,
            requestsAllowedSupported = requestsAllowedSupported,
            advisoryAgeSupport = form.advisoryAgeSupport,
        )
    }

    /**
     * Uploads the picked photo and makes it the form's stored avatar, so another
     * save doesn't send it again. Returns false, with the error shown, when it
     * didn't get there. After a lost reply the profile is read again first.
     */
    private suspend fun uploadPhoto(profileId: String, jpeg: ByteArray): Boolean {
        val result = profileRepository.uploadAvatar(profileId, jpeg, managementSession)
        if (result is ApiResult.Success) {
            _uiState.update {
                it.copy(
                    photo = null,
                    originalAvatar = result.data.avatar,
                    selectedAvatar = result.data.avatar,
                    selectedAvatarUrl = result.data.avatarUrl,
                )
            }
            return true
        }
        val reload = result.needsProfileReload()
        _uiState.update {
            it.copy(
                isSaving = false,
                requestsAllowedSupported = it.requestsAllowedSupported.takeUnless { reload },
                error = if (reload) {
                    UiText.Res(CommonR.string.profiles_edit_unconfirmed)
                } else {
                    result.errorText(CommonR.string.profiles_error_updateFailed)
                },
            )
        }
        return false
    }

    fun onSaveSuccessConsumed() {
        _uiState.update { it.copy(saveSuccess = false) }
    }
}
