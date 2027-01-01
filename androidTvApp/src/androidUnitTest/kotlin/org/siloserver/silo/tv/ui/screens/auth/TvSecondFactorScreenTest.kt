package org.siloserver.silo.tv.ui.screens.auth

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.auth.SecondFactorChallenge
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.tv.ui.theme.SiloTvTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class TvSecondFactorScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun thePhoneLineShowsOnlyWhileAPhoneCanApprove() {
        var canApprove by mutableStateOf(false)
        composeRule.setContent {
            SiloTvTheme {
                TvSecondFactorScreen(
                    step = SecondFactorStep.of(SecondFactorChallenge(challenge = "c1", methods = listOf("totp", "recovery_code")))!!,
                    serverName = "Home",
                    notices = {},
                    canApproveOnPhone = canApprove,
                    onCodeChanged = {},
                    onUseMethod = {},
                    onSubmit = {},
                    onLeave = {},
                )
            }
        }
        val line = composeRule.onNodeWithText("Or open Silo on your phone or tablet and approve there.")
        line.assertDoesNotExist()
        canApprove = true
        line.assertExists()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.RequestFocus))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        canApprove = false
        line.assertDoesNotExist()
    }
}
