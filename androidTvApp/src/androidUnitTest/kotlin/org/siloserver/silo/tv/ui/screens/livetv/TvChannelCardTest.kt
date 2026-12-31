package org.siloserver.silo.tv.ui.screens.livetv

import android.app.Application
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.livetv.LiveVerticalPress.Companion.HOLD_MS
import org.siloserver.silo.common.livetv.rememberLiveTvFormat
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.ui.theme.SiloTvTheme
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class TvChannelCardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val heard = mutableListOf<String>()
    private lateinit var view: View

    private fun send(action: Int, at: Long, flags: Int = 0) = composeRule.runOnUiThread {
        view.dispatchKeyEvent(KeyEvent(1_000, 1_000 + at, action, KeyEvent.KEYCODE_DPAD_CENTER, 0, 0, 0, 0, flags))
        Unit
    }

    /** What a press of [ms] by the system's clock does, when the release comes before any timer has run. */
    private fun releasedAfter(ms: Long, flags: Int = 0): List<String> {
        heard.clear()
        composeRule.mainClock.autoAdvance = false
        send(KeyEvent.ACTION_DOWN, 0)
        send(KeyEvent.ACTION_UP, ms, flags)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        return heard.toList()
    }

    @Test
    fun aBusyDeviceStillTellsAHoldFromATap() {
        composeRule.setContent {
            view = LocalView.current
            val focus = remember { FocusRequester() }
            SiloTvTheme {
                TvChannelCard(
                    entry = OnNowEntry(TvChannel("1", "Harbor News"), null, null), favorite = false, watching = false, nowMs = 0,
                    format = rememberLiveTvFormat(null), focus = Modifier.focusRequester(focus), lit = false,
                    onSelect = { heard += "tap" }, onHold = { heard += "hold" }, onHeldReleased = { heard += "released" },
                )
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        }
        composeRule.onNode(hasText("Harbor News")).assertExists()

        assertEquals(listOf("tap"), releasedAfter(HOLD_MS - 1))
        assertEquals(listOf("hold", "released"), releasedAfter(HOLD_MS))
        assertEquals(emptyList(), releasedAfter(100, KeyEvent.FLAG_CANCELED))
        assertEquals(emptyList(), releasedAfter(HOLD_MS, KeyEvent.FLAG_CANCELED))
    }
}
