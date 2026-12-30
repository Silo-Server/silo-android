package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvSubtitleMovingTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var streamUrl by mutableStateOf<String?>(null)
    private var shown = false
    private lateinit var start: () -> Unit
    private lateinit var select: () -> Unit

    /** As TvPlayerScreen has it: the key handler is installed once, before the title has loaded. */
    private fun showPlayer() = composeRule.setContent {
        var moving by rememberSubtitleMoving(streamUrl)
        fun finish() {
            if (moving) moving = false
        }
        DisposableEffect(Unit) {
            select = { finish() }
            onDispose { }
        }
        start = { moving = true }
        shown = moving
    }

    @Test
    fun `select ends a move started after the title loaded`() {
        showPlayer()
        streamUrl = "https://media.example/1"
        composeRule.waitForIdle()
        composeRule.runOnIdle { start() }
        composeRule.runOnIdle { assertTrue(shown) }

        composeRule.runOnIdle { select() }
        composeRule.runOnIdle { assertFalse(shown) }
    }

    @Test
    fun `another title ends the move`() {
        showPlayer()
        composeRule.runOnIdle { start() }
        composeRule.runOnIdle { assertTrue(shown) }

        streamUrl = "https://media.example/2"
        composeRule.runOnIdle { assertFalse(shown) }
    }
}
