package org.siloserver.silo.android.ui.screens.profiles

import androidx.compose.foundation.layout.Box
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.screens.auth.AuthColors
import org.siloserver.silo.android.ui.screens.auth.AuthErrorBanner
import org.siloserver.silo.android.ui.screens.auth.SiloButton
import org.siloserver.silo.android.ui.screens.auth.SiloTextField
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.screens.settings.SubtitleLanguageMenu
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.ProfileAvatarRef

/**
 * Form for creating a new profile.
 *
 * @param onNavigateBack Called when the user presses the back arrow.
 * @param onProfileCreated Called after the profile is successfully created.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateProfileScreen(
    onNavigateBack: () -> Unit,
    onProfileCreated: () -> Unit,
    viewModel: CreateProfileViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val formScroll = rememberScrollState()
    val errors = rememberProfileFormErrors(formScroll, state.error)

    LaunchedEffect(state.createSuccess) {
        if (state.createSuccess) {
            viewModel.onCreateSuccessConsumed()
            onProfileCreated()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AuthColors.Background),
    ) {
        TopAppBar(
            title = {
                Text(
                    text = stringResource(CommonR.string.newProfile_title),
                    fontWeight = FontWeight.SemiBold,
                    color = AuthColors.OnBackground,
                )
            },
            navigationIcon = {
                IconButton(onClick = onNavigateBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(CommonR.string.common_back),
                        tint = AuthColors.OnBackground,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = AuthColors.Background),
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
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

            // Preview
            ProfileAvatar(
                avatar = ProfileAvatarRef(state.selectedAvatar, state.selectedAvatarUrl),
                name = state.name.ifBlank { "?" },
                size = 80.dp,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )

            Spacer(modifier = Modifier.height(12.dp))

            if (state.farmAvatarsSupported) {
                FarmAvatarPicker(state.selectedAvatar, viewModel::onAvatarSelected)
            } else if (state.profileLoadFailed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(CommonR.string.profiles_error_loadFailed),
                        color = AuthColors.OnBackground,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::loadProfiles) {
                        Text(stringResource(CommonR.string.common_retry), color = AuthColors.Primary)
                    }
                }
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

            // -- PIN toggle + entry --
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
                    label = stringResource(CommonR.string.profiles_form_pin),
                    keyboardType = KeyboardType.NumberPassword,
                    isSecure = true,
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            // -- Subtitle mode --
            SubtitleModeField(
                mode = state.subtitleMode,
                language = state.subtitleLanguage,
                onModeSelected = viewModel::onSubtitleModeSelected,
                onAlwaysOnWithLanguage = viewModel::onAlwaysOnWithLanguageSelected,
            )

            Spacer(modifier = Modifier.height(32.dp))

            SiloButton(
                text = stringResource(CommonR.string.newProfile_create),
                onClick = {
                    viewModel.onCreateClick()
                    errors.reveal(viewModel.uiState.value.nameError, viewModel.uiState.value.error)
                },
                isLoading = state.isLoading,
            )

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

// ---- Reusable internal composables ----

@Composable
internal fun SectionHeader(text: String) {
    // iOS phone field labels use siloCaption (12pt regular, secondary).
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Normal,
        color = AuthColors.OnSurfaceVariant,
        modifier = Modifier.padding(bottom = 12.dp),
    )
}

@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            // iOS phone Toggle title: siloBody (14pt), onSurface.
            Text(
                text = label,
                fontSize = 14.sp,
                color = AuthColors.OnBackground,
            )
            if (subtitle != null) {
                // iOS phone Toggle subtitle: siloCaption (12pt), secondary.
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    color = AuthColors.OnSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = AuthColors.Primary,
                checkedTrackColor = AuthColors.Primary.copy(alpha = 0.4f),
                uncheckedThumbColor = AuthColors.OnSurfaceVariant,
                uncheckedTrackColor = AuthColors.Surface,
            ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> DropdownField(
    label: String,
    selected: String,
    options: List<T>,
    onSelected: (T) -> Unit,
    optionLabel: @Composable (T) -> String,
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
    ) {
        OutlinedTextField(
            value = selected,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = AuthColors.OnSurface,
                unfocusedTextColor = AuthColors.OnSurface,
                focusedBorderColor = AuthColors.FieldBorderFocused,
                unfocusedBorderColor = AuthColors.FieldBorder,
                focusedLabelColor = AuthColors.Primary,
                unfocusedLabelColor = AuthColors.OnSurfaceVariant,
                cursorColor = AuthColors.Primary,
                focusedContainerColor = AuthColors.Surface,
                unfocusedContainerColor = AuthColors.Surface,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { option ->
                SiloDropdownMenuItem(
                    text = { Text(optionLabel(option)) },
                    onClick = {
                        onSelected(option)
                        expanded = false
                    },
                )
            }
        }
    }
}

/**
 * Subtitles in both forms. Choosing Always for a profile without a preferred
 * subtitle [language] asks for one, and the form saves both.
 */
@Composable
internal fun SubtitleModeField(
    mode: String?,
    language: String?,
    onModeSelected: (String) -> Unit,
    onAlwaysOnWithLanguage: (String) -> Unit,
) {
    var choosingLanguage by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        DropdownField(
            label = stringResource(CommonR.string.profiles_form_subtitles),
            selected = subtitleModeLabel(subtitleModeOption(mode)),
            options = SUBTITLE_MODES,
            optionLabel = { subtitleModeLabel(it) },
            onSelected = { if (it == "Always" && language.isNullOrBlank()) choosingLanguage = true else onModeSelected(it) },
        )
        SubtitleLanguageMenu(
            expanded = choosingLanguage,
            onDismiss = { choosingLanguage = false },
            onChosen = onAlwaysOnWithLanguage,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    }
    if (mode == "always" && language.isNullOrBlank()) {
        Text(
            text = stringResource(CommonR.string.settings_subtitles_chooseLanguageNote),
            fontSize = 12.sp,
            color = AuthColors.OnSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/**
 * The form's value for a stored mode. One that isn't set shows as Auto, the
 * server's standard default. An administrator can set another default for new
 * profiles, which the form can't read.
 */
internal fun subtitleModeOption(stored: String?): String =
    if (stored.isNullOrBlank()) "Auto" else stored.replace("_", " ").replaceFirstChar { it.uppercaseChar() }

/**
 * A [SUBTITLE_MODES] entry as the form shows it, or a [subtitleModeOption]. That
 * turns `forced_only` into "Forced only", which the menu spells "Forced Only",
 * so it has its own string.
 */
@Composable
internal fun subtitleModeLabel(mode: String): String = when (mode) {
    "Auto" -> stringResource(CommonR.string.settingsManifest_playback_subtitle_mode_option_auto)
    "Off" -> stringResource(CommonR.string.profiles_subtitleMode_off)
    "Default" -> stringResource(CommonR.string.profiles_subtitleMode_default)
    "Always" -> stringResource(CommonR.string.profiles_subtitleMode_always)
    "Forced Only" -> stringResource(CommonR.string.profiles_subtitleMode_forcedOnly)
    "Forced only" -> stringResource(CommonR.string.profiles_subtitleMode_forcedOnlySelected)
    else -> mode
}

/** A [QUALITY_OPTIONS] entry as the form shows it; resolutions stay as written. */
@Composable
internal fun qualityOptionLabel(option: String): String =
    if (option == "Auto") stringResource(CommonR.string.profiles_quality_auto) else option
