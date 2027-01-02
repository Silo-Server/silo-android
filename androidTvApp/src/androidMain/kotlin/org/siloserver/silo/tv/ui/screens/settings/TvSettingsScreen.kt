package org.siloserver.silo.tv.ui.screens.settings

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalLayoutDirection
import kotlinx.coroutines.launch
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.AppLanguageStore
import org.siloserver.silo.common.i18n.appLanguageOptions
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.network.clientVersionLabel
import org.siloserver.silo.common.player.ArabicSubtitleTypeface
import org.siloserver.silo.common.profiles.ProfileLaunchBehavior
import org.siloserver.silo.common.settings.SettingsPage
import org.siloserver.silo.common.settings.CardPresentationSupport
import org.siloserver.silo.common.settings.ConnectionSpeedSettingsModel
import org.siloserver.silo.common.settings.SeekIntervalSettingsModel
import org.siloserver.silo.common.settings.SeekIntervalSettingsUiState
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.common.settings.UnsavedSettings
import org.siloserver.silo.common.settings.UseProfileSettingsCopy
import org.siloserver.silo.common.settings.bufferingQualityModeLabel
import org.siloserver.silo.common.settings.choices
import org.siloserver.silo.common.settings.label
import org.siloserver.silo.common.settings.effectiveSubtitleBrightness
import org.siloserver.silo.common.settings.learnedLimitLabel
import org.siloserver.silo.common.settings.profileLaunchDescription
import org.siloserver.silo.common.settings.profileLaunchTitle
import org.siloserver.silo.common.settings.shownIn
import org.siloserver.silo.common.settings.text
import org.siloserver.silo.common.ui.components.ProfileAvatarRef
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.components.profileAvatarDisplayText
import org.siloserver.silo.common.ui.components.rememberProfileAvatarImage
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas
import org.siloserver.silo.common.ui.withSubtitleBrightness
import org.siloserver.silo.common.watchparty.WatchPartyExperiment
import org.siloserver.silo.domain.player.BufferingQualityMode
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.model.settings.CardPosterSize
import org.siloserver.silo.model.settings.CardPresentation
import org.siloserver.silo.model.settings.LanguageOptions
import org.siloserver.silo.model.settings.NextEpisodeMode
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.QualityChoices
import org.siloserver.silo.model.settings.QualityPresets
import org.siloserver.silo.model.settings.SeekDirection
import org.siloserver.silo.model.settings.SeekIntervalSupport
import org.siloserver.silo.model.settings.SeekIntervals
import org.siloserver.silo.model.settings.SeekMedia
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import org.siloserver.silo.model.settings.SurroundPassthroughMode
import org.siloserver.silo.model.settings.ThemeMusicMode
import org.siloserver.silo.model.settings.pointSize
import org.siloserver.silo.tv.BuildConfig
import org.siloserver.silo.tv.data.preferences.SubtitleMode
import org.siloserver.silo.tv.ui.components.TvDialog
import org.siloserver.silo.tv.ui.components.TvDialogAction
import org.siloserver.silo.tv.ui.components.TvDialogActionStyle
import org.siloserver.silo.tv.ui.components.TvSignOutDialog
import org.siloserver.silo.tv.ui.components.ignoreOpeningSelectPress
import org.siloserver.silo.tv.ui.components.tvDialogSurface
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvControlState
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvControlSemantics
import org.siloserver.silo.tv.ui.screens.player.TvSubtitleAppearanceOptions
import org.siloserver.silo.tv.ui.screens.player.tvLabelResources
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsSettingsPane
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.TvDiagnosticsViewModel
import org.siloserver.silo.tv.ui.screens.settings.diagnostics.dimWhenDisabled
import org.siloserver.silo.tv.ui.theme.Spacing
import org.siloserver.silo.tv.ui.theme.endTextAlign
import org.siloserver.silo.tv.ui.theme.inLayout
import org.siloserver.silo.watchtogether.RoomSession

/**
 * TV Settings — Theatre Glass & Inline Controls split rail/detail surface.
 *
 * Six unified rail categories (`General`, `Appearance`, `Playback`,
 * `Subtitles`, `Account & Server`, `Support & About`), single-layer glass
 * rows, `#30D158` green switches, D-pad-friendly inline segmented pills and
 * color swatches, a docked live Subtitle preview on the right, and a fixed
 * 1-line bottom contextual caption bar.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvSettingsScreen(
    onManageServers: () -> Unit = {},
    onSignOut: (removeServer: Boolean) -> Unit = {},
    onSwitchProfile: () -> Unit = {},
    onNavigateHome: () -> Unit = {},
    onOpenDiagnosticsReport: (reportId: String) -> Unit = {},
    onInitialContentFocus: () -> Unit = {},
    initialManageServersFocus: Boolean = false,
    onManageServersReturnFocusConsumed: () -> Unit = {},
    viewModel: TvSettingsViewModel = koinViewModel(),
    diagnosticsViewModel: TvDiagnosticsViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val diagnosticsState by diagnosticsViewModel.state.collectAsState()
    val context = LocalContext.current
    val categoryFocusRequesters = remember {
        TvSettingsCategory.entries.associateWith { FocusRequester() }
    }
    val detailFocusRequester = remember { FocusRequester() }
    val detailPane = remember { TvSettingsPaneFocus() }

    var selectedCategory by rememberSaveable {
        mutableStateOf(
            if (initialManageServersFocus) TvSettingsCategory.AccountServer else TvSettingsCategory.General,
        )
    }
    var detailHasFocus by remember { mutableStateOf(false) }
    var categoryColumnHasFocus by remember { mutableStateOf(false) }
    var detailFocusRequest by remember { mutableStateOf(0) }
    var showSignOutConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(viewModel) { viewModel.connectionSpeed?.follow() }
    LaunchedEffect(state.playbackOverridesReset) {
        val landed = state.playbackOverridesReset ?: return@LaunchedEffect
        Toast.makeText(context, UseProfileSettingsCopy.notice(landed), Toast.LENGTH_SHORT).show()
        viewModel.onPlaybackOverridesResetShown()
    }

    LaunchedEffect(Unit) {
        val focusRestored = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = {
                if (initialManageServersFocus) {
                    detailFocusRequester.requestFocus()
                } else {
                    categoryFocusRequesters.getValue(selectedCategory).requestFocus()
                }
            },
            isFocused = { categoryColumnHasFocus || (initialManageServersFocus && detailHasFocus) },
        ) == TvObservedFocusResult.Focused
        if (initialManageServersFocus && focusRestored) onManageServersReturnFocusConsumed()
        if (focusRestored) onInitialContentFocus()
    }

    LaunchedEffect(diagnosticsState.profileEligible) {
        val fallback = tvSettingsCategoryForEligibility(
            selectedCategory,
            diagnosticsState.profileEligible,
        )
        if (fallback == selectedCategory) return@LaunchedEffect
        selectedCategory = fallback
        categoryFocusRequesters.getValue(fallback)
            .claimFocusOrReport(target = "settings_category", action = "eligibility_fallback")
    }

    LaunchedEffect(detailFocusRequest) {
        if (detailFocusRequest > 0 && !detailPane.restore()) {
            // Nothing to return to. The first row may have scrolled away.
            detailPane.listState?.scrollToItem(0)
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = detailFocusRequester::requestFocus,
                isFocused = { detailHasFocus },
            )
        }
    }

    BackHandler {
        if (detailHasFocus) {
            detailPane.save()
            categoryFocusRequesters.getValue(selectedCategory)
                .claimFocusOrReport(target = "settings_category", action = "back_from_detail")
        } else {
            onNavigateHome()
        }
    }

    LaunchedEffect(state.navAction) {
        when (state.navAction) {
            TvSettingsViewModel.NavAction.SWITCH_PROFILE -> {
                viewModel.onNavActionConsumed()
                onSwitchProfile()
            }
            null -> Unit
        }
    }

    SettingsSplitLayout(
        state = state,
        diagnosticsState = diagnosticsState,
        diagnosticsViewModel = diagnosticsViewModel,
        selectedCategory = selectedCategory,
        categoryFocusRequesters = categoryFocusRequesters,
        detailFocusRequester = detailFocusRequester,
        detailPane = detailPane,
        onDetailFocusChanged = { detailHasFocus = it },
        onRailCategoryFocusChanged = { categoryColumnHasFocus = it },
        onCategorySelected = { selectedCategory = it },
        onEnterCategory = {
            selectedCategory = it
            detailFocusRequest += 1
        },
        onSwitchProfile = viewModel::onSwitchProfile,
        onManageServers = onManageServers,
        onOpenDiagnosticsReport = onOpenDiagnosticsReport,
        onRequestSignOut = { showSignOutConfirm = true },
        onResolutionSelected = viewModel::onResolutionSelected,
        onMaxBitrateSelected = viewModel::onMaxBitrateSelected,
        onAudioLanguageChanged = viewModel::onAudioLanguageChanged,
        onNextEpisodeModeChanged = viewModel::onNextEpisodeModeChanged,
        onIntroSkipModeChanged = viewModel::onIntroSkipModeChanged,
        onAutoSkipRecapChanged = viewModel::onAutoSkipRecapChanged,
        onBufferingQualityModeChanged = viewModel::onBufferingQualityModeChanged,
        onLiveBufferSelected = viewModel::onLiveBufferSelected,
        onResetLearnedLimit = viewModel::onResetLearnedLimit,
        onAutoSkipCreditsChanged = viewModel::onAutoSkipCreditsChanged,
        onHideUnwatchedEpisodeImagesChanged = viewModel::setHideUnwatchedEpisodeImages,
        onHideUnwatchedEpisodeOverviewsChanged = viewModel::setHideUnwatchedEpisodeOverviews,
        onShowAdvisoryAgeChanged = viewModel::setShowAdvisoryAge,
        onThemeMusicModeChanged = viewModel::onThemeMusicModeChanged,
        onHdrEnabledChanged = viewModel::onHdrEnabledChanged,
        onMatchContentFrameRateChanged = viewModel::onMatchContentFrameRateChanged,
        onDolbyVisionEnabledChanged = viewModel::onDolbyVisionEnabledChanged,
        onDvProfile7HDR10FallbackChanged = viewModel::onDvProfile7HDR10FallbackChanged,
        onForceHdrPassthroughChanged = viewModel::onForceHdrPassthroughChanged,
        onTrueBlackBarsChanged = viewModel::onTrueBlackBarsChanged,
        onAppPackedAudioPassthroughChanged = viewModel::onAppPackedAudioPassthroughChanged,
        onSurroundPassthroughChanged = viewModel::onSurroundPassthroughChanged,
        onPassOutThresholdChanged = viewModel::onPassOutThresholdChanged,
        onResetPlaybackOverrides = viewModel::resetPlaybackOverrides,
        onUseProfileSetting = viewModel::onUseProfileSetting,
        onRetryUnsaved = viewModel::retryUnsavedSettings,
        onDiscardUnsaved = viewModel::discardUnsavedSettings,
        onDismissRefused = viewModel::dismissRefusedSettings,
        seekIntervals = viewModel.seekIntervals,
        connectionSpeed = viewModel.connectionSpeed,
        directDeviceLimitReached = viewModel.directDeviceLimitReached.collectAsState().value,
        onSubtitleModeChanged = viewModel::onSubtitleModeChanged,
        onAlwaysOnWithLanguage = viewModel::onAlwaysOnWithLanguage,
        onSubtitleLanguageChanged = viewModel::onSubtitleLanguageChanged,
        onSubtitleFallbackLanguageChanged = viewModel::onSubtitleFallbackLanguageChanged,
        onMetadataLanguageChanged = viewModel::onMetadataLanguageChanged,
        // Metadata language is gated on localization availability, NOT AI-only.
        metadataLanguageEnabled = state.settingsAvailability != ProfileSettingsController.Availability.UNAVAILABLE,
        onShowForcedSubtitlesChanged = viewModel::onShowForcedSubtitlesChanged,
        onCardPresentationChanged = viewModel::onCardPresentationSelected,
        onSubtitleFontSizeChanged = viewModel::setSubtitleFontSize,
        onSubtitleFontFamilyChanged = viewModel::setSubtitleFontFamily,
        onSubtitleFontColorChanged = viewModel::setSubtitleFontColor,
        onSubtitleTextOpacityChanged = viewModel::setSubtitleTextOpacity,
        onSubtitleTextOutlineChanged = viewModel::setSubtitleTextOutline,
        onSubtitleTextOutlineColorChanged = viewModel::setSubtitleTextOutlineColor,
        onSubtitleBackgroundStyleChanged = viewModel::setSubtitleBackgroundStyle,
        onSubtitleBackgroundOpacityChanged = viewModel::setSubtitleBackgroundOpacity,
        onSubtitleBackgroundColorChanged = viewModel::setSubtitleBackgroundColor,
        onSubtitlePositionChanged = viewModel::setSubtitlePosition,
        onResetSubtitleStyle = viewModel::resetSubtitleStyle,
        onSubtitleDeviceOverrideEnabledChanged = viewModel::setSubtitleDeviceOverrideEnabled,
        onSubtitleMatchesDeviceChanged = viewModel::onSubtitleMatchesDeviceChanged,
        onBrightnessChanged = viewModel::setSubtitleBrightness,
        onShowAudiobooksTabChanged = viewModel::onShowAudiobooksTabChanged,
        onProfileLaunchBehaviorChanged = viewModel::onProfileLaunchBehaviorChanged,
    )

    if (showSignOutConfirm) {
        TvSignOutDialog(
            onSignOut = { removeServer ->
                showSignOutConfirm = false
                onSignOut(removeServer)
            },
            onDismiss = { showSignOutConfirm = false },
        )
    }
}

/**
 * The six unified TV Settings rail categories across Phone, Tablet, and TV.
 */
internal enum class TvSettingsCategory(
    @StringRes val title: Int,
    @StringRes val railDescription: Int,
    @StringRes val blurb: Int,
    val icon: ImageVector,
) {
    General(
        title = CommonR.string.settings_category_general,
        railDescription = CommonR.string.settings_category_generalSubtitle,
        blurb = CommonR.string.settings_category_generalSubtitle,
        icon = Icons.Outlined.Settings,
    ),
    Appearance(
        title = CommonR.string.settings_category_appearance,
        railDescription = CommonR.string.settings_category_appearanceSubtitle,
        blurb = CommonR.string.settings_category_appearanceSubtitle,
        icon = Icons.Outlined.Palette,
    ),
    Playback(
        title = CommonR.string.settings_category_playback,
        railDescription = CommonR.string.settings_category_playbackSubtitle,
        blurb = CommonR.string.settings_category_playbackSubtitle,
        icon = Icons.Outlined.SmartDisplay,
    ),
    Subtitles(
        title = CommonR.string.settings_category_subtitles,
        railDescription = CommonR.string.settings_category_subtitlesSubtitle,
        blurb = CommonR.string.settings_category_subtitlesSubtitle,
        icon = Icons.Outlined.ClosedCaption,
    ),
    AccountServer(
        title = CommonR.string.settings_category_accountServer,
        railDescription = CommonR.string.settings_category_accountServerSubtitle,
        blurb = CommonR.string.settings_category_accountServerSubtitle,
        icon = Icons.Outlined.Dns,
    ),
    SupportAbout(
        title = CommonR.string.settings_category_supportAbout,
        railDescription = CommonR.string.settings_category_supportAboutSubtitle,
        blurb = CommonR.string.settings_category_supportAboutSubtitle,
        icon = Icons.Outlined.Info,
    ),
}

/**
 * All six categories remain visible on the rail for every profile because
 * `Support & About` always hosts `About` (Version, Acknowledgements, Legal)
 * even when Diagnostics reporting is hidden for an ineligible profile.
 */
internal fun tvSettingsVisibleCategories(
    @Suppress("UNUSED_PARAMETER") diagnosticsEligible: Boolean,
): List<TvSettingsCategory> = TvSettingsCategory.entries

internal fun tvSettingsCategoryForEligibility(
    current: TvSettingsCategory,
    diagnosticsEligible: Boolean,
): TvSettingsCategory =
    if (current in tvSettingsVisibleCategories(diagnosticsEligible)) {
        current
    } else {
        TvSettingsCategory.General
    }

private val LocalSettingsDetailFocusReporter = staticCompositionLocalOf<(Boolean) -> Unit> { {} }
internal val LocalTvSettingsCaptionReporter = staticCompositionLocalOf<(String?) -> Unit> { {} }

