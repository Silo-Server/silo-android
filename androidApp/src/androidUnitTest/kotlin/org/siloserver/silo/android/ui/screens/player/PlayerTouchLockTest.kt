package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.R as CommonR
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlayerTouchLockTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun afterTimeoutATapRevealsThePillButAccessibleUnlockActsImmediately() {
        val label = ApplicationProvider.getApplicationContext<Application>()
            .getString(CommonR.string.player_controls_unlockTouches)
        var unlocks = 0
        compose.setContent { PlayerTouchLock { unlocks++ } }
        compose.onNodeWithText(label).assertExists()
        compose.mainClock.advanceTimeBy(4_100)
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.onNodeWithContentDescription(label).performTouchInput { click() }
        compose.onNodeWithText(label).assertExists()
        compose.runOnIdle { assertEquals(0, unlocks) }

        compose.mainClock.advanceTimeBy(4_100)
        compose.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(1, unlocks) }
    }
}
