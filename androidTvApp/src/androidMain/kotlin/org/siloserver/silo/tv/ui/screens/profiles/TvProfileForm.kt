package org.siloserver.silo.tv.ui.screens.profiles

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChildCare
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.profile.AdvisoryAgeSupport
import org.siloserver.silo.model.profile.AssignableLibraries
import org.siloserver.silo.model.profile.ProfileAccessLimits
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.components.FarmAvatar
import org.siloserver.silo.common.ui.components.ProfileAvatarRef
import org.siloserver.silo.common.ui.components.isEmojiAvatar
import org.siloserver.silo.common.ui.components.profileAvatarDisplayText
import org.siloserver.silo.common.ui.components.rememberFarmAvatars
import org.siloserver.silo.common.ui.components.rememberProfileAvatarImage
import org.siloserver.silo.tv.ui.components.TvAuroraBackdrop
import org.siloserver.silo.tv.ui.components.TvAuroraVariant
import org.siloserver.silo.tv.ui.components.TvHeroActionPill
import org.siloserver.silo.tv.ui.components.TvPillVariant
import org.siloserver.silo.tv.ui.components.TvTextInputDialog
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.viewmodel.AllowancesEntry

private val ProfileEditorHeaderPadding = 80.dp
private val ProfileEditorContentPadding = 80.dp
private val ProfileEditorPreviewWidth = 180.dp
private val ProfileEditorColumnGap = 40.dp
private val ProfileEditorColumnWidth = 584.dp
private val ProfileEditorGridGap = 6.dp
private val ProfileStyleChipGap = 4.dp
private val ProfileEditorSectionGap = 8.dp
private val ProfileEditorBottomPadding = 48.dp
private val ProfileAvatarCellHeight = 46.dp
private val ProfileAvatarImageSize = 42.dp
private val ProfileTextEntryHeight = 52.dp

private enum class ProfileTextField {
    Name,
    Pin,
}

/**
 * Snapshot of the editable profile fields shared by create + edit. The TV
 * layout intentionally mirrors tvOS: profile creation is identity-first, with
 * avatar style/preset selection in the main flow rather than mobile-only
 * preference rows.
 */
data class TvProfileFormState(
    val title: String,
    val subtitle: String,
    val name: String,
    val selectedAvatar: String?,
    val farmAvatarsSupported: Boolean,
    /**
     * Server-supplied URL for [selectedAvatar], loaded with the profile or taken
     * from the chosen preset, for the preview tile.
     */
    val selectedAvatarUrl: String? = null,
    val access: ProfileAccessLimits,
    val advisoryAgeSupport: AdvisoryAgeSupport,
    val libraries: AssignableLibraries,
    val pinEnabled: Boolean,
    val pin: String,
    val qualityPreference: String?,
    val subtitleMode: String?,
    /** The Allow requests switch appears only when the server takes `requests_allowed`. */
    val requestsAllowedSupported: Boolean = false,
    val pinHelper: String,
    val submitLabel: String,
    val isSubmitting: Boolean,
    val error: String?,
    /** The Allowed titles row, for a stored profile with a limit. */
    val allowances: AllowancesEntry = AllowancesEntry.Hidden,
    /** The form came back from Allowed titles, so focus starts on that row. */
    val startsOnAllowances: Boolean = false,
)

