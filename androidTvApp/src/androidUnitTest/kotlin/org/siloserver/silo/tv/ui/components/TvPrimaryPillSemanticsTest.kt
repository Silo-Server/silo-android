package org.siloserver.silo.tv.ui.components

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.requestFocus
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A primary pill that stops acting while focused keeps focus and stops offering a click. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvPrimaryPillSemanticsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aFocusedPillThatStopsActingKeepsFocusWithNoClickAction() {
        val action = mutableStateOf<(() -> Unit)?>({})
        composeRule.setContent {
            TvPrimaryPillButton(
                icon = Icons.Filled.Add,
                title = "Request",
                onClick = action.value,
                modifier = Modifier.testTag("pill"),
                stableHero = true,
            )
        }
        composeRule.onNodeWithTag("pill").assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).requestFocus()

        action.value = null
        composeRule.onNodeWithTag("pill")
            .assertIsFocused()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
    }
}
