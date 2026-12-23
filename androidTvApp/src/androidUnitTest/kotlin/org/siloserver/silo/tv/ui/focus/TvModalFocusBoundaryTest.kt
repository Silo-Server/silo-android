package org.siloserver.silo.tv.ui.focus

import android.app.Application
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvModalFocusBoundaryTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Before Android 16 a dialog window closes on Back only if it sees the key
     * press, so the boundary must not consume it.
     */
    @Test
    fun backPassesThroughTheBoundary() {
        composeRule.setContent {
            Box(Modifier.tvModalFocusBoundary()) {
                Box(Modifier.size(40.dp).testTag("inside").focusable())
            }
        }
        val inside = composeRule.onNodeWithTag("inside")
        inside.requestFocus()

        val press = AndroidKeyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_BACK)
        assertFalse(inside.performKeyPress(KeyEvent(press)))
        inside.assertIsFocused()
    }
}
