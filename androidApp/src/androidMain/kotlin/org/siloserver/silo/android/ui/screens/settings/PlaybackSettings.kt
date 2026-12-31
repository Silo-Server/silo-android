package org.siloserver.silo.android.ui.screens.settings

import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.settings.ConnectionSpeedUiState
import org.siloserver.silo.common.settings.LiveBuffer
import org.siloserver.silo.common.settings.UseProfileSettingsCopy
import org.siloserver.silo.common.settings.bufferingQualityModeLabel
import org.siloserver.silo.common.settings.choices
import org.siloserver.silo.common.settings.connectionRateLabel
import org.siloserver.silo.common.settings.connectionSpeedLabel
import org.siloserver.silo.common.settings.connectionSpeedMessageLabel
import org.siloserver.silo.common.settings.connectionSpeedSkipLabel
import org.siloserver.silo.common.settings.directSpeedLabel
import org.siloserver.silo.common.settings.label
import org.siloserver.silo.common.settings.learnedLimitLabel
import org.siloserver.silo.common.settings.rememberMinuteClock
import org.siloserver.silo.domain.player.BufferingQualityMode
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.model.settings.CellularQuality
import org.siloserver.silo.model.settings.LanguageOptions
import org.siloserver.silo.model.settings.NextEpisodeMode
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.QualityChoices
import org.siloserver.silo.model.settings.QualityPresets
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.network.apiv2.PlaybackLearnedLimitV2

private val defaultPassOutOptions = listOf(0, 2, 3, 4, 5)

/** Lossless pass-out threshold options preserving any stored value in 0..20 (`gpt-17`). */
internal fun passOutThresholdOptionsFor(current: Int): List<Int> {
    val safe = current.coerceIn(0, 20)
    return (defaultPassOutOptions + safe).distinct().sorted()
}

@Composable
private fun passOutThresholdLabel(count: Int) =
    if (count <= 0) stringResource(CommonR.string.settings_off)
    else LocaleFormat.integer(count, currentNumberLocale())

/**
 * Playback → Video quality: Resolution, Max bitrate, Cellular quality,
 * Lower quality when buffering (inline pills), Live TV buffer where there are
 * live channels, conditional Buffering limit + Reset,
 * a note when the account has its most devices on Silo Direct
 * ([directDeviceLimitReached]), and conditional Connection speed + Test with
 * the Silo Direct connection speed under it while the account has a Direct
 * client.
 */
