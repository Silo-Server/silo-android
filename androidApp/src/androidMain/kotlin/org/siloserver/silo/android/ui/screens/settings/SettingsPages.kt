package org.siloserver.silo.android.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.downloads.DownloadStorage
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.BuildConfig
import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.downloads.DownloadsViewModel
import org.siloserver.silo.android.ui.screens.home.HomeSectionsEditor
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsConfirmAlwaysDialog
import org.siloserver.silo.android.ui.screens.settings.diagnostics.DiagnosticsViewModel
import org.siloserver.silo.android.ui.screens.settings.diagnostics.diagnosticsSettingsSections
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.diagnostics.DiagnosticsConsentMode
import org.siloserver.silo.common.i18n.AppLanguageStore
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.network.clientVersionLabel
import org.siloserver.silo.common.profiles.ProfileLaunchBehavior
import org.siloserver.silo.common.profiles.ProfileLaunchPreferences
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.common.settings.UseProfileSettingsCopy
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.common.settings.effectiveSubtitleBrightness
import org.siloserver.silo.common.settings.profileLaunchDescription
import org.siloserver.silo.common.settings.SettingsPage
import org.siloserver.silo.common.settings.profileLaunchTitle
import org.siloserver.silo.common.settings.shownIn
import org.siloserver.silo.common.settings.text
import org.siloserver.silo.common.ui.rememberNotInterestedAvailable
import org.siloserver.silo.common.ui.settings.SettingsAcknowledgements
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas
import org.siloserver.silo.common.watchparty.WatchPartyExperiment
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.model.settings.LanguageOptions
import org.siloserver.silo.model.settings.SeekMedia
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.watchtogether.RoomSession

/**
 * Shared Theatre Glass Settings page scaffold for pushed Phone sub-pages.
 * Uses the same Silo blue background as the Settings overview.
 */
@Composable
internal fun SettingsPageScaffold(
    title: String,
    onBackClick: () -> Unit,
    stickyHeader: (@Composable () -> Unit)? = null,
    itemGap: Dp = SettingsDimens.sectionGap,
    content: LazyListScope.() -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .theatreGlassCanvas(),
    ) {
        Scaffold(
            topBar = {
                SiloTopBar(
                    title = title,
                    onBackClick = onBackClick,
                    containerColor = Color.Transparent,
                    centerTitle = true,
                )
            },
            containerColor = Color.Transparent,
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                if (stickyHeader != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = SettingsDimens.pageGutter,
                                end = SettingsDimens.pageGutter,
                                top = 4.dp,
                                bottom = 10.dp,
                            ),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Box(Modifier.widthIn(max = SettingsDimens.pageMaxWidth)) { stickyHeader() }
                    }
                }
                SettingsPageColumn(
                    state = rememberDetailListState(),
                    modifier = Modifier.weight(1f),
                    topPadding = if (stickyHeader != null) 4.dp else SettingsDimens.pageTopPadding,
                    itemGap = itemGap,
                    content = content,
                )
            }
        }
    }
}

// =============================================================================
// 1. General
// =============================================================================

@Composable
fun SettingsGeneralRoute(viewModel: SettingsViewModel, onBackClick: () -> Unit, onOpenNotInterested: () -> Unit) {
    SettingsGeneralHost(
        viewModel = viewModel,
        onOpenNotInterested = onOpenNotInterested,
        inPane = false,
        title = stringResource(CommonR.string.settings_category_general),
        onBackClick = onBackClick,
    )
}

@Composable
internal fun SettingsGeneralPane(viewModel: SettingsViewModel, onOpenNotInterested: () -> Unit) {
    SettingsGeneralHost(
        viewModel = viewModel,
        onOpenNotInterested = onOpenNotInterested,
        inPane = true,
        title = stringResource(CommonR.string.settings_category_general),
        onBackClick = {},
    )
}

