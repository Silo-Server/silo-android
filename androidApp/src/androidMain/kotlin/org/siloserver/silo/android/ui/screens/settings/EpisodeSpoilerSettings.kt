package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.SettingsSaveError
import org.siloserver.silo.common.settings.text

/**
 * Spoiler protection rows inside Appearance → Title pages (`catalog.hide_unwatched_episode_*`).
 */
@Composable
fun EpisodeSpoilerRows(
    hideImages: Boolean,
    hideOverviews: Boolean,
    onHideImagesChanged: (Boolean) -> Unit,
    onHideOverviewsChanged: (Boolean) -> Unit,
    saveError: SettingsSaveError? = null,
    showLeadingDivider: Boolean = true,
) {
    SettingsSwitchRow(
        label = stringResource(CommonR.string.settingsManifest_catalog_hide_unwatched_episode_images_label),
        checked = hideImages,
        onCheckedChange = onHideImagesChanged,
        showDivider = showLeadingDivider,
    )
    SettingsSwitchRow(
        label = stringResource(CommonR.string.settingsManifest_catalog_hide_unwatched_episode_overviews_label),
        description = stringResource(CommonR.string.settings_spoilers_footer),
        checked = hideOverviews,
        onCheckedChange = onHideOverviewsChanged,
    )
    saveError?.let { SettingsProse(body = it.text()) }
}