@Composable
fun PlaybackVideoQualitySection(
    qualityResolution: String,
    maxBitrateKbps: Int?,
    cellularResolution: String,
    cellularMaxBitrateKbps: Int?,
    bufferingQualityMode: BufferingQualityMode,
    bufferingQualityModeSupported: Boolean,
    liveBuffer: LiveBuffer?,
    learnedLimit: PlaybackLearnedLimitV2?,
    learnedLimitResetFailed: Boolean,
    connectionSpeed: ConnectionSpeedUiState?,
    directDeviceLimitReached: Boolean,
    deviceOverrides: Set<String>,
    onResolutionSelected: (String) -> Unit,
    onMaxBitrateSelected: (Int?) -> Unit,
    onCellularPresetSelected: (String) -> Unit,
    onBufferingQualityModeChanged: (BufferingQualityMode) -> Unit,
    onLiveBufferSelected: (Int?) -> Unit,
    onResetLearnedLimit: () -> Unit,
    onTestSpeed: () -> Unit,
    onUseProfileSetting: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    fun overridden(key: String) = PlaybackSettingsKeys.hasDeviceOverride(deviceOverrides, key)
    val bitrateChoices = remember(maxBitrateKbps) { QualityChoices.bitrateChoices(maxBitrateKbps) }
    val cellularLabel = CellularQuality.label(cellularResolution, cellularMaxBitrateKbps)
    val cellularCustom = cellularLabel.takeIf {
        overridden(PlaybackSettingsKeys.CellularPreferredQuality) &&
            QualityPresets.presetFor(cellularResolution, cellularMaxBitrateKbps) == null
    }
    val cellularOptions = QualityPresets.ALL.map { it.label } + listOfNotNull(cellularCustom)
    val now by rememberMinuteClock()

    val connectionBudgetFooter = connectionSpeed?.takeIf { it.visible }?.autoBudgetKbps?.let {
        stringResource(CommonR.string.settings_connection_budget, connectionRateLabel(it))
    }
    val footer = listOfNotNull(
        stringResource(CommonR.string.settings_playback_videoQualityCaption),
        connectionBudgetFooter,
    ).joinToString(" ")

    SettingsSection(
        title = stringResource(CommonR.string.settings_playback_videoQualitySection),
        footer = footer,
        modifier = modifier,
    ) {
        val resolutionValue = QualityChoices.resolutionLabel(qualityResolution)
        val resolutionOptions = QualityChoices.RESOLUTIONS.map { it.label }
        ProfileBackedDropdownRow(
            label = stringResource(CommonR.string.settings_control_resolution),
            value = resolutionValue.text(),
            options = resolutionOptions.map { it.text() },
            selectedIndex = resolutionOptions.indexOf(resolutionValue),
            overridden = overridden(PlaybackSettingsKeys.PreferredQuality),
            onUseProfileSetting = { onUseProfileSetting(PlaybackSettingsKeys.PreferredQuality) },
            onIndexSelected = { onResolutionSelected(QualityChoices.RESOLUTIONS[it].value) },
            showDivider = false,
        )

        val bitrateValue = QualityChoices.bitrateLabel(maxBitrateKbps)
        val bitrateOptions = bitrateChoices.map { it.label }
        ProfileBackedDropdownRow(
            label = stringResource(CommonR.string.settings_control_bitrate),
            value = bitrateValue.text(),
            options = bitrateOptions.map { it.text() },
            selectedIndex = bitrateOptions.indexOf(bitrateValue),
            overridden = overridden(PlaybackSettingsKeys.MaxBitrateKbps),
            onUseProfileSetting = { onUseProfileSetting(PlaybackSettingsKeys.MaxBitrateKbps) },
            onIndexSelected = { onMaxBitrateSelected(bitrateChoices[it].value) },
        )

        ProfileBackedDropdownRow(
            label = stringResource(CommonR.string.settings_playback_cellularQuality),
            description = stringResource(CommonR.string.settings_playback_cellularQualityCaption),
            value = cellularLabel.text(),
            options = cellularOptions.map { it.text() },
            selectedIndex = cellularOptions.indexOf(cellularLabel),
            overridden = overridden(PlaybackSettingsKeys.CellularPreferredQuality),
            onUseProfileSetting = { onUseProfileSetting(PlaybackSettingsKeys.CellularPreferredQuality) },
            onIndexSelected = { index -> QualityPresets.ALL.getOrNull(index)?.let { onCellularPresetSelected(it.id) } },
        )

        if (bufferingQualityModeSupported) {
            val modes = listOf(
                BufferingQualityMode.ALWAYS,
                BufferingQualityMode.ASK,
                BufferingQualityMode.NEVER,
            )
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.settings_bufferingQuality_title),
                description = stringResource(CommonR.string.settings_playback_bufferingAutoCaption),
                options = modes.map { stringResource(bufferingQualityModeLabel(it)) },
                selectedIndex = modes.indexOf(bufferingQualityMode).coerceAtLeast(0),
                overridden = overridden(PlaybackSettingsKeys.BufferingQualityMode),
                onIndexSelected = { onBufferingQualityModeChanged(modes[it]) },
            )
        }

        if (liveBuffer != null) {
            val choices = liveBuffer.choices()
            SettingsIndexedDropdownRow(
                label = stringResource(CommonR.string.settings_liveBuffer_title),
                description = stringResource(CommonR.string.settings_liveBuffer_help),
                value = liveBuffer.label(),
                options = choices.map { it.second },
                selectedIndex = choices.indexOfFirst { it.first == liveBuffer.seconds.takeIf { liveBuffer.own } },
                overridden = liveBuffer.own,
                onIndexSelected = { onLiveBufferSelected(choices[it].first) },
            )
        }

        if (learnedLimit != null) {
            SettingsRow(label = learnedLimitLabel(learnedLimit), textAction = true) {
                TextButton(onClick = onResetLearnedLimit) {
                    Text(stringResource(CommonR.string.settings_learnedLimit_reset))
                }
            }
            if (learnedLimitResetFailed) {
                SettingsProse(body = stringResource(CommonR.string.settings_learnedLimit_resetFailed))
            }
        }

        if (directDeviceLimitReached) {
            SettingsProse(body = stringResource(CommonR.string.error_direct_device_limit))
        }

        if (connectionSpeed?.visible == true) {
            val skipped = connectionSpeed.skipped
            SettingsRow(
                label = stringResource(CommonR.string.settings_connection_speed),
                textAction = true,
                description = if (skipped != null) {
                    connectionSpeedSkipLabel(skipped)
                } else {
                    connectionSpeedLabel(connectionSpeed.reading, now)
                },
            ) {
                if (skipped == null) {
                    TextButton(onClick = onTestSpeed, enabled = !connectionSpeed.testing) {
                        Text(
                            stringResource(
                                if (connectionSpeed.testing) {
                                    CommonR.string.settings_connection_testing
                                } else {
                                    CommonR.string.settings_connection_test
                                },
                            ),
                        )
                    }
                }
            }
            connectionSpeed.direct?.let { direct ->
                SettingsRow(
                    label = stringResource(CommonR.string.settings_connection_directSpeed),
                    description = directSpeedLabel(direct, now),
                )
            }
            connectionSpeed.message?.takeIf { skipped == null }?.let {
                SettingsProse(body = connectionSpeedMessageLabel(it))
            }
        }
    }
}

