package org.siloserver.silo.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.settings.ConnectionSpeedUiState
import org.siloserver.silo.common.settings.connectionRateLabel
import org.siloserver.silo.common.settings.connectionSpeedLabel
import org.siloserver.silo.common.settings.connectionSpeedMessageLabel
import org.siloserver.silo.common.settings.directSpeedLabel
import org.siloserver.silo.common.settings.rememberMinuteClock

/**
 * Playback → Connection rows integrated inside the Video quality section: a
 * note when the account has its most devices on Silo Direct
 * ([directDeviceLimitReached]), then, when [speed] is given (the server measures speed), the
 * measured speed alongside the inline **Test** action, reporting the Auto
 * budget or metered notice into the fixed bottom caption bar on focus, and
 * the Silo Direct connection speed under it while the account has a Direct
 * client.
 */
@Composable
internal fun TvConnectionSettingsRows(
    speed: ConnectionSpeedUiState?,
    directDeviceLimitReached: Boolean,
    onTestSpeed: () -> Unit,
) {
    val now by rememberMinuteClock()
    if (directDeviceLimitReached) SettingsFooterText(text = stringResource(R.string.error_direct_device_limit))
    if (speed == null) return
    if (speed.skipped != null) {
        SettingsInfoRow(
            label = stringResource(R.string.settings_connection_speed),
            value = stringResource(R.string.settings_connection_skippedMetered),
            singleLine = false,
        )
    } else {
        val statusMsg = speed.message?.let { connectionSpeedMessageLabel(it) }
        val budgetMsg = speed.autoBudgetKbps?.let {
            stringResource(R.string.settings_connection_budget, connectionRateLabel(it))
        }
        val caption = listOfNotNull(statusMsg, budgetMsg).joinToString(" · ")
        SettingsValueRow(
            label = stringResource(R.string.settings_connection_speed),
            supportingText = connectionSpeedLabel(speed.reading, now),
            value = stringResource(
                if (speed.testing) R.string.settings_connection_testing else R.string.settings_connection_test,
            ),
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