@Composable
private fun SettingsGeneralHost(
    viewModel: SettingsViewModel,
    onOpenNotInterested: () -> Unit,
    inPane: Boolean,
    title: String,
    onBackClick: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val appLanguageStore: AppLanguageStore = koinInject()
    val profileLaunchPreferences: ProfileLaunchPreferences = koinInject()
    val launchState by profileLaunchPreferences.state.collectAsState()
    val watchPartyExperiment: WatchPartyExperiment = koinInject()
    val watchPartyEnabled by watchPartyExperiment.enabled.collectAsState()
    val roomSession: RoomSession = koinInject()
    val settingsScope = rememberCoroutineScope()
    var confirmDisableWatchParty by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(appLanguageStore) { appLanguageStore.refresh() }
    val notInterestedAvailable = rememberNotInterestedAvailable(koinInject())

    val metadataLanguageAvailable =
        state.settingsAvailability != ProfileSettingsController.Availability.UNAVAILABLE
    val metadataLanguageOptions = remember(state.metadataLanguage, state.metadataLanguageSuggestions) {
        LanguageOptions.options(
            key = SettingKeys.CATALOG_METADATA_LANGUAGE,
            currentValue = state.metadataLanguage,
            runtimeValues = state.metadataLanguageSuggestions,
        )
    }

    val body: LazyListScope.() -> Unit = {
        // Startup
        item(key = "startup") {
            UnsavedSettingsCard(SettingsPage.General, state, viewModel)
            val behaviors = ProfileLaunchBehavior.entries
            SettingsSection(
                title = stringResource(CommonR.string.settings_section_startup),
                footer = stringResource(
                    profileLaunchDescription(
                        launchState.behavior,
                        CommonR.string.settings_profileLaunch_automatic_detailPhone,
                    ),
                ),
            ) {
                SettingsIndexedDropdownRow(
                    label = stringResource(CommonR.string.settings_control_profileSelection),
                    value = stringResource(profileLaunchTitle(launchState.behavior)),
                    options = behaviors.map { stringResource(profileLaunchTitle(it)) },
                    selectedIndex = behaviors.indexOf(launchState.behavior),
                    onIndexSelected = { profileLaunchPreferences.setBehavior(behaviors[it]) },
                    showDivider = false,
                )
            }
        }

        // Languages (App language + localization-gated Metadata language, NOT AI-only per gpt-10)
        item(key = "languages") {
            val appLangState by appLanguageStore.state.collectAsState()
            if (appLangState.supported || metadataLanguageAvailable) {
                SettingsSection(title = stringResource(CommonR.string.settings_section_languages)) {
                    val showedAppLang = AppLanguageSettingsRow(
                        store = appLanguageStore,
                        showDivider = false,
                    )
                    if (metadataLanguageAvailable) {
                        val metadataValue = LanguageOptions.label(
                            state.metadataLanguage,
                            SettingKeys.CATALOG_METADATA_LANGUAGE,
                        )
                        val metadataLabels = metadataLanguageOptions.map { it.second }
                        SettingsIndexedDropdownRow(
                            label = stringResource(CommonR.string.settings_control_metadataLanguage),
                            description = stringResource(CommonR.string.settings_general_metadataLanguageFooter),
                            value = metadataValue.text(),
                            options = metadataLabels.map { it.text() },
                            selectedIndex = metadataLabels.indexOf(metadataValue),
                            onIndexSelected = { viewModel.setMetadataLanguage(metadataLanguageOptions[it].first) },
                            showDivider = showedAppLang,
                        )
                    }
                }
            }
        }

        // Features (Audiobooks default On + Watch Party default On, graduated from Experimental)
        item(key = "features") {
            SettingsSection(title = stringResource(CommonR.string.settings_section_features)) {
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.settings_general_audiobooksTitle),
                    description = stringResource(CommonR.string.settings_general_audiobooksSubtitle),
                    checked = state.showAudiobooks,
                    onCheckedChange = viewModel::setShowAudiobooks,
                    showDivider = false,
                )
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.settings_general_watchPartyTitle),
                    description = stringResource(CommonR.string.settings_general_watchPartySubtitle),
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
                )
            }
        }

        // Titles marked Not Interested (server-gated)
        if (notInterestedAvailable) {
            item(key = "not-interested") {
                SettingsSectionCard {
                    SettingsNavigationRow(
                        label = stringResource(CommonR.string.settings_notInterested_title),
                        description = stringResource(CommonR.string.settings_notInterested_description),
                        showDivider = false,
                        onClick = onOpenNotInterested,
                    )
                }
            }
        }

        // Notifications (server-gated)
        if (state.notificationsAvailable) {
            item(key = "notifications") {
                SettingsSection(title = stringResource(CommonR.string.settings_notifications_title)) {
                    SettingsSwitchRow(
                        label = stringResource(CommonR.string.settings_notifications_inApp),
                        checked = state.notificationsEnabled,
                        onCheckedChange = viewModel::setNotificationsEnabled,
                        showDivider = false,
                    )
                    if (state.notificationsEnabled) {
                        SettingsSwitchRow(
                            label = stringResource(CommonR.string.home_section_nextUp),
                            description = stringResource(CommonR.string.settings_notifications_nextUpFooter),
                            checked = state.notifyNextUp,
                            onCheckedChange = viewModel::setNotifyNextUp,
                        )
                    }
                }
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = title,
            onBackClick = onBackClick,
            content = body,
        )
    }

    if (confirmDisableWatchParty) {
        SiloConfirmDialog(
            title = stringResource(CommonR.string.watchParty_leave_title),
            body = stringResource(CommonR.string.settings_experimental_watchPartyFooter),
            confirmLabel = stringResource(CommonR.string.watchParty_leave_confirm),
            onConfirm = {
                confirmDisableWatchParty = false
                watchPartyExperiment.setEnabled(false)
            },
            onDismiss = { confirmDisableWatchParty = false },
        )
    }
}

// =============================================================================
// 2. Appearance (formerly Interface)
// =============================================================================

@Composable
fun SettingsInterfaceScreen(viewModel: SettingsViewModel, onBackClick: () -> Unit) {
    SettingsAppearanceHost(
        viewModel = viewModel,
        inPane = false,
        onBackClick = onBackClick,
    )
}

@Composable
internal fun SettingsAppearancePane(viewModel: SettingsViewModel) {
    SettingsAppearanceHost(
        viewModel = viewModel,
        inPane = true,
        onBackClick = {},
    )
}