/**
 * A menu for a setting the profile also holds. Its first option drops this
 * device's own value, and stays checked while there is none.
 * [selectedIndex] and [onIndexSelected] count [options] alone.
 */
@Composable
private fun ProfileBackedDropdownRow(
    label: String,
    value: String,
    options: List<String>,
    selectedIndex: Int,
    overridden: Boolean,
    onUseProfileSetting: () -> Unit,
    onIndexSelected: (Int) -> Unit,
    description: String? = null,
    showDivider: Boolean = true,
) {
    SettingsIndexedDropdownRow(
        label = label,
        description = description,
        value = value,
        options = listOf(UseProfileSettingsCopy.option) + options,
        selectedIndex = when {
            !overridden -> 0
            selectedIndex < 0 -> selectedIndex
            else -> selectedIndex + 1
        },
        overridden = overridden,
        onIndexSelected = { if (it == 0) onUseProfileSetting() else onIndexSelected(it - 1) },
        showDivider = showDivider,
    )
}

/**
 * Playback → Audio & episodes: Audio language, combined Next episode (`Auto-play | Ask | Off`),
 * Skip intros (`Never | Ask | Auto`), Skip recaps, Skip credits, Still watching prompt
 * (lossless for 0..20), and Picture-in-Picture. Rewind on resume is intentionally omitted
 * from Settings UI while keeping its silent 7s default.
 */
