package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.settings.CardPresentationSupport
import org.siloserver.silo.common.settings.CardPresentationUiState
import org.siloserver.silo.model.settings.CardPosterSize

/**
 * Appearance → Cards: inline segmented Poster size selector (`Compact | Standard | Large`).
 * Writes at `profile_client` and automatically deletes any stale `profile_device`
 * override so an older device override never silently shadows edits (`gpt-2`).
 */
@Composable
fun MediaCardsSettings(
    state: CardPresentationUiState,
    saveFailed: Boolean,
    onPosterSizeSelected: (CardPosterSize) -> Unit,
    modifier: Modifier = Modifier,
) {
    val unsupported = state.support == CardPresentationSupport.Unsupported
    SettingsSection(
        title = stringResource(CommonR.string.settings_section_cards),
        modifier = modifier,
    ) {
        if (unsupported) {
            SettingsProse(body = stringResource(CommonR.string.settings_cards_unsupported))
            return@SettingsSection
        }

        val presentation = state.presentation
        SettingsSegmentedRow(
            label = stringResource(CommonR.string.settings_cards_posterSize),
            options = CardPosterSize.entries.map { it.displayName.text() },
            selectedIndex = CardPosterSize.entries.indexOf(presentation.posterSize),
            onIndexSelected = { onPosterSizeSelected(CardPosterSize.entries[it]) },
            showDivider = false,
        )
        if (saveFailed) SettingsProse(body = stringResource(CommonR.string.settings_cards_posterSizeSaveFailed))
    }
}