@Composable
private fun SettingsAppearanceHost(
    viewModel: SettingsViewModel,
    inPane: Boolean,
    onBackClick: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    var showHomeSectionsEditor by rememberSaveable { mutableStateOf(false) }
    val titleArtStore: TitleArtStore = koinInject()
    val titleArtState by titleArtStore.state.collectAsState()
    LaunchedEffect(titleArtStore) { titleArtStore.refresh() }

    val body: LazyListScope.() -> Unit = {
        // Home
        item(key = "home") {
            UnsavedSettingsCard(SettingsPage.Appearance, state, viewModel)
            SettingsSection(title = stringResource(CommonR.string.settings_section_home)) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_homeSections_title),
                    value = stringResource(CommonR.string.settings_appearance_customizeRows),
                    onClick = { showHomeSectionsEditor = true },
                )
            }
        }

        // Cards (inline segmented Poster size, clearing stale profile_device override)
        item(key = "cards") {
            MediaCardsSettings(
                state = state.cardPresentation,
                saveFailed = state.cardSaveFailed,
                onPosterSizeSelected = viewModel::setCardPosterSize,
            )
        }

        // Title pages (Show title art, Theme music inline pills, Advisory age, Episode spoilers)
        item(key = "title-pages") {
            SettingsSection(title = stringResource(CommonR.string.settings_section_titlePages)) {
                val hasTitleArt = titleArtState.isSupported
                if (hasTitleArt) {
                    TitleArtSettingsRow(store = titleArtStore, showDivider = false)
                }
                ThemeMusicSettingsRow(
                    mode = state.themeMusicMode,
                    onModeSelected = viewModel::setThemeMusicMode,
                    showDivider = hasTitleArt,
                )
                if (PlaybackSettingsKeys.hasDeviceOverride(state.deviceOverrides, PlaybackSettingsKeys.ThemeMusicEnabled)) {
                    SettingsButtonRow(
                        label = UseProfileSettingsCopy.rowDescription(stringResource(CommonR.string.settings_themeMusic_title)),
                        labelColor = org.siloserver.silo.common.ui.settings.TheatreGlassColors.PrimaryText,
                        onClick = { viewModel.useProfileSetting(PlaybackSettingsKeys.ThemeMusicEnabled) },
                    )
                }
                if (state.advisoryAge.isSupported) {
                    SettingsSwitchRow(
                        label = stringResource(CommonR.string.settings_general_showAdvisoryAge),
                        description = stringResource(CommonR.string.settings_general_showAdvisoryAgeFooter),
                        checked = state.advisoryAge.showAdvisoryAge,
                        onCheckedChange = viewModel::setShowAdvisoryAge,
                    )
                    state.advisoryAgeSaveError?.let { SettingsProse(body = it.text()) }
                }
                if (state.episodeSpoilers.isSupported) {
                    EpisodeSpoilerRows(
                        hideImages = state.episodeSpoilers.hideImages,
                        hideOverviews = state.episodeSpoilers.hideOverviews,
                        onHideImagesChanged = viewModel::setHideUnwatchedEpisodeImages,
                        onHideOverviewsChanged = viewModel::setHideUnwatchedEpisodeOverviews,
                        saveError = state.episodeSpoilerSaveError,
                        showLeadingDivider = true,
                    )
                }
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_category_appearance),
            onBackClick = onBackClick,
            content = body,
        )
    }

    if (showHomeSectionsEditor) {
        HomeSectionsEditor(onDismiss = { showHomeSectionsEditor = false }, activeProfile = state.activeProfile)
    }
}

// =============================================================================
// 3. Playback (+ Playback › Advanced)
// =============================================================================

@Composable
fun SettingsPlaybackScreen(
    viewModel: SettingsViewModel,
    onBackClick: () -> Unit,
    onOpenAdvanced: () -> Unit = {},
) {
    SettingsPlaybackHost(
        viewModel = viewModel,
        inPane = false,
        onBackClick = onBackClick,
        onOpenAdvanced = onOpenAdvanced,
    )
}

@Composable
internal fun SettingsPlaybackPane(
    viewModel: SettingsViewModel,
    onOpenAdvanced: () -> Unit,
) {
    SettingsPlaybackHost(
        viewModel = viewModel,
        inPane = true,
        onBackClick = {},
        onOpenAdvanced = onOpenAdvanced,
    )
}

