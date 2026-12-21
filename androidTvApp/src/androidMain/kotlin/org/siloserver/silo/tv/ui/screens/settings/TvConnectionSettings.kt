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
 * Playback → Connection rows integrated inside the Video quality section: the
 * Silo Direct **Connection path** row when [path] shows it, which opens its
 * picker, then, when [speed] is given (the server measures speed), the
 * measured speed alongside the inline **Test** action, reporting the Auto
 * budget or metered notice into the fixed bottom caption bar on focus, and
 * the Silo Direct connection speed under it while the account has a Direct
 * client.
 */
@Composable
internal fun TvConnectionSettingsRows(
    speed: ConnectionSpeedUiState?,
    path: ConnectionPathUiState,
    onTestSpeed: () -> Unit,
    onConnectionPath: () -> Unit,
) {
    val now by rememberMinuteClock()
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
            caption = stringResource(R.string.settingsManifest_playback_connection_path_description),
        )
        if (path.deviceLimit) SettingsFooterText(text = stringResource(R.string.error_direct_device_limit))
    }
    if (speed == null) return
    if (speed.skipped != null) {
        SettingsInfoRow(
            label = stringResource(R.string.settings_connection_speed),
            value = stringResource(R.string.settings_connection_skippedMetered),
        )
    } else {
        val speedSummary = connectionSpeedLabel(speed.reading, now)
        val statusMsg = speed.message?.let { connectionSpeedMessageLabel(it) }
        val budgetMsg = speed.autoBudgetKbps?.let {
            stringResource(R.string.settings_connection_budget, connectionRateLabel(it))
        }
        val caption = listOfNotNull(statusMsg, speedSummary, budgetMsg).joinToString(" · ")
        val valueLabel = buildString {
            if (speed.testing) {
                append(stringResource(R.string.settings_connection_testing))
            } else {
                append(speedSummary)
                append(" · ")
                append(stringResource(R.string.settings_connection_test))
            }
        }
        SettingsValueRow(
            label = stringResource(R.string.settings_connection_speed),
            value = valueLabel,
            onClick = onTestSpeed,
            caption = caption,
        )
        speed.direct?.let { direct ->
            SettingsInfoRow(
                label = stringResource(R.string.settings_connection_directSpeed),
                value = directSpeedLabel(direct, now),
                singleLine = false,
            )
        }
    }
}
