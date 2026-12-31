package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.tv.ui.theme.SiloTvTheme
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The rows under a button that acts on release, as the player's own do, driven by real key events. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
class TvPlayerShelfTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val state = TvShelfState()
    private var recent by mutableStateOf(listOf("a", "b", "c"))
    private var around by mutableStateOf((1..20).map { "n$it" })
    private var start by mutableStateOf(0)
    private val pressed = mutableListOf<String>()
    private lateinit var view: View

    private fun show() {
        composeRule.setContent {
            view = LocalView.current
            val button = remember { FocusRequester() }
            val cards = listOf(TvShelfRow.RecentChannels to recent, TvShelfRow.Neighbours to around, TvShelfRow.Info to listOf("info"))
                .filter { it.second.isNotEmpty() }.toMap()
            val rows = cards.keys.toList()
            fun entry(row: TvShelfRow) = if (row == TvShelfRow.Neighbours) start else 0
            SiloTvTheme {
                Column(
                    Modifier.shelfEntryKeys(state, enabled = true) { from, down, _ ->
                        rows.getOrNull(rows.indexOf(from) + if (down) 1 else -1)?.let { state.enter(it, entry(it)) }
                    },
                ) {
                    Box(
                        Modifier.size(50.dp).testTag("button").focusRequester(button)
                            .onFocusChanged { if (it.isFocused) state.onLeft() }
                            .onPreviewKeyEvent {
                                val key = it.nativeKeyEvent
                                if (key.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && key.action == KeyEvent.ACTION_DOWN) state.enter(rows.first(), 0)
                                if (key.keyCode == KeyEvent.KEYCODE_DPAD_CENTER && key.action == KeyEvent.ACTION_UP) pressed += "button"
                                true
                            }.focusable(),
                    )
                    TvPlayerShelf(
                        cards = cards, state = state, enabled = true, title = { it.name }, cardWidth = { 100.dp }, entry = ::entry,
                        onLeave = { button.requestFocus() },
                    ) { row, index, focus ->
                        val key = cards.getValue(row)[index]
                        Box(focus.size(100.dp).testTag(key).clickable { pressed += key })
                    }
                }
            }
            androidx.compose.runtime.LaunchedEffect(Unit) { button.requestFocus() }
        }
        composeRule.onNodeWithTag("button").assertIsFocused()
    }

    private var time = 0L

    private fun down(code: Int): Long = (++time).also { send(KeyEvent.ACTION_DOWN, code, it) }

    private fun up(code: Int, since: Long) = send(KeyEvent.ACTION_UP, code, since)

    private fun send(action: Int, code: Int, since: Long) = composeRule.runOnUiThread {
        view.dispatchKeyEvent(KeyEvent(since, ++time, action, code, 0))
        Unit
    }

    private fun press(code: Int) = up(code, down(code))

    /** Presses that come before the next frame is drawn. */
    private fun quickly(presses: () -> Unit) {
        composeRule.mainClock.autoAdvance = false
        presses()
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    private fun assertFocus(tag: String) = composeRule.onNodeWithTag(tag).assertIsFocused()

    @Test
    fun okBeforeTheCardHasFocusPressesNeitherItNorTheButtonLeftBehind() {
        show()
        var ok = 0L
        quickly {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            ok = down(KeyEvent.KEYCODE_DPAD_CENTER)
        }
        assertFocus("a")
        // Focus has arrived, and the release is still the old press's.
        up(KeyEvent.KEYCODE_DPAD_CENTER, ok)
        composeRule.waitForIdle()
        assertEquals(emptyList(), pressed)

        press(KeyEvent.KEYCODE_DPAD_CENTER)
        composeRule.waitForIdle()
        assertEquals(listOf("a"), pressed)
    }

    @Test
    fun everyQuickPressCountsBetweenTwoRows() {
        show()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertFocus("a")
        quickly { repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) } }
        assertFocus("info")

        press(KeyEvent.KEYCODE_DPAD_UP)
        assertFocus("n1")
        quickly {
            press(KeyEvent.KEYCODE_DPAD_UP)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        assertFocus("b")
    }

    @Test
    fun upTakesBackADownThatHasNotArrived() {
        show()
        quickly {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_UP)
        }
        assertFocus("button")
        assertNull(state.focused)
    }

    @Test
    fun focusStaysWithItsChannelAndGoesToTheNearestOneWhenThatLeaves() {
        show()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertFocus("b")

        recent = listOf("new", "a", "b", "c")
        assertFocus("b")
        recent = listOf("new", "a", "c")
        assertFocus("c")
        recent = listOf("new", "a")
        assertFocus("a")
        // The last card of the row, wherever it stood before.
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertFocus("a")
    }

    @Test
    fun aRowOpensWithItsCardInTheMiddleAndIsLeftWhereItWas() {
        start = 9
        show()
        fun left(tag: String) = composeRule.onNodeWithTag(tag).getBoundsInRoot().left
        repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        assertFocus("n10")
        assertEquals(430.dp, left("n10"))

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_UP)
        // Nothing stands before the first card, so it can't be in the middle.
        assertEquals(40.dp, left("a"))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertFocus("n11")
    }
}
