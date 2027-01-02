package org.siloserver.silo.android.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.common.direct.SiloDirect
import org.siloserver.silo.model.profile.ActiveProfileStore
import org.siloserver.silo.android.auth.SignOutTeardown
import org.siloserver.silo.common.settings.AdvisoryAgeState
import org.siloserver.silo.common.settings.AdvisoryAgeStore
import org.siloserver.silo.common.settings.CardPresentationStore
import org.siloserver.silo.common.settings.CardPresentationUiState
import org.siloserver.silo.common.settings.EpisodeSpoilerSetting
import org.siloserver.silo.common.settings.EpisodeSpoilerState
import org.siloserver.silo.common.settings.EpisodeSpoilerStore
import org.siloserver.silo.common.settings.LibraryPlaybackPrefsStore
import org.siloserver.silo.common.settings.LiveBuffer
import org.siloserver.silo.common.settings.OverlayPrefsStore
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.liveBufferFlow
import org.siloserver.silo.common.settings.SeekIntervalSettingsModel
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.common.player.AudiobookSettingsStore
import org.siloserver.silo.domain.player.BufferingQualityMode
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.download.effectiveDefault
import org.siloserver.silo.model.download.labelFor
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.model.notifications.NotificationPreferencesUpdate
import org.siloserver.silo.model.settings.CardPosterSize
import org.siloserver.silo.model.settings.CardPresentation
import org.siloserver.silo.model.settings.CellularQuality
import org.siloserver.silo.model.settings.NextEpisodeMode
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.QualityPresets
import org.siloserver.silo.model.settings.ThemeMusicMode
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.apiv2.PlaybackLearnedLimitV2
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.NotificationsRepository
import org.siloserver.silo.repository.PlaybackConnectionRepository
import org.siloserver.silo.common.player.probe.BandwidthProbeScheduler
import org.siloserver.silo.common.settings.ConnectionSpeedSettingsModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.common.settings.SettingsPage
import org.siloserver.silo.common.settings.SettingsSaveError
import org.siloserver.silo.common.settings.UnsavedSettings
import androidx.annotation.StringRes
import org.siloserver.silo.common.R as CommonR

/**
 * Subtitle display mode. [wire] is the `playback.subtitle_mode` enum member
 * the settings contract declares — the labels are display only.
 */
enum class SubtitleMode(@StringRes val label: Int, val wire: String) {
    OFF(CommonR.string.settingsManifest_playback_subtitle_mode_option_off, "off"),
    AUTO(CommonR.string.settingsManifest_playback_subtitle_mode_option_auto, "auto"),
    ALWAYS(CommonR.string.settings_subtitles_mode_always, "always");

    companion object {
        fun fromWire(value: String?): SubtitleMode =
            entries.firstOrNull { it.wire == value?.lowercase() } ?: AUTO
    }
}