@Composable
fun PlaybackAudioEpisodesSection(
    audioLanguage: String,
    audioLanguageSuggestions: List<String>,
    nextEpisodeMode: NextEpisodeMode,
    nextUpEnabledSupported: Boolean,
    introSkipMode: IntroSkipMode,
    autoSkipRecap: Boolean,
    autoSkipCredits: Boolean,
    passOutThreshold: Int,
    pictureInPictureEnabled: Boolean,
    deviceOverrides: Set<String>,
    onAudioLanguageChanged: (String) -> Unit,
    onUseProfileSetting: (String) -> Unit,
    onNextEpisodeModeChanged: (NextEpisodeMode) -> Unit,
    onIntroSkipModeChanged: (IntroSkipMode) -> Unit,
    onAutoSkipRecapChanged: (Boolean) -> Unit,
    onAutoSkipCreditsChanged: (Boolean) -> Unit,
    onPassOutThresholdChanged: (Int) -> Unit,
    onPictureInPictureEnabledChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    fun overridden(key: String) = PlaybackSettingsKeys.hasDeviceOverride(deviceOverrides, key)
    val audioLanguageOptions = remember(audioLanguage, audioLanguageSuggestions) {
        LanguageOptions.namedOptions(
            key = SettingKeys.PLAYBACK_AUDIO_LANGUAGE,
            currentValue = audioLanguage,
            runtimeValues = audioLanguageSuggestions,
        )
    }
    val nextEpisodeChoices = remember(nextUpEnabledSupported) {
        if (nextUpEnabledSupported) {
            listOf(NextEpisodeMode.AutoPlay, NextEpisodeMode.Ask, NextEpisodeMode.Off)
        } else {
            listOf(NextEpisodeMode.AutoPlay, NextEpisodeMode.Ask)
        }
    }
    val introModes = listOf(IntroSkipMode.NEVER, IntroSkipMode.ASK, IntroSkipMode.ALWAYS)
    val passOutOptions = remember(passOutThreshold) { passOutThresholdOptionsFor(passOutThreshold) }

    SettingsSection(
        title = stringResource(CommonR.string.settings_playback_audioEpisodesSection),
        modifier = modifier,
    ) {
        val audioLanguageValue = LanguageOptions.label(audioLanguage, SettingKeys.PLAYBACK_AUDIO_LANGUAGE)
        val audioLanguageLabels = audioLanguageOptions.map { it.second }
        ProfileBackedDropdownRow(
            label = stringResource(CommonR.string.settings_control_audioLanguage),
            value = audioLanguageValue.text(),
            options = audioLanguageLabels.map { it.text() },
            selectedIndex = audioLanguageLabels.indexOf(audioLanguageValue),
            overridden = overridden(PlaybackSettingsKeys.AudioLanguage),
            onUseProfileSetting = { onUseProfileSetting(PlaybackSettingsKeys.AudioLanguage) },
            onIndexSelected = { onAudioLanguageChanged(audioLanguageOptions[it].first) },
            showDivider = false,
        )

        val effectiveNextMode = if (nextUpEnabledSupported) {
            nextEpisodeMode
        } else if (nextEpisodeMode == NextEpisodeMode.AutoPlay) {
            NextEpisodeMode.AutoPlay
        } else {
            NextEpisodeMode.Ask
        }
        SettingsSegmentedRow(
            label = stringResource(CommonR.string.settings_playback_nextEpisode),
            description = stringResource(CommonR.string.settings_playback_nextEpisodeCaption),
            options = nextEpisodeChoices.map { stringResource(nextEpisodeModeLabel(it)) },
            selectedIndex = nextEpisodeChoices.indexOf(effectiveNextMode).coerceAtLeast(0),
            overridden = overridden(PlaybackSettingsKeys.NextUpEnabled),
            onIndexSelected = { onNextEpisodeModeChanged(nextEpisodeChoices[it]) },
        )

        SettingsSegmentedRow(
            label = stringResource(CommonR.string.settings_control_intros),
            options = introModes.map { stringResource(introSkipModeLabel(it)) },
            selectedIndex = introModes.indexOf(introSkipMode).coerceAtLeast(0),
            overridden = overridden(PlaybackSettingsKeys.IntroSkipMode),
            onIndexSelected = { onIntroSkipModeChanged(introModes[it]) },
        )

        SettingsSwitchRow(
            label = stringResource(CommonR.string.settingsManifest_playback_auto_skip_recap_label),
            checked = autoSkipRecap,
            overridden = overridden(PlaybackSettingsKeys.AutoSkipRecap),
            onCheckedChange = onAutoSkipRecapChanged,
        )

        SettingsSwitchRow(
            label = stringResource(CommonR.string.settings_control_credits),
            checked = autoSkipCredits,
            overridden = overridden(PlaybackSettingsKeys.AutoSkipCredits),
            onCheckedChange = onAutoSkipCreditsChanged,
        )

        SettingsIndexedDropdownRow(
            label = stringResource(CommonR.string.settings_stillWatching_title),
            value = passOutThresholdLabel(passOutThreshold),
            options = passOutOptions.map { passOutThresholdLabel(it) },
            selectedIndex = passOutOptions.indexOf(passOutThreshold.coerceIn(0, 20)),
            onIndexSelected = { onPassOutThresholdChanged(passOutOptions[it]) },
        )

        SettingsSwitchRow(
            label = stringResource(CommonR.string.settings_playback_pictureInPicture),
            checked = pictureInPictureEnabled,
            onCheckedChange = onPictureInPictureEnabledChanged,
        )
    }
}