@Composable
private fun SettingsPlaybackHost(
    viewModel: SettingsViewModel,
    inPane: Boolean,
    onBackClick: () -> Unit,
    onOpenAdvanced: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val seekIntervals by viewModel.seekIntervals.state.collectAsState()
    val connectionSpeed = viewModel.connectionSpeed?.state?.collectAsState()?.value
    val directDeviceLimitReached by viewModel.directDeviceLimitReached.collectAsState()
    val remoteDevices: RemoteDevices = koinInject()
    val remotePermissions by remoteDevices.permissions.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(viewModel) { viewModel.connectionSpeed?.follow() }
    LaunchedEffect(state.playbackOverridesReset) {
        val landed = state.playbackOverridesReset ?: return@LaunchedEffect
        Toast.makeText(context, UseProfileSettingsCopy.notice(landed), Toast.LENGTH_SHORT).show()
        viewModel.onPlaybackOverridesResetShown()
    }

    val body: LazyListScope.() -> Unit = {
        item(key = "video-quality") {
            UnsavedSettingsCard(SettingsPage.Playback, state, viewModel)
            PlaybackVideoQualitySection(
                qualityResolution = state.qualityResolution,
                maxBitrateKbps = state.maxBitrateKbps,
                cellularResolution = state.cellularQualityResolution,
                cellularMaxBitrateKbps = state.cellularMaxBitrateKbps,
                bufferingQualityMode = state.bufferingQualityMode,
                bufferingQualityModeSupported = state.bufferingQualityModeSupported,
                learnedLimit = state.learnedLimit.shownIn(state.bufferingQualityMode),
                learnedLimitResetFailed = state.learnedLimitResetFailed,
                connectionSpeed = connectionSpeed?.shownIn(state.bufferingQualityMode, state.learnedLimit),
                directDeviceLimitReached = directDeviceLimitReached,
                deviceOverrides = state.deviceOverrides,
                onResolutionSelected = viewModel::setPreferredQuality,
                onMaxBitrateSelected = viewModel::setMaxBitrateKbps,
                onCellularPresetSelected = viewModel::setCellularQualityPreset,
                onBufferingQualityModeChanged = viewModel::setBufferingQualityMode,
                onResetLearnedLimit = viewModel::resetLearnedLimit,
                onTestSpeed = { viewModel.connectionSpeed?.testSpeed() },
                onUseProfileSetting = viewModel::useProfileSetting,
            )
        }

        item(key = "audio-episodes") {
            PlaybackAudioEpisodesSection(
                audioLanguage = state.audioLanguage,
                audioLanguageSuggestions = state.audioLanguageSuggestions,
                nextEpisodeMode = state.nextEpisodeMode,
                nextUpEnabledSupported = state.nextUpEnabledSupported,
                introSkipMode = state.introSkipMode,
                autoSkipRecap = state.autoSkipRecap,
                autoSkipCredits = state.autoSkipCredits,
                passOutThreshold = state.passOutThreshold,
                pictureInPictureEnabled = state.pictureInPictureEnabled,
                deviceOverrides = state.deviceOverrides,
                onAudioLanguageChanged = viewModel::setAudioLanguage,
                onUseProfileSetting = viewModel::useProfileSetting,
                onNextEpisodeModeChanged = viewModel::setNextEpisodeMode,
                onIntroSkipModeChanged = viewModel::setIntroSkipMode,
                onAutoSkipRecapChanged = viewModel::setAutoSkipRecap,
                onAutoSkipCreditsChanged = viewModel::setAutoSkipCredits,
                onPassOutThresholdChanged = viewModel::setPassOutThreshold,
                onPictureInPictureEnabledChanged = viewModel::setPictureInPictureEnabled,
            )
        }

        item(key = "seek-video") {
            SeekIntervalSettings(
                media = SeekMedia.Video,
                state = seekIntervals,
                onIntervalSelected = viewModel.seekIntervals::select,
                onImportLegacyAudiobook = viewModel.seekIntervals::importLegacyAudiobook,
                onRetry = viewModel.seekIntervals::refresh,
            )
        }

        // Conditional audiobook skip intervals when Audiobooks is On
        if (state.showAudiobooks) {
            item(key = "seek-audiobook") {
                SeekIntervalSettings(
                    media = SeekMedia.Audiobook,
                    state = seekIntervals,
                    onIntervalSelected = viewModel.seekIntervals::select,
                    onImportLegacyAudiobook = viewModel.seekIntervals::importLegacyAudiobook,
                    onRetry = viewModel.seekIntervals::refresh,
                )
            }
        }

        if (remotePermissions.isNotEmpty()) {
            item(key = "remote-permissions") { RemotePermissionsSection(remotePermissions, remoteDevices::askAgain) }
        }

        item(key = "advanced-link") {
            SettingsSection(title = null) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_playback_advanced),
                    onClick = onOpenAdvanced,
                )
            }
        }

        if (state.hasPlaybackOverrides) {
            item(key = "reset") {
                PlaybackResetSection(onResetPlaybackOverrides = viewModel::resetPlaybackOverrides)
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_category_playback),
            onBackClick = onBackClick,
            content = body,
        )
    }
}

@Composable
fun SettingsPlaybackAdvancedScreen(viewModel: SettingsViewModel, onBackClick: () -> Unit) {
    val state by viewModel.uiState.collectAsState()
    SettingsPageScaffold(
        title = stringResource(CommonR.string.settings_playback_advanced),
        onBackClick = onBackClick,
    ) {
        item(key = "advanced") {
            UnsavedSettingsCard(SettingsPage.Playback, state, viewModel)
            PlaybackAdvancedSection(
                hdrEnabled = state.hdrEnabled,
                dolbyVisionEnabled = state.dolbyVisionEnabled,
                dvProfile7HDR10Fallback = state.dvProfile7HDR10Fallback,
                onHdrEnabledChanged = viewModel::setHdrEnabled,
                onDolbyVisionEnabledChanged = viewModel::setDolbyVisionEnabled,
                onDvProfile7HDR10FallbackChanged = viewModel::setDvProfile7HDR10Fallback,
            )
        }
    }
}

@Composable
internal fun SettingsPlaybackAdvancedPane(viewModel: SettingsViewModel) {
    val state by viewModel.uiState.collectAsState()
    SettingsSplitDetailLazyColumn {
        item(key = "advanced") {
            UnsavedSettingsCard(SettingsPage.Playback, state, viewModel)
            PlaybackAdvancedSection(
                hdrEnabled = state.hdrEnabled,
                dolbyVisionEnabled = state.dolbyVisionEnabled,
                dvProfile7HDR10Fallback = state.dvProfile7HDR10Fallback,
                onHdrEnabledChanged = viewModel::setHdrEnabled,
                onDolbyVisionEnabledChanged = viewModel::setDolbyVisionEnabled,
                onDvProfile7HDR10FallbackChanged = viewModel::setDvProfile7HDR10Fallback,
            )
        }
    }
}