data class SettingsUiState(
    // Account
    val user: User? = null,
    val serverUrl: String = "",
    // The account card shows the active profile's name and avatar, and it and
    // the Accounts row the server's display name, as the Apple apps do.
    val activeProfile: Profile? = null,
    val serverName: String = "",
    val isLoadingUser: Boolean = false,
    val loggedOut: Boolean = false,

    // Whether the canonical settings probe succeeded. Playback keeps working
    // from the local defaults either way.
    val settingsAvailability: ProfileSettingsController.Availability =
        ProfileSettingsController.Availability.UNKNOWN,

    // Playback
    // Two pickers: playback.preferred_quality (a resolution cap) and
    // playback.max_bitrate_kbps (a bandwidth cap; null = uncapped). The
    // compound legacy spellings are dead and never written.
    val qualityResolution: String = QualityPresets.RESOLUTION_AUTO,
    val maxBitrateKbps: Int? = null,
    // The pair used on mobile data or a metered network, picked as one preset.
    val cellularQualityResolution: String = CellularQuality.DEFAULT_RESOLUTION,
    val cellularMaxBitrateKbps: Int? = CellularQuality.DEFAULT_MAX_BITRATE_KBPS,
    /** True when policy capped the resolution below the profile's choice. */
    val qualityConstrained: Boolean = false,
    // BCP 47 tag, "" = no preference. The picker converts to and from labels.
    val audioLanguage: String = "",
    val audioLanguageSuggestions: List<String> = emptyList(),
    val introSkipMode: IntroSkipMode = IntroSkipMode.Default,
    val bufferingQualityMode: BufferingQualityMode = BufferingQualityMode.Default,
    /** The server's settings manifest is known to define the buffering mode: its row shows only then. */
    val bufferingQualityModeSupported: Boolean = false,
    /** Null where the server has no such setting or no live channels: its row shows only otherwise. */
    val liveBuffer: LiveBuffer? = null,
    /**
     * The limit the server learned for this device on this connection after
     * buffering, or null when there is none or the server does not advertise
     * the feature. Read with the connection ([ConnectionSpeedSettingsModel]).
     */
    val learnedLimit: PlaybackLearnedLimitV2? = null,
    /** True after a reset the server did not confirm, until the next attempt. */
    val learnedLimitResetFailed: Boolean = false,
    val autoSkipRecap: Boolean = false,
    val autoSkipCredits: Boolean = false,
    val pictureInPictureEnabled: Boolean = true,
    val hdrEnabled: Boolean = true,
    val unsaved: UnsavedSettings = UnsavedSettings(),
    /** Discard Held Change couldn't read the server, so nothing was dropped. */
    val discardNeedsServer: Boolean = false,
    val cardSaveFailed: Boolean = false,
    val dolbyVisionEnabled: Boolean = true,
    val dvProfile7HDR10Fallback: Boolean = false,
    val subtitleMatchesDevice: Boolean = false,
    /** Unified "This device only": subtitle style, timing, and brightness stay on this device. */
    val subtitleUsesDeviceOverride: Boolean = false,
    val showAudiobooks: Boolean = true,
    val themeMusicEnabled: Boolean = false,
    val themeMusicLoop: Boolean = false,
    val subtitleAppearance: org.siloserver.silo.model.settings.SubtitleAppearance =
        org.siloserver.silo.model.settings.SubtitleAppearance.DEFAULT,
    /**
     * What playback draws: [subtitleAppearance], or the device caption style
     * while Use Device Settings is on. The preview shows this; the editors
     * edit [subtitleAppearance].
     */
    val effectiveSubtitleAppearance: org.siloserver.silo.model.settings.SubtitleAppearance =
        org.siloserver.silo.model.settings.SubtitleAppearance.DEFAULT,
    /** False when the server is known to discard subtitle text opacity. */
    val subtitleTextOpacitySupported: Boolean = true,
    /** `playback.subtitle_brightness` as this device resolves it. */
    val subtitleBrightness: org.siloserver.silo.model.settings.SubtitleBrightness =
        org.siloserver.silo.model.settings.SubtitleBrightness.DEFAULT,
    /** False when the server is known to predate subtitle brightness (revision 32). */
    val subtitleBrightnessSupported: Boolean = true,
    // Up Next card: auto-play the next episode at countdown expiry, and how
    // many seconds before the end to surface the card (0 = only at end).
    val autoPlayNext: Boolean = true,
    val nextUpEnabled: Boolean = true,
    val nextUpEnabledSupported: Boolean = true,
    val nextUpPromptSeconds: Int = 30,
    /**
     * Keys this device holds its own value for. A profile-layered control
     * whose key is absent shows "Use profile setting" as its choice.
     */
    val deviceOverrides: Set<String> = emptySet(),
    /**
     * Outcome of the last "Use Profile Settings", until the screen has told the
     * user: true when the server confirmed every clear, false when it
     * couldn't (offline, refused, or interrupted).
     */
    val playbackOverridesReset: Boolean? = null,
    // Seconds to skip back on resume (0 = off); consecutive auto-advances
    // before the "Still watching?" prompt (0 = off).
    val resumeRewindSeconds: Int = 7,
    val passOutThreshold: Int = 3,

    // Downloads
    val downloadsCapabilityAllowed: Boolean = true,
    val downloadsWifiOnly: Boolean = true,
    val keepWatchedDownloads: Boolean = false,
    val deleteWatchedForNewMonitors: Boolean = false,
    val defaultDownloadQuality: String = DownloadQuality.Original.label,
    // The presets this account may request, labelled with the server's
    // resolution ceiling once the download capability has loaded.
    val downloadQualityOptions: List<String> = DownloadQuality.entries.map { it.label },

    // Subtitles
    // BCP 47 tag, "" = off. The picker converts to and from labels.
    val subtitleLanguage: String = "",
    /** False until the server or this device has said which language the profile has, or that it has none. */
    val subtitleLanguageKnown: Boolean = false,
    val subtitleFallbackLanguage: String = "",
    /** False until the server says it has the setting. */
    val subtitleFallbackSupported: Boolean = false,
    val subtitleLanguageSuggestions: List<String> = emptyList(),
    // Metadata AI: preferred description/metadata language.
    // ISO 639-1 code; "" = inherit library metadata language.
    val metadataLanguage: String = "",
    val metadataLanguageSuggestions: List<String> = emptyList(),
    val subtitleMode: SubtitleMode = SubtitleMode.AUTO,
    val showForcedSubtitles: Boolean = true,

    // Media cards: the effective `ui.card_presentation` value plus where it
    // resolved from and whether the server supports the key at all.
    val cardPresentation: CardPresentationUiState = CardPresentationUiState(),
    /** Spoiler protection for unwatched episodes; toggles show only when supported. */
    val episodeSpoilers: EpisodeSpoilerState = EpisodeSpoilerState(),
    /** Why the last spoiler switch change wasn't saved. */
    val episodeSpoilerSaveError: SettingsSaveError? = null,
    /** Advisory age badge toggle (`catalog.show_advisory_age`, rev 10+). */
    val advisoryAge: AdvisoryAgeState = AdvisoryAgeState(),
    val advisoryAgeSaveError: SettingsSaveError? = null,

    // Notifications (in-app). Section is hidden entirely unless the server
    // reports in-app notifications are enabled AND preferences load.
    val notificationsAvailable: Boolean = false,
    val notificationsEnabled: Boolean = true,
    val notifyNextUp: Boolean = true,
) {
    val nextEpisodeMode: NextEpisodeMode
        get() = NextEpisodeMode.from(nextUpEnabled = nextUpEnabled, autoPlayNext = autoPlayNext)

    val themeMusicMode: ThemeMusicMode
        get() = ThemeMusicMode.from(enabled = themeMusicEnabled, loop = themeMusicLoop)

    val hasPlaybackOverrides: Boolean
        get() = deviceOverrides.any { it in PlaybackSettingsKeys.PlaybackResetDeviceSettings }
}

