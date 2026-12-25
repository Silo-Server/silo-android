package org.siloserver.silo.tv.ui.screens.profiles

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.components.TvLoadingScreen
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * TV "Edit profile" form. Mirrors the phone's EditProfileScreen and calls the
 * same [org.siloserver.silo.repository.ProfileRepository] through
 * [TvEditProfileViewModel]. The profile id is supplied as a Koin parameter
 * (mirrors how TvItemDetailViewModel takes contentId) so the VM can load on init.
 *
 * @param profileId The id of the profile to edit.
 * @param onSaved Called after a successful save (host pops back to selection).
 */
@Composable
fun TvEditProfileScreen(
    profileId: String,
    onSaved: () -> Unit,
    viewModel: TvEditProfileViewModel = koinViewModel(
        key = "tv-edit-profile-$profileId",
        parameters = { parametersOf(profileId) },
    ),
) {
    val state by viewModel.uiState.collectAsState()

    LaunchedEffect(state.saveSuccess) {
        if (state.saveSuccess) {
            viewModel.onSaveSuccessConsumed()
            onSaved()
        }
    }

    if (state.isLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            TvLoadingScreen()
        }
        return
    }

    val requestsAllowedSupported = state.requestsAllowedSupported
    if (requestsAllowedSupported == null) {
        TvErrorScreen(
            message = state.error?.text() ?: stringResource(CommonR.string.profiles_error_loadOne),
            onRetry = viewModel::loadProfile,
        )
        return
    }

    TvProfileForm(
        state = TvProfileFormState(
            title = stringResource(CommonR.string.profiles_edit_title),
            subtitle = stringResource(CommonR.string.profiles_edit_subtitle),
            name = state.name,
            selectedAvatar = state.selectedAvatar,
            farmAvatarsSupported = state.farmAvatarsSupported,
            selectedAvatarUrl = state.selectedAvatarUrl,
            access = state.access,
            advisoryAgeSupport = state.advisoryAgeSupport,
            libraries = state.libraries,
            pinEnabled = state.pinEnabled,
            pin = state.pin,
            qualityPreference = state.qualityPreference,
            subtitleMode = state.subtitleMode,
            requestsAllowedSupported = requestsAllowedSupported,
            pinHelper = stringResource(CommonR.string.profiles_edit_pinHintTv),
            submitLabel = stringResource(CommonR.string.profiles_edit_save),
            isSubmitting = state.isSaving,
            error = state.error?.text(),
        ),
        callbacks = TvProfileFormCallbacks(
            onNameChanged = viewModel::onNameChanged,
            onAvatarSelected = viewModel::onAvatarSelected,
            onChildToggled = viewModel::onChildToggled,
            onContentRatingSelected = viewModel::onContentRatingSelected,
            onMaxAdvisoryAgeSelected = viewModel::onMaxAdvisoryAgeSelected,
            onRequireAdvisoryAgeToggled = viewModel::onRequireAdvisoryAgeToggled,
            onMaxPlaybackQualitySelected = viewModel::onMaxPlaybackQualitySelected,
            onLibraryRestrictionsToggled = viewModel::onLibraryRestrictionsToggled,
            onLibraryToggled = viewModel::onLibraryToggled,
            onRetryLibraries = viewModel::loadLibraries,
            onPinToggled = viewModel::onPinToggled,
            onPinChanged = viewModel::onPinChanged,
            onQualitySelected = viewModel::onQualitySelected,
            onSubtitleModeSelected = viewModel::onSubtitleModeSelected,
            onRequestsAllowedToggled = viewModel::onRequestsAllowedToggled,
            onSubmit = viewModel::onSaveClick,
        ),
    )
}
