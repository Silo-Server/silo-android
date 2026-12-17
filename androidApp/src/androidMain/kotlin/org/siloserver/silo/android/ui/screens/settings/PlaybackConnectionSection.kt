package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.settings.ConnectionPathUiState
import org.siloserver.silo.common.settings.ConnectionSpeedUiState
import org.siloserver.silo.common.settings.connectionRateLabel
import org.siloserver.silo.common.settings.connectionSpeedLabel
import org.siloserver.silo.common.settings.connectionSpeedMessageLabel
import org.siloserver.silo.common.settings.connectionSpeedSkipLabel
import org.siloserver.silo.common.settings.directSpeedLabel
import org.siloserver.silo.common.settings.rememberMinuteClock

/**
 * Playback → Connection (the buffering-quality spec's *Reporting and
 * display*, phase 2): the Silo Direct connection path when [path] shows it,
 * then the measured speed with **Test speed**, the Silo Direct connection
 * speed under it while the account has a Direct client, and Auto's budget in the
 * footer, when [speed] is given (the server measures speed). On cellular and
 * metered networks the speed row says speed tests are skipped and offers no
 * test. The copy is the spec's.
 */
@Composable
fun PlaybackConnectionSection(
    speed: ConnectionSpeedUiState?,
    path: ConnectionPathUiState,
    onTestSpeed: () -> Unit,
    onDirectOnlyChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val now by rememberMinuteClock()
    SettingsSection(
        title = stringResource(R.string.settings_connection_title),
        footer = speed?.autoBudgetKbps?.let { stringResource(R.string.settings_connection_budget, connectionRateLabel(it)) },
        modifier = modifier,
    ) {
        if (path.visible) {
            val options = listOf(
                stringResource(R.string.settingsManifest_playback_connection_path_option_automatic),
                stringResource(R.string.settingsManifest_playback_connection_path_option_direct_only),
            )
            val selected = if (path.directOnly) 1 else 0
            SettingsIndexedDropdownRow(
                label = stringResource(R.string.settingsManifest_playback_connection_path_label),
                value = options[selected],
                options = options,
                selectedIndex = selected,
                onIndexSelected = { onDirectOnlyChanged(it == 1) },
                description = stringResource(R.string.settingsManifest_playback_connection_path_description),
            )
            if (path.deviceLimit) SettingsProse(body = stringResource(R.string.error_direct_device_limit))
        }
        if (speed == null) return@SettingsSection
        val skipped = speed.skipped
        SettingsRow(
            label = stringResource(R.string.settings_connection_speed),
            description = if (skipped != null) connectionSpeedSkipLabel(skipped) else connectionSpeedLabel(speed.reading, now),
        ) {
            if (skipped == null) {
                TextButton(onClick = onTestSpeed, enabled = !speed.testing) {
                    Text(
                        stringResource(
                            if (speed.testing) R.string.settings_connection_testing else R.string.settings_connection_test,
                        ),
                    )
                }
            }
        }
        speed.direct?.let { direct ->
            SettingsRow(
                label = stringResource(R.string.settings_connection_directSpeed),
                description = directSpeedLabel(direct, now),
            )
        }
        speed.message?.takeIf { skipped == null }?.let { SettingsProse(body = connectionSpeedMessageLabel(it)) }
    }
}
