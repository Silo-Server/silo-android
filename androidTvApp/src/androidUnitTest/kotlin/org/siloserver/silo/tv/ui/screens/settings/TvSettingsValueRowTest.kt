package org.siloserver.silo.tv.ui.screens.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvSettingsValueRowTest {
    @get:Rule
    val composeRule = createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun focusSkipsADisabledRowThatStillShowsItsValue() {
        composeRule.setContent {
            Column {
                SettingsValueRow(label = "Language", value = "None", onClick = {})
                SettingsValueRow(label = "Fallback", value = "English", onClick = {}, enabled = false)
                SettingsValueRow(label = "Behavior", value = "Auto", onClick = {})
            }
        }
        composeRule.onNode(hasText("Fallback") and hasText("English")).assertIsDisplayed().assertIsNotEnabled()

        val language = composeRule.onNode(hasText("Language"))
        language.requestFocus()
        language.performKeyInput { pressKey(Key.DirectionDown) }
        composeRule.onNode(hasText("Behavior")).assertIsFocused()
        composeRule.onNode(hasText("Behavior")).performKeyInput { pressKey(Key.DirectionUp) }
        language.assertIsFocused()
    }
}
