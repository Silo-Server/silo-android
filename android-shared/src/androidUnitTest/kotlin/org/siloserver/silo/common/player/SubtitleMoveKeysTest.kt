package org.siloserver.silo.common.player

import android.view.KeyEvent
import kotlin.test.assertTrue
import org.siloserver.silo.common.player.SubtitleMoveKeys.Action
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleMoveKeysTest {
    private val keys = SubtitleMoveKeys()

    private fun down(key: Int, at: Long = 1_000L, held: Int = 0) =
        keys.onKey(key, KeyEvent.ACTION_DOWN, downTime = at, eventTime = at + held * 50L, repeatCount = held)

    private fun up(key: Int, at: Long = 1_000L) = keys.onKey(key, KeyEvent.ACTION_UP, at, at + 10, 0)

    @Test
    fun `a held arrow keeps moving, at most about 15 steps a second`() {
        // Android repeats a held key every 50 ms.
        val steps = (0 until 40).count { down(KeyEvent.KEYCODE_DPAD_UP, held = it) == Action.Move(SubtitleMoveKey.Up) }
        assertTrue(steps in 28..32, "$steps steps in two seconds")
        assertEquals(Action.Nothing, up(KeyEvent.KEYCODE_DPAD_UP))
    }

    @Test
    fun `quick separate presses each count`() {
        for (at in 1_000L..1_200L step 20) {
            assertEquals(Action.Move(SubtitleMoveKey.Left), down(KeyEvent.KEYCODE_DPAD_LEFT, at))
        }
    }

    @Test
    fun `Select, Back and Escape finish on release`() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE)) {
            assertEquals(Action.Nothing, down(key))
            assertEquals(Action.Done, up(key))
        }
    }

    @Test
    fun `the release of the press that began the move is kept from everyone but ends nothing`() {
        assertEquals(Action.Nothing, up(KeyEvent.KEYCODE_DPAD_CENTER, at = 500L))
        down(KeyEvent.KEYCODE_DPAD_CENTER, at = 2_000L)
        assertEquals(Action.Nothing, up(KeyEvent.KEYCODE_BACK, at = 500L))
        assertEquals(Action.Done, up(KeyEvent.KEYCODE_DPAD_CENTER, at = 2_000L))
    }

    @Test
    fun `other keys are not part of moving`() {
        assertNull(down(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertNull(down(KeyEvent.KEYCODE_VOLUME_UP))
    }
}