// ---------------------------------------------------------------------------
// Split settings layout (Theatre Glass)
// ---------------------------------------------------------------------------

@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun SettingsSplitLayout(
    state: TvSettingsViewModel.UiState,
    diagnosticsState: org.siloserver.silo.common.diagnostics.DiagnosticsUiState,
    diagnosticsViewModel: TvDiagnosticsViewModel,
    selectedCategory: TvSettingsCategory,
    categoryFocusRequesters: Map<TvSettingsCategory, FocusRequester>,
    detailFocusRequester: FocusRequester,
    detailPane: TvSettingsPaneFocus,
    onDetailFocusChanged: (Boolean) -> Unit,
    onRailCategoryFocusChanged: (Boolean) -> Unit,
    onCategorySelected: (TvSettingsCategory) -> Unit,
    onEnterCategory: (TvSettingsCategory) -> Unit,
    onShowAudiobooksTabChanged: (Boolean) -> Unit,
    onProfileLaunchBehaviorChanged: (ProfileLaunchBehavior) -> Unit,
    onSwitchProfile: () -> Unit,
    onManageServers: () -> Unit,
    onOpenDiagnosticsReport: (reportId: String) -> Unit,
    onRequestSignOut: () -> Unit,
    onResolutionSelected: (String) -> Unit,
    onMaxBitrateSelected: (Int?) -> Unit,
    onAudioLanguageChanged: (String) -> Unit,
    onNextEpisodeModeChanged: (NextEpisodeMode) -> Unit,
    onIntroSkipModeChanged: (IntroSkipMode) -> Unit,
    onAutoSkipRecapChanged: (Boolean) -> Unit,
    onBufferingQualityModeChanged: (BufferingQualityMode) -> Unit,
    onLiveBufferSelected: (Int?) -> Unit,
    onResetLearnedLimit: () -> Unit,
    onAutoSkipCreditsChanged: (Boolean) -> Unit,
    onHideUnwatchedEpisodeImagesChanged: (Boolean) -> Unit,
    onHideUnwatchedEpisodeOverviewsChanged: (Boolean) -> Unit,
    onShowAdvisoryAgeChanged: (Boolean) -> Unit,
    onThemeMusicModeChanged: (ThemeMusicMode) -> Unit,
    onHdrEnabledChanged: (Boolean) -> Unit,
    onMatchContentFrameRateChanged: (Boolean) -> Unit,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    onDvProfile7HDR10FallbackChanged: (Boolean) -> Unit,
    onForceHdrPassthroughChanged: (Boolean) -> Unit,
    onTrueBlackBarsChanged: (Boolean) -> Unit,
    onAppPackedAudioPassthroughChanged: (Boolean) -> Unit,
    onSurroundPassthroughChanged: (SurroundPassthroughMode) -> Unit,
    onPassOutThresholdChanged: (Int) -> Unit,
    onResetPlaybackOverrides: () -> Unit,
    onUseProfileSetting: (String) -> Unit,
    onRetryUnsaved: (SettingsPage) -> Unit,
    onDiscardUnsaved: (SettingsPage) -> Unit,
    onDismissRefused: (SettingsPage) -> Unit,
    seekIntervals: SeekIntervalSettingsModel? = null,
    connectionSpeed: ConnectionSpeedSettingsModel? = null,
    directDeviceLimitReached: Boolean = false,
    onSubtitleModeChanged: (SubtitleMode) -> Unit,
    onAlwaysOnWithLanguage: (String) -> Unit,
    onSubtitleLanguageChanged: (String) -> Unit,
    onSubtitleFallbackLanguageChanged: (String) -> Unit,
    onMetadataLanguageChanged: (String) -> Unit,
    metadataLanguageEnabled: Boolean,
    onShowForcedSubtitlesChanged: (Boolean) -> Unit,
    onCardPresentationChanged: (CardPresentation) -> Unit,
    onSubtitleFontSizeChanged: (SubtitleFontSizePreset) -> Unit,
    onSubtitleFontFamilyChanged: (String) -> Unit,
    onSubtitleFontColorChanged: (String) -> Unit,
    onSubtitleTextOpacityChanged: (Int) -> Unit,
    onSubtitleTextOutlineChanged: (Boolean) -> Unit,
    onSubtitleTextOutlineColorChanged: (String) -> Unit,
    onSubtitleBackgroundStyleChanged: (SubtitleBackgroundStylePreset) -> Unit,
    onSubtitleBackgroundOpacityChanged: (Int) -> Unit,
    onSubtitleBackgroundColorChanged: (String) -> Unit,
    onSubtitlePositionChanged: (SubtitlePositionPreset) -> Unit,
    onResetSubtitleStyle: () -> Unit,
    onSubtitleDeviceOverrideEnabledChanged: (Boolean) -> Unit,
    onSubtitleMatchesDeviceChanged: (Boolean) -> Unit,
    onBrightnessChanged: (SubtitleDynamicRange, Int) -> Unit = { _, _ -> },
) {
    val layoutDirection = LocalLayoutDirection.current
    Row(
        modifier = Modifier
            .fillMaxSize()
            .theatreGlassCanvas()
            .padding(
                start = 40.dp,
                top = Spacing.safeArea,
                end = 40.dp,
                bottom = 20.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(26.dp),
        verticalAlignment = Alignment.Top,
    ) {
        SettingsRail(
            state = state,
            visibleCategories = tvSettingsVisibleCategories(diagnosticsState.profileEligible),
            selectedCategory = selectedCategory,
            categoryFocusRequesters = categoryFocusRequesters,
            onCategorySelected = onCategorySelected,
            onEnterCategory = onEnterCategory,
            onRailCategoryFocused = {
                onDetailFocusChanged(false)
                onRailCategoryFocusChanged(true)
            },
            onSwitchProfile = onSwitchProfile,
            onRequestSignOut = onRequestSignOut,
            modifier = Modifier.width(244.dp),
        )
        SettingsDetailPane(
            state = state,
            diagnosticsState = diagnosticsState,
            diagnosticsViewModel = diagnosticsViewModel,
            selectedCategory = selectedCategory,
            detailFocusRequester = detailFocusRequester,
            detailPane = detailPane,
            onDetailFocusChanged = onDetailFocusChanged,
            onShowAudiobooksTabChanged = onShowAudiobooksTabChanged,
            onProfileLaunchBehaviorChanged = onProfileLaunchBehaviorChanged,
            onManageServers = onManageServers,
            onOpenDiagnosticsReport = onOpenDiagnosticsReport,
            onResolutionSelected = onResolutionSelected,
            onMaxBitrateSelected = onMaxBitrateSelected,
            onAudioLanguageChanged = onAudioLanguageChanged,
            onNextEpisodeModeChanged = onNextEpisodeModeChanged,
            onIntroSkipModeChanged = onIntroSkipModeChanged,
            onAutoSkipRecapChanged = onAutoSkipRecapChanged,
            onBufferingQualityModeChanged = onBufferingQualityModeChanged,
            onLiveBufferSelected = onLiveBufferSelected,
            onResetLearnedLimit = onResetLearnedLimit,
            onAutoSkipCreditsChanged = onAutoSkipCreditsChanged,
            onHideUnwatchedEpisodeImagesChanged = onHideUnwatchedEpisodeImagesChanged,
            onHideUnwatchedEpisodeOverviewsChanged = onHideUnwatchedEpisodeOverviewsChanged,
            onShowAdvisoryAgeChanged = onShowAdvisoryAgeChanged,
            onThemeMusicModeChanged = onThemeMusicModeChanged,
            onHdrEnabledChanged = onHdrEnabledChanged,
            onMatchContentFrameRateChanged = onMatchContentFrameRateChanged,
            onDolbyVisionEnabledChanged = onDolbyVisionEnabledChanged,
            onDvProfile7HDR10FallbackChanged = onDvProfile7HDR10FallbackChanged,
            onForceHdrPassthroughChanged = onForceHdrPassthroughChanged,
            onTrueBlackBarsChanged = onTrueBlackBarsChanged,
            onAppPackedAudioPassthroughChanged = onAppPackedAudioPassthroughChanged,
            onSurroundPassthroughChanged = onSurroundPassthroughChanged,
            onPassOutThresholdChanged = onPassOutThresholdChanged,
            onResetPlaybackOverrides = onResetPlaybackOverrides,
            onUseProfileSetting = onUseProfileSetting,
            onRetryUnsaved = onRetryUnsaved,
            onDiscardUnsaved = onDiscardUnsaved,
            onDismissRefused = onDismissRefused,
            seekIntervals = seekIntervals,
            connectionSpeed = connectionSpeed,
            directDeviceLimitReached = directDeviceLimitReached,
            onSubtitleModeChanged = onSubtitleModeChanged,
            onAlwaysOnWithLanguage = onAlwaysOnWithLanguage,
            onSubtitleLanguageChanged = onSubtitleLanguageChanged,
            onSubtitleFallbackLanguageChanged = onSubtitleFallbackLanguageChanged,
            onMetadataLanguageChanged = onMetadataLanguageChanged,
            metadataLanguageEnabled = metadataLanguageEnabled,
            onShowForcedSubtitlesChanged = onShowForcedSubtitlesChanged,
            onCardPresentationChanged = onCardPresentationChanged,
            onSubtitleFontSizeChanged = onSubtitleFontSizeChanged,
            onSubtitleFontFamilyChanged = onSubtitleFontFamilyChanged,
            onSubtitleFontColorChanged = onSubtitleFontColorChanged,
            onSubtitleTextOpacityChanged = onSubtitleTextOpacityChanged,
            onSubtitleTextOutlineChanged = onSubtitleTextOutlineChanged,
            onSubtitleTextOutlineColorChanged = onSubtitleTextOutlineColorChanged,
            onSubtitleBackgroundStyleChanged = onSubtitleBackgroundStyleChanged,
            onSubtitleBackgroundOpacityChanged = onSubtitleBackgroundOpacityChanged,
            onSubtitleBackgroundColorChanged = onSubtitleBackgroundColorChanged,
            onSubtitlePositionChanged = onSubtitlePositionChanged,
            onResetSubtitleStyle = onResetSubtitleStyle,
            onSubtitleDeviceOverrideEnabledChanged = onSubtitleDeviceOverrideEnabledChanged,
            onSubtitleMatchesDeviceChanged = onSubtitleMatchesDeviceChanged,
            onBrightnessChanged = onBrightnessChanged,
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { onDetailFocusChanged(it.hasFocus) }
                .focusGroup()
                .focusProperties {
                    exit = { direction ->
                        when (direction.inLayout(layoutDirection)) {
                            // The Not Saved rows are above the settings.
                            FocusDirection.Up ->
                                if (state.showsUnsaved(selectedCategory)) FocusRequester.Default else FocusRequester.Cancel
                            FocusDirection.Left -> {
                                detailPane.save()
                                categoryFocusRequesters.getValue(selectedCategory)
                            }
                            else -> FocusRequester.Default
                        }
                    }
                },
        )
    }
}

@Composable
private fun SettingsRail(
    state: TvSettingsViewModel.UiState,
    visibleCategories: List<TvSettingsCategory>,
    selectedCategory: TvSettingsCategory,
    categoryFocusRequesters: Map<TvSettingsCategory, FocusRequester>,
    onCategorySelected: (TvSettingsCategory) -> Unit,
    onEnterCategory: (TvSettingsCategory) -> Unit,
    onRailCategoryFocused: () -> Unit,
    onSwitchProfile: () -> Unit,
    onRequestSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var railActionHasFocus by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = stringResource(CommonR.string.settings_title),
            style = MaterialTheme.typography.displayMedium.copy(fontSize = 23.sp, lineHeight = 28.sp),
            fontWeight = FontWeight.Bold,
            color = TheatreGlassColors.PrimaryText,
            modifier = Modifier.padding(start = 12.dp, bottom = 6.dp),
        )
        SettingsAccountRow(
            name = state.profileName ?: state.user?.username ?: "Silo",
            subtitle = accountSubtitle(state),
            avatar = state.profileAvatar,
            onClick = onSwitchProfile,
        )
        Spacer(modifier = Modifier.height(6.dp))
        visibleCategories.forEach { category ->
            SettingsRailCategoryRow(
                category = category,
                selected = category == selectedCategory && !railActionHasFocus,
                onClick = { onEnterCategory(category) },
                onFocused = {
                    railActionHasFocus = false
                    onRailCategoryFocused()
                    onCategorySelected(category)
                },
                focusRequester = categoryFocusRequesters.getValue(category),
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        SettingsRailActionRow(
            label = stringResource(CommonR.string.settings_signOut),
            icon = Icons.AutoMirrored.Filled.Logout,
            onClick = onRequestSignOut,
            destructive = true,
            onFocused = { railActionHasFocus = true },
        )
        Text(
            text = "Silo ${clientVersionLabel(BuildConfig.VERSION_NAME, BuildConfig.BUILD_NUMBER)}", // i18n-ignore
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
            color = TheatreGlassColors.TertiaryText,
            modifier = Modifier.padding(start = 12.dp, top = 4.dp),
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SettingsRailCategoryRow(
    category: TvSettingsCategory,
    selected: Boolean,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
    focusRequester: FocusRequester? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val foreground = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TheatreGlassColors.RailSelected else Color.Transparent,
            contentColor = TheatreGlassColors.PrimaryText,
            focusedContainerColor = TheatreGlassColors.TvRowFocused,
            focusedContentColor = TheatreGlassColors.TvRowFocusedContent,
            pressedContainerColor = TheatreGlassColors.TvRowFocused,
            pressedContentColor = TheatreGlassColors.TvRowFocusedContent,
        ),
        border = ClickableSurfaceDefaults.border(
            border = if (selected) {
                Border(BorderStroke(1.dp, TheatreGlassColors.TopSpecular), shape = RowShape)
            } else {
                Border.None
            },
            focusedBorder = Border.None,
            pressedBorder = Border.None,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = (focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .height(RailRowHeight)
            .entersSettingsPane(onClick)
            .onFocusChanged { if (it.isFocused) onFocused() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = category.icon,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(17.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(category.title),
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp, lineHeight = 18.sp),
                    fontWeight = if (selected || isFocused) FontWeight.SemiBold else FontWeight.Medium,
                    color = foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(category.railDescription),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 17.sp),
                    color = foreground.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SettingsRailActionRow(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    destructive: Boolean = false,
    onFocused: () -> Unit = {},
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val foreground = when {
        isFocused && destructive -> DestructiveRedOnPlatter
        isFocused -> TheatreGlassColors.TvRowFocusedContent
        destructive -> TheatreGlassColors.Danger
        else -> TheatreGlassColors.PrimaryText
    }
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = TheatreGlassColors.PrimaryText,
            focusedContainerColor = TheatreGlassColors.TvRowFocused,
            focusedContentColor = TheatreGlassColors.TvRowFocusedContent,
            pressedContainerColor = TheatreGlassColors.TvRowFocused,
            pressedContentColor = TheatreGlassColors.TvRowFocusedContent,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .onFocusChanged { if (it.isFocused) onFocused() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(17.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = foreground,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SettingsDetailPane(
    state: TvSettingsViewModel.UiState,
    diagnosticsState: org.siloserver.silo.common.diagnostics.DiagnosticsUiState,
    diagnosticsViewModel: TvDiagnosticsViewModel,
    selectedCategory: TvSettingsCategory,
    detailFocusRequester: FocusRequester,
    detailPane: TvSettingsPaneFocus,
    onDetailFocusChanged: (Boolean) -> Unit,
    onShowAudiobooksTabChanged: (Boolean) -> Unit,
    onProfileLaunchBehaviorChanged: (ProfileLaunchBehavior) -> Unit,
    onManageServers: () -> Unit,
    onOpenDiagnosticsReport: (reportId: String) -> Unit,
    onResolutionSelected: (String) -> Unit,
    onMaxBitrateSelected: (Int?) -> Unit,
    onAudioLanguageChanged: (String) -> Unit,
    onNextEpisodeModeChanged: (NextEpisodeMode) -> Unit,
    onIntroSkipModeChanged: (IntroSkipMode) -> Unit,
    onAutoSkipRecapChanged: (Boolean) -> Unit,
    onBufferingQualityModeChanged: (BufferingQualityMode) -> Unit,
    onLiveBufferSelected: (Int?) -> Unit,
    onResetLearnedLimit: () -> Unit,
    onAutoSkipCreditsChanged: (Boolean) -> Unit,
    onHideUnwatchedEpisodeImagesChanged: (Boolean) -> Unit,
    onHideUnwatchedEpisodeOverviewsChanged: (Boolean) -> Unit,
    onShowAdvisoryAgeChanged: (Boolean) -> Unit,
    onThemeMusicModeChanged: (ThemeMusicMode) -> Unit,
    onHdrEnabledChanged: (Boolean) -> Unit,
    onMatchContentFrameRateChanged: (Boolean) -> Unit,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    onDvProfile7HDR10FallbackChanged: (Boolean) -> Unit,
    onForceHdrPassthroughChanged: (Boolean) -> Unit,
    onTrueBlackBarsChanged: (Boolean) -> Unit,
    onAppPackedAudioPassthroughChanged: (Boolean) -> Unit,
    onSurroundPassthroughChanged: (SurroundPassthroughMode) -> Unit,
    onPassOutThresholdChanged: (Int) -> Unit,
    onResetPlaybackOverrides: () -> Unit,
    onUseProfileSetting: (String) -> Unit,
    onRetryUnsaved: (SettingsPage) -> Unit,
    onDiscardUnsaved: (SettingsPage) -> Unit,
    onDismissRefused: (SettingsPage) -> Unit,
    seekIntervals: SeekIntervalSettingsModel? = null,
    connectionSpeed: ConnectionSpeedSettingsModel? = null,
    directDeviceLimitReached: Boolean = false,
    onSubtitleModeChanged: (SubtitleMode) -> Unit,
    onAlwaysOnWithLanguage: (String) -> Unit,
    onSubtitleLanguageChanged: (String) -> Unit,
    onSubtitleFallbackLanguageChanged: (String) -> Unit,
    onMetadataLanguageChanged: (String) -> Unit,
    metadataLanguageEnabled: Boolean,
    onShowForcedSubtitlesChanged: (Boolean) -> Unit,
    onCardPresentationChanged: (CardPresentation) -> Unit,
    onSubtitleFontSizeChanged: (SubtitleFontSizePreset) -> Unit,
    onSubtitleFontFamilyChanged: (String) -> Unit,
    onSubtitleFontColorChanged: (String) -> Unit,
    onSubtitleTextOpacityChanged: (Int) -> Unit,
    onSubtitleTextOutlineChanged: (Boolean) -> Unit,
    onSubtitleTextOutlineColorChanged: (String) -> Unit,
    onSubtitleBackgroundStyleChanged: (SubtitleBackgroundStylePreset) -> Unit,
    onSubtitleBackgroundOpacityChanged: (Int) -> Unit,
    onSubtitleBackgroundColorChanged: (String) -> Unit,
    onSubtitlePositionChanged: (SubtitlePositionPreset) -> Unit,
    onResetSubtitleStyle: () -> Unit,
    onSubtitleDeviceOverrideEnabledChanged: (Boolean) -> Unit,
    onSubtitleMatchesDeviceChanged: (Boolean) -> Unit,
    onBrightnessChanged: (SubtitleDynamicRange, Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    var focusedCaption by remember(selectedCategory) { mutableStateOf<String?>(null) }

    CompositionLocalProvider(
        LocalTvSettingsPaneFocus provides detailPane,
        LocalSettingsDetailFocusReporter provides onDetailFocusChanged,
        LocalTvSettingsCaptionReporter provides { caption -> focusedCaption = caption },
    ) {
        Column(modifier = modifier.fillMaxSize()) {
            SettingsPaneHeader(selectedCategory)
            selectedCategory.unsavedPage?.let { page ->
                TvUnsavedSettingsRows(
                    page = page,
                    unsaved = state.unsaved,
                    discardNeedsServer = state.discardNeedsServer,
                    firstSetting = detailFocusRequester,
                    onRetry = onRetryUnsaved,
                    onDiscard = onDiscardUnsaved,
                    onDismissRefused = onDismissRefused,
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (selectedCategory) {
                    TvSettingsCategory.General -> TvGeneralSettingsPane(
                        state = state,
                        firstFocusRequester = detailFocusRequester,
                        onShowAudiobooksTabChanged = onShowAudiobooksTabChanged,
                        onProfileLaunchBehaviorChanged = onProfileLaunchBehaviorChanged,
                        onMetadataLanguageChanged = onMetadataLanguageChanged,
                        metadataLanguageEnabled = metadataLanguageEnabled,
                    )
                    TvSettingsCategory.Appearance -> TvAppearanceSettingsPane(
                        state = state,
                        firstFocusRequester = detailFocusRequester,
                        onUseProfileSetting = onUseProfileSetting,
                        onCardPresentationChanged = onCardPresentationChanged,
                        onThemeMusicModeChanged = onThemeMusicModeChanged,
                        onShowAdvisoryAgeChanged = onShowAdvisoryAgeChanged,
                        onHideUnwatchedEpisodeImagesChanged = onHideUnwatchedEpisodeImagesChanged,
                        onHideUnwatchedEpisodeOverviewsChanged = onHideUnwatchedEpisodeOverviewsChanged,
                    )
                    TvSettingsCategory.Playback -> TvPlaybackSettingsPane(
                        state = state,
                        firstFocusRequester = detailFocusRequester,
                        onResolutionSelected = onResolutionSelected,
                        onMaxBitrateSelected = onMaxBitrateSelected,
                        onAudioLanguageChanged = onAudioLanguageChanged,
                        onNextEpisodeModeChanged = onNextEpisodeModeChanged,
                        onIntroSkipModeChanged = onIntroSkipModeChanged,
                        onAutoSkipRecapChanged = onAutoSkipRecapChanged,
                        onBufferingQualityModeChanged = onBufferingQualityModeChanged,
                        onLiveBufferSelected = onLiveBufferSelected,
                        onResetLearnedLimit = onResetLearnedLimit,
                        onAutoSkipCreditsChanged = onAutoSkipCreditsChanged,
                        onHdrEnabledChanged = onHdrEnabledChanged,
                        onMatchContentFrameRateChanged = onMatchContentFrameRateChanged,
                        onDolbyVisionEnabledChanged = onDolbyVisionEnabledChanged,
                        onDvProfile7HDR10FallbackChanged = onDvProfile7HDR10FallbackChanged,
                        onForceHdrPassthroughChanged = onForceHdrPassthroughChanged,
                        onTrueBlackBarsChanged = onTrueBlackBarsChanged,
                        onAppPackedAudioPassthroughChanged = onAppPackedAudioPassthroughChanged,
                        onSurroundPassthroughChanged = onSurroundPassthroughChanged,
                        onPassOutThresholdChanged = onPassOutThresholdChanged,
                        onResetPlaybackOverrides = onResetPlaybackOverrides,
                        onUseProfileSetting = onUseProfileSetting,
                        seekIntervals = seekIntervals,
                        connectionSpeed = connectionSpeed,
                        directDeviceLimitReached = directDeviceLimitReached,
                    )
                    TvSettingsCategory.Subtitles -> TvSubtitleSettingsPane(
                        state = state,
                        firstFocusRequester = detailFocusRequester,
                        onSubtitleModeChanged = onSubtitleModeChanged,
                        onAlwaysOnWithLanguage = onAlwaysOnWithLanguage,
                        onSubtitleLanguageChanged = onSubtitleLanguageChanged,
                        onSubtitleFallbackLanguageChanged = onSubtitleFallbackLanguageChanged,
                        onShowForcedSubtitlesChanged = onShowForcedSubtitlesChanged,
                        onSubtitleFontSizeChanged = onSubtitleFontSizeChanged,
                        onSubtitleFontFamilyChanged = onSubtitleFontFamilyChanged,
                        onSubtitleFontColorChanged = onSubtitleFontColorChanged,
                        onSubtitleTextOpacityChanged = onSubtitleTextOpacityChanged,
                        onSubtitleTextOutlineChanged = onSubtitleTextOutlineChanged,
                        onSubtitleTextOutlineColorChanged = onSubtitleTextOutlineColorChanged,
                        onSubtitleBackgroundStyleChanged = onSubtitleBackgroundStyleChanged,
                        onSubtitleBackgroundOpacityChanged = onSubtitleBackgroundOpacityChanged,
                        onSubtitleBackgroundColorChanged = onSubtitleBackgroundColorChanged,
                        onSubtitlePositionChanged = onSubtitlePositionChanged,
                        onResetSubtitleStyle = onResetSubtitleStyle,
                        onSubtitleDeviceOverrideEnabledChanged = onSubtitleDeviceOverrideEnabledChanged,
                        onSubtitleMatchesDeviceChanged = onSubtitleMatchesDeviceChanged,
                        onBrightnessChanged = onBrightnessChanged,
                    )
                    TvSettingsCategory.AccountServer -> TvAccountServerSettingsPane(
                        state = state,
                        firstFocusRequester = detailFocusRequester,
                        onManageServers = onManageServers,
                    )
                    TvSettingsCategory.SupportAbout -> TvDiagnosticsSettingsPane(
                        state = diagnosticsState,
                        serverName = state.serverName,
                        firstFocusRequester = detailFocusRequester,
                        onSetDestination = diagnosticsViewModel::setDestination,
                        onSetConsent = diagnosticsViewModel::setConsent,
                        onSetDebugLogging = diagnosticsViewModel::setDebugLogging,
                        onCaptureNow = { diagnosticsViewModel.captureNow(onOpenDiagnosticsReport) },
                        onStartTimedCapture = diagnosticsViewModel::startTimedCapture,
                        onStopTimedCapture = {
                            diagnosticsViewModel.stopTimedCapture(onOpenDiagnosticsReport)
                        },
                        onCancelTimedCapture = diagnosticsViewModel::cancelTimedCapture,
                        onReportSelected = onOpenDiagnosticsReport,
                    )
                }
            }

            // Reserve two lines so common hints fit without moving focus between rows.
            TvSettingsBottomCaptionBar(
                text = focusedCaption?.takeIf { it.isNotBlank() } ?: stringResource(selectedCategory.blurb),
            )
        }
    }
}

@Composable
private fun TvSettingsBottomCaptionBar(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .drawBehind {
                drawLine(
                    color = TheatreGlassColors.Divider,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(top = 8.dp, start = 4.dp, end = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 16.sp, lineHeight = 20.sp),
            color = TheatreGlassColors.SecondaryText,
            minLines = 2,
        )
    }
}

@Composable
private fun SettingsPaneHeader(category: TvSettingsCategory) {
    SettingsPaneHeader(
        icon = category.icon,
        title = stringResource(category.title),
        blurb = stringResource(category.blurb),
    )
}

/** The pane header for a settings page outside the rail (Settings › Accounts). */
@Composable
internal fun SettingsPaneHeader(icon: ImageVector, title: String, blurb: String) {
    Row(
        modifier = Modifier.padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(TheatreGlassColors.Glass)
                .border(1.dp, TheatreGlassColors.TopSpecular, RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = TheatreGlassColors.PrimaryText,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.displaySmall.copy(fontSize = 20.sp, lineHeight = 24.sp),
                fontWeight = FontWeight.Bold,
                color = TheatreGlassColors.PrimaryText,
            )
            Text(
                text = blurb,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = TheatreGlassColors.SecondaryText,
            )
        }
    }
}

// =============================================================================
// 1. General
// =============================================================================

@Composable
private fun TvGeneralSettingsPane(
    state: TvSettingsViewModel.UiState,
    firstFocusRequester: FocusRequester,
    onShowAudiobooksTabChanged: (Boolean) -> Unit,
    onProfileLaunchBehaviorChanged: (ProfileLaunchBehavior) -> Unit,
    onMetadataLanguageChanged: (String) -> Unit,
    metadataLanguageEnabled: Boolean,
) {
    var showProfileLaunchPicker by remember { mutableStateOf(false) }
    var showAppLanguagePicker by remember { mutableStateOf(false) }
    var showMetadataLanguagePicker by remember { mutableStateOf(false) }
    var confirmDisableWatchParty by remember { mutableStateOf(false) }

    val appLanguageStore: AppLanguageStore = koinInject()
    val appLanguageState by appLanguageStore.state.collectAsState()
    LaunchedEffect(appLanguageStore) { appLanguageStore.refresh() }

    val watchPartyExperiment: WatchPartyExperiment = koinInject()
    val watchPartyEnabled by watchPartyExperiment.enabled.collectAsState()
    val roomSession: RoomSession = koinInject()
    val settingsScope = rememberCoroutineScope()

    val activity = LocalActivity.current
    val appLanguageOptionsList = appLanguageOptions(
        stringResource(CommonR.string.settings_appLanguage_matchDevice),
        appLanguageState,
        appLanguageStore.offeredPseudoLocales(appLanguageState),
    )
    val appliedPseudo = remember(appLanguageState, LocalConfiguration.current) {
        appLanguageStore.appliedPseudoLocale()
    }
    val selectedAppLanguageId = appliedPseudo ?: appLanguageState.choice.orEmpty()

    val metadataLanguages = remember(state.metadataLanguage, state.metadataLanguageSuggestions) {
        LanguageOptions.options(
            key = SettingKeys.CATALOG_METADATA_LANGUAGE,
            currentValue = state.metadataLanguage,
            runtimeValues = state.metadataLanguageSuggestions,
        )
    }

    TvSettingsPaneList {
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_section_startup)) {
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_control_profileSelection),
                    value = stringResource(profileLaunchTitle(state.profileLaunchBehavior)),
                    onClick = { showProfileLaunchPicker = true },
                    caption = stringResource(
                        profileLaunchDescription(
                            state.profileLaunchBehavior,
                            CommonR.string.settings_profileLaunch_automatic_detailAndroidTv,
                        ),
                    ),
                    focusRequester = firstFocusRequester,
                )
            }
        }
        if (appLanguageState.supported || metadataLanguageEnabled) {
            item {
                SettingsGroup(title = stringResource(CommonR.string.settings_section_languages)) {
                    if (appLanguageState.supported) {
                        SettingsValueRow(
                            label = stringResource(CommonR.string.settings_control_appLanguage),
                            value = appLanguageOptionsList.firstOrNull { it.id == selectedAppLanguageId }?.label.orEmpty(),
                            onClick = { showAppLanguagePicker = true },
                            caption = stringResource(CommonR.string.settings_general_appLanguageFooter),
                        )
                        if (appLanguageState.saveRefused) {
                            SettingsFooterText(text = stringResource(CommonR.string.settings_appLanguage_saveFailed))
                        }
                    }
                    if (metadataLanguageEnabled) {
                        SettingsValueRow(
                            label = stringResource(CommonR.string.settings_control_metadataLanguage),
                            value = LanguageOptions.label(
                                state.metadataLanguage,
                                SettingKeys.CATALOG_METADATA_LANGUAGE,
                            ).text(),
                            onClick = { showMetadataLanguagePicker = true },
                            caption = stringResource(CommonR.string.settings_general_metadataLanguageFooter),
                        )
                    }
                }
            }
        }
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_section_features)) {
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_general_audiobooksTitle),
                    checked = state.showAudiobooksTab,
                    onCheckedChange = onShowAudiobooksTabChanged,
                    caption = stringResource(CommonR.string.settings_general_audiobooksSubtitle),
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_general_watchPartyTitle),
                    checked = watchPartyEnabled,
                    onCheckedChange = { enable ->
                        settingsScope.launch {
                            if (!enable && (roomSession.room.value != null || roomSession.isActive())) {
                                confirmDisableWatchParty = true
                            } else {
                                watchPartyExperiment.setEnabled(enable)
                            }
                        }
                    },
                    caption = stringResource(CommonR.string.settings_general_watchPartySubtitle),
                )
            }
        }
    }

    if (showProfileLaunchPicker) {
        TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_control_profileSelection),
            options = ProfileLaunchBehavior.entries.map {
                PickerOption(
                    it.raw,
                    stringResource(profileLaunchTitle(it)),
                    detail = stringResource(
                        profileLaunchDescription(it, CommonR.string.settings_profileLaunch_automatic_detailAndroidTv),
                    ),
                )
            },
            selectedId = state.profileLaunchBehavior.raw,
            onSelect = { id ->
                onProfileLaunchBehaviorChanged(ProfileLaunchBehavior.fromRaw(id))
                showProfileLaunchPicker = false
            },
            onDismiss = { showProfileLaunchPicker = false },
        )
    }

    if (showAppLanguagePicker && activity != null) {
        TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_control_appLanguage),
            options = appLanguageOptionsList.map { PickerOption(it.id, it.label) },
            selectedId = selectedAppLanguageId,
            onSelect = { id ->
                if (id != selectedAppLanguageId) appLanguageStore.choose(activity, id.ifEmpty { null })
                showAppLanguagePicker = false
            },
            onDismiss = { showAppLanguagePicker = false },
        )
    }

    if (showMetadataLanguagePicker) {
        TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_control_metadataLanguage),
            options = metadataLanguages.map { PickerOption(it.first, it.second.text()) },
            selectedId = state.metadataLanguage,
            onSelect = { id ->
                onMetadataLanguageChanged(id)
                showMetadataLanguagePicker = false
            },
            onDismiss = { showMetadataLanguagePicker = false },
        )
    }

    if (confirmDisableWatchParty) {
        TvSettingsConfirmDialog(
            title = stringResource(CommonR.string.settings_general_watchPartyTitle),
            message = stringResource(CommonR.string.settings_experimental_watchPartyFooter),
            confirmLabel = stringResource(CommonR.string.settings_off),
            destructive = true,
            onConfirm = {
                confirmDisableWatchParty = false
                watchPartyExperiment.setEnabled(false)
            },
            onDismiss = { confirmDisableWatchParty = false },
        )
    }
}

