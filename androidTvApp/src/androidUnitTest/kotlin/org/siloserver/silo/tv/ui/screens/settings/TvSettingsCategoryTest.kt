package org.siloserver.silo.tv.ui.screens.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class TvSettingsCategoryTest {
    @Test
    fun railUsesTheSixUnifiedCategoriesInOrder() {
        assertEquals(
            listOf(
                TvSettingsCategory.General,
                TvSettingsCategory.Appearance,
                TvSettingsCategory.Playback,
                TvSettingsCategory.Subtitles,
                TvSettingsCategory.AccountServer,
                TvSettingsCategory.SupportAbout,
            ),
            TvSettingsCategory.entries,
        )
    }

    @Test
    fun supportAndAboutStaysVisibleEvenWhenDiagnosticsIsIneligible() {
        // Support & About always carries About (Version, Acknowledgements, Legal)
        // even when Diagnostics reporting is hidden for an ineligible profile.
        assertEquals(
            TvSettingsCategory.entries,
            tvSettingsVisibleCategories(diagnosticsEligible = false),
        )
        assertEquals(
            TvSettingsCategory.entries,
            tvSettingsVisibleCategories(diagnosticsEligible = true),
        )
    }

    @Test
    fun categoryEligibilityPreservesAllSixCategories() {
        for (category in TvSettingsCategory.entries) {
            assertEquals(
                category,
                tvSettingsCategoryForEligibility(
                    current = category,
                    diagnosticsEligible = false,
                ),
            )
            assertEquals(
                category,
                tvSettingsCategoryForEligibility(
                    current = category,
                    diagnosticsEligible = true,
                ),
            )
        }
    }
}