// =============================================================================
// 4. Subtitles (Sticky Pinned Preview + Tracks + Appearance)
// =============================================================================

@Composable
fun SettingsSubtitlesScreen(viewModel: SettingsViewModel, onBackClick: () -> Unit) {
    SettingsSubtitlesHost(
        viewModel = viewModel,
        inPane = false,
        onBackClick = onBackClick,
    )
}

@Composable
internal fun SettingsSubtitlesPane(viewModel: SettingsViewModel) {
    SettingsSubtitlesHost(
        viewModel = viewModel,
        inPane = true,
        onBackClick = {},
    )
}

@Composable
private fun SettingsSubtitlesHost(
    viewModel: SettingsViewModel,
    inPane: Boolean,
    onBackClick: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    var previewRange by rememberSaveable { mutableStateOf(SubtitleDynamicRange.Sdr) }
    val previewBrightness = effectiveSubtitleBrightness(
        brightness = state.subtitleBrightness,
        matchesDevice = state.subtitleMatchesDevice,
        range = previewRange,
        supported = state.subtitleBrightnessSupported,
    )

    val pinPreview = androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.2f &&
        androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp >= 600
    val stickyPreview: @Composable () -> Unit = {
        PinnedSubtitlePreview(
            appearance = state.effectiveSubtitleAppearance,
            brightness = previewBrightness,
            previewRange = previewRange,
            onPreviewRangeChanged = { previewRange = it },
            showRangeChips = state.subtitleBrightnessSupported && !state.subtitleMatchesDevice,
        )
    }

    val body: LazyListScope.() -> Unit = {
        if (!pinPreview) item(key = "preview") { stickyPreview() }
        item(key = "tracks") {
            UnsavedSettingsCard(SettingsPage.Subtitles, state, viewModel)
            SubtitleTracksSection(
                subtitleLanguage = state.subtitleLanguage,
                subtitleLanguageSuggestions = state.subtitleLanguageSuggestions,
                subtitleMode = state.subtitleMode,
                showForcedSubtitles = state.showForcedSubtitles,
                onLanguageChanged = viewModel::setSubtitleLanguage,
                onModeChanged = viewModel::setSubtitleMode,
                onForcedSubtitlesChanged = viewModel::setShowForcedSubtitles,
            )
        }
        item(key = "appearance") {
            SubtitleAppearanceControlsSection(
                appearance = state.subtitleAppearance,
                brightness = state.subtitleBrightness,
                subtitleMatchesDevice = state.subtitleMatchesDevice,
                subtitleUsesDeviceOverride = state.subtitleUsesDeviceOverride,
                showTextOpacity = state.subtitleTextOpacitySupported,
                showBrightness = state.subtitleBrightnessSupported,
                onSubtitleMatchesDeviceChanged = viewModel::setSubtitleMatchesDevice,
                onSubtitleDeviceOverrideChanged = viewModel::setSubtitleDeviceOverrideEnabled,
                onEditAppearance = viewModel::editSubtitleAppearance,
                onBrightnessChanged = viewModel::setSubtitleBrightness,
                onPreviewRangeChanged = { previewRange = it },
                onResetStyle = viewModel::resetSubtitleStyle,
            )
        }
    }

    if (inPane) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (pinPreview) Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SettingsDimens.pageGutter, vertical = 8.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(Modifier.widthIn(max = SettingsDimens.pageMaxWidth)) { stickyPreview() }
            }
            SettingsSplitDetailLazyColumn(
                modifier = Modifier.weight(1f),
                content = body,
            )
        }
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_category_subtitles),
            onBackClick = onBackClick,
            stickyHeader = if (pinPreview) stickyPreview else null,
            content = body,
        )
    }
}

// =============================================================================
// 5. Downloads (Capability-gated, inverted Suggest removing watched per gpt-6)
// =============================================================================

@Composable
fun SettingsDownloadsScreen(
    viewModel: SettingsViewModel,
    downloadsViewModel: DownloadsViewModel,
    onBackClick: () -> Unit,
) {
    SettingsDownloadsHost(
        viewModel = viewModel,
        downloadsViewModel = downloadsViewModel,
        inPane = false,
        onBackClick = onBackClick,
    )
}

@Composable
internal fun SettingsDownloadsPane(
    viewModel: SettingsViewModel,
    downloadsViewModel: DownloadsViewModel,
) {
    SettingsDownloadsHost(
        viewModel = viewModel,
        downloadsViewModel = downloadsViewModel,
        inPane = true,
        onBackClick = {},
    )
}

