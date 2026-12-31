package org.siloserver.silo.android.ui.screens.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.ui.components.FarmAvatar
import org.siloserver.silo.model.profile.AdvisoryAgeSupport
import org.siloserver.silo.model.profile.AssignableLibraries
import org.siloserver.silo.model.profile.CreateProfileRequest
import org.siloserver.silo.model.profile.ProfileAccessLimits
import org.siloserver.silo.model.profile.withAccessLimits
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.ProfilesResponse
import org.siloserver.silo.model.profile.hasProfileNamed
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.ProfileRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.model.profile.CHOOSE_A_LIBRARY_TEXT

data class CreateProfileUiState(
    val name: String = "",
    val farmAvatarsSupported: Boolean = false,
    val profileLoadFailed: Boolean = false,
    val selectedAvatar: String? = null,
    val selectedAvatarUrl: String? = null,
    val access: ProfileAccessLimits = ProfileAccessLimits(),
    val libraries: AssignableLibraries = AssignableLibraries.Loading,
    val pinEnabled: Boolean = false,
    val pin: String = "",
    val language: String? = null,
    val subtitleLanguage: String? = null,
    val subtitleMode: String? = null,
    /**
     * The server takes `requests_allowed`, so the form shows the switch and
     * sends it. Null until the household list has been read.
     */
    val requestsAllowedSupported: Boolean? = null,
    val advisoryAgeSupport: AdvisoryAgeSupport = AdvisoryAgeSupport.None,
    val isLoading: Boolean = false,
    /** Why [name] was refused, shown under its field. */
    val nameError: UiText? = null,
    val error: UiText? = null,
    val createSuccess: Boolean = false,
)

/** Available quality preferences, shown through [qualityOptionLabel]. */
val QUALITY_OPTIONS = listOf("Auto", "4K", "1080p", "720p", "480p")

/** Available subtitle modes, shown through [subtitleModeLabel]. */
val SUBTITLE_MODES = listOf("Auto", "Off", "Default", "Always", "Forced Only")