// =============================================================================
// 2. Appearance
// =============================================================================

@Composable
private fun TvAppearanceSettingsPane(
    state: TvSettingsViewModel.UiState,
    firstFocusRequester: FocusRequester,
    onUseProfileSetting: (String) -> Unit,
    onCardPresentationChanged: (CardPresentation) -> Unit,
    onThemeMusicModeChanged: (ThemeMusicMode) -> Unit,
    onShowAdvisoryAgeChanged: (Boolean) -> Unit,
    onHideUnwatchedEpisodeImagesChanged: (Boolean) -> Unit,
    onHideUnwatchedEpisodeOverviewsChanged: (Boolean) -> Unit,
) {
    var showHomeSectionsEditor by remember { mutableStateOf(false) }
    val titleArtStore: TitleArtStore = koinInject()
    val titleArtState by titleArtStore.state.collectAsState()
    val titleArtSaveError by titleArtStore.saveError.collectAsState()
    LaunchedEffect(titleArtStore) { titleArtStore.refresh() }

    val posterOptions = CardPosterSize.entries.map { it to it.displayName.text() }
    val themeMusicOptions = listOf(
        ThemeMusicMode.Off to stringResource(CommonR.string.settings_themeMusic_off),
        ThemeMusicMode.Once to stringResource(CommonR.string.settings_themeMusic_once),
        ThemeMusicMode.Loop to stringResource(CommonR.string.settings_themeMusic_loop),
    )

    TvSettingsPaneList {
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_section_home)) {
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_homeSections_title),
                    value = stringResource(CommonR.string.settings_appearance_customizeRows),
                    onClick = { showHomeSectionsEditor = true },
                    caption = stringResource(CommonR.string.home_customize_settingsDescription),
                    focusRequester = firstFocusRequester,
                )
            }
        }
        if (state.cardPresentationSupport != CardPresentationSupport.Unsupported) {
            item {
                SettingsGroup(title = stringResource(CommonR.string.settings_section_cards)) {
                    TvSettingsSegmentedRow(
                        label = stringResource(CommonR.string.settings_cards_posterSize),
                        options = posterOptions,
                        selected = state.cardPresentation.posterSize,
                        onSelect = { size ->
                            onCardPresentationChanged(state.cardPresentation.copy(posterSize = size))
                        },
                    )
                    if (state.cardSaveFailed) {
                        SettingsFooterText(text = stringResource(CommonR.string.settings_cards_posterSizeSaveFailed))
                    }
                }
            }
        }
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_section_titlePages)) {
                if (titleArtState.isSupported) {
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settingsManifest_ui_title_art_label),
                        checked = titleArtState.showTitleArt,
                        onCheckedChange = titleArtStore::setShowTitleArt,
                        enabled = titleArtState.canEdit,
                        caption = stringResource(CommonR.string.settings_titleArt_footer),
                    )
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settings_titleArt_applyToAll),
                        checked = titleArtState.appliesToAllDevices,
                        onCheckedChange = titleArtStore::setAppliesToAllDevices,
                        enabled = titleArtState.canEdit,
                    )
                    titleArtSaveError?.let { SettingsFooterText(text = it.text()) }
                }
                TvSettingsSegmentedRow(
                    label = stringResource(CommonR.string.settings_themeMusic_title),
                    options = themeMusicOptions,
                    selected = state.themeMusicMode,
                    onSelect = onThemeMusicModeChanged,
                    caption = stringResource(CommonR.string.settings_themeMusic_caption),
                )
                if (PlaybackSettingsKeys.hasDeviceOverride(state.deviceOverrides, PlaybackSettingsKeys.ThemeMusicEnabled)) {
                    SettingsActionRow(
                        label = UseProfileSettingsCopy.rowDescription(stringResource(CommonR.string.settings_themeMusic_title)),
                        onClick = { onUseProfileSetting(PlaybackSettingsKeys.ThemeMusicEnabled) },
                    )
                }
                if (state.advisoryAge.isSupported) {
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settings_general_showAdvisoryAge),
                        checked = state.advisoryAge.showAdvisoryAge,
                        onCheckedChange = onShowAdvisoryAgeChanged,
                        caption = stringResource(CommonR.string.settings_general_showAdvisoryAgeFooter),
                    )
                    state.advisoryAgeSaveError?.let { SettingsFooterText(text = it.text()) }
                }
                if (state.episodeSpoilers.isSupported) {
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settingsManifest_catalog_hide_unwatched_episode_images_label),
                        checked = state.episodeSpoilers.hideImages,
                        onCheckedChange = onHideUnwatchedEpisodeImagesChanged,
                        caption = stringResource(CommonR.string.settings_spoilers_footer),
                    )
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settingsManifest_catalog_hide_unwatched_episode_overviews_label),
                        checked = state.episodeSpoilers.hideOverviews,
                        onCheckedChange = onHideUnwatchedEpisodeOverviewsChanged,
                        caption = stringResource(CommonR.string.settings_spoilers_footer),
                    )
                    state.episodeSpoilerSaveError?.let { SettingsFooterText(text = it.text()) }
                }
            }
        }
    }

    if (showHomeSectionsEditor) {
        TvHomeSectionsEditor(showAudiobooks = state.showAudiobooksTab, onDismiss = { showHomeSectionsEditor = false })
    }
}