data class TvProfileFormCallbacks(
    val onNameChanged: (String) -> Unit,
    val onAvatarSelected: (FarmAvatar?) -> Unit,
    val onChildToggled: (Boolean) -> Unit,
    val onContentRatingSelected: (String?) -> Unit,
    val onMaxAdvisoryAgeSelected: (Int?) -> Unit,
    val onRequireAdvisoryAgeToggled: (Boolean) -> Unit,
    val onMaxPlaybackQualitySelected: (String?) -> Unit,
    val onLibraryRestrictionsToggled: (Boolean) -> Unit,
    val onLibraryToggled: (Int, Boolean) -> Unit,
    val onRetryLibraries: () -> Unit,
    val onOpenAllowances: () -> Unit = {},
    val onCheckAllowances: () -> Unit = {},
    val onPinToggled: (Boolean) -> Unit,
    val onPinChanged: (String) -> Unit,
    val onQualitySelected: (String) -> Unit,
    val onSubtitleModeSelected: (String) -> Unit,
    val onRequestsAllowedToggled: (Boolean) -> Unit = {},
    val onSubmit: () -> Unit,
    val onCancel: (() -> Unit)? = null,
    val onRetryProfiles: (() -> Unit)? = null,
)

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TvProfileForm(
    state: TvProfileFormState,
    callbacks: TvProfileFormCallbacks,
) {
    val previewAvatar = ProfileAvatarRef(state.selectedAvatar, state.selectedAvatarUrl)
    val nameFocusRequester = remember { FocusRequester() }
    val pinFocusRequester = remember { FocusRequester() }
    val childFocusRequester = remember { FocusRequester() }
    val requestsFocusRequester = remember { FocusRequester() }
    val submitFocusRequester = remember { FocusRequester() }
    val access = state.access
    val accessFocus = rememberTvProfileAccessFocus(
        access = access,
        advisoryAgeSupport = state.advisoryAgeSupport,
        allowances = state.allowances,
        libraries = state.libraries,
        childFocusRequester = childFocusRequester,
        // The Allow requests switch, when shown, sits between the limits and submit.
        submitFocusRequester = if (state.requestsAllowedSupported) requestsFocusRequester else submitFocusRequester,
    )
    LaunchedEffect(Unit) {
        if (!state.startsOnAllowances) return@LaunchedEffect
        withFrameNanos { }
        accessFocus.allowances.claimFocusOrReport(target = "profile_allowances", action = "return")
    }
    val formScrollState = rememberScrollState()
    var editingTextField by remember { mutableStateOf<ProfileTextField?>(null) }
    // Local validation feedback: without it, Save on a blank name is a silent
    // no-op. Keyed on the name so editing it clears the message.
    var blankNameError by remember(state.name) { mutableStateOf(false) }
    // The preview tile's stand-in name; the caption under it shows while it's drawn.
    val placeholderName = stringResource(CommonR.string.newProfile_previewName)
    val previewName = state.name.ifBlank { placeholderName }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        TvAuroraBackdrop(variant = TvAuroraVariant.Profile)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 60.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ProfileEditorHeaderPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = state.title,
                        fontSize = 36.sp,
                        lineHeight = 40.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        text = state.subtitle,
                        fontSize = 16.sp,
                        lineHeight = 20.sp,
                        color = Color.White.copy(alpha = 0.55f),
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                callbacks.onCancel?.let { onCancel ->
                    TvHeroActionPill(
                        label = stringResource(CommonR.string.common_cancel),
                        icon = Icons.Filled.Close,
                        variant = TvPillVariant.Hollow,
                        heightOverride = 22.dp,
                        horizontalPaddingOverride = 10.dp,
                        labelStyle = MaterialTheme.typography.labelSmall,
                        onClick = onCancel,
                    )
                }
            }

            Spacer(modifier = Modifier.height(0.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = ProfileEditorContentPadding),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.Top,
            ) {
                TvProfilePreviewColumn(
                    avatar = previewAvatar,
                    name = previewName,
                    showsPlaceholderCaption = previewName == placeholderName,
                    hasPin = state.pinEnabled,
                    isChild = access.isChild,
                )

                Spacer(modifier = Modifier.width(ProfileEditorColumnGap))

                // One scroll for the whole column: moving down into the child
                // limits scrolls the avatar grid away instead of squeezing the
                // rest of the form into the space under it.
                Column(
                    modifier = Modifier
                        .width(ProfileEditorColumnWidth)
                        .fillMaxSize()
                        .verticalScroll(formScrollState)
                        .padding(bottom = ProfileEditorBottomPadding),
                    verticalArrangement = Arrangement.spacedBy(ProfileEditorSectionGap),
                ) {
                    callbacks.onRetryProfiles?.let { retry ->
                        TvProfileFormSection(title = stringResource(CommonR.string.profiles_form_avatar)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(CommonR.string.profiles_error_loadFailed),
                                    color = Color.White,
                                    modifier = Modifier.weight(1f),
                                )
                                TvChoiceChip(
                                    label = stringResource(CommonR.string.common_retry),
                                    isSelected = false,
                                    onSelect = {
                                        // Retry removes this chip. Keep focus in the form.
                                        nameFocusRequester.claimFocusOrReport(target = "profile_name", action = "retry_profiles")
                                        retry()
                                    },
                                )
                            }
                        }
                    }
                    if (state.farmAvatarsSupported) {
                        val avatars = rememberFarmAvatars(state.selectedAvatar)
                        val category = avatars.category
                        val presets = category.presets
                        val columns = 6
                        val rows = (presets.size + columns - 1) / columns
                        val lastPresetFocus = remember { FocusRequester() }
                        TvProfileFormSection(title = stringResource(CommonR.string.profiles_form_avatar)) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(ProfileStyleChipGap),
                            ) {
                                avatars.categories.forEach { option ->
                                    TvChoiceChip(
                                        label = option.label.text(),
                                        isSelected = option == category,
                                        onSelect = { avatars.browse(option) },
                                    )
                                }
                            }
                            // Let the form be the only vertical scroller. A nested grid can
                            // scroll focus out of view while moving between the longer rows.
                            FlowRow(
                                maxItemsInEachRow = columns,
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(ProfileEditorGridGap),
                                verticalArrangement = Arrangement.spacedBy(ProfileEditorGridGap),
                            ) {
                                presets.forEachIndexed { index, preset ->
                                    val isBottomRow = index / columns == rows - 1
                                    val cell = Modifier.weight(1f).then(
                                        if (index == presets.lastIndex) Modifier.focusRequester(lastPresetFocus) else Modifier,
                                    )
                                    TvPresetAvatarCell(
                                        preset = preset,
                                        picture = avatars.picture(preset),
                                        isSelected = preset.ref == state.selectedAvatar,
                                        onSelect = {
                                            if (avatars.loaded) {
                                                avatars.browse(category)
                                                callbacks.onAvatarSelected(preset.takeUnless { state.selectedAvatar == preset.ref })
                                            }
                                        },
                                        modifier = if (isBottomRow) {
                                            cell
                                                .focusProperties { down = nameFocusRequester }
                                                .onPreviewKeyEvent { event ->
                                                    if (
                                                        event.type == KeyEventType.KeyDown &&
                                                        event.key == Key.DirectionDown
                                                    ) {
                                                        nameFocusRequester.claimFocusOrReport(target = "profile_name", action = "dpad_down")
                                                        true
                                                    } else {
                                                        false
                                                    }
                                                }
                                        } else if (index + columns >= presets.size) {
                                            // A short final row has no cell directly below this one.
                                            cell.focusProperties { down = lastPresetFocus }
                                        } else {
                                            cell
                                        },
                                    )
                                }
                                // Leave empty cells at the end so the last row keeps its columns.
                                repeat(rows * columns - presets.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }

                    Column(
                        verticalArrangement = Arrangement.spacedBy(ProfileEditorSectionGap),
                    ) {
                        TvProfileFormSection(title = stringResource(CommonR.string.newProfile_name)) {
                            TvProfileTextEntryField(
                                value = state.name,
                                placeholder = stringResource(CommonR.string.newProfile_namePlaceholder),
                                onClick = { editingTextField = ProfileTextField.Name },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(nameFocusRequester)
                                    .focusProperties { down = pinFocusRequester }
                                    .onPreviewKeyEvent { event ->
                                        if (
                                            event.type == KeyEventType.KeyDown &&
                                            event.key == Key.DirectionDown
                                        ) {
                                            pinFocusRequester.claimFocusOrReport(target = "profile_pin", action = "dpad_down")
                                            true
                                        } else {
                                            false
                                        }
                                    },
                            )
                        }

                        TvProfileFormSection(
                            title = stringResource(CommonR.string.newProfile_pin),
                            trailing = if (state.pinEnabled) {
                                {
                                    TvHeroActionPill(
                                        label = stringResource(CommonR.string.profiles_form_removePin),
                                        icon = Icons.Filled.Close,
                                        variant = TvPillVariant.Hollow,
                                        heightOverride = 24.dp,
                                        horizontalPaddingOverride = 10.dp,
                                        labelStyle = MaterialTheme.typography.labelSmall,
                                        onClick = { callbacks.onPinToggled(false) },
                                    )
                                }
                            } else {
                                null
                            },
                        ) {
                            TvProfileTextEntryField(
                                // The room can see this row, so show how many digits were typed, not which.
                                value = "\u2022".repeat(state.pin.length),
                                placeholder = state.pinHelper,
                                onClick = { editingTextField = ProfileTextField.Pin },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(pinFocusRequester)
                                    .focusProperties {
                                        up = nameFocusRequester
                                        down = childFocusRequester
                                    }
                                    .onPreviewKeyEvent { event ->
                                        if (
                                            event.type == KeyEventType.KeyDown &&
                                            event.key == Key.DirectionDown
                                        ) {
                                            childFocusRequester.claimFocusOrReport(target = "profile_child", action = "dpad_down")
                                            true
                                        } else {
                                            false
                                        }
                                    },
                            )
                        }

                        TvSwitchRow(
                            title = stringResource(CommonR.string.newProfile_child),
                            subtitle = stringResource(CommonR.string.profiles_form_childDetail),
                            isOn = access.isChild,
                            onToggle = { callbacks.onChildToggled(!access.isChild) },
                            modifier = Modifier
                                .focusRequester(childFocusRequester)
                                .focusProperties {
                                    up = pinFocusRequester
                                    down = accessFocus.rating
                                },
                        )

                        TvProfileAccessControls(
                            access = access,
                            advisoryAgeSupport = state.advisoryAgeSupport,
                            allowances = state.allowances,
                            libraries = state.libraries,
                            focus = accessFocus,
                            callbacks = callbacks,
                        )

                        if (state.requestsAllowedSupported) {
                            TvSwitchRow(
                                title = stringResource(CommonR.string.newProfile_requestsAllowed),
                                subtitle = stringResource(CommonR.string.newProfile_requestsAllowedHelp),
                                isOn = access.requestsAllowed,
                                onToggle = { callbacks.onRequestsAllowedToggled(!access.requestsAllowed) },
                                modifier = Modifier
                                    .focusRequester(requestsFocusRequester)
                                    .focusProperties {
                                        up = accessFocus.beforeSubmit
                                        down = submitFocusRequester
                                    },
                            )
                        }

                        val errorText = state.error
                            ?: stringResource(CommonR.string.profiles_error_enterName).takeIf { blankNameError }
                        if (errorText != null) {
                            Text(
                                text = errorText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        TvHeroActionPill(
                            label = if (state.isSubmitting) stringResource(CommonR.string.profiles_form_saving) else state.submitLabel,
                            icon = Icons.Filled.Check,
                            variant = TvPillVariant.Filled,
                            focusRequester = submitFocusRequester,
                            upFocusRequester = if (state.requestsAllowedSupported) requestsFocusRequester else accessFocus.beforeSubmit,
                            onClick = {
                                when {
                                    state.isSubmitting -> Unit
                                    state.name.isBlank() -> blankNameError = true
                                    else -> callbacks.onSubmit()
                                }
                            },
                        )
                    }
                }
            }
        }

        editingTextField?.let { field ->
            TvTextInputDialog(
                title = when (field) {
                    ProfileTextField.Name -> stringResource(CommonR.string.profiles_form_name)
                    ProfileTextField.Pin -> stringResource(CommonR.string.profiles_form_pinTitle)
                },
                label = when (field) {
                    ProfileTextField.Name -> stringResource(CommonR.string.newProfile_namePlaceholder)
                    ProfileTextField.Pin -> stringResource(CommonR.string.newProfile_pinPlaceholder)
                },
                confirmLabel = stringResource(CommonR.string.common_done),
                initialValue = when (field) {
                    ProfileTextField.Name -> state.name
                    ProfileTextField.Pin -> state.pin
                },
                allowBlank = field == ProfileTextField.Pin,
                keyboardType = when (field) {
                    ProfileTextField.Name -> KeyboardType.Text
                    ProfileTextField.Pin -> KeyboardType.NumberPassword
                },
                onConfirm = { text ->
                    when (field) {
                        ProfileTextField.Name -> callbacks.onNameChanged(text.trim())
                        ProfileTextField.Pin -> {
                            // Entering a PIN implies the profile should be
                            // PIN-protected. A blank confirmation never turns it
                            // on: on edit it keeps a stored PIN, and without one
                            // it turns a typed PIN off again. Remove is the
                            // deliberate way to turn a stored PIN off.
                            val digits = text.filter(Char::isDigit).take(4)
                            callbacks.onPinChanged(digits)
                            if (digits.isNotBlank()) {
                                callbacks.onPinToggled(true)
                            }
                        }
                    }
                    editingTextField = null
                },
                onDismiss = { editingTextField = null },
            )
        }
    }
}