class CreateProfileViewModel(
    private val profileRepository: ProfileRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CreateProfileUiState())
    val uiState: StateFlow<CreateProfileUiState> = _uiState.asStateFlow()

    /** The management session this form was opened in; it saves in no other. */
    private val managementSession = profileRepository.householdManagement.generation

    /** Existing profiles, loaded for the duplicate-name pre-check. Best
     *  effort: if the load fails the server still enforces the rule. */
    private var existingProfiles: List<Profile> = emptyList()

    private var householdLoad: Job? = null

    init {
        loadProfiles()
        loadLibraries()
    }

    fun loadProfiles() {
        if (householdLoad?.isActive == true || _uiState.value.isLoading) return
        _uiState.update { it.copy(profileLoadFailed = false) }
        householdLoad = viewModelScope.launch { loadHousehold() }
    }

    private suspend fun loadHousehold(): ApiResult<ProfilesResponse> {
        val result = profileRepository.householdProfiles()
        if (result is ApiResult.Success) {
            existingProfiles = result.data.profiles
            _uiState.update {
                it.copy(
                    profileLoadFailed = false,
                    farmAvatarsSupported = result.data.farmAvatarsSupported,
                    requestsAllowedSupported = result.data.requestsAllowedSupported,
                    advisoryAgeSupport = result.data.advisoryAgeSupport,
                )
            }
        } else {
            _uiState.update { it.copy(profileLoadFailed = true) }
        }
        return result
    }

    fun loadLibraries() {
        _uiState.update { it.copy(libraries = it.libraries.loading()) }
        viewModelScope.launch {
            val libraries = AssignableLibraries.from(profileRepository.listAssignableLibraries())
            _uiState.update { it.copy(libraries = libraries) }
        }
    }

    fun onNameChanged(value: String) {
        _uiState.update { it.copy(name = value, nameError = null, error = null) }
    }

    fun onAvatarSelected(preset: FarmAvatar?) {
        _uiState.update { it.copy(selectedAvatar = preset?.ref.orEmpty(), selectedAvatarUrl = preset?.url) }
    }

    fun onChildToggled(checked: Boolean) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withChild(checked), error = null) }
    }

    fun onContentRatingSelected(rating: String?) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withContentRating(rating)) }
    }

    fun onMaxAdvisoryAgeSelected(age: Int?) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withMaxAdvisoryAge(age)) }
    }

    fun onRequireAdvisoryAgeToggled(required: Boolean) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withRequireAdvisoryAge(required)) }
    }

    fun onMaxPlaybackQualitySelected(quality: String?) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withMaxPlaybackQuality(quality)) }
    }

    fun onRequestsAllowedToggled(allowed: Boolean) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withRequestsAllowed(allowed)) }
    }

    fun onLibraryRestrictionsToggled(enabled: Boolean) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withLibraryRestrictions(enabled), error = null) }
    }

    fun onLibraryToggled(libraryId: Int, allowed: Boolean) {
        _uiState.update { if (it.isLoading) it else it.copy(access = it.access.withLibrary(libraryId, allowed), error = null) }
    }

    fun onPinToggled(enabled: Boolean) {
        _uiState.update { it.copy(pinEnabled = enabled, pin = if (!enabled) "" else it.pin) }
    }

    fun onPinChanged(value: String) {
        // Restrict to 4 digits.
        val filtered = value.filter { it.isDigit() }.take(4)
        _uiState.update { it.copy(pin = filtered, error = null) }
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
            // "Off" goes out as "off": for a missing mode the server applies its own default.
            it.copy(
                subtitleMode = mode.lowercase().replace(" ", "_"),
                // Only chosen for Always, so it goes with it.
                subtitleLanguage = it.subtitleLanguage.takeIf { mode == "Always" },
            )
        }
    }

    fun onCreateClick() {
        val current = _uiState.value
        if (current.isLoading) return

        if (current.name.isBlank()) {
            _uiState.update { it.copy(nameError = UiText.Res(CommonR.string.profiles_error_nameRequired)) }
            return
        }
        if (existingProfiles.hasProfileNamed(current.name)) {
            _uiState.update { it.copy(nameError = UiText.Res(CommonR.string.profiles_error_nameTaken)) }
            return
        }
        if (current.pinEnabled && current.pin.length != 4) {
            _uiState.update { it.copy(error = UiText.Res(CommonR.string.profiles_error_pinLength)) }
            return
        }
        if (current.access.needsLibrary(assignable = current.libraries.ids)) {
            _uiState.update { it.copy(error = CHOOSE_A_LIBRARY_TEXT) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }

            // Without the support answer a Child Profile would be created with
            // requests allowed, the server's default.
            householdLoad?.join()
            val requestsAllowedSupported = _uiState.value.requestsAllowedSupported ?: run {
                val household = loadHousehold()
                if (household !is ApiResult.Success) {
                    // Worded as a failed create below: the server's explanation
                    // when it refused, else the network error.
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = if (household is ApiResult.Error) {
                                household.errorText(CommonR.string.newProfile_error_createFailed)
                            } else {
                                UiText.Res(CommonR.string.profiles_error_network)
                            },
                        )
                    }
                    return@launch
                }
                household.data.requestsAllowedSupported
            }

            val request = CreateProfileRequest(
                name = current.name,
                avatar = current.selectedAvatar,
                pin = if (current.pinEnabled) current.pin else null,
                language = current.language,
                subtitleLanguage = current.subtitleLanguage,
                subtitleMode = current.subtitleMode,
            ).withAccessLimits(
                current.access,
                requestsAllowedSupported = requestsAllowedSupported,
                advisoryAgeSupport = _uiState.value.advisoryAgeSupport,
            )

            when (val result = profileRepository.createProfile(request, managementSession)) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(isLoading = false, createSuccess = true) }
                }

                is ApiResult.Error -> {
                    // Surface the server's explanation (e.g. the account's
                    // profile limit) instead of a generic failure.
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = result.errorText(CommonR.string.newProfile_error_createFailed),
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

    fun onCreateSuccessConsumed() {
        _uiState.update { it.copy(createSuccess = false) }
    }
}