// =============================================================================
// 3. Playback (+ Advanced sub-pane)
// =============================================================================

@StringRes
private fun subtitleModeLabel(mode: SubtitleMode): Int = when (mode) {
    SubtitleMode.Off -> CommonR.string.settingsManifest_playback_subtitle_mode_option_off
    SubtitleMode.Auto -> CommonR.string.settingsManifest_playback_subtitle_mode_option_auto
    SubtitleMode.Always -> CommonR.string.settings_subtitles_mode_always
}

private const val NoBitrateLimitId = "no_limit"

private fun TvSettingsViewModel.UiState.showsUnsaved(category: TvSettingsCategory): Boolean =
    category.unsavedPage?.let { unsaved.on(it) != UnsavedSettings() } == true

/** The page whose unsaved changes this category shows. */
private val TvSettingsCategory.unsavedPage: SettingsPage?
    get() = when (this) {
        TvSettingsCategory.General -> SettingsPage.General
        TvSettingsCategory.Appearance -> SettingsPage.Appearance
        TvSettingsCategory.Playback -> SettingsPage.Playback
        TvSettingsCategory.Subtitles -> SettingsPage.Subtitles
        TvSettingsCategory.AccountServer, TvSettingsCategory.SupportAbout -> null
    }

@Composable
private fun TvPlaybackSettingsPane(
    state: TvSettingsViewModel.UiState,
    firstFocusRequester: FocusRequester,
    onResolutionSelected: (String) -> Unit,
    onMaxBitrateSelected: (Int?) -> Unit,
    onAudioLanguageChanged: (String) -> Unit,
    onNextEpisodeModeChanged: (NextEpisodeMode) -> Unit,
    onIntroSkipModeChanged: (IntroSkipMode) -> Unit,
    onAutoSkipRecapChanged: (Boolean) -> Unit,
    onBufferingQualityModeChanged: (BufferingQualityMode) -> Unit,
    onLiveBufferSelected: (Int?) -> Unit,
    onResetLearnedLimit: () -> Unit,
    onAutoSkipCreditsChanged: (Boolean) -> Unit,
    onHdrEnabledChanged: (Boolean) -> Unit,
    onMatchContentFrameRateChanged: (Boolean) -> Unit,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    onDvProfile7HDR10FallbackChanged: (Boolean) -> Unit,
    onForceHdrPassthroughChanged: (Boolean) -> Unit,
    onTrueBlackBarsChanged: (Boolean) -> Unit,
    onAppPackedAudioPassthroughChanged: (Boolean) -> Unit,
    onSurroundPassthroughChanged: (SurroundPassthroughMode) -> Unit,
    onPassOutThresholdChanged: (Int) -> Unit,
    onResetPlaybackOverrides: () -> Unit,
    onUseProfileSetting: (String) -> Unit,
    seekIntervals: SeekIntervalSettingsModel? = null,
    connectionSpeed: ConnectionSpeedSettingsModel? = null,
    directDeviceLimitReached: Boolean = false,
) {
    var activePicker by remember { mutableStateOf<PlaybackPicker?>(null) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var confirmingReset by remember { mutableStateOf(false) }
    var seekPicker by remember { mutableStateOf<Pair<SeekMedia, SeekDirection>?>(null) }

    val bufferingQualityFocus = remember { FocusRequester() }
    val seekFallbackFocus = remember { FocusRequester() }
    val advancedReturnFocus = remember { FocusRequester() }
    val playbackList = rememberLazyListState()
    var advancedRowFocused by remember { mutableStateOf(false) }
    var returnToAdvancedRow by remember { mutableStateOf(false) }

    if (showAdvanced) {
        BackHandler {
            showAdvanced = false
            returnToAdvancedRow = true
        }
        LaunchedEffect(Unit) {
            repeat(TvContentInitialFocusMaxAttempts) {
                withFrameNanos { }
                if (firstFocusRequester.claimFocusOrReport(target = "playback_advanced", action = "open")) {
                    return@LaunchedEffect
                }
            }
        }
        TvPlaybackAdvancedPane(
            state = state,
            firstFocusRequester = firstFocusRequester,
            onBack = {
                showAdvanced = false
                returnToAdvancedRow = true
            },
            onHdrEnabledChanged = onHdrEnabledChanged,
            onDolbyVisionEnabledChanged = onDolbyVisionEnabledChanged,
            onDvProfile7HDR10FallbackChanged = onDvProfile7HDR10FallbackChanged,
            onMatchContentFrameRateChanged = onMatchContentFrameRateChanged,
            onForceHdrPassthroughChanged = onForceHdrPassthroughChanged,
            onTrueBlackBarsChanged = onTrueBlackBarsChanged,
            onAppPackedAudioPassthroughChanged = onAppPackedAudioPassthroughChanged,
            onSurroundPassthroughChanged = onSurroundPassthroughChanged,
        )
        return
    }

    LaunchedEffect(returnToAdvancedRow) {
        if (!returnToAdvancedRow) return@LaunchedEffect
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = { advancedReturnFocus.requestFocus() },
            isFocused = { advancedRowFocused },
        )
        returnToAdvancedRow = false
    }

    fun overridden(key: String) = PlaybackSettingsKeys.hasDeviceOverride(state.deviceOverrides, key)

    val useProfileOption = UseProfileSettingsCopy.option
    fun profileLayered(key: String, options: List<PickerOption>, selectedId: String) =
        Pair(
            listOf(PickerOption(UseProfileSettingId, useProfileOption)) + options,
            if (overridden(key)) selectedId else UseProfileSettingId,
        )

    val seekState = seekIntervals?.state?.collectAsState()?.value
    val connectionState = connectionSpeed?.state?.collectAsState()?.value
    val audioLanguages = remember(state.audioLanguage, state.audioLanguageSuggestions) {
        LanguageOptions.namedOptions(
            key = SettingKeys.PLAYBACK_AUDIO_LANGUAGE,
            currentValue = state.audioLanguage,
            runtimeValues = state.audioLanguageSuggestions,
        )
    }

    val bufferingOptions = BufferingQualityMode.entries.map { mode ->
        mode to stringResource(bufferingQualityModeLabel(mode))
    }
    val nextEpisodeOptions = buildList {
        add(NextEpisodeMode.AutoPlay to stringResource(CommonR.string.settings_playback_nextEpisodeAutoPlay))
        add(NextEpisodeMode.Ask to stringResource(CommonR.string.settings_playback_nextEpisodeAsk))
        if (state.nextUpEnabledSupported) {
            add(NextEpisodeMode.Off to stringResource(CommonR.string.settings_playback_nextEpisodeOff))
        }
    }
    val introSkipOptions = IntroSkipMode.entries.map { mode ->
        mode to stringResource(introSkipModeLabel(mode))
    }

    TvSettingsPaneList(state = playbackList) {
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_playback_videoQualitySection)) {
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_control_resolution),
                    value = QualityChoices.resolutionLabel(state.qualityResolution).text(),
                    onClick = { activePicker = PlaybackPicker.Resolution },
                    overridden = overridden(PlaybackSettingsKeys.PreferredQuality),
                    caption = QualityChoices.description(state.qualityResolution, state.maxBitrateKbps).text(),
                    focusRequester = firstFocusRequester,
                )
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_control_bitrate),
                    value = QualityChoices.bitrateLabel(state.maxBitrateKbps).text(),
                    onClick = { activePicker = PlaybackPicker.MaxBitrate },
                    overridden = overridden(PlaybackSettingsKeys.MaxBitrateKbps),
                    caption = QualityChoices.description(state.qualityResolution, state.maxBitrateKbps).text(),
                    focusRequester = bufferingQualityFocus.takeIf { !state.bufferingQualityModeSupported },
                )
                if (state.bufferingQualityModeSupported) {
                    TvSettingsSegmentedRow(
                        label = stringResource(CommonR.string.settings_bufferingQuality_title),
                        options = bufferingOptions,
                        selected = state.bufferingQualityMode,
                        onSelect = onBufferingQualityModeChanged,
                        overridden = overridden(PlaybackSettingsKeys.BufferingQualityMode),
                        caption = stringResource(CommonR.string.settings_bufferingQuality_description),
                        focusRequester = bufferingQualityFocus,
                    )
                }
                state.liveBuffer?.let { buffer ->
                    SettingsValueRow(
                        label = stringResource(CommonR.string.settings_liveBuffer_title),
                        value = buffer.label(),
                        onClick = { activePicker = PlaybackPicker.LiveBuffer },
                        overridden = buffer.own,
                        caption = stringResource(CommonR.string.settings_liveBuffer_help),
                    )
                }
                state.learnedLimit.shownIn(state.bufferingQualityMode)?.let { limit ->
                    SettingsValueRow(
                        label = learnedLimitLabel(limit),
                        value = stringResource(CommonR.string.settings_learnedLimit_reset),
                        onClick = {
                            bufferingQualityFocus.requestFocus()
                            onResetLearnedLimit()
                        },
                        caption = if (state.learnedLimitResetFailed) {
                            stringResource(CommonR.string.settings_learnedLimit_resetFailed)
                        } else {
                            stringResource(CommonR.string.settings_bufferingQuality_description)
                        },
                    )
                    if (state.learnedLimitResetFailed) {
                        SettingsFooterText(text = stringResource(CommonR.string.settings_learnedLimit_resetFailed))
                    }
                }
                TvConnectionSettingsRows(
                    speed = connectionState?.takeIf { it.visible }
                        ?.shownIn(state.bufferingQualityMode, state.learnedLimit),
                    directDeviceLimitReached = directDeviceLimitReached,
                    onTestSpeed = { connectionSpeed?.testSpeed() },
                )
            }
        }
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_playback_audioEpisodesSection)) {
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_control_audioLanguage),
                    value = LanguageOptions.label(
                        state.audioLanguage,
                        SettingKeys.PLAYBACK_AUDIO_LANGUAGE,
                    ).text(),
                    onClick = { activePicker = PlaybackPicker.AudioLanguage },
                    overridden = overridden(PlaybackSettingsKeys.AudioLanguage),
                )
                TvSettingsSegmentedRow(
                    label = stringResource(CommonR.string.settings_playback_nextEpisode),
                    options = nextEpisodeOptions,
                    selected = if (!state.nextUpEnabledSupported && state.nextEpisodeMode == NextEpisodeMode.Off) {
                        NextEpisodeMode.Ask
                    } else {
                        state.nextEpisodeMode
                    },
                    onSelect = onNextEpisodeModeChanged,
                    overridden = overridden(PlaybackSettingsKeys.AutoPlayNext) ||
                        overridden(PlaybackSettingsKeys.NextUpEnabled),
                    caption = stringResource(CommonR.string.settings_playback_nextEpisodeCaption),
                )
                TvSettingsSegmentedRow(
                    label = stringResource(CommonR.string.settings_control_intros),
                    options = introSkipOptions,
                    selected = state.introSkipMode,
                    onSelect = onIntroSkipModeChanged,
                    overridden = overridden(PlaybackSettingsKeys.IntroSkipMode),
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settingsManifest_playback_auto_skip_recap_label),
                    checked = state.autoSkipRecap,
                    onCheckedChange = onAutoSkipRecapChanged,
                    overridden = overridden(PlaybackSettingsKeys.AutoSkipRecap),
                    caption = stringResource(CommonR.string.settingsManifest_playback_auto_skip_recap_description),
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_control_credits),
                    checked = state.autoSkipCredits,
                    onCheckedChange = onAutoSkipCreditsChanged,
                    overridden = overridden(PlaybackSettingsKeys.AutoSkipCredits),
                    caption = stringResource(CommonR.string.settings_episodes_footer),
                )
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_stillWatching_title),
                    value = passOutThresholdLabel(state.passOutThreshold),
                    onClick = { activePicker = PlaybackPicker.PassOutThreshold },
                    caption = stringResource(CommonR.string.settings_episodes_footer),
                    focusRequester = seekFallbackFocus,
                )
            }
        }
        if (seekState != null) {
            item {
                TvSeekIntervalGroup(
                    media = SeekMedia.Video,
                    state = seekState,
                    onOpenPicker = { direction -> seekPicker = SeekMedia.Video to direction },
                    onImportLegacyAudiobook = {},
                    onRetry = { seekIntervals?.refresh() },
                    fallbackFocus = seekFallbackFocus,
                )
            }
            if (state.showAudiobooksTab) {
                item {
                    TvSeekIntervalGroup(
                        media = SeekMedia.Audiobook,
                        state = seekState,
                        onOpenPicker = { direction -> seekPicker = SeekMedia.Audiobook to direction },
                        onImportLegacyAudiobook = { seekIntervals?.importLegacyAudiobook() },
                        onRetry = { seekIntervals?.refresh() },
                        fallbackFocus = seekFallbackFocus,
                    )
                }
            }
        }
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_playback_advanced)) {
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_playback_advanced),
                    value = "",
                    onClick = { showAdvanced = true },
                    caption = stringResource(CommonR.string.settings_playback_advancedSubtitle),
                    focusRequester = advancedReturnFocus,
                    modifier = Modifier.onFocusChanged { advancedRowFocused = it.isFocused },
                )
            }
        }
        if (state.hasPlaybackOverrides) {
            item {
                SettingsGroup(title = stringResource(CommonR.string.settings_section_reset)) {
                    SettingsActionRow(
                        label = UseProfileSettingsCopy.resetAllRow,
                        onClick = { confirmingReset = true },
                        destructive = true,
                        caption = UseProfileSettingsCopy.footer,
                    )
                }
            }
        }
    }

    when (activePicker) {
        PlaybackPicker.Resolution -> {
            val (options, selectedId) = profileLayered(
                PlaybackSettingsKeys.PreferredQuality,
                QualityChoices.RESOLUTIONS.map { PickerOption(it.value, it.label.text()) },
                QualityPresets.normalizeResolution(state.qualityResolution),
            )
            TvSettingsPickerSheet(
                title = stringResource(CommonR.string.settings_control_resolution),
                options = options,
                selectedId = selectedId,
                onSelect = { id ->
                    if (id == UseProfileSettingId) {
                        onUseProfileSetting(PlaybackSettingsKeys.PreferredQuality)
                    } else {
                        onResolutionSelected(id)
                    }
                    activePicker = null
                },
                onDismiss = { activePicker = null },
            )
        }
        PlaybackPicker.MaxBitrate -> {
            val (options, selectedId) = profileLayered(
                PlaybackSettingsKeys.MaxBitrateKbps,
                QualityChoices.bitrateChoices(state.maxBitrateKbps).map {
                    PickerOption(it.value?.toString() ?: NoBitrateLimitId, it.label.text())
                },
                state.maxBitrateKbps?.toString() ?: NoBitrateLimitId,
            )
            TvSettingsPickerSheet(
                title = stringResource(CommonR.string.settings_control_bitrate),
                options = options,
                selectedId = selectedId,
                onSelect = { id ->
                    when (id) {
                        UseProfileSettingId -> onUseProfileSetting(PlaybackSettingsKeys.MaxBitrateKbps)
                        NoBitrateLimitId -> onMaxBitrateSelected(null)
                        else -> id.toIntOrNull()?.let(onMaxBitrateSelected)
                    }
                    activePicker = null
                },
                onDismiss = { activePicker = null },
            )
        }
        PlaybackPicker.LiveBuffer -> state.liveBuffer?.let { buffer ->
            TvSettingsPickerSheet(
                title = stringResource(CommonR.string.settings_liveBuffer_title),
                options = buffer.choices().map { (seconds, label) ->
                    PickerOption(seconds?.toString() ?: UseProfileSettingId, label)
                },
                selectedId = if (buffer.own) buffer.seconds.toString() else UseProfileSettingId,
                onSelect = { id ->
                    onLiveBufferSelected(id.toIntOrNull())
                    activePicker = null
                },
                onDismiss = { activePicker = null },
            )
        }
        PlaybackPicker.AudioLanguage -> {
            val (options, selectedId) = profileLayered(
                PlaybackSettingsKeys.AudioLanguage,
                audioLanguages.map { PickerOption(it.first, it.second.text()) },
                state.audioLanguage,
            )
            TvSettingsPickerSheet(
                title = stringResource(CommonR.string.settings_control_audioLanguage),
                options = options,
                selectedId = selectedId,
                onSelect = { id ->
                    if (id == UseProfileSettingId) {
                        onUseProfileSetting(PlaybackSettingsKeys.AudioLanguage)
                    } else {
                        onAudioLanguageChanged(id)
                    }
                    activePicker = null
                },
                onDismiss = { activePicker = null },
            )
        }
        PlaybackPicker.PassOutThreshold -> {
            val choices = (PassOutThresholdOptions + state.passOutThreshold).distinct().sorted()
            TvSettingsPickerSheet(
                title = stringResource(CommonR.string.settings_stillWatching_title),
                options = choices.map { PickerOption(it.toString(), passOutThresholdLabel(it)) },
                selectedId = state.passOutThreshold.toString(),
                onSelect = { id ->
                    id.toIntOrNull()?.let(onPassOutThresholdChanged)
                    activePicker = null
                },
                onDismiss = { activePicker = null },
            )
        }
        null -> Unit
    }

    val openSeekPicker = seekPicker
    if (openSeekPicker != null && seekState != null) {
        val (media, direction) = openSeekPicker
        val pair = if (media == SeekMedia.Video) seekState.video else seekState.audiobook
        TvSettingsPickerSheet(
            title = stringResource(seekIntervalPickerTitle(media, direction)),
            options = seekState.choices.map { PickerOption(it.toString(), SeekIntervals.label(it).text()) },
            selectedId = pair.seconds(direction).toString(),
            onSelect = { id ->
                id.toIntOrNull()?.let { seekIntervals?.select(media, direction, it) }
                seekPicker = null
            },
            onDismiss = { seekPicker = null },
        )
    }

    if (confirmingReset) {
        TvSettingsConfirmDialog(
            title = UseProfileSettingsCopy.confirmTitle,
            message = UseProfileSettingsCopy.confirmMessage,
            confirmLabel = UseProfileSettingsCopy.confirmButton,
            onConfirm = {
                confirmingReset = false
                onResetPlaybackOverrides()
            },
            onDismiss = { confirmingReset = false },
        )
    }
}

