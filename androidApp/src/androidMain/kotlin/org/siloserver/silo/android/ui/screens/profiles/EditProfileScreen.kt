package org.siloserver.silo.android.ui.screens.profiles

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.screens.auth.AuthColors
import org.siloserver.silo.android.ui.screens.auth.AuthErrorBanner
import org.siloserver.silo.android.ui.screens.auth.SiloButton
import org.siloserver.silo.android.ui.screens.auth.SiloTextField
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.ProfileAvatarRef
import org.siloserver.silo.viewmodel.ProfileAllowancesViewModel
import org.siloserver.silo.model.profile.displayProfileQualityPreference
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * Form for editing an existing profile.
 *
 * @param profileId The ID of the profile to edit.
 * @param onNavigateBack Called when the user presses the back arrow or save succeeds.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EditProfileScreen(
    profileId: String,
    onNavigateBack: () -> Unit,
    viewModel: EditProfileViewModel = koinViewModel(),
    allowances: ProfileAllowancesViewModel = koinViewModel(key = "allowances-$profileId") { parametersOf(profileId) },
) {
    val state by viewModel.uiState.collectAsState()
    val resolver = LocalContext.current.applicationContext.contentResolver
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.onPhotoPicked { readProfilePhoto(resolver, uri) }
    }
    val allowancesState by allowances.uiState.collectAsState()
    val formScroll = rememberScrollState()
    val errors = rememberProfileFormErrors(formScroll, state.error)

    // Load the profile data once.
    LaunchedEffect(profileId) {
        viewModel.loadProfile(profileId)
    }

    // Leaving cancels the save. A photo could then be stored without the PIN or
    // limit saved with it, and nobody would be told.
    BackHandler(enabled = state.isSaving) {}

    LaunchedEffect(state.saveSuccess) {
        if (state.saveSuccess) {
            viewModel.onSaveSuccessConsumed()
            onNavigateBack()
        }
    }

    LaunchedEffect(state.canHaveAllowances) {
        if (state.canHaveAllowances) allowances.checkSupport()
    }

    // Drawn in place of the form, whose view model and scroll position stay. A
    // dialog window would cover the primary PIN prompt a change can bring up.
    if (allowancesState.isOpen) {
        ProfileAllowedTitlesScreen(allowancesState, allowances)
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AuthColors.Background),
    ) {
        TopAppBar(
            title = {
                Text(
                    text = stringResource(CommonR.string.profiles_edit_title),
                    fontWeight = FontWeight.SemiBold,
                    color = AuthColors.OnBackground,
                )
            },
            navigationIcon = {
                IconButton(onClick = onNavigateBack, enabled = !state.isSaving) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(CommonR.string.common_back),
                        tint = AuthColors.OnBackground,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = AuthColors.Background),
        )

        if (state.isLoading) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = AuthColors.Primary)
            }
        } else if (state.requestsAllowedSupported == null) {
            ErrorView(
                message = state.error?.text() ?: stringResource(CommonR.string.profiles_error_loadOne),
                onRetry = { viewModel.loadProfile(profileId) },
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(formScroll)
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp),
            ) {
                state.error?.let { error ->
                    AuthErrorBanner(message = error.text())
                    Spacer(modifier = Modifier.height(8.dp))
                }

                // -- Avatar selection --
                SectionHeader(stringResource(CommonR.string.profiles_form_avatar))

                AvatarPreview(state, Modifier.align(Alignment.CenterHorizontally))

                FlowRow(
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (state.avatarUploadEnabled) {
                        TextButton(
                            onClick = {
                                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                            enabled = !state.isSaving,
                        ) {
                            Text(stringResource(CommonR.string.profiles_edit_photo), color = AuthColors.Primary)
                        }
                    }
                    if (state.canUseInitials) {
                        TextButton(onClick = { viewModel.onAvatarSelected(null) }, enabled = !state.isSaving) {
                            Text(stringResource(CommonR.string.profiles_edit_initials), color = AuthColors.Primary)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                if (state.farmAvatarsSupported) {
                    FarmAvatarPicker(state.selectedAvatar.takeIf { state.photo == null }, viewModel::onAvatarSelected)
                }

                Spacer(modifier = Modifier.height(24.dp))

                // -- Name --
                SiloTextField(
                    value = state.name,
                    onValueChange = viewModel::onNameChanged,
                    label = stringResource(CommonR.string.profiles_form_name),
                    modifier = errors.nameField,
                    error = state.nameError?.text(),
                )

                Spacer(modifier = Modifier.height(24.dp))

                // -- Child profile toggle --
                SwitchRow(
                    label = stringResource(CommonR.string.newProfile_child),
                    checked = state.access.isChild,
                    onCheckedChange = viewModel::onChildToggled,
                    subtitle = stringResource(CommonR.string.profiles_form_childDetail),
                )

                // -- Rating ceiling + library allowlist (every profile, as on the web) --
                Spacer(modifier = Modifier.height(16.dp))
                ProfileAccessControls(
                    access = state.access,
                    advisoryAgeSupport = state.advisoryAgeSupport,
                    libraries = state.libraries,
                    onContentRatingSelected = viewModel::onContentRatingSelected,
                    onMaxAdvisoryAgeSelected = viewModel::onMaxAdvisoryAgeSelected,
                    onRequireAdvisoryAgeToggled = viewModel::onRequireAdvisoryAgeToggled,
                    onMaxPlaybackQualitySelected = viewModel::onMaxPlaybackQualitySelected,
                    onLibraryRestrictionsToggled = viewModel::onLibraryRestrictionsToggled,
                    onLibraryToggled = viewModel::onLibraryToggled,
                    onRetryLibraries = viewModel::loadLibraries,
                    allowances = allowancesState.entry,
                    // A save that succeeds leaves this screen, and would take the open page with it.
                    canOpenAllowances = !state.isSaving,
                    onOpenAllowances = { if (!viewModel.uiState.value.isSaving) allowances.open() },
                    onCheckAllowances = allowances::checkSupport,
                )

                if (state.requestsAllowedSupported == true) {
                    Spacer(modifier = Modifier.height(24.dp))
                    SwitchRow(
                        label = stringResource(CommonR.string.newProfile_requestsAllowed),
                        checked = state.access.requestsAllowed,
                        onCheckedChange = viewModel::onRequestsAllowedToggled,
                        subtitle = stringResource(CommonR.string.newProfile_requestsAllowedHelp),
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                // -- PIN --
                SwitchRow(
                    label = stringResource(CommonR.string.profiles_form_requirePin),
                    checked = state.pinEnabled,
                    onCheckedChange = viewModel::onPinToggled,
                )

                if (state.pinEnabled) {
                    Spacer(modifier = Modifier.height(8.dp))
                    SiloTextField(
                        value = state.pin,
                        onValueChange = viewModel::onPinChanged,
                        label = stringResource(
                            if (state.hasPin) CommonR.string.profiles_edit_pinLabel else CommonR.string.profiles_form_pin,
                        ),
                        keyboardType = KeyboardType.NumberPassword,
                        isSecure = true,
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                // -- Quality preference --
                DropdownField(
                    label = stringResource(CommonR.string.profiles_form_quality),
                    selected = qualityOptionLabel(displayProfileQualityPreference(state.qualityPreference)),
                    options = QUALITY_OPTIONS,
                    optionLabel = { qualityOptionLabel(it) },
                    onSelected = viewModel::onQualitySelected,
                )

                Spacer(modifier = Modifier.height(16.dp))

                // -- Subtitle mode --
                DropdownField(
                    label = stringResource(CommonR.string.profiles_form_subtitles),
                    selected = subtitleModeLabel(subtitleModeOption(state.subtitleMode)),
                    options = SUBTITLE_MODES,
                    optionLabel = { subtitleModeLabel(it) },
                    onSelected = viewModel::onSubtitleModeSelected,
                )

                Spacer(modifier = Modifier.height(32.dp))

                SiloButton(
                    text = stringResource(CommonR.string.profiles_edit_save),
                    onClick = {
                        viewModel.onSaveClick()
                        errors.reveal(viewModel.uiState.value.nameError, viewModel.uiState.value.error)
                    },
                    isLoading = state.isSaving,
                    enabled = !state.isReadingPhoto,
                )

                Spacer(modifier = Modifier.height(32.dp))
            }
        }
    }
}

/** The picked photo when there is one, a spinner while it is read, else the profile's avatar. */
@Composable
private fun AvatarPreview(state: EditProfileUiState, modifier: Modifier = Modifier) {
    val name = state.name.ifBlank { "?" }
    when {
        state.isReadingPhoto -> Box(modifier.size(80.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = AuthColors.Primary)
        }

        state.photo != null -> AsyncImage(
            model = state.photo,
            contentDescription = stringResourceWithNames(CommonR.string.profiles_avatar_description, name),
            contentScale = ContentScale.Crop,
            modifier = modifier.size(80.dp).clip(CircleShape),
        )

        else -> ProfileAvatar(
            avatar = ProfileAvatarRef(state.selectedAvatar, state.selectedAvatarUrl),
            name = name,
            size = 80.dp,
            modifier = modifier,
        )
    }
}