@Composable
private fun SettingsDownloadsHost(
    viewModel: SettingsViewModel,
    downloadsViewModel: DownloadsViewModel,
    inPane: Boolean,
    onBackClick: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val downloadsState by downloadsViewModel.uiState.collectAsState()
    val canMonitorSeries by koinInject<org.siloserver.silo.common.downloads.SeriesMonitors>().canMonitor.collectAsState(initial = false)
    var showRemoveAllDownloadsConfirm by rememberSaveable { mutableStateOf(false) }
    val storage: DownloadStorage = koinInject()
    // The space shown beside the limit includes other profiles. Deletion stays scoped.
    val deviceUsage by produceState(downloadsState.totalBytesUsed, downloadsState.totalBytesUsed) {
        value = withContext(Dispatchers.IO) {
            runCatching { storage.totalBytesUsed() }.getOrDefault(downloadsState.totalBytesUsed)
        }
    }

    val body: LazyListScope.() -> Unit = {
        item(key = "downloads") {
            SettingsSection(
                title = stringResource(CommonR.string.settings_downloads_title),
                footer = stringResource(CommonR.string.settings_downloads_qualityFooter),
            ) {
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.settings_downloads_wifiOnly),
                    checked = state.downloadsWifiOnly,
                    onCheckedChange = viewModel::setDownloadsWifiOnly,
                    showDivider = false,
                )
                SettingsDropdownRow(
                    label = stringResource(CommonR.string.settings_downloads_quality),
                    value = state.defaultDownloadQuality,
                    options = state.downloadQualityOptions,
                    onOptionSelected = viewModel::setDefaultDownloadQuality,
                )
                // Inverted boolean mapping to keepWatchedDownloads (`gpt-6`)
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.settings_downloads_suggestRemovingWatched),
                    description = stringResource(CommonR.string.settings_downloads_suggestRemovingWatchedCaption),
                    checked = !state.keepWatchedDownloads,
                    onCheckedChange = { suggestRemoving -> viewModel.setKeepWatchedDownloads(!suggestRemoving) },
                )
                if (canMonitorSeries) {
                    SettingsSwitchRow(
                        label = stringResource(CommonR.string.downloads_settings_deleteWatched),
                        description = stringResource(CommonR.string.settings_downloads_autoDeleteNewSubscriptionsCaption),
                        checked = state.deleteWatchedForNewMonitors,
                        onCheckedChange = viewModel::setDeleteWatchedForNewMonitors,
                    )
                }
            }
        }
        item(key = "storage") {
            SettingsSection(
                title = stringResource(CommonR.string.settings_downloads_storage),
                footer = stringResource(CommonR.string.downloads_device_storageHelp),
            ) {
                DownloadLimitRow()
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_downloads_used),
                    value = formatBytes(deviceUsage, currentFormatLocale()),
                )
                if (!downloadsState.isEmpty || downloadsState.totalBytesUsed > 0L) {
                    SettingsDestructiveRow(
                        label = stringResource(
                            if (downloadsState.isRemovingAllDownloads) {
                                CommonR.string.settings_downloads_removingAll
                            } else {
                                CommonR.string.settings_downloads_removeAll
                            },
                        ),
                        enabled = !downloadsState.isRemovingAllDownloads,
                        onClick = { showRemoveAllDownloadsConfirm = true },
                    )
                }
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_category_downloads),
            onBackClick = onBackClick,
            content = body,
        )
    }

    if (showRemoveAllDownloadsConfirm) {
        SiloConfirmDialog(
            title = stringResource(CommonR.string.settings_downloads_removeAllConfirm_title),
            body = stringResource(
                CommonR.string.settings_downloads_removeAllConfirm_body,
                formatBytes(downloadsState.totalBytesUsed),
            ),
            confirmLabel = stringResource(
                if (downloadsState.isRemovingAllDownloads) {
                    CommonR.string.settings_downloads_removeAllConfirm_removing
                } else {
                    CommonR.string.settings_downloads_removeAllConfirm_confirm
                },
            ),
            confirmEnabled = !downloadsState.isRemovingAllDownloads,
            onConfirm = {
                showRemoveAllDownloadsConfirm = false
                downloadsViewModel.removeAllDownloads()
            },
            onDismiss = { showRemoveAllDownloadsConfirm = false },
        )
    }
}

// =============================================================================
// 6. Account & Server (+ External sign-in disclosure screen)
// =============================================================================

@Composable
fun SettingsAccountServerScreen(
    viewModel: SettingsViewModel,
    signInViewModel: SignInSettingsViewModel,
    onBackClick: () -> Unit,
    onSwitchProfile: () -> Unit,
    onNavigateToServers: () -> Unit,
    onPairDevice: () -> Unit,
    onOpenExternalSignIn: () -> Unit,
) {
    SettingsAccountServerHost(
        viewModel = viewModel,
        signInViewModel = signInViewModel,
        inPane = false,
        onBackClick = onBackClick,
        onSwitchProfile = onSwitchProfile,
        onNavigateToServers = onNavigateToServers,
        onPairDevice = onPairDevice,
        onOpenExternalSignIn = onOpenExternalSignIn,
    )
}

@Composable
internal fun SettingsAccountServerPane(
    viewModel: SettingsViewModel,
    signInViewModel: SignInSettingsViewModel,
    onSwitchProfile: () -> Unit,
    onNavigateToServers: () -> Unit,
    onPairDevice: () -> Unit,
    onOpenExternalSignIn: () -> Unit,
) {
    SettingsAccountServerHost(
        viewModel = viewModel,
        signInViewModel = signInViewModel,
        inPane = true,
        onBackClick = {},
        onSwitchProfile = onSwitchProfile,
        onNavigateToServers = onNavigateToServers,
        onPairDevice = onPairDevice,
        onOpenExternalSignIn = onOpenExternalSignIn,
    )
}

