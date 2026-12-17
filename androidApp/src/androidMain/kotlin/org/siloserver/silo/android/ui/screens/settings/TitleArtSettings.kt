package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
        showDivider = showDivider,
        enabled = state.canEdit,
    )
    SettingsSwitchRow(
        label = stringResource(CommonR.string.settings_titleArt_applyToAll),
        checked = state.appliesToAllDevices,
        onCheckedChange = store::setAppliesToAllDevices,
        enabled = state.canEdit,
        modifier = Modifier.padding(start = 10.dp),
        showDivider = false,
        nested = true,
    )
    saveError?.let { SettingsProse(body = it.text()) }
}
