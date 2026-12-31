package org.siloserver.silo.android.ui.screens.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
        var known by mutableStateOf(false)
        composeRule.setContent {
            SubtitleTracksSection(
                subtitleLanguage = language,
                subtitleLanguageKnown = known,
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
        // Not known yet, such as offline: it may well have one.
        fallback.assertIsEnabled()

        known = true
        fallback.assertIsNotEnabled()

        language = "nl"
        fallback.assertIsEnabled()

        // A refused save can put the language back to None while the menu is open.
        fallback.performClick()
        composeRule.onNodeWithText("French").assertExists()
        language = ""
        composeRule.onNodeWithText("French").assertDoesNotExist()
    }
}