@Composable
private fun SettingsAccountServerHost(
    viewModel: SettingsViewModel,
    signInViewModel: SignInSettingsViewModel,
    inPane: Boolean,
    onBackClick: () -> Unit,
    onSwitchProfile: () -> Unit,
    onNavigateToServers: () -> Unit,
    onPairDevice: () -> Unit,
    onOpenExternalSignIn: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val signInState by signInViewModel.uiState.collectAsState()
    val host = serverHostForSettings(state.serverUrl)
    val serverLabel = state.serverName.ifBlank { host ?: stringResource(CommonR.string.settings_overview_notConnected) }

    val body: LazyListScope.() -> Unit = {
        item(key = "active-server") {
            SettingsAccountCard(
                profile = state.activeProfile,
                user = state.user,
                serverHost = host,
                onClick = onSwitchProfile,
            )
        }
        item(key = "server-actions") {
            SettingsSection(title = stringResource(CommonR.string.settings_category_accountServer)) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.accounts_title),
                    value = serverLabel,
                    onClick = onNavigateToServers,
                )
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.signInTv_settingsLabel),
                    onClick = onPairDevice,
                )
                if (signInState.visible) {
                    SettingsNavigationRow(
                        label = stringResource(CommonR.string.settings_signIn_title),
                        onClick = onOpenExternalSignIn,
                    )
                }
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_category_accountServer),
            onBackClick = onBackClick,
            content = body,
        )
    }
}

@Composable
fun SettingsExternalSignInScreen(
    signInViewModel: SignInSettingsViewModel = koinViewModel(),
    onBackClick: () -> Unit,
) {
    SettingsPageScaffold(
        title = stringResource(CommonR.string.settings_signIn_title),
        onBackClick = onBackClick,
    ) {
        item(key = "external-sign-in") {
            SignInSection(viewModel = signInViewModel)
        }
    }
}

@Composable
internal fun SettingsExternalSignInPane(
    signInViewModel: SignInSettingsViewModel = koinViewModel(),
) {
    SettingsSplitDetailLazyColumn {
        item(key = "external-sign-in") {
            SignInSection(viewModel = signInViewModel)
        }
    }
}

// =============================================================================
// 7. Support & About (+ Acknowledgements)
// =============================================================================

@Composable
fun SettingsSupportAboutScreen(
    diagnosticsViewModel: DiagnosticsViewModel,
    onBackClick: () -> Unit,
    onReportSelected: (String) -> Unit,
    onOpenAcknowledgements: () -> Unit,
) {
    SettingsSupportAboutHost(
        diagnosticsViewModel = diagnosticsViewModel,
        inPane = false,
        onBackClick = onBackClick,
        onReportSelected = onReportSelected,
        onOpenAcknowledgements = onOpenAcknowledgements,
    )
}

@Composable
internal fun SettingsSupportAboutPane(
    diagnosticsViewModel: DiagnosticsViewModel,
    onReportSelected: (String) -> Unit,
    onOpenAcknowledgements: () -> Unit,
) {
    SettingsSupportAboutHost(
        diagnosticsViewModel = diagnosticsViewModel,
        inPane = true,
        onBackClick = {},
        onReportSelected = onReportSelected,
        onOpenAcknowledgements = onOpenAcknowledgements,
    )
}

@Composable
private fun SettingsSupportAboutHost(
    diagnosticsViewModel: DiagnosticsViewModel,
    inPane: Boolean,
    onBackClick: () -> Unit,
    onReportSelected: (String) -> Unit,
    onOpenAcknowledgements: () -> Unit,
) {
    val diagnosticsState by diagnosticsViewModel.state.collectAsState()
    val uriHandler = LocalUriHandler.current
    val versionLabel = clientVersionLabel(BuildConfig.VERSION_NAME, BuildConfig.BUILD_NUMBER)
    var confirmAlways by rememberSaveable { mutableStateOf(false) }

    val body: LazyListScope.() -> Unit = {
        diagnosticsSettingsSections(
            state = diagnosticsState,
            onConsentChanged = diagnosticsViewModel::setConsent,
            onRequestConfirmAlways = { confirmAlways = true },
            onDestinationChanged = diagnosticsViewModel::setDestination,
            onDebugLoggingChanged = diagnosticsViewModel::setDebugLogging,
            onSendNow = { diagnosticsViewModel.captureNow(onReportSelected) },
            onStartCapture = diagnosticsViewModel::startTimedCapture,
            onStopCapture = { diagnosticsViewModel.stopTimedCapture(onReportSelected) },
            onCancelCapture = diagnosticsViewModel::cancelTimedCapture,
            onReportSelected = onReportSelected,
        )

        item(key = "about") {
            SettingsSection(title = stringResource(CommonR.string.settings_about_title)) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_about_version),
                    value = versionLabel,
                )
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_about_privacyPolicy),
                    onClick = { uriHandler.openUri(SettingsAcknowledgements.PRIVACY_POLICY_URL) },
                )
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_about_acknowledgements),
                    onClick = onOpenAcknowledgements,
                )
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_about_sourceCode),
                    onClick = { uriHandler.openUri(SettingsAcknowledgements.SOURCE_CODE_URL) },
                )
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_category_supportAbout),
            onBackClick = onBackClick,
            content = body,
        )
    }

    if (confirmAlways && !diagnosticsState.isChild && diagnosticsState.allowsAutomaticUpload) {
        DiagnosticsConfirmAlwaysDialog(
            onConfirm = {
                confirmAlways = false
                diagnosticsViewModel.setConsent(DiagnosticsConsentMode.ALWAYS)
            },
            onDismiss = { confirmAlways = false },
        )
    }
}

@Composable
fun SettingsAcknowledgementsScreen(
    onBackClick: () -> Unit,
) {
    SettingsAcknowledgementsHost(
        inPane = false,
        onBackClick = onBackClick,
    )
}