@Composable
private fun TvPlaybackAdvancedPane(
    state: TvSettingsViewModel.UiState,
    firstFocusRequester: FocusRequester,
    onBack: () -> Unit,
    onHdrEnabledChanged: (Boolean) -> Unit,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    onDvProfile7HDR10FallbackChanged: (Boolean) -> Unit,
    onMatchContentFrameRateChanged: (Boolean) -> Unit,
    onForceHdrPassthroughChanged: (Boolean) -> Unit,
    onTrueBlackBarsChanged: (Boolean) -> Unit,
    onAppPackedAudioPassthroughChanged: (Boolean) -> Unit,
    onSurroundPassthroughChanged: (SurroundPassthroughMode) -> Unit,
) {
    var choosingSurround by remember { mutableStateOf(false) }
    if (choosingSurround) {
        TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_audio_surroundPassthrough),
            options = SurroundPassthroughMode.entries.map { mode ->
                PickerOption(
                    id = mode.value,
                    label = stringResource(surroundPassthroughLabel(mode)),
                    detail = stringResource(surroundPassthroughDetail(mode)),
                )
            },
            selectedId = state.surroundPassthrough.value,
            onSelect = { id ->
                onSurroundPassthroughChanged(SurroundPassthroughMode.from(id))
                choosingSurround = false
            },
            onDismiss = { choosingSurround = false },
        )
    }
    TvSettingsPaneList {
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_playback_advanced)) {
                SettingsActionRow(
                    label = stringResource(CommonR.string.settings_category_playback),
                    onClick = onBack,
                    caption = stringResource(CommonR.string.settings_picker_backToClose),
                    focusRequester = firstFocusRequester,
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settingsManifest_player_hdr_enabled_label),
                    checked = state.hdrEnabled,
                    onCheckedChange = onHdrEnabledChanged,
                    caption = stringResource(CommonR.string.settingsManifest_player_hdr_enabled_description),
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settingsManifest_player_dolby_vision_enabled_label),
                    checked = state.dolbyVisionEnabled,
                    onCheckedChange = onDolbyVisionEnabledChanged,
                )
                if (state.dolbyVisionEnabled) {
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settings_video_dvProfile7Fallback),
                        checked = state.dvProfile7HDR10Fallback,
                        onCheckedChange = onDvProfile7HDR10FallbackChanged,
                    )
                }
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_video_matchFrameRate),
                    checked = state.matchContentFrameRate,
                    onCheckedChange = onMatchContentFrameRateChanged,
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_video_forceHdrPassthrough),
                    checked = state.forceHdrPassthrough,
                    onCheckedChange = onForceHdrPassthroughChanged,
                    caption = stringResource(CommonR.string.settings_video_forceHdrWarning),
                )
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_video_trueBlackBars),
                    checked = state.trueBlackBars,
                    onCheckedChange = onTrueBlackBarsChanged,
                )
                SettingsValueRow(
                    label = stringResource(CommonR.string.settings_audio_surroundPassthrough),
                    value = stringResource(surroundPassthroughLabel(state.surroundPassthrough)),
                    onClick = { choosingSurround = true },
                    caption = stringResource(CommonR.string.settings_audio_surroundPassthroughFooter),
                )
                // Off sends nothing undecoded, so this has nothing left to do.
                val passesSurround = state.surroundPassthrough != SurroundPassthroughMode.Off
                SettingsToggleRow(
                    label = stringResource(CommonR.string.settings_audio_directHdAudio),
                    checked = state.appPackedAudioPassthrough,
                    onCheckedChange = onAppPackedAudioPassthroughChanged,
                    enabled = passesSurround,
                    modifier = Modifier
                        .tvControlSemantics(TvControlState.structural(passesSurround))
                        .dimWhenDisabled(passesSurround),
                    caption = stringResource(CommonR.string.settings_audio_directHdAudioFooter),
                )
            }
        }
    }
}

@StringRes
private fun surroundPassthroughLabel(mode: SurroundPassthroughMode): Int = when (mode) {
    SurroundPassthroughMode.Automatic -> CommonR.string.settings_audio_surroundAutomatic
    SurroundPassthroughMode.DtsCore -> CommonR.string.settings_audio_surroundDtsCore
    SurroundPassthroughMode.DolbyOnly -> CommonR.string.settings_audio_surroundDolby
    SurroundPassthroughMode.Off -> CommonR.string.settings_off
}

@StringRes
private fun surroundPassthroughDetail(mode: SurroundPassthroughMode): Int = when (mode) {
    SurroundPassthroughMode.Automatic -> CommonR.string.settings_audio_surroundAutomaticDetail
    SurroundPassthroughMode.DtsCore -> CommonR.string.settings_audio_surroundDtsCoreDetail
    SurroundPassthroughMode.DolbyOnly -> CommonR.string.settings_audio_surroundDolbyDetail
    SurroundPassthroughMode.Off -> CommonR.string.settings_audio_surroundOffDetail
}

private const val UseProfileSettingId = "use_profile_setting"

@StringRes
private fun seekIntervalGroupTitle(media: SeekMedia): Int = when (media) {
    SeekMedia.Video -> CommonR.string.settings_section_video
    SeekMedia.Audiobook -> CommonR.string.settings_section_audiobooks
}

@StringRes
private fun seekDirectionLabel(direction: SeekDirection): Int = when (direction) {
    SeekDirection.Back -> CommonR.string.settings_control_skipBack
    SeekDirection.Forward -> CommonR.string.settings_control_skipForward
}

@StringRes
private fun seekIntervalPickerTitle(media: SeekMedia, direction: SeekDirection): Int = when (media) {
    SeekMedia.Video -> when (direction) {
        SeekDirection.Back -> CommonR.string.settings_skipIntervals_picker_videoBack
        SeekDirection.Forward -> CommonR.string.settings_skipIntervals_picker_videoForward
    }
    SeekMedia.Audiobook -> when (direction) {
        SeekDirection.Back -> CommonR.string.settings_skipIntervals_picker_audiobookBack
        SeekDirection.Forward -> CommonR.string.settings_skipIntervals_picker_audiobookForward
    }
}

