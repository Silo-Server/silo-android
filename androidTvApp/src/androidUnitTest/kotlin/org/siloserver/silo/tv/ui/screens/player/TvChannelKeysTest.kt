package org.siloserver.silo.tv.ui.screens.player

import android.view.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.livetv.LiveDoublePress
import org.siloserver.silo.common.livetv.LiveRemoteAction
import org.siloserver.silo.common.livetv.LiveSidewaysPress
import org.siloserver.silo.common.livetv.LiveSkipBurst
import org.siloserver.silo.common.livetv.LiveTransportAction
import org.siloserver.silo.common.livetv.LiveVerticalPress
import org.siloserver.silo.common.livetv.liveRemoteAction
import org.siloserver.silo.common.livetv.liveTransportAction

@OptIn(ExperimentalCoroutinesApi::class)
class TvChannelKeysTest {
    @Test
    fun okOpensTheControlsAndIsTheirsOnceTheyShow() {
        assertEquals(LiveRemoteAction.Controls, liveRemoteAction(KeyEvent.KEYCODE_DPAD_CENTER, 0, false))
        assertNull(liveRemoteAction(KeyEvent.KEYCODE_DPAD_CENTER, 0, true))
    }

    @Test
    fun aHeldLeftOrRightRunsWithoutSkippingFirst() = runTest {
        val heard = mutableListOf<String>()
        val press = LiveSidewaysPress(this, { true }, { heard += "skip $it" }, { heard += "run $it" })
        for (key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            heard.clear()
            press.handle(key, KeyEvent.ACTION_DOWN, 0)
            advanceTimeBy(LiveSidewaysPress.HOLD_MS + 100)
            assertTrue(press.handle(key, KeyEvent.ACTION_DOWN, 1))
            assertTrue(press.handle(key, KeyEvent.ACTION_UP, 0))
            assertEquals(listOf("run $key"), heard)

            heard.clear()
            press.handle(key, KeyEvent.ACTION_DOWN, 0)
            assertEquals(emptyList(), heard, "It can still become a hold")
            press.handle(key, KeyEvent.ACTION_UP, 0)
            assertEquals(listOf("skip $key"), heard)
        }
        assertFalse(press.handle(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN, 0))
    }

    @Test
    fun aHeldArrowDoesNotGoOnInTheNextChannel() = runTest {
        val heard = mutableListOf<String>()
        val press = LiveSidewaysPress(this, { true }, { heard += "skip $it" }, { heard += "run $it" })
        val key = KeyEvent.KEYCODE_DPAD_LEFT
        press.handle(key, KeyEvent.ACTION_DOWN, 0)
        press.spend()
        advanceTimeBy(LiveSidewaysPress.HOLD_MS + 100)
        assertTrue(press.handle(key, KeyEvent.ACTION_DOWN, 1), "The rest of the press goes nowhere else either")
        assertTrue(press.handle(key, KeyEvent.ACTION_UP, 0))
        assertEquals(emptyList(), heard)

        press.handle(key, KeyEvent.ACTION_DOWN, 0)
        press.handle(key, KeyEvent.ACTION_UP, 0)
        assertEquals(listOf("skip $key"), heard)
    }