/**
 * Playback → Advanced: hardware display & audio passthrough toggles.
 */
@Composable
fun PlaybackAdvancedSection(
    hdrEnabled: Boolean,
    dolbyVisionEnabled: Boolean,
    dvProfile7HDR10Fallback: Boolean,
    onHdrEnabledChanged: (Boolean) -> Unit,
    onDolbyVisionEnabledChanged: (Boolean) -> Unit,
    onDvProfile7HDR10FallbackChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsSection(
        title = stringResource(CommonR.string.settings_playback_advanced),
        modifier = modifier,
    ) {
        SettingsSwitchRow(
            label = stringResource(CommonR.string.settingsManifest_player_hdr_enabled_label),
            checked = hdrEnabled,
            onCheckedChange = onHdrEnabledChanged,
            showDivider = false,
        )
        SettingsSwitchRow(
            label = stringResource(CommonR.string.settingsManifest_player_dolby_vision_enabled_label),
            checked = dolbyVisionEnabled,
            onCheckedChange = onDolbyVisionEnabledChanged,
        )
        if (dolbyVisionEnabled) {
            SettingsSwitchRow(
                label = stringResource(CommonR.string.settings_video_dvProfile7Fallback),
                checked = dvProfile7HDR10Fallback,
                onCheckedChange = onDvProfile7HDR10FallbackChanged,
            )
        }
    }
}

/**
 * Playback → Reset playback for this device (shown only when playback overrides
 * exist). Strictly resets Playback keys only (`gpt-3`).
 */
@Composable
fun PlaybackResetSection(onResetPlaybackOverrides: () -> Unit, modifier: Modifier = Modifier) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    SettingsSection(
        title = null,
        footer = UseProfileSettingsCopy.footer,
        modifier = modifier,
    ) {
        SettingsDestructiveRow(
            label = UseProfileSettingsCopy.resetAllRow,
            onClick = { confirming = true },
        )
    }
    if (confirming) {
        SiloConfirmDialog(
            title = UseProfileSettingsCopy.confirmTitle,
            body = UseProfileSettingsCopy.confirmMessage,
            confirmLabel = UseProfileSettingsCopy.confirmButton,
            onConfirm = {
                confirming = false
                onResetPlaybackOverrides()
            },
            onDismiss = { confirming = false },
        )
    }
}

@StringRes
internal fun nextEpisodeModeLabel(mode: NextEpisodeMode): Int = when (mode) {
    NextEpisodeMode.AutoPlay -> CommonR.string.settings_playback_nextEpisodeAutoPlay
    NextEpisodeMode.Ask -> CommonR.string.settings_playback_nextEpisodeAsk
    NextEpisodeMode.Off -> CommonR.string.settings_playback_nextEpisodeOff
}

@StringRes
private fun introSkipModeLabel(mode: IntroSkipMode): Int = when (mode) {
    IntroSkipMode.NEVER -> CommonR.string.settings_introSkip_never
    IntroSkipMode.ASK -> CommonR.string.settings_introSkip_ask
    IntroSkipMode.ALWAYS -> CommonR.string.settings_introSkip_always
}
