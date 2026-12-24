package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.tv.ui.theme.SiloTvTheme
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.siloserver.silo.common.R as CommonR

/**
 * The player's error screen under the player's root focus target, driven by
 * real key events through the Compose view. A TV-sized screen and native
 * graphics give the buttons their real widths: Select from a focused root
 * picks the button by geometry, and with measured labels that is the wide
 * second one.
 *
 * Not covered here: the rest of TvPlayerScreen (its view model, the key
 * bridge, which returns early while an error shows, and how the screen
 * calls these pieces). TvPlayerBackTest holds the Back ladder.
 * Runs on the debug variant only, as every Robolectric suite in this module.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPlayerErrorFocusTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val retryLabel = context.getString(CommonR.string.common_retry)
    private val actions = mutableListOf<String>()
    private lateinit var view: View
    private var showingError by mutableStateOf(false)
    private var message by mutableStateOf("The play stopped.")
    private var secondaryLabel by mutableStateOf<String?>(null)

    /** The player as it is when a play stops: root focused, then the error. */
    private fun showStop(secondaryLabel: String?) {
        this.secondaryLabel = secondaryLabel
        composeRule.setContent {
            val secondaryLabel = this.secondaryLabel
            view = LocalView.current
            val rootFocus = remember { FocusRequester() }
            val errorFocus = remember { FocusRequester() }
            var errorHasFocus by remember { mutableStateOf(false) }
            SiloTvTheme {
                Box(Modifier.fillMaxSize().tvPlayerRootFocusTarget(rootFocus, showingError) {}) {
                    if (showingError) {
                        TvPlayerErrorScreen(
                            player = null,
                            ownMountInstanceId = null,
                            message = message,
                            onRetry = { actions += "retry" },
                            secondaryActionLabel = secondaryLabel,
                            onSecondaryAction = secondaryLabel?.let { { actions += "secondary" } },
                            onGoBack = {},
                            onOpenPartyPanel = null,
                            focusRequester = errorFocus,
                            hasFocus = { errorHasFocus },
                            onHasFocusChange = { errorHasFocus = it },
                        )
                    }
                }
            }
            LaunchedEffect(Unit) { rootFocus.requestFocus() }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { showingError = true }
        composeRule.waitForIdle()
    }

    private fun button(label: String): SemanticsNodeInteraction =
        composeRule.onNode(hasText(label) and hasClickAction())

    /** Returns whether Compose consumed the press's key-down. */
    private fun press(keyCode: Int): Boolean {
        var consumed = false
        composeRule.runOnIdle {
            consumed = view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
        composeRule.waitForIdle()
        return consumed
    }

    private fun twoButtonStop(secondaryLabel: String) {
        showStop(secondaryLabel)
        button(retryLabel).assertIsFocused()

        press(KeyEvent.KEYCODE_DPAD_DOWN)
        button(secondaryLabel).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_UP)
        button(retryLabel).assertIsFocused()

        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("retry"), actions)

        actions.clear()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("secondary"), actions)
    }

    @Test
    fun directOnlyStopFocusesRetryAndMovesBetweenItsButtons() =
        twoButtonStop(context.getString(CommonR.string.player_error_switchToAutomatic))

    @Test
    fun anotherErrorPutsFocusBackOnRetry() {
        val switchLabel = context.getString(CommonR.string.player_error_switchToAutomatic)
        showStop(switchLabel)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        button(switchLabel).assertIsFocused()

        // A one-button error takes the stop's place: the focused button is gone.
        composeRule.runOnIdle {
            message = "Playback failed."
            secondaryLabel = null
        }
        composeRule.waitForIdle()

        button(retryLabel).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("retry"), actions)
    }

    @Test
    fun backFromAButtonIsLeftForTheBackHandler() {
        val switchLabel = context.getString(CommonR.string.player_error_switchToAutomatic)
        showStop(switchLabel)

        // Compose would spend Back on a focus exit to a focusable root.
        assertFalse(press(KeyEvent.KEYCODE_BACK), "Compose consumed Back")
        button(retryLabel).assertIsFocused()
        button(switchLabel).assertIsNotFocused()
        assertTrue(actions.isEmpty())
    }
}