class SettingsViewModel(
    private val authRepository: AuthRepository,
    private val playerSettingsStore: PlayerSettingsStore,
    private val activeProfileStore: ActiveProfileStore,
    private val notificationsRepository: NotificationsRepository,
    private val profileSettings: ProfileSettingsController,
    private val cardPresentationStore: CardPresentationStore,
    private val seekIntervalStore: SeekIntervalStore,
    private val episodeSpoilerStore: EpisodeSpoilerStore,
    private val signOutTeardown: SignOutTeardown,
    audiobookSettingsStore: AudiobookSettingsStore,
    private val downloadsRepository: DownloadsRepository? = null,
    private val serverRegistry: ServerRegistry? = null,
    private val playbackConnection: PlaybackConnectionRepository? = null,
    bandwidthProbe: BandwidthProbeScheduler? = null,
    private val advisoryAgeStore: AdvisoryAgeStore? = null,
    private val liveTvStore: LiveTvStore? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private var subtitleLanguageEditGeneration = 0L
    private var subtitleFallbackEditGeneration = 0L
    private var subtitleModeEditGeneration = 0L
    private var forcedSubtitlesEditGeneration = 0L
    private var subtitleLanguageConfirmedGeneration = 0L
    private var subtitleFallbackConfirmedGeneration = 0L
    private var subtitleModeConfirmedGeneration = 0L
    private var forcedSubtitlesConfirmedGeneration = 0L

    /** A second Reset press while the first is in flight is ignored. */
    private var learnedLimitResetInFlight = false

    /** Profile-wide video and audiobook skip intervals (settings revision 9). */
    val seekIntervals = SeekIntervalSettingsModel(seekIntervalStore, audiobookSettingsStore, viewModelScope)

    /**
     * Playback → Connection: the measured speed, **Test speed**, the Silo
     * Direct speed while the account has a Direct client, and Auto's
     * budget. Null without the probe; hidden unless the server measures speed.
     * On cellular and metered networks the phone's Cellular quality applies.
     */
    val connectionSpeed: ConnectionSpeedSettingsModel? = bandwidthProbe?.let { probe ->
        playbackConnection?.let { connection ->
            ConnectionSpeedSettingsModel(
                probe,
                connection,
                viewModelScope,
                hasCellularQuality = true,
                directClient = SiloDirect.hasClient,
            )
        }
    }.also { model ->
        model?.settings?.onEach { settings ->
            _uiState.update { it.copy(learnedLimit = settings?.connection?.learnedLimit) }
        }?.launchIn(viewModelScope)
    }

    /** The server refused to enroll this device for Silo Direct: the account has its most devices on it. */
    val directDeviceLimitReached: StateFlow<Boolean> =
        SiloDirect.deviceLimitReached.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        loadUserInfo()
        observeAccountCard()
        observePlayerSettings()
        observePlaybackBehaviorSettings()
        observeNotifications()
        observeCardPresentation()
        observeEpisodeSpoilers()
        observeAdvisoryAge()
        observeUnsavedSettings()
        // Opening Settings is a refresh edge for the seek-interval support probe.
        seekIntervals.refresh()
    }

    private fun observeAccountCard() {
        activeProfileStore.activeProfile.onEach { profile ->
            _uiState.update { it.copy(activeProfile = profile) }
        }.launchIn(viewModelScope)
        serverRegistry?.activeEntry?.onEach { entry ->
            _uiState.update { it.copy(serverName = entry?.displayName.orEmpty()) }
        }?.launchIn(viewModelScope)
        // Cached after the first fetch, so this is cheap on every later visit.
        viewModelScope.launch { activeProfileStore.refresh() }
    }

    private fun loadUserInfo() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingUser = true) }
            when (val result = authRepository.getCurrentUser()) {
                is ApiResult.Success -> {
                    _uiState.update { it.copy(user = result.data, isLoadingUser = false) }
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    _uiState.update { it.copy(isLoadingUser = false) }
                }
            }

            val serverUrl = authRepository.getServerUrl()
            _uiState.update { it.copy(serverUrl = serverUrl) }

            playerSettingsStore.refreshFromServer()

            // The active profile is no longer resolved here. It existed only to
            // decide the admin gate, which this screen no longer has; the
            // profile-scoped *preferences* are resolved canonically below.
            loadProfileSettings()
        }
    }

    /**
     * Resolves the profile-scoped preferences through the canonical settings
     * API. When the probe fails the values are left as they are. Playback is
     * unaffected: it runs from the device-scoped store, which has its own
     * defaults.
     */
    fun loadProfileSettings() {
        viewModelScope.launch {
            applyLoaded(profileSettings.load())
        }
    }

    /** After an unsaved change was saved, discarded or refused: what is left also goes to offline playback. */
    private suspend fun reloadProfileSettings() {
        val result = profileSettings.load()
        applyLoaded(result)
        activeProfileStore.update(result::appliedTo)
    }

    private fun applyLoaded(result: ProfileSettingsController.LoadResult) {
        _uiState.update { state ->
            val snapshot = result.shown(
                ProfileSettingsController.Snapshot(
                    subtitleLanguage = state.subtitleLanguage,
                    subtitleFallbackLanguage = state.subtitleFallbackLanguage,
                    subtitleMode = state.subtitleMode.wire,
                    showForcedSubtitles = state.showForcedSubtitles,
                    metadataLanguage = state.metadataLanguage,
                    audioLanguageSuggestions = state.audioLanguageSuggestions,
                    subtitleLanguageSuggestions = state.subtitleLanguageSuggestions,
                    metadataLanguageSuggestions = state.metadataLanguageSuggestions,
                ),
            )
            state.copy(
                settingsAvailability = result.availability,
                subtitleFallbackSupported = result.subtitleFallbackSupported ?: state.subtitleFallbackSupported,
                subtitleLanguageKnown = state.subtitleLanguageKnown || result.knowsSubtitleLanguage,
                subtitleLanguage = snapshot.subtitleLanguage,
                subtitleFallbackLanguage = snapshot.subtitleFallbackLanguage,
                subtitleMode = SubtitleMode.fromWire(snapshot.subtitleMode),
                showForcedSubtitles = snapshot.showForcedSubtitles,
                metadataLanguage = snapshot.metadataLanguage,
                audioLanguageSuggestions = snapshot.audioLanguageSuggestions,
                subtitleLanguageSuggestions = snapshot.subtitleLanguageSuggestions,
                metadataLanguageSuggestions = snapshot.metadataLanguageSuggestions,
            )
        }
    }

    private data class PlayerSettingsSnapshot(
        val quality: String,
        val maxBitrateKbps: Int?,
        val audioLanguage: String,
        val introSkipMode: IntroSkipMode,
        val autoSkipCredits: Boolean,
    )

    private fun observePlayerSettings() {
        combine(
            playerSettingsStore.preferredQualityFlow,
            playerSettingsStore.maxBitrateKbpsFlow,
            playerSettingsStore.audioLanguageFlow,
            playerSettingsStore.introSkipModeFlow,
            playerSettingsStore.autoSkipCreditsFlow,
            ::PlayerSettingsSnapshot,
        ).onEach { snap ->
            _uiState.update {
                it.copy(
                    qualityResolution = snap.quality,
                    maxBitrateKbps = snap.maxBitrateKbps,
                    audioLanguage = snap.audioLanguage,
                    introSkipMode = snap.introSkipMode,
                    autoSkipCredits = snap.autoSkipCredits,
                )
            }
        }.launchIn(viewModelScope)
        playerSettingsStore.bufferingQualityModeFlow.onEach { mode ->
            _uiState.update { it.copy(bufferingQualityMode = mode) }
        }.launchIn(viewModelScope)
        playerSettingsStore.bufferingQualityModeSupportedFlow.onEach { supported ->
            _uiState.update { it.copy(bufferingQualityModeSupported = supported) }
        }.launchIn(viewModelScope)
        combine(
            playerSettingsStore.cellularPreferredQualityFlow,
            playerSettingsStore.cellularMaxBitrateKbpsFlow,
        ) { resolution, bitrate -> resolution to bitrate }.onEach { (resolution, bitrate) ->
            _uiState.update { it.copy(cellularQualityResolution = resolution, cellularMaxBitrateKbps = bitrate) }
        }.launchIn(viewModelScope)
        playerSettingsStore.downloadsWifiOnlyFlow.onEach { wifiOnly ->
            _uiState.update { it.copy(downloadsWifiOnly = wifiOnly) }
        }.launchIn(viewModelScope)
        playerSettingsStore.deleteWatchedForNewMonitorsFlow.onEach { delete ->
            _uiState.update { it.copy(deleteWatchedForNewMonitors = delete) }
        }.launchIn(viewModelScope)
        playerSettingsStore.keepWatchedDownloadsFlow.onEach { keepWatched ->
            _uiState.update { it.copy(keepWatchedDownloads = keepWatched) }
        }.launchIn(viewModelScope)
        val downloadCapability = downloadsRepository?.capability ?: MutableStateFlow(null)
        combine(playerSettingsStore.defaultDownloadQualityFlow, downloadCapability) { quality, capability ->
            val offered = capability?.allowedQualities() ?: DownloadQuality.entries
            val allowed = capability == null || (capability.enabled && capability.downloadAllowed)
            _uiState.update {
                it.copy(
                    downloadsCapabilityAllowed = allowed,
                    // The preset new downloads will actually use.
                    defaultDownloadQuality = capability.labelFor(capability.effectiveDefault(DownloadQuality.fromWire(quality))),
                    downloadQualityOptions = offered.map { preset -> capability.labelFor(preset) },
                )
            }
        }.launchIn(viewModelScope)
        // Opening Settings refreshes the capability, as the detail screen does,
        // so the labels reflect the server's current download settings.
        downloadsRepository?.let { repository -> viewModelScope.launch { repository.refreshCapability() } }
        playerSettingsStore.pictureInPictureEnabledFlow.onEach { enabled ->
            _uiState.update { it.copy(pictureInPictureEnabled = enabled) }
        }.launchIn(viewModelScope)

        playerSettingsStore.hdrEnabledFlow.onEach { enabled ->
            _uiState.update { it.copy(hdrEnabled = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.dolbyVisionEnabledFlow.onEach { enabled ->
            _uiState.update { it.copy(dolbyVisionEnabled = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.dvProfile7HDR10FallbackFlow.onEach { enabled ->
            _uiState.update { it.copy(dvProfile7HDR10Fallback = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.autoSkipRecapFlow.onEach { enabled ->
            _uiState.update { it.copy(autoSkipRecap = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.nextUpEnabledFlow.onEach { enabled ->
            _uiState.update { it.copy(nextUpEnabled = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.nextUpEnabledSupportedFlow.onEach { supported ->
            _uiState.update { it.copy(nextUpEnabledSupported = supported) }
        }.launchIn(viewModelScope)
        combine(
            playerSettingsStore.themeMusicEnabledFlow,
            playerSettingsStore.themeMusicLoopFlow,
        ) { enabled, loop -> enabled to loop }.onEach { (enabled, loop) ->
            _uiState.update { it.copy(themeMusicEnabled = enabled, themeMusicLoop = loop) }
        }.launchIn(viewModelScope)
        playerSettingsStore.subtitleMatchesDeviceFlow.onEach { enabled ->
            _uiState.update { it.copy(subtitleMatchesDevice = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.subtitleUsesDeviceOverrideFlow.onEach { enabled ->
            _uiState.update { it.copy(subtitleUsesDeviceOverride = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.showAudiobooksFlow.onEach { enabled ->
            _uiState.update { it.copy(showAudiobooks = enabled) }
        }.launchIn(viewModelScope)
        playerSettingsStore.subtitleAppearanceFlow.onEach { appearance ->
            _uiState.update { it.copy(subtitleAppearance = appearance) }
        }.launchIn(viewModelScope)
        playerSettingsStore.effectiveSubtitleAppearanceFlow.onEach { appearance ->
            _uiState.update { it.copy(effectiveSubtitleAppearance = appearance) }
        }.launchIn(viewModelScope)
        playerSettingsStore.subtitleTextOpacitySupportedFlow.onEach { supported ->
            _uiState.update { it.copy(subtitleTextOpacitySupported = supported) }
        }.launchIn(viewModelScope)
        liveTvStore?.let(playerSettingsStore::liveBufferFlow)?.onEach { buffer ->
            _uiState.update { it.copy(liveBuffer = buffer) }
        }?.launchIn(viewModelScope)
        playerSettingsStore.deviceOverrideKeysFlow.onEach { keys ->
            _uiState.update { it.copy(deviceOverrides = keys) }
        }.launchIn(viewModelScope)
        playerSettingsStore.subtitleBrightnessFlow.onEach { brightness ->
            _uiState.update { it.copy(subtitleBrightness = brightness) }
        }.launchIn(viewModelScope)
        playerSettingsStore.subtitleBrightnessSupportedFlow.onEach { supported ->
            _uiState.update { it.copy(subtitleBrightnessSupported = supported) }
        }.launchIn(viewModelScope)
    }

    fun setDownloadsWifiOnly(value: Boolean) {
        viewModelScope.launch { playerSettingsStore.setDownloadsWifiOnly(value) }
    }

    fun setDeleteWatchedForNewMonitors(value: Boolean) {
        viewModelScope.launch { playerSettingsStore.setDeleteWatchedForNewMonitors(value) }
    }

    fun setKeepWatchedDownloads(value: Boolean) {
        viewModelScope.launch { playerSettingsStore.setKeepWatchedDownloads(value) }
    }

    fun setDefaultDownloadQuality(value: String) {
        viewModelScope.launch {
            playerSettingsStore.setDefaultDownloadQuality(downloadQualityWireValue(value))
        }
    }

    // Separate from observePlayerSettings() because combine() has no typed
    // overload past 5 flows — these behavior settings get their own.
    private fun observePlaybackBehaviorSettings() {
        combine(
            playerSettingsStore.resumeRewindSecondsFlow,
            playerSettingsStore.passOutThresholdFlow,
            playerSettingsStore.autoPlayNextFlow,
            playerSettingsStore.nextUpPromptSecondsFlow,
        ) { rewind, threshold, autoPlayNext, nextUpPrompt ->
            _uiState.update {
                it.copy(
                    resumeRewindSeconds = rewind,
                    passOutThreshold = threshold,
                    autoPlayNext = autoPlayNext,
                    nextUpPromptSeconds = nextUpPrompt,
                )
            }
        }.launchIn(viewModelScope)
    }

    fun setResumeRewindSeconds(value: Int) {
        viewModelScope.launch { playerSettingsStore.setResumeRewindSeconds(value) }
    }

    fun setAutoPlayNext(value: Boolean) {
        viewModelScope.launch { playerSettingsStore.setAutoPlayNext(value) }
    }

    fun setNextEpisodeMode(mode: NextEpisodeMode) {
        viewModelScope.launch { playerSettingsStore.setNextEpisodeMode(mode) }
    }

    fun setThemeMusicMode(mode: ThemeMusicMode) {
        viewModelScope.launch { playerSettingsStore.setThemeMusicMode(mode) }
    }

    fun setAutoSkipRecap(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setAutoSkipRecap(enabled) }
    }

    fun setHdrEnabled(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setHdrEnabled(enabled) }
    }

    fun setNextUpPromptSeconds(value: Int) {
        viewModelScope.launch { playerSettingsStore.setNextUpPromptSeconds(value) }
    }

    fun setPassOutThreshold(value: Int) {
        viewModelScope.launch { playerSettingsStore.setPassOutThreshold(value) }
    }

    // -- Notifications (in-app) --

    /**
     * Folds capability + preferences into UI state. The section is gated on the
     * server reporting in-app notifications enabled AND preferences having
     * loaded — a failed fetch leaves both null, so the section stays hidden and
     * no toggles (least of all push) ever render. Refresh runs on init.
     */
    private fun observeNotifications() {
        combine(
            notificationsRepository.capability,
            notificationsRepository.preferences,
        ) { capability, preferences ->
            val available = capability?.inApp?.enabled == true
            _uiState.update { state ->
                if (!available || preferences == null) {
                    state.copy(notificationsAvailable = false)
                } else {
                    state.copy(
                        notificationsAvailable = true,
                        notificationsEnabled = preferences.enabled,
                        notifyNextUp = preferences.notifyNextUp,
                    )
                }
            }
        }.launchIn(viewModelScope)

        viewModelScope.launch { notificationsRepository.loadCapability() }
        viewModelScope.launch { notificationsRepository.loadPreferences() }
    }

    // -- Media cards --

    private fun observeCardPresentation() {
        cardPresentationStore.state.onEach { state ->
            _uiState.update { it.copy(cardPresentation = state) }
        }.launchIn(viewModelScope)
        cardPresentationStore.saveFailed.onEach { failed ->
            _uiState.update { it.copy(cardSaveFailed = failed) }
        }.launchIn(viewModelScope)
        // The provider above the nav graph hydrates too, but this screen can
        // be reached before any card rendered — make hydration unconditional.
        viewModelScope.launch { cardPresentationStore.hydrateIfNeeded() }
    }

    fun setCardPosterSize(size: CardPosterSize) {
        setCardPresentation(
            _uiState.value.cardPresentation.presentation.copy(posterSize = size),
        )
    }

    /**
     * Optimistic write at `profile_client` — the store also clears any stale
     * `profile_device` row so a legacy override never silently shadows edits.
     */
    private fun setCardPresentation(presentation: CardPresentation) {
        cardPresentationStore.set(presentation, deviceOnly = false)
    }

    // -- Spoilers --

    private fun observeEpisodeSpoilers() {
        episodeSpoilerStore.state.onEach { state ->
            _uiState.update { it.copy(episodeSpoilers = state) }
        }.launchIn(viewModelScope)
        episodeSpoilerStore.saveError.onEach { error ->
            _uiState.update { it.copy(episodeSpoilerSaveError = error) }
        }.launchIn(viewModelScope)
        // Opening Settings is a refresh edge, so a change made on another
        // device shows here without waiting for the next foreground.
        viewModelScope.launch { episodeSpoilerStore.refresh() }
    }

    fun setHideUnwatchedEpisodeImages(enabled: Boolean) {
        episodeSpoilerStore.set(EpisodeSpoilerSetting.Images, enabled)
    }

    fun setHideUnwatchedEpisodeOverviews(enabled: Boolean) {
        episodeSpoilerStore.set(EpisodeSpoilerSetting.Overviews, enabled)
    }

    // -- Advisory age --

    private fun observeAdvisoryAge() {
        val store = advisoryAgeStore ?: return
        store.state.onEach { state ->
            _uiState.update { it.copy(advisoryAge = state) }
        }.launchIn(viewModelScope)
        store.saveError.onEach { error ->
            _uiState.update { it.copy(advisoryAgeSaveError = error) }
        }.launchIn(viewModelScope)
        viewModelScope.launch { store.refresh() }
    }

    fun setShowAdvisoryAge(enabled: Boolean) {
        advisoryAgeStore?.setShowAdvisoryAge(enabled)
    }

    fun setNotificationsEnabled(value: Boolean) {
        updateNotificationPreferences(NotificationPreferencesUpdate(enabled = value))
    }

    fun setNotifyNextUp(value: Boolean) {
        updateNotificationPreferences(NotificationPreferencesUpdate(notifyNextUp = value))
    }

    /**
     * Sends a partial PUT (one named field) and lets the repository's
     * preferences flow drive the UI back to the server's truth.
     */
    private fun updateNotificationPreferences(update: NotificationPreferencesUpdate) {
        viewModelScope.launch { notificationsRepository.updatePreferences(update) }
    }

    fun logout() {
        viewModelScope.launch {
            // Pushes in-flight settings, then drops per-profile cached prefs so
            // the next user doesn't see stale rows flash before the fresh fetch.
            if (signOutTeardown.signOut()) _uiState.update { it.copy(loggedOut = true) }
        }
    }

    fun onLogoutConsumed() {
        _uiState.update { it.copy(loggedOut = false) }
    }

    // -- Changes the server doesn't have --

    private fun observeUnsavedSettings() {
        playerSettingsStore.unsavedSettingsFlow.onEach { unsaved ->
            val before = _uiState.value.unsaved
            // No longer held, or refused by a retry: the server's value counts again.
            val settled = (before.held - unsaved.held) + (unsaved.refused - before.refused)
            _uiState.update {
                it.copy(unsaved = unsaved, discardNeedsServer = it.discardNeedsServer && unsaved.held.isNotEmpty())
            }
            // The profile's own settings live here, not in the player settings store.
            if (settled.any { SettingsPage.General.shows(it) || SettingsPage.Subtitles.shows(it) }) reloadProfileSettings()
        }.launchIn(viewModelScope)
    }

    fun retryUnsavedSettings(page: SettingsPage) {
        val keys = _uiState.value.unsaved.on(page).held
        _uiState.update { it.copy(discardNeedsServer = false) }
        viewModelScope.launch { playerSettingsStore.retryUnsavedSettings(keys) }
    }

    private var discarding: Job? = null

    fun discardUnsavedSettings(page: SettingsPage) {
        if (discarding?.isActive == true) return
        val keys = _uiState.value.unsaved.on(page).held
        discarding = viewModelScope.launch {
            val result = profileSettings.discarding(_uiState.value.settingsAvailability) {
                playerSettingsStore.discardUnsavedSettings(keys)
            }
            _uiState.update { it.copy(discardNeedsServer = result == null) }
            if (result != null) {
                applyLoaded(result)
                activeProfileStore.update(result::appliedTo)
            }
        }
    }

    fun dismissRefusedSettings(page: SettingsPage) {
        val keys = _uiState.value.unsaved.on(page).refused
        viewModelScope.launch {
            playerSettingsStore.dismissRefusedSettings(keys)
            reloadProfileSettings()
        }
    }

    // -- Playback --

    /** The resolution ceiling, independent of the bitrate. */
    fun setPreferredQuality(resolution: String) {
        viewModelScope.launch { playerSettingsStore.setPreferredQuality(resolution) }
    }

    /** The bitrate ceiling, independent of the resolution; null is no limit. */
    fun setMaxBitrateKbps(kbps: Int?) {
        viewModelScope.launch { playerSettingsStore.setMaxBitrateKbps(kbps) }
    }

    /** Applies one cellular preset — the two axes it decomposes into. */
    fun setCellularQualityPreset(presetId: String) {
        val preset = QualityPresets.byId(presetId) ?: return
        viewModelScope.launch {
            playerSettingsStore.setCellularQuality(preset.resolution, preset.bitrateKbps)
        }
    }

    /** [language] is a BCP 47 tag, or "" for no preference. */
    fun setAudioLanguage(language: String) {
        viewModelScope.launch {
            playerSettingsStore.setAudioLanguage(language)
        }
    }

    fun setIntroSkipMode(mode: IntroSkipMode) {
        viewModelScope.launch { playerSettingsStore.setIntroSkipMode(mode) }
    }

    fun setBufferingQualityMode(mode: BufferingQualityMode) {
        viewModelScope.launch { playerSettingsStore.setBufferingQualityMode(mode) }
    }

    fun setLiveBuffer(seconds: Int?) {
        viewModelScope.launch { playerSettingsStore.setLiveBufferSeconds(seconds) }
    }

    /**
     * Forgets the learned limit, then reads the connection again so the row
     * goes and the Connection group's Auto budget, which the limit capped,
     * catches up.
     */
    fun resetLearnedLimit() {
        val repository = playbackConnection ?: return
        if (learnedLimitResetInFlight) return
        learnedLimitResetInFlight = true
        _uiState.update { it.copy(learnedLimitResetFailed = false) }
        viewModelScope.launch {
            try {
                if (repository.resetLearnedLimit() is ApiResult.Success) {
                    connectionSpeed?.read()
                } else {
                    _uiState.update { it.copy(learnedLimitResetFailed = true) }
                }
            } finally {
                learnedLimitResetInFlight = false
            }
        }
    }

    fun setAutoSkipCredits(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setAutoSkipCredits(enabled) }
    }

    fun setPictureInPictureEnabled(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setPictureInPictureEnabled(enabled) }
    }

    fun setDolbyVisionEnabled(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setDolbyVisionEnabled(enabled) }
    }

    fun setDvProfile7HDR10Fallback(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setDvProfile7HDR10Fallback(enabled) }
    }

    fun setSubtitleMatchesDevice(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setSubtitleMatchesDevice(enabled) }
    }

    fun setSubtitleDeviceOverrideEnabled(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setSubtitleDeviceOverrideEnabled(enabled) }
    }

    fun setSubtitleBrightness(range: org.siloserver.silo.model.settings.SubtitleDynamicRange, percent: Int) {
        viewModelScope.launch { playerSettingsStore.updateSubtitleBrightness { it.withRange(range, percent) } }
    }

    /** Restores subtitle font, color, background, position, and brightness to defaults. */
    fun resetSubtitleStyle() {
        viewModelScope.launch {
            playerSettingsStore.setSubtitleAppearance(org.siloserver.silo.model.settings.SubtitleAppearance.DEFAULT)
            playerSettingsStore.flushProjectedSubtitleAppearance()
            playerSettingsStore.resetSubtitleBrightness()
        }
    }

    fun setShowAudiobooks(enabled: Boolean) {
        viewModelScope.launch { playerSettingsStore.setShowAudiobooks(enabled) }
    }

    /**
     * Commits a subtitle-appearance change via a transform rather than a
     * precomputed value (replaced the former `setSubtitleAppearance`).
     * [PlayerSettingsStore.updateSubtitleAppearance][org.siloserver.silo.common.settings.PlayerSettingsStore.updateSubtitleAppearance]
     * applies it atomically inside the store's own write transaction, so two
     * edits committing around the same time (e.g. two opacity fields as the
     * sheet is dismissed) can't race on a snapshot read before either writes.
     */
    fun editSubtitleAppearance(
        transform: (org.siloserver.silo.model.settings.SubtitleAppearance) -> org.siloserver.silo.model.settings.SubtitleAppearance,
    ) {
        viewModelScope.launch {
            playerSettingsStore.updateSubtitleAppearance(transform)
            playerSettingsStore.flushProjectedSubtitleAppearance()
        }
    }

    /** "Use Profile Settings": clears every setting this device holds its own value for. */
    fun resetPlaybackOverrides() {
        viewModelScope.launch {
            val landed = playerSettingsStore.resetAllDeviceSettings()
            _uiState.update { it.copy(playbackOverridesReset = landed) }
        }
    }

    fun onPlaybackOverridesResetShown() {
        _uiState.update { it.copy(playbackOverridesReset = null) }
    }

    /** Goes back to the profile's value for one setting's control on this device. */
    fun useProfileSetting(key: String) {
        viewModelScope.launch { playerSettingsStore.resetDeviceSetting(key) }
    }

    /** Lifecycle hook — call from ON_STOP so debounced writes survive. */
    fun flushPendingSettings() {
        viewModelScope.launch { playerSettingsStore.flushPendingDeviceSettings() }
    }

    // -- Subtitles --

    // These four are profile-scoped canonical settings. They used to ride
    // named columns on PUT /profiles/{id}; each now writes exactly the one key
    // it changes at scope=profile, so a failed write cannot also revert the
    // other three (which sending the whole triple every time did).
    //
    // Each applies optimistically and rolls back only if the state still shows
    // the value it wrote — a newer edit landing during the request wins. A
    // change that isn't saved yet but is kept for another try stays on screen.

    fun setMetadataLanguage(code: String) {
        val previous = _uiState.value.metadataLanguage
        _uiState.update { it.copy(metadataLanguage = code) }
        viewModelScope.launch {
            val result = profileSettings.setMetadataLanguage(code)
            if (result.waiting) return@launch
            if (!result.succeeded) {
                _uiState.update {
                    if (it.metadataLanguage == code) it.copy(metadataLanguage = previous) else it
                }
            } else {
                applyResolved(result.snapshot, edited = code) { it.metadataLanguage }
            }
        }
    }

    // The subtitle setters below also store each write's confirmed value in
    // the cached profile, which offline playback reads for its subtitle
    // preferences. Only a newer successful write to the same field supersedes
    // a confirmed value; pending or failed edits leave that value available.
    // A change that is kept for another try counts too: it is what Settings shows.

    /** [language] is a BCP 47 tag, or "" for off. */
    fun setSubtitleLanguage(language: String) {
        val editGeneration = ++subtitleLanguageEditGeneration
        val previous = _uiState.value.subtitleLanguage
        _uiState.update { it.copy(subtitleLanguage = language) }
        viewModelScope.launch {
            val result = profileSettings.setSubtitleLanguage(language)
            if (result.waiting || result.succeeded) _uiState.update { it.copy(subtitleLanguageKnown = true) }
            if (result.waiting) {
                activeProfileStore.update { it.copy(subtitleLanguage = language) }
                return@launch
            }
            if (!result.succeeded) {
                _uiState.update {
                    if (it.subtitleLanguage == language) it.copy(subtitleLanguage = previous) else it
                }
            } else {
                if (editGeneration > subtitleLanguageConfirmedGeneration) {
                    applyResolved(result.snapshot, edited = language) { it.subtitleLanguage }
                    subtitleLanguageConfirmedGeneration = editGeneration
                    val confirmed = result.snapshot?.subtitleLanguage ?: language
                    activeProfileStore.update { it.copy(subtitleLanguage = confirmed) }
                }
            }
        }
    }

    /** [language] is a BCP 47 tag, or "" for none. */
    fun setSubtitleFallbackLanguage(language: String) {
        val editGeneration = ++subtitleFallbackEditGeneration
        val previous = _uiState.value.subtitleFallbackLanguage
        _uiState.update { it.copy(subtitleFallbackLanguage = language) }
        viewModelScope.launch {
            val result = profileSettings.setSubtitleFallbackLanguage(language)
            if (result.waiting) {
                if (editGeneration > subtitleFallbackConfirmedGeneration) {
                    subtitleFallbackConfirmedGeneration = editGeneration
                    activeProfileStore.update { it.copy(subtitleFallbackLanguage = language) }
                }
                return@launch
            }
            if (!result.succeeded) {
                _uiState.update {
                    if (it.subtitleFallbackLanguage == language) it.copy(subtitleFallbackLanguage = previous) else it
                }
            } else if (editGeneration > subtitleFallbackConfirmedGeneration) {
                applyResolved(result.snapshot, edited = language) { it.subtitleFallbackLanguage }
                subtitleFallbackConfirmedGeneration = editGeneration
                val confirmed = result.snapshot?.subtitleFallbackLanguage ?: language
                activeProfileStore.update { it.copy(subtitleFallbackLanguage = confirmed) }
            }
        }
    }

    fun setSubtitleMode(mode: SubtitleMode) {
        val editGeneration = ++subtitleModeEditGeneration
        val previous = _uiState.value.subtitleMode
        _uiState.update { it.copy(subtitleMode = mode) }
        viewModelScope.launch {
            val result = profileSettings.setSubtitleMode(mode.wire)
            if (result.waiting) {
                activeProfileStore.update { it.copy(subtitleMode = mode.wire) }
                return@launch
            }
            if (!result.succeeded) {
                _uiState.update {
                    if (it.subtitleMode == mode) it.copy(subtitleMode = previous) else it
                }
            } else {
                if (editGeneration > subtitleModeConfirmedGeneration) {
                    applyResolved(result.snapshot, edited = mode.wire) { it.subtitleMode }
                    subtitleModeConfirmedGeneration = editGeneration
                    val confirmed = result.snapshot?.subtitleMode ?: mode.wire
                    activeProfileStore.update { it.copy(subtitleMode = confirmed) }
                }
            }
        }
    }

    /** Always on and the preferred [language] it needs, saved together. */
    fun setAlwaysOnWithLanguage(language: String) {
        val languageGeneration = ++subtitleLanguageEditGeneration
        val modeGeneration = ++subtitleModeEditGeneration
        val mode = SubtitleMode.ALWAYS
        val previous = _uiState.value
        _uiState.update { it.copy(subtitleLanguage = language, subtitleMode = mode) }
        viewModelScope.launch {
            val result = profileSettings.setAlwaysOnWithLanguage(language)
            if (result.waiting) {
                activeProfileStore.update { it.copy(subtitleLanguage = language, subtitleMode = mode.wire) }
                return@launch
            }
            if (!result.succeeded) {
                _uiState.update {
                    it.copy(
                        subtitleLanguage = if (it.subtitleLanguage == language) previous.subtitleLanguage else it.subtitleLanguage,
                        subtitleMode = if (it.subtitleMode == mode) previous.subtitleMode else it.subtitleMode,
                    )
                }
                return@launch
            }
            if (languageGeneration > subtitleLanguageConfirmedGeneration) {
                applyResolved(result.snapshot, edited = language) { it.subtitleLanguage }
                subtitleLanguageConfirmedGeneration = languageGeneration
                val confirmed = result.snapshot?.subtitleLanguage ?: language
                activeProfileStore.update { it.copy(subtitleLanguage = confirmed) }
            }
            if (modeGeneration > subtitleModeConfirmedGeneration) {
                applyResolved(result.snapshot, edited = mode.wire) { it.subtitleMode }
                subtitleModeConfirmedGeneration = modeGeneration
                val confirmed = result.snapshot?.subtitleMode ?: mode.wire
                activeProfileStore.update { it.copy(subtitleMode = confirmed) }
            }
        }
    }

    fun setShowForcedSubtitles(enabled: Boolean) {
        val editGeneration = ++forcedSubtitlesEditGeneration
        val previous = _uiState.value.showForcedSubtitles
        _uiState.update { it.copy(showForcedSubtitles = enabled) }
        viewModelScope.launch {
            val result = profileSettings.setShowForcedSubtitles(enabled)
            if (result.waiting) {
                activeProfileStore.update { it.copy(showForcedSubtitles = enabled) }
                return@launch
            }
            if (!result.succeeded) {
                _uiState.update {
                    if (it.showForcedSubtitles == enabled) it.copy(showForcedSubtitles = previous) else it
                }
            } else {
                if (editGeneration > forcedSubtitlesConfirmedGeneration) {
                    applyResolved(result.snapshot, edited = enabled.toString()) {
                        it.showForcedSubtitles.toString()
                    }
                    forcedSubtitlesConfirmedGeneration = editGeneration
                    val confirmed = result.snapshot?.showForcedSubtitles ?: enabled
                    activeProfileStore.update { it.copy(showForcedSubtitles = confirmed) }
                }
            }
        }
    }

    /**
     * Replaces the optimistic values with what the server actually resolves.
     *
     * A successful PUT stores the authored value; it does not make it
     * effective. Policy can narrow it, and a device-scoped row for the same key
     * outranks the profile row these setters write — so the screen would
     * otherwise show a preference playback is not using. Skipped when a newer
     * edit for the *same* field landed while the round trip was in flight
     * ([edited] no longer matches [fieldOf]), which the optimistic rollback
     * above guards the same way.
     */
    private fun applyResolved(
        snapshot: ProfileSettingsController.Snapshot?,
        edited: String,
        fieldOf: (ProfileSettingsController.Snapshot) -> String,
    ) {
        if (snapshot == null) return
        if (fieldOf(snapshot) == edited) {
            _uiState.update {
                it.copy(
                    audioLanguageSuggestions = snapshot.audioLanguageSuggestions,
                    subtitleLanguageSuggestions = snapshot.subtitleLanguageSuggestions,
                    metadataLanguageSuggestions = snapshot.metadataLanguageSuggestions,
                )
            }
            return
        }
        _uiState.update { state ->
            state.copy(
                subtitleLanguage = snapshot.subtitleLanguage,
                subtitleFallbackLanguage = snapshot.subtitleFallbackLanguage,
                subtitleMode = SubtitleMode.fromWire(snapshot.subtitleMode),
                showForcedSubtitles = snapshot.showForcedSubtitles,
                metadataLanguage = snapshot.metadataLanguage,
                audioLanguageSuggestions = snapshot.audioLanguageSuggestions,
                subtitleLanguageSuggestions = snapshot.subtitleLanguageSuggestions,
                metadataLanguageSuggestions = snapshot.metadataLanguageSuggestions,
            )
        }
    }

    // A shown label is the preset's bitrate label plus an optional
    // " · up to …" suffix, so the bitrate part alone identifies the preset
    // even if the capability refreshed after the list was drawn.
    private fun downloadQualityWireValue(value: String): String =
        DownloadQuality.entries.firstOrNull { it.label == value.substringBefore(" · ") }?.wire
            ?: DownloadQuality.Original.wire
}