@Composable
private fun TvSeekIntervalGroup(
    media: SeekMedia,
    state: SeekIntervalSettingsUiState,
    onOpenPicker: (SeekDirection) -> Unit,
    onImportLegacyAudiobook: () -> Unit,
    onRetry: () -> Unit,
    fallbackFocus: FocusRequester,
) {
    val showRows = state.editable
    val showImport = showRows && media == SeekMedia.Audiobook && state.showLegacyImport
    val showRetry = state.checkFailed

    val firstRowFocus = remember { FocusRequester() }
    var focusedAction by remember { mutableStateOf<SeekGroupAction?>(null) }
    var handoffLanded by remember { mutableStateOf(false) }
    val latestShowImport by rememberUpdatedState(showImport)
    val latestShowRetry by rememberUpdatedState(showRetry)
    val actionGone = when (focusedAction) {
        SeekGroupAction.Import -> !showImport
        SeekGroupAction.Retry -> !showRetry
        null -> false
    }
    LaunchedEffect(actionGone) {
        if (!actionGone) return@LaunchedEffect
        focusedAction = null
        handoffLanded = false
        if (showRows) {
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = firstRowFocus::requestFocus,
                isFocused = { handoffLanded },
            )
        } else {
            withFrameNanos { }
            fallbackFocus.claimFocusOrReport(target = "settings_seek_interval", action = "action_row_removed")
        }
    }
    fun trackActionFocus(action: SeekGroupAction, visible: () -> Boolean) = Modifier.onFocusChanged {
        if (!visible()) return@onFocusChanged
        if (it.isFocused) {
            focusedAction = action
        } else if (focusedAction == action) {
            focusedAction = null
        }
    }
    val trackHandoff = Modifier.onFocusChanged { if (it.isFocused) handoffLanded = true }
    val mediaCaption = when (media) {
        SeekMedia.Video -> stringResource(CommonR.string.settings_skipIntervals_footerVideo)
        SeekMedia.Audiobook -> stringResource(CommonR.string.settings_skipIntervals_footerAudiobook)
    }

    SettingsGroup(title = stringResource(seekIntervalGroupTitle(media))) {
        when (state.support) {
            SeekIntervalSupport.Unsupported -> SettingsFooterText(
                text = when (media) {
                    SeekMedia.Video -> stringResource(CommonR.string.settings_skipIntervals_unsupportedVideo)
                    SeekMedia.Audiobook -> stringResource(CommonR.string.settings_skipIntervals_unsupportedAudiobook)
                },
            )
            SeekIntervalSupport.Unknown -> SettingsFooterText(
                text = stringResource(CommonR.string.settings_skipIntervals_checking),
            )
            SeekIntervalSupport.Unavailable -> {
                SettingsActionRow(
                    label = stringResource(CommonR.string.settings_skipIntervals_tryAgain),
                    onClick = onRetry,
                    caption = when (media) {
                        SeekMedia.Video -> stringResource(CommonR.string.settings_skipIntervals_unavailableVideo)
                        SeekMedia.Audiobook -> stringResource(CommonR.string.settings_skipIntervals_unavailableAudiobook)
                    },
                    modifier = trackActionFocus(SeekGroupAction.Retry) { latestShowRetry },
                )
            }
            SeekIntervalSupport.Supported -> {
                val pair = if (media == SeekMedia.Video) state.video else state.audiobook
                SeekDirection.entries.forEach { direction ->
                    SettingsValueRow(
                        label = stringResource(seekDirectionLabel(direction)),
                        value = SeekIntervals.label(pair.seconds(direction)).text(),
                        onClick = { onOpenPicker(direction) },
                        caption = mediaCaption,
                        focusRequester = if (direction == SeekDirection.Back) firstRowFocus else null,
                        modifier = if (direction == SeekDirection.Back) trackHandoff else Modifier,
                    )
                }
                if (showImport) {
                    SettingsActionRow(
                        label = if (state.importInProgress) {
                            stringResource(CommonR.string.settings_skipIntervals_importing)
                        } else {
                            stringResource(CommonR.string.settings_skipIntervals_importThisTv)
                        },
                        onClick = onImportLegacyAudiobook,
                        caption = stringResource(
                            CommonR.string.settings_skipIntervals_importFooter,
                            state.legacyAudiobookSummary,
                        ),
                        modifier = trackActionFocus(SeekGroupAction.Import) { latestShowImport },
                    )
                }
                state.saveErrorFor(media)?.let { SettingsFooterText(text = it) }
            }
        }
        if (media == SeekMedia.Audiobook) {
            state.importMessage?.let { SettingsFooterText(text = it) }
        }
    }
}

private enum class SeekGroupAction { Import, Retry }

// =============================================================================
// 4. Subtitles (Docked Right Live Preview + Collapsible Manual Controls)
// =============================================================================

@Composable
internal fun TvSubtitleSettingsPane(
    state: TvSettingsViewModel.UiState,
    firstFocusRequester: FocusRequester,
    onSubtitleModeChanged: (SubtitleMode) -> Unit,
    onAlwaysOnWithLanguage: (String) -> Unit,
    onSubtitleLanguageChanged: (String) -> Unit,
    onSubtitleFallbackLanguageChanged: (String) -> Unit,
    onShowForcedSubtitlesChanged: (Boolean) -> Unit,
    onSubtitleFontSizeChanged: (SubtitleFontSizePreset) -> Unit,
    onSubtitleFontFamilyChanged: (String) -> Unit,
    onSubtitleFontColorChanged: (String) -> Unit,
    onSubtitleTextOpacityChanged: (Int) -> Unit,
    onSubtitleTextOutlineChanged: (Boolean) -> Unit,
    onSubtitleTextOutlineColorChanged: (String) -> Unit,
    onSubtitleBackgroundStyleChanged: (SubtitleBackgroundStylePreset) -> Unit,
    onSubtitleBackgroundOpacityChanged: (Int) -> Unit,
    onSubtitleBackgroundColorChanged: (String) -> Unit,
    onSubtitlePositionChanged: (SubtitlePositionPreset) -> Unit,
    onResetSubtitleStyle: () -> Unit,
    onSubtitleDeviceOverrideEnabledChanged: (Boolean) -> Unit,
    onSubtitleMatchesDeviceChanged: (Boolean) -> Unit,
    onBrightnessChanged: (SubtitleDynamicRange, Int) -> Unit = { _, _ -> },
) {
    var activePicker by remember { mutableStateOf<SubtitlePicker?>(null) }
    // Always on needs a preferred language, so without one it asks. Whoever
    // closes that list can still go on to Off, which comes after Always.
    val hasNoLanguage = state.subtitleLanguageKnown && state.subtitleLanguage.isEmpty()
    var declinedAlwaysOn by remember { mutableStateOf(false) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var brightnessPreviewRange by rememberSaveable { mutableStateOf(SubtitleDynamicRange.Sdr) }

    val appearance = state.subtitleAppearance
    val appearanceLabels = tvLabelResources()
    val subtitleLanguages = remember(
        state.subtitleLanguage,
        state.subtitleLanguageSuggestions,
    ) {
        LanguageOptions.options(
            key = SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE,
            currentValue = state.subtitleLanguage,
            runtimeValues = state.subtitleLanguageSuggestions,
        )
    }

    val subtitleFallbackLanguages = remember(
        state.subtitleFallbackLanguage,
        state.subtitleLanguageSuggestions,
    ) {
        LanguageOptions.options(
            key = SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE,
            currentValue = state.subtitleFallbackLanguage,
            runtimeValues = state.subtitleLanguageSuggestions,
        )
    }

    // Off uses neither language, and the fallback does nothing without a
    // preferred one. They stay stored for when that changes.
    val languageEnabled = state.subtitleMode != SubtitleMode.Off
    val fallbackEnabled = languageEnabled && !hasNoLanguage
    val latestEnabled by rememberUpdatedState(mapOf(SubtitlePicker.Language to languageEnabled, SubtitlePicker.FallbackLanguage to fallbackEnabled))
    val languageFocus = remember { FocusRequester() }
    var focusedLanguageRow by remember { mutableStateOf<SubtitlePicker?>(null) }
    var focusRescues by remember { mutableIntStateOf(0) }
    fun trackFocus(row: SubtitlePicker) = Modifier.onFocusChanged {
        when {
            it.isFocused -> focusedLanguageRow = row
            // Losing focus because the row was disabled doesn't count.
            focusedLanguageRow == row && latestEnabled[row] == true -> focusedLanguageRow = null
        }
    }
    // A refused save can disable the row in use, or the one whose list is open.
    LaunchedEffect(languageEnabled, fallbackEnabled) {
        val inUse = activePicker ?: focusedLanguageRow
        if (latestEnabled[inUse] != false) return@LaunchedEffect
        // Kept until focus has moved: the next change can cancel this one.
        focusedLanguageRow = inUse
        activePicker = null
        focusRescues++
        withFrameNanos { }
        (if (languageEnabled) languageFocus else firstFocusRequester)
            .claimFocusOrReport(target = "settings_subtitles", action = "language_row_disabled")
        if (focusedLanguageRow == inUse) focusedLanguageRow = null
    }

    val subtitleModeOptions = listOf(
        SubtitleMode.Off to stringResource(subtitleModeLabel(SubtitleMode.Off)),
        SubtitleMode.Auto to stringResource(subtitleModeLabel(SubtitleMode.Auto)),
        SubtitleMode.Always to stringResource(subtitleModeLabel(SubtitleMode.Always)),
    )
    val fontSizeOptions = listOf(
        SubtitleFontSizePreset.Small to "S",
        SubtitleFontSizePreset.Medium to "M",
        SubtitleFontSizePreset.Large to "L",
        SubtitleFontSizePreset.XLarge to "XL",
        SubtitleFontSizePreset.XXLarge to "2XL",
    )
    val backgroundStyleOptions = listOf(
        SubtitleBackgroundStylePreset.Box to stringResource(CommonR.string.player_subtitles_background_box),
        SubtitleBackgroundStylePreset.Shadow to stringResource(CommonR.string.player_subtitles_background_dropShadow),
        SubtitleBackgroundStylePreset.Outline to stringResource(CommonR.string.player_subtitles_background_outline),
        SubtitleBackgroundStylePreset.None to stringResource(CommonR.string.player_subtitles_background_noBackground),
    )
    val positionOptions = listOf(
        SubtitlePositionPreset.Bottom to stringResource(CommonR.string.player_subtitles_position_bottom),
        SubtitlePositionPreset.LowerThird to stringResource(CommonR.string.player_subtitles_position_lowerThirdTitleCase),
        SubtitlePositionPreset.Top to stringResource(CommonR.string.player_subtitles_position_top),
    )

    val previewBrightness = effectiveSubtitleBrightness(
        state.subtitleBrightness,
        state.subtitleMatchesDevice,
        brightnessPreviewRange,
        state.subtitleBrightnessSupported,
    )

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalAlignment = Alignment.Top,
    ) {
        TvSettingsPaneList(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            item {
                SettingsGroup(title = stringResource(CommonR.string.player_hud_tracks)) {
                    TvSettingsSegmentedRow(
                        label = stringResource(CommonR.string.settings_control_behavior),
                        options = subtitleModeOptions,
                        selected = state.subtitleMode,
                        onSelect = {
                            if (it == SubtitleMode.Always && hasNoLanguage) {
                                activePicker = SubtitlePicker.AlwaysOnLanguage
                            } else {
                                declinedAlwaysOn = false
                                onSubtitleModeChanged(it)
                            }
                        },
                        caption = stringResource(CommonR.string.settings_subtitles_languageFooter),
                        passOver = SubtitleMode.Always.takeIf { hasNoLanguage && declinedAlwaysOn },
                        focusRequester = firstFocusRequester,
                        // Select may still be down when focus is sent here.
                        modifier = Modifier.ignoreOpeningSelectPress(focusRescues),
                    )
                    SettingsValueRow(
                        label = stringResource(CommonR.string.settings_control_language),
                        value = LanguageOptions.label(
                            state.subtitleLanguage,
                            SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE,
                        ).text(),
                        onClick = { activePicker = SubtitlePicker.Language },
                        caption = stringResource(CommonR.string.settings_subtitles_languageFooter),
                        supportingText = if (hasNoLanguage && state.subtitleMode != SubtitleMode.Off) {
                            stringResource(CommonR.string.settings_subtitles_chooseLanguageNote)
                        } else {
                            null
                        },
                        focusRequester = languageFocus,
                        enabled = languageEnabled,
                        modifier = trackFocus(SubtitlePicker.Language),
                    )
                    if (state.subtitleFallbackSupported) {
                        SettingsValueRow(
                            label = stringResource(CommonR.string.settingsManifest_playback_subtitle_fallback_language_label),
                            value = LanguageOptions.label(
                                state.subtitleFallbackLanguage,
                                SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE,
                            ).text(),
                            onClick = { activePicker = SubtitlePicker.FallbackLanguage },
                            caption = stringResource(CommonR.string.settingsManifest_playback_subtitle_fallback_language_description),
                            enabled = fallbackEnabled,
                            modifier = trackFocus(SubtitlePicker.FallbackLanguage),
                        )
                    }
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settings_control_forced),
                        checked = state.showForcedSubtitles,
                        onCheckedChange = onShowForcedSubtitlesChanged,
                        caption = stringResource(CommonR.string.settings_subtitles_languageFooter),
                    )
                }
            }
            item {
                SettingsGroup(title = stringResource(CommonR.string.settings_section_appearance)) {
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settings_subtitles_useSystemCaptions),
                        checked = state.subtitleMatchesDevice,
                        onCheckedChange = onSubtitleMatchesDeviceChanged,
                    )
                    SettingsToggleRow(
                        label = stringResource(CommonR.string.settings_subtitles_thisDeviceOnly),
                        checked = state.subtitleUsesDeviceOverride,
                        onCheckedChange = onSubtitleDeviceOverrideEnabledChanged,
                        caption = stringResource(
                            if (state.subtitleUsesDeviceOverride) {
                                CommonR.string.settings_subtitles_thisDeviceOnlyOnCaption
                            } else {
                                CommonR.string.settings_subtitles_thisDeviceOnlyOffCaption
                            },
                        ),
                    )
                    // Collapses manual style & brightness controls when Use system captions is On.
                    if (!state.subtitleMatchesDevice) {
                        TvSettingsSegmentedRow(
                            label = stringResource(CommonR.string.settings_subtitles_fontSize),
                            options = fontSizeOptions,
                            selected = appearance.fontSize,
                            onSelect = onSubtitleFontSizeChanged,
                        )
                        SettingsValueRow(
                            label = stringResource(CommonR.string.settings_subtitles_fontFamily),
                            value = TvSubtitleAppearanceOptions.fontFamilyLabel(appearance.fontFamily, appearanceLabels),
                            onClick = { activePicker = SubtitlePicker.FontFamily },
                        )
                        TvSettingsColorSwatchRow(
                            label = stringResource(CommonR.string.settings_subtitles_fontColor),
                            swatches = TvSubtitleAppearanceOptions.TEXT_COLOR_SWATCHES,
                            selectedHex = appearance.fontColor,
                            onOpenPicker = { activePicker = SubtitlePicker.FontColor },
                            caption = TvSubtitleAppearanceOptions.fontColorLabel(appearance.fontColor, appearanceLabels),
                        )
                        if (state.subtitleTextOpacitySupported) {
                            SettingsValueRow(
                                label = stringResource(CommonR.string.settings_subtitles_textOpacity),
                                value = stringResource(CommonR.string.settings_subtitles_percent, appearance.textOpacity),
                                onClick = { activePicker = SubtitlePicker.TextOpacity },
                            )
                        }
                        TvSettingsSegmentedRow(
                            label = stringResource(CommonR.string.settings_subtitles_backgroundStyle),
                            options = backgroundStyleOptions,
                            selected = appearance.backgroundStyle,
                            onSelect = onSubtitleBackgroundStyleChanged,
                        )
                        if (appearance.backgroundStyle == SubtitleBackgroundStylePreset.Box) {
                            SettingsValueRow(
                                label = stringResource(CommonR.string.settings_subtitles_backgroundOpacity),
                                value = stringResource(CommonR.string.settings_subtitles_percent, appearance.backgroundOpacity),
                                onClick = { activePicker = SubtitlePicker.BackgroundOpacity },
                            )
                            TvSettingsColorSwatchRow(
                                label = stringResource(CommonR.string.settings_subtitles_backgroundColor),
                                swatches = TvSubtitleAppearanceOptions.BACKGROUND_COLOR_SWATCHES,
                                selectedHex = appearance.backgroundColor,
                                onOpenPicker = { activePicker = SubtitlePicker.BackgroundColor },
                                caption = TvSubtitleAppearanceOptions.backgroundColorLabel(
                                    appearance.backgroundColor,
                                    appearanceLabels,
                                ),
                            )
                        }
                        SettingsToggleRow(
                            label = stringResource(CommonR.string.settings_subtitles_textOutline),
                            checked = appearance.textOutline,
                            onCheckedChange = onSubtitleTextOutlineChanged,
                        )
                        if (appearance.textOutline || appearance.backgroundStyle == SubtitleBackgroundStylePreset.Outline) {
                            TvSettingsColorSwatchRow(
                                label = stringResource(CommonR.string.settings_subtitles_outlineColor),
                                swatches = TvSubtitleAppearanceOptions.OUTLINE_COLOR_SWATCHES,
                                selectedHex = appearance.textOutlineColor,
                                onOpenPicker = { activePicker = SubtitlePicker.OutlineColor },
                                caption = TvSubtitleAppearanceOptions.outlineColorLabel(
                                    appearance.textOutlineColor,
                                    appearanceLabels,
                                ),
                            )
                        }
                        TvSettingsSegmentedRow(
                            label = stringResource(CommonR.string.settings_subtitles_position),
                            options = positionOptions,
                            selected = appearance.position,
                            onSelect = onSubtitlePositionChanged,
                        )
                        if (state.subtitleBrightnessSupported) {
                            TvSubtitleAppearanceOptions.BRIGHTNESS_RANGES.forEach { (range, label, _) ->
                                val currentPercent = state.subtitleBrightness.forRange(range)
                                SettingsValueRow(
                                    label = stringResource(label),
                                    value = stringResource(CommonR.string.settings_subtitles_percent, currentPercent),
                                    onClick = {
                                        brightnessPreviewRange = range
                                        activePicker = SubtitlePicker.brightness(range)
                                    },
                                    caption = stringResource(CommonR.string.settings_subtitles_brightnessFooter),
                                    modifier = Modifier.onFocusChanged {
                                        if (it.isFocused) brightnessPreviewRange = range
                                    },
                                )
                            }
                            if (state.subtitleBrightnessSaveFailed) {
                                SettingsFooterText(text = stringResource(CommonR.string.settings_subtitles_brightnessSaveFailed))
                            }
                        }
                        SettingsActionRow(
                            label = stringResource(CommonR.string.settings_subtitles_resetStyle),
                            onClick = { showResetConfirmation = true },
                            destructive = true,
                            caption = stringResource(CommonR.string.settings_subtitles_resetStyleMessage),
                        )
                    }
                }
            }
        }

        // Docked right live subtitle preview with SDR | HDR | Dolby Vision chips & luminance badge.
        TvDockedSubtitlePreviewPanel(
            appearance = state.effectiveSubtitleAppearance,
            brightness = previewBrightness,
            activeRange = brightnessPreviewRange,
            brightnessSupported = state.subtitleBrightnessSupported && !state.subtitleMatchesDevice,
            modifier = Modifier.width(248.dp),
        )
    }

    when (activePicker) {
        SubtitlePicker.Language -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_control_language),
            options = subtitleLanguages.map { PickerOption(it.first, it.second.text()) },
            selectedId = state.subtitleLanguage,
            onSelect = {
                declinedAlwaysOn = false
                onSubtitleLanguageChanged(it)
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.FallbackLanguage -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settingsManifest_playback_subtitle_fallback_language_label),
            options = subtitleFallbackLanguages.map { PickerOption(it.first, it.second.text()) },
            selectedId = state.subtitleFallbackLanguage,
            onSelect = { onSubtitleFallbackLanguageChanged(it); activePicker = null },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.AlwaysOnLanguage -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_chooseLanguageTitle),
            options = subtitleLanguages.filter { it.first.isNotEmpty() }.map { PickerOption(it.first, it.second.text()) },
            selectedId = "",
            onSelect = {
                declinedAlwaysOn = false
                onAlwaysOnWithLanguage(it)
                activePicker = null
            },
            onDismiss = {
                declinedAlwaysOn = true
                activePicker = null
            },
        )
        SubtitlePicker.FontFamily -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_fontFamily),
            options = TvSubtitleAppearanceOptions.fontFamilies(appearanceLabels).map { PickerOption(it.first, it.second) },
            selectedId = appearance.fontFamily,
            onSelect = { id ->
                TvSubtitleAppearanceOptions.fontFamilies(appearanceLabels).firstOrNull { it.first == id }?.let {
                    onSubtitleFontFamilyChanged(it.first)
                }
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.FontColor -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_fontColor),
            options = TvSubtitleAppearanceOptions.fontColors(appearanceLabels).map { PickerOption(it.first, it.second) },
            selectedId = appearance.fontColor.lowercase(),
            onSelect = { id ->
                onSubtitleFontColorChanged(id)
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.TextOpacity -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_textOpacity),
            options = TvSubtitleAppearanceOptions.percentOptions(
                TvSubtitleAppearanceOptions.TEXT_OPACITY_PERCENT_STEPS,
                appearance.textOpacity,
            ).map { PickerOption(it.toString(), stringResource(CommonR.string.settings_subtitles_percent, it)) },
            selectedId = appearance.textOpacity.toString(),
            onSelect = { id ->
                id.toIntOrNull()?.let { onSubtitleTextOpacityChanged(it) }
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.OutlineColor -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_outlineColor),
            options = TvSubtitleAppearanceOptions.outlineColors(appearanceLabels).map { PickerOption(it.first, it.second) },
            selectedId = appearance.textOutlineColor.lowercase(),
            onSelect = { id ->
                onSubtitleTextOutlineColorChanged(id)
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.BackgroundOpacity -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_backgroundOpacity),
            options = TvSubtitleAppearanceOptions.percentOptions(
                TvSubtitleAppearanceOptions.OPACITY_PERCENT_STEPS,
                appearance.backgroundOpacity,
            ).map { PickerOption(it.toString(), stringResource(CommonR.string.settings_subtitles_percent, it)) },
            selectedId = appearance.backgroundOpacity.toString(),
            onSelect = { id ->
                id.toIntOrNull()?.let { onSubtitleBackgroundOpacityChanged(it) }
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.BackgroundColor -> TvSettingsPickerSheet(
            title = stringResource(CommonR.string.settings_subtitles_backgroundColor),
            options = TvSubtitleAppearanceOptions.backgroundColors(appearanceLabels).map { PickerOption(it.first, it.second) },
            selectedId = appearance.backgroundColor.lowercase(),
            onSelect = { id ->
                onSubtitleBackgroundColorChanged(id)
                activePicker = null
            },
            onDismiss = { activePicker = null },
        )
        SubtitlePicker.BrightnessSdr,
        SubtitlePicker.BrightnessHdr,
        SubtitlePicker.BrightnessDolbyVision -> {
            val picker = activePicker!!
            val (range, label, _) = TvSubtitleAppearanceOptions.BRIGHTNESS_RANGES.first { it.first == picker.brightnessRange }
            val current = state.subtitleBrightness.forRange(range)
            TvSettingsPickerSheet(
                title = stringResource(label),
                options = TvSubtitleAppearanceOptions.percentOptions(
                    TvSubtitleAppearanceOptions.BRIGHTNESS_PERCENT_STEPS,
                    current,
                ).reversed().map { PickerOption(it.toString(), stringResource(CommonR.string.settings_subtitles_percent, it)) },
                selectedId = current.toString(),
                onSelect = { id ->
                    id.toIntOrNull()?.let { onBrightnessChanged(range, it) }
                    activePicker = null
                },
                onDismiss = { activePicker = null },
            )
        }
        null -> Unit
    }

    if (showResetConfirmation) {
        TvSettingsConfirmDialog(
            title = stringResource(CommonR.string.settings_subtitles_resetStyleTitle),
            message = stringResource(CommonR.string.settings_subtitles_resetStyleMessage),
            confirmLabel = stringResource(CommonR.string.settings_subtitles_resetConfirm),
            onConfirm = {
                showResetConfirmation = false
                onResetSubtitleStyle()
            },
            onDismiss = { showResetConfirmation = false },
        )
    }
}

