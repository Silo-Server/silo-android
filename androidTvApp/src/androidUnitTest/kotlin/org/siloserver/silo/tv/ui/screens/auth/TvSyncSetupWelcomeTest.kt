package org.siloserver.silo.tv.ui.screens.auth

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.tv.ui.theme.SiloTvTheme
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class TvSyncSetupWelcomeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun renewalOffersCancelUntilThePhoneDisconnects() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val context = instrumentation.targetContext
        val connected = mutableStateOf(true)
        compose.setContent {
            SiloTvTheme {
                TvSyncSetupWelcome(
                    code = null,
                    connected = connected.value,
                    unavailable = false,
                    mode = TvSyncSetupMode.Renewal,
                    onAction = { error("changing server during a renewal") },
                    retry = { connected.value = false },
                )
            }
        }

        compose.onNodeWithText(context.getString(CommonR.string.common_cancel))
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNodeWithText(context.getString(CommonR.string.common_changeServer)).assertIsFocused()
        compose.onNodeWithText(context.getString(CommonR.string.sync_useRemote)).assertDoesNotExist()
    }

    @Test
    fun retryReturnsFocusToCancelAndTheQrHasOnlyASpokenLabel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val context = instrumentation.targetContext
        val unavailable = mutableStateOf(true)
        var cancelled = false
        val link = "synthetic-qr-content"
        compose.setContent {
            SiloTvTheme {
                TvSyncSetupWelcome(
                    code = link.takeUnless { unavailable.value },
                    connected = false,
                    unavailable = unavailable.value,
                    mode = TvSyncSetupMode.Pairing,
                    onAction = { cancelled = true },
                    retry = { unavailable.value = false },
                )
            }
        }

        val cancel = compose.onNodeWithText(context.getString(CommonR.string.common_cancel))
        cancel.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithText(context.getString(CommonR.string.common_tryAgain))
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        cancel.assertIsFocused()
        compose.onNodeWithContentDescription(context.getString(CommonR.string.sync_tvCode)).assertIsDisplayed()
        compose.onNodeWithContentDescription(link, substring = true).assertDoesNotExist()
        compose.onNodeWithText(link, substring = true).assertDoesNotExist()
        cancel.performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertTrue(cancelled) }
    }
}
