package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.settings.ThemeMusicMode

/**
 * Appearance → Title pages: single inline `Off | Once | Loop` Theme music
 * segmented control writing both `ui.theme_music_enabled` and
 * `ui.theme_music_loop` in order (`gpt-11`).
 */
@Composable
internal fun ThemeMusicSettingsRow(
    mode: ThemeMusicMode,
    onModeSelected: (ThemeMusicMode) -> Unit,
    showDivider: Boolean = true,
) {
    val options = listOf(
        stringResource(CommonR.string.settings_themeMusic_off),
        stringResource(CommonR.string.settings_themeMusic_once),
        stringResource(CommonR.string.settings_themeMusic_loop),
    )
    SettingsSegmentedRow(
        label = stringResource(CommonR.string.settings_themeMusic_title),
        description = stringResource(CommonR.string.settings_themeMusic_caption),
        options = options,
        selectedIndex = mode.ordinal,
        onIndexSelected = { index -> onModeSelected(ThemeMusicMode.entries[index]) },
        showDivider = showDivider,
    )
}