@Composable
private fun TvDockedSubtitlePreviewPanel(
    appearance: SubtitleAppearance,
    brightness: Int,
    activeRange: SubtitleDynamicRange,
    brightnessSupported: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .padding(top = 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(TheatreGlassColors.Glass)
            .border(1.dp, TheatreGlassColors.GlassBorder, RoundedCornerShape(12.dp))
            .drawBehind {
                drawLine(
                    color = TheatreGlassColors.TopSpecular,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TvSubtitleAppearanceOptions.BRIGHTNESS_RANGES.forEach { (range, _, shortLabel) ->
                    val isSelected = range == activeRange
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (isSelected) TheatreGlassColors.PillSelected else TheatreGlassColors.PillTrack,
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(shortLabel),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 14.sp),
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) TheatreGlassColors.PrimaryText else TheatreGlassColors.SecondaryText,
                        )
                    }
                }
            }
            if (brightnessSupported) {
                Text(
                    text = stringResource(CommonR.string.settings_subtitles_percent, brightness),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 14.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = TheatreGlassColors.SecondaryText,
                )
            }
        }
        TvSettingsSubtitlePreview(
            appearance = appearance,
            brightness = brightness,
        )
    }
}

@Composable
private fun TvSettingsSubtitlePreview(
    appearance: SubtitleAppearance,
    brightness: Int = 100,
) {
    val safe = appearance.sanitized()
    val previewText = stringResource(CommonR.string.settings_subtitles_preview)
    val alignment = when (safe.position) {
        SubtitlePositionPreset.Top -> Alignment.TopCenter
        SubtitlePositionPreset.LowerThird -> Alignment.BottomCenter
        SubtitlePositionPreset.Bottom -> Alignment.BottomCenter
    }
    val bottomPadding = if (safe.position == SubtitlePositionPreset.LowerThird) 24.dp else 8.dp
    val fontFamily = ArabicSubtitleTypeface.previewFontFamily(LocalContext.current, safe.fontFamily, previewText)
    val fontSize = (safe.fontSize.pointSize * 0.34).sp
    val foreground = settingsHexColor(safe.fontColor).copy(
        alpha = TvSubtitleAppearanceOptions.previewOpacityAlpha(safe.textOpacity, floor = 1),
    ).withSubtitleBrightness(brightness)
    val outline = settingsHexColor(safe.textOutlineColor).withSubtitleBrightness(brightness)
    val showOutline = safe.textOutline || safe.backgroundStyle == SubtitleBackgroundStylePreset.Outline
    val boxColor = settingsHexColor(safe.backgroundColor).copy(
        alpha = if (safe.backgroundStyle == SubtitleBackgroundStylePreset.Box) {
            TvSubtitleAppearanceOptions.previewOpacityAlpha(safe.backgroundOpacity, floor = 0)
        } else {
            0f
        },
    ).withSubtitleBrightness(brightness)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(132.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF3E4452), Color(0xFF14161D), Color(0xFF0A0B0F)),
                ),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = alignment,
    ) {
        Box(
            modifier = Modifier
                .padding(bottom = bottomPadding)
                .clip(RoundedCornerShape(3.dp))
                .background(boxColor)
                .padding(
                    horizontal = if (safe.backgroundStyle == SubtitleBackgroundStylePreset.Box) 7.dp else 0.dp,
                    vertical = if (safe.backgroundStyle == SubtitleBackgroundStylePreset.Box) 2.dp else 0.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (showOutline) {
                listOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1).forEach { (x, y) ->
                    Text(
                        text = previewText,
                        color = outline,
                        fontFamily = fontFamily,
                        fontSize = fontSize,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.offset(x.dp, y.dp),
                    )
                }
            }
            Text(
                text = previewText,
                color = foreground,
                fontFamily = fontFamily,
                fontSize = fontSize,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
        }
    }
}

// =============================================================================
// 5. Account & Server
// =============================================================================

@Composable
private fun TvAccountServerSettingsPane(
    state: TvSettingsViewModel.UiState,
    firstFocusRequester: FocusRequester,
    onManageServers: () -> Unit,
) {
    TvSettingsPaneList {
        item {
            SettingsGroup(title = stringResource(CommonR.string.settings_activeServer_title)) {
                SettingsInfoRow(
                    label = stringResource(CommonR.string.settings_activeServer_server),
                    value = state.serverName.ifBlank { stringResource(CommonR.string.settings_activeServer_notConfigured) },
                )
                if (state.serverUrl.isNotBlank() && state.serverName != state.serverUrl) {
                    SettingsInfoRow(
                        label = stringResource(CommonR.string.settings_activeServer_address),
                        value = state.serverUrl,
                        singleLine = false,
                    )
                }
                SettingsActionRow(
                    label = stringResource(CommonR.string.accounts_title),
                    onClick = onManageServers,
                    caption = stringResource(CommonR.string.servers_accounts_blurb),
                    focusRequester = firstFocusRequester,
                )
            }
        }
    }
}

// =============================================================================
// Helpers & Pickers
// =============================================================================

private fun settingsHexColor(value: String): Color = runCatching {
    val normalized = value.trim().removePrefix("#")
    Color(0xFF000000.toInt() or (normalized.toLong(16).toInt() and 0x00FFFFFF))
}.getOrElse { Color.White }

@Composable
private fun accountSubtitle(state: TvSettingsViewModel.UiState): String {
    val role = state.user?.role?.trim().orEmpty()
    if (role.equals("admin", ignoreCase = true)) return stringResource(CommonR.string.settings_account_administrator)
    return state.user?.username?.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.settings_account_signedIn)
}

private enum class PlaybackPicker {
    Resolution,
    MaxBitrate,
    LiveBuffer,
    AudioLanguage,
    PassOutThreshold,
}

@StringRes
private fun introSkipModeLabel(mode: IntroSkipMode): Int = when (mode) {
    IntroSkipMode.NEVER -> CommonR.string.settings_introSkip_never
    IntroSkipMode.ASK -> CommonR.string.settings_introSkip_ask
    IntroSkipMode.ALWAYS -> CommonR.string.settings_introSkip_always
}

private enum class SubtitlePicker {
    Language,
    FallbackLanguage,
    AlwaysOnLanguage,
    FontFamily,
    FontColor,
    TextOpacity,
    OutlineColor,
    BackgroundOpacity,
    BackgroundColor,
    BrightnessSdr,
    BrightnessHdr,
    BrightnessDolbyVision,
    ;

    val brightnessRange: SubtitleDynamicRange?
        get() = when (this) {
            BrightnessSdr -> SubtitleDynamicRange.Sdr
            BrightnessHdr -> SubtitleDynamicRange.Hdr
            BrightnessDolbyVision -> SubtitleDynamicRange.DolbyVision
            else -> null
        }

    companion object {
        fun brightness(range: SubtitleDynamicRange): SubtitlePicker = when (range) {
            SubtitleDynamicRange.Sdr -> BrightnessSdr
            SubtitleDynamicRange.Hdr -> BrightnessHdr
            SubtitleDynamicRange.DolbyVision -> BrightnessDolbyVision
        }
    }
}

data class PickerOption(val id: String, val label: String, val detail: String? = null)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvSettingsPickerSheet(
    title: String,
    options: List<PickerOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)

    val initialFocus = remember { FocusRequester() }
    val selectedIndex = options.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    var targetHasFocus by remember { mutableStateOf(false) }
    val focusTargetIndex = if (options.isEmpty()) -1 else selectedIndex
    val listState: LazyListState = rememberLazyListState()

    LaunchedEffect(title, selectedId) {
        if (focusTargetIndex >= 0) {
            runCatching { listState.scrollToItem(focusTargetIndex) }
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = initialFocus::requestFocus,
                isFocused = { targetHasFocus },
            )
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.88f)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .width(380.dp)
                    .heightIn(max = 460.dp)
                    .tvDialogSurface(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 14.dp, top = 16.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.displaySmall.copy(fontSize = 21.sp, lineHeight = 25.sp),
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                        Text(
                            text = stringResource(CommonR.string.settings_picker_chooseOption),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                            color = Color.White.copy(alpha = 0.6f),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.055f))
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Undo,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.6f),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = stringResource(CommonR.string.settings_picker_backToClose),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                            color = Color.White.copy(alpha = 0.6f),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(TheatreGlassColors.Divider),
                )
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(options, key = { it.id }) { option ->
                        val isFocusTarget = option.id == (options.getOrNull(focusTargetIndex)?.id)
                        TvSettingsPickerOptionRow(
                            option = option,
                            selected = option.id == selectedId,
                            onClick = { onSelect(option.id) },
                            modifier = if (isFocusTarget) {
                                Modifier
                                    .focusRequester(initialFocus)
                                    .onFocusChanged { targetHasFocus = it.isFocused }
                            } else {
                                Modifier
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSettingsPickerOptionRow(
    option: PickerOption,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val foreground = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText

    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TheatreGlassColors.RailSelected else TheatreGlassColors.TvRowResting,
            contentColor = TheatreGlassColors.PrimaryText,
            focusedContainerColor = TheatreGlassColors.TvRowFocused,
            focusedContentColor = TheatreGlassColors.TvRowFocusedContent,
            pressedContainerColor = TheatreGlassColors.TvRowFocused,
            pressedContentColor = TheatreGlassColors.TvRowFocusedContent,
        ),
        border = invertedRowBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = modifier
            .fillMaxWidth()
            .semantics { this.selected = selected },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = RowHeight)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = option.label,
                    style = SettingsRowTextStyle(),
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = foreground,
                )
                option.detail?.let { detail ->
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                        color = foreground.copy(alpha = 0.72f),
                    )
                }
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = foreground,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun TvSettingsConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
) {
    TvDialog(
        title = title,
        message = message,
        onDismissRequest = onDismiss,
        actions = listOf(
            TvDialogAction(label = stringResource(CommonR.string.common_cancel), onClick = onDismiss),
            TvDialogAction(
                label = confirmLabel,
                onClick = onConfirm,
                style = if (destructive) TvDialogActionStyle.Destructive else TvDialogActionStyle.Primary,
            ),
        ),
    )
}

