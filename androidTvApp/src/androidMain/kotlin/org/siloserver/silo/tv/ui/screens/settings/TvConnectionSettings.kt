package org.siloserver.silo.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.settings.ConnectionPathUiState
import org.siloserver.silo.common.settings.ConnectionSpeedUiState
import org.siloserver.silo.common.settings.connectionRateLabel
import org.siloserver.silo.common.settings.connectionSpeedLabel
import org.siloserver.silo.common.settings.connectionSpeedMessageLabel
import org.siloserver.silo.common.settings.directSpeedLabel
import org.siloserver.silo.common.settings.rememberMinuteClock

/**
 * Playback → Connection (the buffering-quality spec's *Reporting and
 * display*, phase 2): the Silo Direct **Connection path** row when [path]
 * shows it, which opens its picker, then, when [speed] is given (the server
 * measures speed), a focusable **Connection speed** row that runs Test speed,
 * the measured speed under it, the Silo Direct connection speed while the
 * account has a Direct client, then Auto's budget. A TV has no Cellular
 * quality settings; on a metered network the note that speed tests are
 * skipped replaces the speed, and Test speed and the budget line hide. The
 * copy is the spec's.
 */
@Composable
internal fun TvConnectionSettingsGroup(
    speed: ConnectionSpeedUiState?,
    path: ConnectionPathUiState,
    onTestSpeed: () -> Unit,
    onConnectionPath: () -> Unit,
) {
    val now by rememberMinuteClock()
    SettingsGroup(title = stringResource(R.string.settings_connection_title)) {
        if (path.visible) {
            SettingsValueRow(
                label = stringResource(R.string.settingsManifest_playback_connection_path_label),
                value = stringResource(
                    if (path.directOnly) {
                        R.string.settingsManifest_playback_connection_path_option_direct_only
                    } else {
                        R.string.settingsManifest_playback_connection_path_option_automatic
                    },
                ),
                onClick = onConnectionPath,
            )
            SettingsFooterText(text = stringResource(R.string.settingsManifest_playback_connection_path_description))
            if (path.deviceLimit) SettingsFooterText(text = stringResource(R.string.error_direct_device_limit))
        }
        if (speed == null) return@SettingsGroup
        if (speed.skipped != null) {
            SettingsInfoRow(label = stringResource(R.string.settings_connection_speed), value = "")
            SettingsFooterText(text = stringResource(R.string.settings_connection_skippedMetered))
        } else {
            // Stays enabled while a test runs, so focus never drops off it; a
            // second press is ignored.
            SettingsValueRow(
                label = stringResource(R.string.settings_connection_speed),
                value = stringResource(
                    if (speed.testing) R.string.settings_connection_testing else R.string.settings_connection_test,
                ),
                onClick = onTestSpeed,
            )
            SettingsFooterText(text = connectionSpeedLabel(speed.reading, now))
            speed.direct?.let { direct ->
                SettingsInfoRow(
                    label = stringResource(R.string.settings_connection_directSpeed),
                    value = directSpeedLabel(direct, now),
                    singleLine = false,
                )
            }
            speed.message?.let { SettingsFooterText(text = connectionSpeedMessageLabel(it)) }
            speed.autoBudgetKbps?.let {
                SettingsFooterText(text = stringResource(R.string.settings_connection_budget, connectionRateLabel(it)))
            }
        }
    }
}
