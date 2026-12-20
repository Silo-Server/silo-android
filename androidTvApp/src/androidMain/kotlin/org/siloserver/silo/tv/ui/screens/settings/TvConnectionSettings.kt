package org.siloserver.silo.tv.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R
import org.siloserver.silo.common.settings.ConnectionSpeedUiState
import org.siloserver.silo.common.settings.connectionRateLabel
import org.siloserver.silo.common.settings.connectionSpeedLabel
import org.siloserver.silo.common.settings.connectionSpeedMessageLabel
import org.siloserver.silo.common.settings.rememberMinuteClock

/**
 * Playback → Connection speed row integrated inside the Video quality section.
 * Shows measured speed alongside the inline **Test** action, reporting the
 * Auto budget or metered notice into the fixed bottom caption bar on focus.
 */
@Composable
internal fun TvConnectionSettingsRows(state: ConnectionSpeedUiState, onTestSpeed: () -> Unit) {
    val now by rememberMinuteClock()
    if (state.skipped != null) {
        SettingsInfoRow(
            label = stringResource(R.string.settings_connection_speed),
            value = stringResource(R.string.settings_connection_skippedMetered),
        )
    } else {
        val speedSummary = connectionSpeedLabel(state.reading, now)
        val statusMsg = state.message?.let { connectionSpeedMessageLabel(it) }
        val budgetMsg = state.autoBudgetKbps?.let {
            stringResource(R.string.settings_connection_budget, connectionRateLabel(it))
        }
        val caption = listOfNotNull(statusMsg, speedSummary, budgetMsg).joinToString(" · ")
        val valueLabel = buildString {
            if (state.testing) {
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
    }
}
