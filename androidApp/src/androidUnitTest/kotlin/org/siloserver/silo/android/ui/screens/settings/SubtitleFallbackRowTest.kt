package org.siloserver.silo.android.ui.screens.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubtitleFallbackRowTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun theFallbackIsDisabledWithoutAPreferredLanguageAndStillShown() {
        var language by mutableStateOf("")
        composeRule.setContent {
            SubtitleTracksSection(
                subtitleLanguage = language,
                subtitleLanguageSuggestions = emptyList(),
                subtitleFallbackLanguage = "en",
                subtitleMode = SubtitleMode.AUTO,
                showForcedSubtitles = true,
                onLanguageChanged = {},
                onFallbackLanguageChanged = {},
                onModeChanged = {},
                onForcedSubtitlesChanged = {},
            )
        }
        val fallback = composeRule.onNode(hasText("Fallback subtitle language") and hasText("English"))
        fallback.assertIsNotEnabled()

        language = "nl"
        fallback.assertIsEnabled()
    }
}
