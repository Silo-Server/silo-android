package org.siloserver.silo.android.ui.screens.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.AppLanguageStore
import org.siloserver.silo.common.i18n.appLanguageOptions

/**
 * App language row inside General → Languages (`ui.app_language`).
 */
@Composable
internal fun AppLanguageSettingsRow(
    store: AppLanguageStore,
    showDivider: Boolean = false,
): Boolean {
    val state by store.state.collectAsState()
    if (!state.supported) return false
    val activity = LocalActivity.current ?: return false
    val title = stringResource(CommonR.string.settings_control_appLanguage)
    val options = appLanguageOptions(
        stringResource(CommonR.string.settings_appLanguage_matchDevice),
        state,
        store.offeredPseudoLocales(state),
    )
    val appliedPseudo = remember(state, LocalConfiguration.current) { store.appliedPseudoLocale() }
    val selectedId = appliedPseudo ?: state.choice.orEmpty()
    val selected = options.firstOrNull { it.id == selectedId } ?: options.first()

    SettingsIndexedDropdownRow(
        label = title,
        description = stringResource(CommonR.string.settings_general_appLanguageFooter),
        value = selected.label,
        options = options.map { it.label },
        selectedIndex = options.indexOf(selected),
        onIndexSelected = { index ->
            options[index]
                .takeIf { it != selected }
                ?.let { store.choose(activity, it.id.ifEmpty { null }) }
        },
        showDivider = showDivider,
    )
    if (state.saveRefused) SettingsProse(body = stringResource(CommonR.string.settings_appLanguage_saveFailed))
    return true
}