@Composable
internal fun TvProfileFormSection(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title.displayUppercase(),
                fontSize = 14.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.6.sp,
                color = Color.White.copy(alpha = 0.50f),
            )
            Spacer(modifier = Modifier.weight(1f))
            trailing?.invoke()
        }
        content()
    }
}

@Composable
private fun TvProfilePreviewColumn(
    avatar: ProfileAvatarRef,
    name: String,
    showsPlaceholderCaption: Boolean,
    hasPin: Boolean,
    isChild: Boolean,
) {
    Column(
        modifier = Modifier
            .width(ProfileEditorPreviewWidth)
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        TvProfileTilePreview(
            avatar = avatar,
            name = name,
            hasPin = hasPin,
            isChild = isChild,
        )
        if (showsPlaceholderCaption) {
            Text(
                text = stringResource(CommonR.string.newProfile_preview),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.45f),
            )
        }
    }
}

@Composable
private fun TvProfileTilePreview(
    avatar: ProfileAvatarRef,
    name: String,
    hasPin: Boolean,
    isChild: Boolean,
) {
    val avatarText = remember(avatar, name) { profileAvatarDisplayText(avatar, name) }
    val avatarImage = rememberProfileAvatarImage(avatar)
    val shape = RoundedCornerShape(18.dp)
    val tint = remember(name, avatar) { profilePreviewTint("$name-${avatar.avatar}") }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(140.dp)
                .background(tint, shape)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
            contentAlignment = Alignment.Center,
        ) {
            if (avatarImage != null) {
                ThumbhashImage(
                    url = avatarImage.url,
                    thumbhash = null,
                    contentDescription = name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    transparent = true,
                    cacheKey = avatarImage.cacheKey,
                    onError = avatarImage.onLoadFailed,
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                1f to Color.Black.copy(alpha = 0.22f),
                            ),
                        ),
                )
            } else {
                Text(
                    text = avatarText,
                    fontSize = if (isEmojiAvatar(avatar)) 70.sp else 60.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White.copy(alpha = 0.94f),
                )
            }

            if (isChild || hasPin) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isChild) TvProfileBadge(Icons.Filled.ChildCare, stringResource(CommonR.string.profiles_childProfile))
                    if (hasPin) TvProfileBadge(Icons.Filled.Lock, stringResource(CommonR.string.profiles_pinProtected))
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = name,
            style = MaterialTheme.typography.titleMedium,
            color = Color.White.copy(alpha = 0.72f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvProfileTextEntryField(
    value: String,
    placeholder: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(6.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Black.copy(alpha = 0.20f),
            contentColor = Color.White,
            focusedContainerColor = Color.Black.copy(alpha = 0.24f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.Black.copy(alpha = 0.30f),
            pressedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.20f)),
                shape = shape,
            ),
            focusedBorder = Border(
                border = BorderStroke(1.5.dp, Color.White.copy(alpha = 0.62f)),
                shape = shape,
            ),
        ),
        modifier = modifier.height(ProfileTextEntryHeight),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = value.ifBlank { placeholder },
                fontSize = 18.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Normal,
                color = Color.White.copy(alpha = if (value.isBlank()) 0.42f else 0.88f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvChoiceChip(
    label: String,
    isSelected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        onClick = onSelect,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (isSelected) Color.White else Color.White.copy(alpha = if (isFocused) 0.12f else 0.06f),
            contentColor = if (isSelected) Color.Black else Color.White.copy(alpha = if (isFocused) 1f else 0.75f),
            focusedContainerColor = if (isSelected) Color.White else Color.White.copy(alpha = 0.12f),
            focusedContentColor = if (isSelected) Color.Black else Color.White,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
        modifier = modifier,
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(
                    width = if (isSelected) 1.5.dp else 1.dp,
                    color = if (isSelected) Color.White else Color.White.copy(alpha = 0.18f),
                ),
                shape = shape,
            ),
            focusedBorder = Border(
                border = BorderStroke(1.5.dp, Color.White.copy(alpha = 0.75f)),
                shape = shape,
            ),
        ),
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvPresetAvatarCell(
    preset: FarmAvatar,
    picture: ProfileAvatarRef,
    isSelected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        onClick = onSelect,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.04f),
            contentColor = Color.White,
            focusedContainerColor = Color.White.copy(alpha = 0.04f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.White.copy(alpha = 0.08f),
            pressedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(
                    width = if (isSelected) 2.dp else 1.dp,
                    color = if (isSelected) Color.White else Color.White.copy(alpha = if (isFocused) 0.50f else 0.12f),
                ),
                shape = shape,
            ),
            focusedBorder = Border(
                border = BorderStroke(if (isSelected) 2.dp else 1.dp, Color.White.copy(alpha = 0.50f)),
                shape = shape,
            ),
        ),
        glow = ClickableSurfaceDefaults.glow(
            focusedGlow = Glow(
                elevationColor = Color.White.copy(alpha = 0.18f),
                elevation = 16.dp,
            ),
        ),
        modifier = modifier.height(ProfileAvatarCellHeight),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            val image = rememberProfileAvatarImage(picture)
            val context = LocalContext.current
            AsyncImage(
                model = remember(image, context) {
                    image?.let {
                        ImageRequest.Builder(context).data(it.url)
                            .memoryCacheKey(it.cacheKey).diskCacheKey(it.cacheKey).build()
                    }
                },
                contentDescription = preset.label.text(),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(ProfileAvatarImageSize)
                    .padding(2.dp)
                    .clip(CircleShape),
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvSwitchRow(
    title: String,
    isOn: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    val shape = RoundedCornerShape(12.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Surface(
        onClick = onToggle,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (isFocused) Color.White.copy(alpha = 0.08f) else Color.Transparent,
            contentColor = Color.White,
            focusedContainerColor = Color.White.copy(alpha = 0.08f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.White.copy(alpha = 0.10f),
            pressedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        border = ClickableSurfaceDefaults.border(
            border = Border(
                border = BorderStroke(1.dp, Color.Transparent),
                shape = shape,
            ),
            focusedBorder = Border(
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                shape = shape,
            ),
        ),
        // Surface handles the click; this only tells TalkBack the row is a switch and whether it's on.
        modifier = modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(isOn)
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 20.sp,
                    lineHeight = 25.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        fontSize = 16.sp,
                        lineHeight = 20.sp,
                        color = Color.White.copy(alpha = 0.55f),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .width(58.dp)
                    .height(34.dp)
                    .background(
                        color = if (isOn) Color.White else Color.White.copy(alpha = 0.20f),
                        shape = CircleShape,
                    )
                    .padding(4.dp),
                contentAlignment = if (isOn) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .background(if (isOn) Color.Black else Color.White, CircleShape),
                )
            }
        }
    }
}

@Composable
private fun TvProfileBadge(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .background(Color.Black.copy(alpha = 0.55f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
    }
}

private fun profilePreviewTint(key: String): Color {
    val palette = listOf(
        Color(0xFFB56F5F),
        Color(0xFF6B7C93),
        Color(0xFF8A785E),
        Color(0xFF607C6A),
        Color(0xFF92656E),
        Color(0xFF6F668B),
        Color(0xFF577B83),
        Color(0xFFA28453),
    )
    return palette[kotlin.math.abs(key.hashCode()) % palette.size]
}
