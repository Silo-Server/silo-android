package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.TitleArtStore
import org.siloserver.silo.common.settings.text

@Composable
internal fun TitleArtSettingsRow(
    store: TitleArtStore,
    showDivider: Boolean = false,
) {
    val state by store.state.collectAsState()
    val saveError by store.saveError.collectAsState()
    if (!state.isSupported) return

    SettingsSwitchRow(
        label = stringResource(CommonR.string.settingsManifest_ui_title_art_label),
        description = stringResource(CommonR.string.settings_titleArt_footer),
        checked = state.showTitleArt,
        onCheckedChange = store::setShowTitleArt,
        enabled = state.canEdit,
    )
    SettingsSwitchRow(
        label = stringResource(CommonR.string.settings_titleArt_applyToAll),
        checked = state.appliesToAllDevices,
        onCheckedChange = store::setAppliesToAllDevices,
        enabled = state.canEdit,
        showDivider = showDivider,
    )
    saveError?.let { SettingsProse(body = it.text()) }
}