    @Test
    fun aShortPressIsATapAndALongOneIsOnlyAHold() = runTest {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            val heard = mutableListOf<String>()
            val press = LiveVerticalPress(this, { true }, { heard += "tap $it" }, { heard += "hold" })
            assertTrue(press.handle(key, KeyEvent.ACTION_DOWN, 0))
            advanceTimeBy(LiveVerticalPress.HOLD_MS - 100)
            assertTrue(press.handle(key, KeyEvent.ACTION_DOWN, 5))
            assertEquals(emptyList(), heard)
            assertTrue(press.handle(key, KeyEvent.ACTION_UP, 0))
            assertEquals(listOf("tap $key"), heard)

            // Some remotes send no repeats while a key is held.
            heard.clear()
            press.handle(key, KeyEvent.ACTION_DOWN, 0)
            advanceTimeBy(LiveVerticalPress.HOLD_MS + 100)
            assertEquals(listOf("hold"), heard)
            assertTrue(press.handle(key, KeyEvent.ACTION_DOWN, 1), "The list must not scroll with the held key")
            assertTrue(press.handle(key, KeyEvent.ACTION_UP, 0))
            assertEquals(listOf("hold"), heard)
            assertFalse(press.handle(key, KeyEvent.ACTION_UP, 0), "The next press is the list's own")

            // On a busy device the release can come before the timer has run.
            heard.clear()
            press.handle(key, KeyEvent.ACTION_DOWN, 0)
            press.handle(key, KeyEvent.ACTION_UP, 0, heldMs = LiveVerticalPress.HOLD_MS + 100)
            assertEquals(listOf("hold"), heard)
        }
    }

    @Test
    fun backActsOnceOnItsOwnReleaseWhereItComesAsAKey() {
        var backs = 0
        val back = TvBackKey(comesAsKey = true) { backs++ }
        // The release of a press that began somewhere else.
        assertTrue(back.handle(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP, 1, false))
        assertEquals(0, backs)
        back.handle(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 2, false)
        back.handle(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 2, false)
        assertEquals(0, backs)
        back.handle(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP, 2, false)
        assertEquals(1, backs)
        assertFalse(back.handle(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN, 3, false))
        assertFalse(TvBackKey(comesAsKey = false) { backs++ }.handle(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP, 4, false))
    }

    @Test
    fun aRunOfSkipsJumpsAtOnceAndThenOnlyOnceMore() = runTest {
        val jumps = mutableListOf<Double>()
        val burst = LiveSkipBurst(this)
        repeat(4) {
            burst.press(-10.0) { jumps += it }
            advanceTimeBy(200)
        }
        assertEquals(listOf(-10.0), jumps)
        advanceTimeBy(LiveSkipBurst.WINDOW_MS)
        assertEquals(listOf(-10.0, -30.0), jumps)
        burst.press(10.0) { jumps += it }
        assertEquals(10.0, jumps.last(), "A press after the run jumps at once again")
        burst.press(10.0) { jumps += it }
        burst.drop()
        advanceTimeBy(1_000)
        assertEquals(3, jumps.size, "Another channel plays")
    }

    @Test
    fun onlyTheSecondOfTwoQuickPressesIsADouble() {
        val presses = LiveDoublePress()
        assertFalse(presses.press(10_000))
        assertTrue(presses.press(10_300))
        assertFalse(presses.press(10_500), "A third press starts over")
        assertFalse(presses.press(11_000), "Too late for a double")
        presses.forget()
        assertFalse(presses.press(11_100))
    }

    @Test
    fun mediaKeysActOnceAndNeverFallThroughToTheMediaSession() {
        for (paused in listOf(true, false)) {
            val commands = mapOf(
                KeyEvent.KEYCODE_MEDIA_STOP to LiveTransportAction.Stop,
                KeyEvent.KEYCODE_GUIDE to LiveTransportAction.Guide,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to LiveTransportAction.Toggle,
                KeyEvent.KEYCODE_MEDIA_PLAY to if (paused) LiveTransportAction.Toggle else LiveTransportAction.Consume,
                KeyEvent.KEYCODE_MEDIA_PAUSE to if (paused) LiveTransportAction.Consume else LiveTransportAction.Toggle,
                KeyEvent.KEYCODE_MEDIA_REWIND to LiveTransportAction.SkipBack,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to LiveTransportAction.SkipForward,
            )
            for ((key, command) in commands) {
                assertEquals(command, liveTransportAction(key, KeyEvent.ACTION_DOWN, 0, paused))
                assertEquals(LiveTransportAction.Consume, liveTransportAction(key, KeyEvent.ACTION_DOWN, 1, paused))
                assertEquals(LiveTransportAction.Consume, liveTransportAction(key, KeyEvent.ACTION_UP, 0, paused))
            }
            assertNull(liveTransportAction(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_DOWN, 0, paused))
        }
    }

    @Test
    fun channelKeysActOncePerPress() {
        for (visible in listOf(true, false)) {
            assertEquals(LiveRemoteAction.Next, liveRemoteAction(KeyEvent.KEYCODE_CHANNEL_UP, 0, visible))
            assertEquals(LiveRemoteAction.Previous, liveRemoteAction(KeyEvent.KEYCODE_PAGE_DOWN, 0, visible))
            assertNull(liveRemoteAction(KeyEvent.KEYCODE_CHANNEL_UP, 1, visible))
            assertNull(liveRemoteAction(KeyEvent.KEYCODE_BACK, 0, visible))
        }
    }
}
