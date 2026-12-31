package org.siloserver.silo.tv.ui.screens.settings

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.tv.data.preferences.SubtitleMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-television")
class TvSubtitleSettingsPaneTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val firstFocus = FocusRequester()
    private var state by mutableStateOf(
        TvSettingsViewModel.UiState(
            subtitleLanguage = "nl",
            subtitleLanguageKnown = true,
            subtitleFallbackLanguage = "en",
            subtitleFallbackSupported = true,
        ),
    )
    private val chosenModes = mutableListOf<SubtitleMode>()

    private val behavior get() = composeRule.onNode(hasText("Behavior"))
    private val language get() = composeRule.onNode(hasText("Language"))
    private val fallback get() = composeRule.onNode(hasText("Fallback subtitle language") and hasText("English"))
    private val openList get() = composeRule.onNode(hasText("Choose an option"))
    private val forced get() = composeRule.onNode(hasText("Show Forced Subtitles"))

    private fun showPane() {
        composeRule.setContent {
            TvSubtitleSettingsPane(
                state = state,
                firstFocusRequester = firstFocus,
                onSubtitleModeChanged = { chosenModes += it },
                onSubtitleLanguageChanged = {},
                onSubtitleFallbackLanguageChanged = {},
                onShowForcedSubtitlesChanged = {},
                onSubtitleFontSizeChanged = {},
                onSubtitleFontFamilyChanged = {},
                onSubtitleFontColorChanged = {},
                onSubtitleTextOpacityChanged = {},
                onSubtitleTextOutlineChanged = {},
                onSubtitleTextOutlineColorChanged = {},
                onSubtitleBackgroundStyleChanged = {},
                onSubtitleBackgroundOpacityChanged = {},
                onSubtitleBackgroundColorChanged = {},
                onSubtitlePositionChanged = {},
                onResetSubtitleStyle = {},
                onSubtitleDeviceOverrideEnabledChanged = {},
                onSubtitleMatchesDeviceChanged = {},
            )
        }
        composeRule.runOnIdle { firstFocus.requestFocus() }
        behavior.assertIsFocused()
    }

    /** With the clock stopped, a plain write to [state] isn't seen until the clock runs again. */
    private fun refuseSave(previous: TvSettingsViewModel.UiState) = composeRule.runOnUiThread {
        state = previous
        Snapshot.sendApplyNotifications()
    }

    private fun SemanticsNodeInteraction.press(key: Key) = performKeyInput { pressKey(key) }

    @Test
    fun focusSkipsTheLanguagesWhileOffAndMovingNeverChangesTheBehavior() {
        state = state.copy(subtitleMode = SubtitleMode.Off)
        showPane()
        language.assertIsDisplayed().assertIsNotEnabled()
        fallback.assertIsDisplayed().assertIsNotEnabled()

        behavior.press(Key.DirectionRight)
        behavior.press(Key.DirectionLeft)
        behavior.press(Key.DirectionDown)
        forced.assertIsFocused()
        forced.press(Key.DirectionUp)
        behavior.assertIsFocused()

        state = state.copy(subtitleMode = SubtitleMode.Auto)
        behavior.press(Key.DirectionDown)
        language.assertIsFocused()
        language.press(Key.DirectionDown)
        fallback.assertIsFocused()
        assertEquals(emptyList<SubtitleMode>(), chosenModes)
    }

    @Test
    fun focusMovesToARowThatWorksWhenARefusedSaveDisablesTheOneInUse() {
        showPane()
        behavior.press(Key.DirectionDown)
        language.press(Key.DirectionDown)
        state = state.copy(subtitleLanguage = "")
        language.assertIsFocused()

        state = state.copy(subtitleMode = SubtitleMode.Off)
        behavior.assertIsFocused()

        // The same with the list of the row open.
        state = state.copy(subtitleMode = SubtitleMode.Auto)
        behavior.press(Key.DirectionDown)
        language.press(Key.DirectionCenter)
        openList.assertExists()
        state = state.copy(subtitleMode = SubtitleMode.Off)
        openList.assertDoesNotExist()
        behavior.assertIsFocused()
    }

    @Test
    fun selectHeldOnADisabledRowDoesNotChangeTheBehavior() {
        showPane()
        behavior.press(Key.DirectionDown)
        language.performKeyInput { keyDown(Key.DirectionCenter) }
        state = state.copy(subtitleMode = SubtitleMode.Off)
        behavior.assertIsFocused()
        behavior.performKeyInput { keyUp(Key.DirectionCenter) }
        assertEquals(emptyList<SubtitleMode>(), chosenModes)

        behavior.press(Key.DirectionCenter)
        assertEquals(listOf(SubtitleMode.Auto), chosenModes)
    }

    @Test
    fun focusIsNotLostWhenTwoSavesAreRefusedRightAfterEachOther() {
        showPane()
        behavior.press(Key.DirectionDown)
        language.press(Key.DirectionDown)
        fallback.assertIsFocused()

        composeRule.mainClock.autoAdvance = false
        refuseSave(state.copy(subtitleLanguage = ""))
        composeRule.mainClock.advanceTimeByFrame()
        refuseSave(state.copy(subtitleMode = SubtitleMode.Off))
        composeRule.mainClock.autoAdvance = true
        behavior.assertIsFocused()
    }
}
