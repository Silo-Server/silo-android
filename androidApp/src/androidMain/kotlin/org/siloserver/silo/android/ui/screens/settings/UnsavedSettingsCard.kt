package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.SettingsPage
import org.siloserver.silo.common.ui.settings.TheatreGlassColors

/**
 * "Not Saved", while the server doesn't have a change made on [page]. Goes
 * inside the list item of the page's first section: as an item of its own, it
 * would appear above what the list shows, out of sight.
 */
@Composable
internal fun UnsavedSettingsCard(page: SettingsPage, state: SettingsUiState, viewModel: SettingsViewModel) {
    val unsaved = state.unsaved.on(page)
    if (unsaved.held.isNotEmpty()) {
        SettingsSection(
            title = stringResource(CommonR.string.settings_heldChange_header),
            footer = stringResource(
                if (state.discardNeedsServer) {
                    CommonR.string.settings_heldChange_discardNeedsServer
                } else {
                    CommonR.string.settings_heldChange_body
                },
            ),
        ) {
            SettingsButtonRow(
                label = stringResource(CommonR.string.settings_heldChange_tryAgain),
                labelColor = TheatreGlassColors.PrimaryText,
                onClick = { viewModel.retryUnsavedSettings(page) },
            )
            SettingsButtonRow(
                label = stringResource(CommonR.string.settings_heldChange_discard),
                onClick = { viewModel.discardUnsavedSettings(page) },
            )
        }
        Spacer(Modifier.height(SettingsDimens.sectionGap))
    }
    if (unsaved.refused.isNotEmpty()) {
        SettingsSection(
            title = stringResource(CommonR.string.settings_heldChange_header),
            footer = stringResource(page.refusedMessage),
        ) {
            SettingsButtonRow(
                label = stringResource(CommonR.string.shell_notice_ok),
                labelColor = TheatreGlassColors.PrimaryText,
                onClick = { viewModel.dismissRefusedSettings(page) },
            )
        }
        Spacer(Modifier.height(SettingsDimens.sectionGap))
    }
}