@Composable
internal fun SettingsAcknowledgementsPane() {
    SettingsAcknowledgementsHost(
        inPane = true,
        onBackClick = {},
    )
}

@Composable
private fun SettingsAcknowledgementsHost(
    inPane: Boolean,
    onBackClick: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val body: LazyListScope.() -> Unit = {
        item(key = "services") {
            SettingsSection(
                title = stringResource(CommonR.string.settings_about_servicesHeader),
                footer = stringResource(CommonR.string.settings_about_trademarkNotice),
            ) {
                SettingsAcknowledgements.serviceCredits.forEachIndexed { index, credit ->
                    val desc = buildString {
                        append(stringResource(credit.descriptionRes))
                        if (!credit.extraNotice.isNullOrBlank()) {
                            append(" ")
                            append(credit.extraNotice)
                        }
                    }
                    SettingsRow(
                        label = credit.name,
                        description = desc,
                        showDivider = index > 0,
                    )
                }
            }
        }
        item(key = "open-source") {
            SettingsSection(
                title = stringResource(CommonR.string.settings_about_openSourceHeader),
                footer = stringResource(CommonR.string.settings_about_openSourceFooter),
            ) {
                SettingsNavigationRow(
                    label = stringResource(CommonR.string.settings_about_sourceCode),
                    onClick = { uriHandler.openUri(SettingsAcknowledgements.SOURCE_CODE_URL) },
                )
            }
        }
    }

    if (inPane) {
        SettingsSplitDetailLazyColumn(content = body)
    } else {
        SettingsPageScaffold(
            title = stringResource(CommonR.string.settings_about_acknowledgements),
            onBackClick = onBackClick,
            content = body,
        )
    }
}

// =============================================================================
// Legacy direct routes kept working if reached via back-stack or deep link
// =============================================================================

@Composable
fun SettingsNotificationsScreen(viewModel: SettingsViewModel, onBackClick: () -> Unit) {
    val state by viewModel.uiState.collectAsState()
    SettingsPageScaffold(
        title = stringResource(CommonR.string.settings_notifications_title),
        onBackClick = onBackClick,
    ) {
        item(key = "in-app") {
            SettingsSection(
                title = null,
                footer = stringResource(CommonR.string.settings_notifications_inAppFooter),
            ) {
                SettingsSwitchRow(
                    label = stringResource(CommonR.string.settings_notifications_inApp),
                    checked = state.notificationsEnabled,
                    onCheckedChange = viewModel::setNotificationsEnabled,
                    showDivider = false,
                )
            }
        }
        if (state.notificationsEnabled) {
            item(key = "topics") {
                SettingsSection(
                    title = stringResource(CommonR.string.settings_notifications_topics),
                    footer = stringResource(CommonR.string.settings_notifications_nextUpFooter),
                ) {
                    SettingsSwitchRow(
                        label = stringResource(CommonR.string.home_section_nextUp),
                        checked = state.notifyNextUp,
                        onCheckedChange = viewModel::setNotifyNextUp,
                        showDivider = false,
                    )
                }
            }
        }
    }
}

@Composable
fun SettingsProfileSelectionScreen(onBackClick: () -> Unit) {
    val preferences: ProfileLaunchPreferences = koinInject()
    val launchState by preferences.state.collectAsState()

    SettingsPageScaffold(
        title = stringResource(CommonR.string.settings_control_profileSelection),
        onBackClick = onBackClick,
    ) {
        item(key = "profile-selection") {
            SettingsSection(
                title = null,
                footer = stringResource(CommonR.string.settings_profileSelection_footer),
            ) {
                ProfileLaunchBehavior.entries.forEach { behavior ->
                    SettingsChoiceRow(
                        label = stringResource(profileLaunchTitle(behavior)),
                        description = stringResource(
                            profileLaunchDescription(behavior, CommonR.string.settings_profileLaunch_automatic_detailPhone),
                        ),
                        selected = behavior == launchState.behavior,
                        onSelect = { preferences.setBehavior(behavior) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun SettingsSplitDetailLazyColumn(
    modifier: Modifier = Modifier,
    itemGap: Dp = SettingsDimens.sectionGap,
    content: LazyListScope.() -> Unit,
) {
    SettingsPageColumn(
        modifier = modifier.fillMaxSize(),
        topPadding = SettingsDimens.pageTopPadding,
        itemGap = itemGap,
        content = content,
    )
}

/**
 * The scrolling column of a settings page. Its content stops at
 * [SettingsDimens.pageMaxWidth] and stays centred, while the whole width scrolls.
 */
@Composable
internal fun SettingsPageColumn(
    topPadding: Dp,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    itemGap: Dp = SettingsDimens.sectionGap,
    content: LazyListScope.() -> Unit,
) {
    BoxWithConstraints(modifier) {
        val sidePadding = maxOf(SettingsDimens.pageGutter, (maxWidth - SettingsDimens.pageMaxWidth) / 2)
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = sidePadding,
                end = sidePadding,
                top = topPadding,
                bottom = SettingsDimens.pageBottomSpacer,
            ),
            verticalArrangement = Arrangement.spacedBy(itemGap),
            content = content,
        )
    }
}

internal fun serverHostForSettings(serverUrl: String): String? {
    if (serverUrl.isBlank()) return null
    return serverUrl
        .substringAfter("://", serverUrl)
        .substringBefore('/')
        .ifBlank { serverUrl }
}