// =============================================================================
// Theatre Glass TV Row Primitives
// =============================================================================

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SettingsGroup(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(SettingsGroupRowSpacing)) {
        Text(
            text = title.displayUppercase(),
            style = SettingsGroupHeaderStyle(),
            color = TheatreGlassColors.SecondaryText,
            modifier = Modifier.padding(start = 10.dp, top = 6.dp, bottom = 2.dp),
        )
        content()
    }
}

@Composable
internal fun TvSettingsStatusBanner(
    text: String,
    isWarning: Boolean = true,
) {
    val accent = if (isWarning) TheatreGlassColors.Warning else TheatreGlassColors.SecondaryText
    Box(
        modifier = Modifier
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .clip(RowShape)
            .background(accent.copy(alpha = 0.14f))
            .border(1.dp, accent.copy(alpha = 0.32f), RowShape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
            color = TheatreGlassColors.PrimaryText,
        )
    }
}

@Composable
private fun TvSettingsCustomBadge(isFocused: Boolean) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(
                if (isFocused) {
                    TheatreGlassColors.TvRowFocusedContent.copy(alpha = 0.12f)
                } else {
                    TheatreGlassColors.CustomBadgeBackground
                },
            )
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = stringResource(CommonR.string.settings_playback_customBadge),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 14.sp, lineHeight = 16.sp),
            fontWeight = FontWeight.Medium,
            color = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.SecondaryText,
        )
    }
}

/**
 * Green `#30D158` pill switch for Android TV rows (unified across Phone,
 * Tablet, and TV — stays `#30D158` when ON even on the `#F4F4F7` focused platter).
 */
@Composable
private fun TvGreenSwitch(
    checked: Boolean,
    isFocused: Boolean,
) {
    val trackColor = when {
        checked -> TheatreGlassColors.SwitchOn
        isFocused -> TheatreGlassColors.SwitchOffOnFocusedPlatter
        else -> TheatreGlassColors.SwitchOff
    }
    Box(
        modifier = Modifier
            .width(40.dp)
            .height(22.dp)
            .clip(CircleShape)
            .background(trackColor)
            .padding(2.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

@Composable
internal fun SettingsGroupHeaderStyle() =
    MaterialTheme.typography.labelMedium.copy(
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 1.sp,
        fontWeight = FontWeight.SemiBold,
    )

@Composable
private fun SettingsRowTextStyle() =
    MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 20.sp)

@Composable
private fun PillTextStyle() =
    MaterialTheme.typography.labelSmall.copy(fontSize = 14.sp, lineHeight = 16.sp)

private val RowShape = RoundedCornerShape(9.dp)
private val RowMaxWidth = 560.dp

internal val SettingsGroupRowSpacing = 4.dp
private val RowHeight = 40.dp
private val RailRowHeight = 48.dp

/** Unified Theatre Glass deep cinema canvas (`#060608`). */
internal val SettingsBackground = TheatreGlassColors.Canvas

private val DestructiveRedOnPlatter = Color(0xFFB00020)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SettingsAccountRow(
    name: String,
    subtitle: String,
    avatar: ProfileAvatarRef,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val foreground = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText
    val avatarImage = rememberProfileAvatarImage(avatar)
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = TheatreGlassColors.Glass,
            contentColor = TheatreGlassColors.PrimaryText,
            focusedContainerColor = TheatreGlassColors.TvRowFocused,
            focusedContentColor = TheatreGlassColors.TvRowFocusedContent,
            pressedContainerColor = TheatreGlassColors.TvRowFocused,
            pressedContentColor = TheatreGlassColors.TvRowFocusedContent,
        ),
        border = invertedRowBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = (focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                if (avatarImage != null) {
                    ThumbhashImage(
                        url = avatarImage.url,
                        thumbhash = null,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        transparent = true,
                        cacheKey = avatarImage.cacheKey,
                        onError = avatarImage.onLoadFailed,
                    )
                } else {
                    Text(
                        text = profileAvatarDisplayText(avatar, name),
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                        color = foreground,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    color = foreground.copy(alpha = 0.62f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = foreground.copy(alpha = 0.5f),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/** Shows [caption] in the bottom bar while the row has focus, and follows it when it changes there. */
@Composable
private fun ReportRowCaption(isFocused: Boolean, caption: String?) {
    val reportCaption = LocalTvSettingsCaptionReporter.current
    LaunchedEffect(isFocused, caption) {
        if (isFocused) reportCaption(caption)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SettingsValueRow(
    label: String,
    value: String,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    enabled: Boolean = true,
    overridden: Boolean = false,
    caption: String? = null,
    /** A second line under the label, for text too long to sit beside it. */
    supportingText: String? = null,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val reportDetailFocus = LocalSettingsDetailFocusReporter.current
    ReportRowCaption(isFocused, caption)
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = invertedRowColors(),
        border = invertedRowBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .heightIn(min = RowHeight)
            // A disabled TV Surface still takes focus.
            .focusProperties { canFocus = enabled }
            .onFocusChanged {
                if (it.isFocused) {
                    reportDetailFocus(true)
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = RowHeight)
                .padding(horizontal = 12.dp, vertical = if (supportingText == null) 0.dp else 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = label,
                        style = SettingsRowTextStyle(),
                        color = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (overridden) TvSettingsCustomBadge(isFocused = isFocused)
                }
                supportingText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                        color = (if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText)
                            .copy(alpha = 0.68f),
                    )
                }
            }
            SettingsRowValue(value = value, isFocused = isFocused)
        }
    }
}

/** The current value and the arrow at the end of a row that opens something. */
@Composable
private fun RowScope.SettingsRowValue(value: String, isFocused: Boolean) {
    val color = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText
    if (value.isNotBlank()) {
        Text(
            text = value,
            style = SettingsRowTextStyle(),
            color = color.copy(alpha = 0.68f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Icon(
        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = color.copy(alpha = 0.55f),
        modifier = Modifier.size(14.dp),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SettingsActionRow(
    label: String,
    onClick: () -> Unit,
    destructive: Boolean = false,
    focusRequester: FocusRequester? = null,
    enabled: Boolean = true,
    caption: String? = null,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val reportDetailFocus = LocalSettingsDetailFocusReporter.current
    ReportRowCaption(isFocused, caption)
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = invertedRowColors(),
        border = invertedRowBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .height(RowHeight)
            .onFocusChanged {
                if (it.isFocused) {
                    reportDetailFocus(true)
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = SettingsRowTextStyle(),
                color = when {
                    isFocused && destructive -> DestructiveRedOnPlatter
                    isFocused -> TheatreGlassColors.TvRowFocusedContent
                    destructive -> TheatreGlassColors.Danger
                    else -> TheatreGlassColors.PrimaryText
                },
                modifier = Modifier.weight(1f),
            )
            if (!destructive) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = (if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText)
                        .copy(alpha = 0.55f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    focusRequester: FocusRequester? = null,
    enabled: Boolean = true,
    overridden: Boolean = false,
    caption: String? = null,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val reportDetailFocus = LocalSettingsDetailFocusReporter.current
    ReportRowCaption(isFocused, caption)
    Surface(
        onClick = { onCheckedChange(!checked) },
        enabled = enabled,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = invertedRowColors(),
        border = invertedRowBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .height(RowHeight)
            .onFocusChanged {
                if (it.isFocused) {
                    reportDetailFocus(true)
                }
            }
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = label,
                    style = SettingsRowTextStyle(),
                    color = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (overridden) TvSettingsCustomBadge(isFocused = isFocused)
            }
            TvGreenSwitch(checked = checked, isFocused = isFocused)
        }
    }
}

/**
 * Inline segmented pill row for 2–5 option controls on TV. OK cycles through
 * the pills. Left and Right never change the value, so Left always returns to
 * the category list, as on every other row.
 *
 * Pills take their width first, so in most languages some row had little or no
 * room for its [label]. A row that doesn't fit shows the current option
 * instead, and OK opens the list. [overridden] is null for a row that never
 * shows the Custom badge; any other row keeps room for it, so it doesn't change
 * kind when the badge appears. OK passes over [passOver], which only the list
 * still offers.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun <T> TvSettingsSegmentedRow(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    focusRequester: FocusRequester? = null,
    overridden: Boolean? = null,
    caption: String? = null,
    passOver: T? = null,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val reportDetailFocus = LocalSettingsDetailFocusReporter.current
    ReportRowCaption(isFocused, caption)
    val selectedIndex = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)

    val currentValue = options.firstOrNull { it.first == selected }?.second.orEmpty()
    var choosing by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier = Modifier.widthIn(max = RowMaxWidth).fillMaxWidth()) {
        val showsPills = pillsFitBeside(label, options.map { it.second }, keepsBadgeRoom = overridden != null, maxWidth)
        Surface(
            onClick = {
                if (!showsPills) {
                    choosing = true
                } else if (options.isNotEmpty()) {
                    val next = options[(selectedIndex + 1) % options.size].first
                    onSelect(if (next == passOver) options[(selectedIndex + 2) % options.size].first else next)
                }
            },
            interactionSource = interactionSource,
            shape = ClickableSurfaceDefaults.shape(shape = RowShape),
            colors = invertedRowColors(),
            border = invertedRowBorder(),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
            modifier = modifier
                .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { if (showsPills) stateDescription = currentValue }
                .onFocusChanged {
                    if (it.isFocused) {
                        reportDetailFocus(true)
                    }
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = RowHeight)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = label,
                        style = SettingsRowTextStyle(),
                        color = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText,
                        maxLines = if (showsPills) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (overridden == true) TvSettingsCustomBadge(isFocused = isFocused)
                }
                if (showsPills) {
                    SettingsPills(options = options, selected = selected, isFocused = isFocused)
                } else {
                    SettingsRowValue(value = currentValue, isFocused = isFocused)
                }
            }
        }
    }
    if (choosing) {
        TvSettingsPickerSheet(
            title = label,
            options = options.mapIndexed { index, (_, optionLabel) -> PickerOption(index.toString(), optionLabel) },
            selectedId = selectedIndex.toString(),
            onSelect = { id ->
                onSelect(options[id.toInt()].first)
                choosing = false
            },
            onDismiss = { choosing = false },
        )
    }
}

@Composable
private fun <T> SettingsPills(options: List<Pair<T, String>>, selected: T, isFocused: Boolean) {
    Row(
        modifier = Modifier.clearAndSetSemantics { }
            .clip(RoundedCornerShape(7.dp))
            .background(
                if (isFocused) {
                    TheatreGlassColors.TvRowFocusedContent.copy(alpha = 0.09f)
                } else {
                    TheatreGlassColors.PillTrack
                },
            )
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { (value, optionLabel) ->
            val active = value == selected
            val pillBg = when {
                active && isFocused -> TheatreGlassColors.TvRowFocusedContent
                active -> TheatreGlassColors.PillSelected
                else -> Color.Transparent
            }
            val pillText = when {
                active && isFocused -> TheatreGlassColors.TvRowFocused
                active -> TheatreGlassColors.PrimaryText
                isFocused -> TheatreGlassColors.TvRowFocusedContent.copy(alpha = 0.72f)
                else -> TheatreGlassColors.SecondaryText
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(pillBg)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = optionLabel,
                    style = PillTextStyle(),
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = pillText,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Whether a row [rowWidth] wide has room for its whole [label] and all its pills. */
@Composable
private fun pillsFitBeside(label: String, options: List<String>, keepsBadgeRoom: Boolean, rowWidth: Dp): Boolean {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelStyle = SettingsRowTextStyle()
    val pillStyle = PillTextStyle().copy(fontWeight = FontWeight.SemiBold)
    val badge = stringResource(CommonR.string.settings_playback_customBadge).takeIf { keepsBadgeRoom }
    return remember(label, options, badge, rowWidth, density, labelStyle, pillStyle) {
        fun width(text: String, style: TextStyle) =
            with(density) { measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() }
        // The paddings and gaps of the row, its badge and its pills below.
        val labelWidth = width(label, labelStyle) + (badge?.let { width(it, pillStyle) + 20.dp } ?: 0.dp)
        val pillsWidth = options.fold(4.dp) { sum, option -> sum + width(option, pillStyle) + 18.dp }
        labelWidth + 8.dp + pillsWidth + 24.dp <= rowWidth
    }
}

/** Inline subtitle color swatch row on TV; OK opens the full named color picker sheet. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSettingsColorSwatchRow(
    label: String,
    swatches: List<String>,
    selectedHex: String,
    onOpenPicker: () -> Unit,
    caption: String? = null,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val reportDetailFocus = LocalSettingsDetailFocusReporter.current
    ReportRowCaption(isFocused, caption)

    val currentValue = caption ?: selectedHex
    Surface(
        onClick = onOpenPicker,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = RowShape),
        colors = invertedRowColors(),
        border = invertedRowBorder(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = modifier
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .height(RowHeight)
            .semantics(mergeDescendants = true) { stateDescription = currentValue }
            .onFocusChanged {
                if (it.isFocused) {
                    reportDetailFocus(true)
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = label,
                style = SettingsRowTextStyle(),
                color = if (isFocused) TheatreGlassColors.TvRowFocusedContent else TheatreGlassColors.PrimaryText,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.clearAndSetSemantics { },
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                swatches.forEach { hex ->
                    val isSelected = hex.equals("#" + selectedHex.removePrefix("#"), ignoreCase = true)
                    val ringColor = when {
                        isSelected && isFocused -> TheatreGlassColors.TvRowFocusedContent
                        isSelected -> Color.White
                        isFocused -> TheatreGlassColors.TvRowFocusedContent.copy(alpha = 0.25f)
                        else -> Color.White.copy(alpha = 0.25f)
                    }
                    Box(
                        modifier = Modifier
                            .size(if (isSelected) 20.dp else 16.dp)
                            .clip(CircleShape)
                            .border(if (isSelected) 2.dp else 1.dp, ringColor, CircleShape)
                            .padding(if (isSelected) 2.dp else 0.dp)
                            .clip(CircleShape)
                            .background(settingsHexColor(hex)),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun SettingsInfoRow(label: String, value: String, singleLine: Boolean = true) {
    Row(
        modifier = Modifier
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .let { if (singleLine) it.height(RowHeight) else it.heightIn(min = RowHeight) }
            .clip(RowShape)
            .background(TheatreGlassColors.TvRowResting)
            .border(1.dp, TheatreGlassColors.GlassBorder, RowShape)
            .padding(horizontal = 12.dp, vertical = if (singleLine) 0.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = SettingsRowTextStyle(),
            color = TheatreGlassColors.PrimaryText,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = SettingsRowTextStyle(),
            color = TheatreGlassColors.SecondaryText,
            maxLines = if (singleLine) 1 else 3,
            overflow = TextOverflow.Ellipsis,
            textAlign = LocalLayoutDirection.current.endTextAlign,
            modifier = Modifier.weight(2f),
        )
    }
}

/** Non-focusable helper note inside settings groups (errors, disclosures, Accounts). */
@Composable
internal fun SettingsFooterText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
        color = TheatreGlassColors.SecondaryText,
        modifier = modifier
            .widthIn(max = RowMaxWidth)
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun invertedRowColors() = ClickableSurfaceDefaults.colors(
    containerColor = TheatreGlassColors.TvRowResting,
    contentColor = TheatreGlassColors.PrimaryText,
    focusedContainerColor = TheatreGlassColors.TvRowFocused,
    focusedContentColor = TheatreGlassColors.TvRowFocusedContent,
    pressedContainerColor = TheatreGlassColors.TvRowFocused,
    pressedContentColor = TheatreGlassColors.TvRowFocusedContent,
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun invertedRowBorder() = ClickableSurfaceDefaults.border(
    border = Border(BorderStroke(1.dp, TheatreGlassColors.GlassBorder), shape = RowShape),
    focusedBorder = Border.None,
    pressedBorder = Border.None,
)

// =============================================================================
// Option Data + Formatting
// =============================================================================

private val PassOutThresholdOptions = listOf(0, 2, 3, 4, 5)

@Composable
private fun passOutThresholdLabel(count: Int): String =
    if (count <= 0) stringResource(CommonR.string.settings_off) else "$count"
