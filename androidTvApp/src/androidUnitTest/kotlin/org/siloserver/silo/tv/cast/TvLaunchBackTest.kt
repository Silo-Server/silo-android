package org.siloserver.silo.tv.cast

import android.app.Application
import android.view.KeyEvent
import android.window.BackEvent
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Back ends what a phone starts before any screen hears of it, and is the screens' again with the next press. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvLaunchBackTest {
    private var isStarting = false
    private var ended = 0
    private val end = {
        isStarting.also {
            if (it) ended++
            isStarting = false
        }
    }

    @Test fun theWholeKeyPressIsForTheLaunch() {
        val back = TvLaunchBackKey(comesAsKey = true, end)
        fun key(action: Int, pressedAt: Long, repeat: Int = 0) = back.handle(KeyEvent(pressedAt, pressedAt + repeat, action, KeyEvent.KEYCODE_BACK, repeat))
        isStarting = true
        assertEquals(
            listOf(true, true, true),
            listOf(key(KeyEvent.ACTION_DOWN, 10), key(KeyEvent.ACTION_DOWN, 10, repeat = 1), key(KeyEvent.ACTION_UP, 10)),
        )
        assertEquals(listOf(false, false), listOf(key(KeyEvent.ACTION_DOWN, 20), key(KeyEvent.ACTION_UP, 20)))

        // One that went down before is for the screen, to its end.
        val down = key(KeyEvent.ACTION_DOWN, 30)
        isStarting = true
        assertEquals(listOf(false, false), listOf(down, key(KeyEvent.ACTION_UP, 30)))
        assertEquals(1, ended)
    }

    @Test fun soIsTheSystemsBackWhichIsOtherwiseLeftAlone() {
        var registered: OnBackInvokedCallback? = null
        val dispatcher = object : OnBackInvokedDispatcher {
            override fun registerOnBackInvokedCallback(priority: Int, callback: OnBackInvokedCallback) {
                assertTrue(priority > OnBackInvokedDispatcher.PRIORITY_DEFAULT)
                registered = callback
            }
            override fun unregisterOnBackInvokedCallback(callback: OnBackInvokedCallback) { registered = null }
        }
        var wentOn = 0
        val back = TvLaunchBackCallback(dispatcher, end) { wentOn++ }
        val pressed = BackEvent(0f, 0f, 0f, BackEvent.EDGE_LEFT)
        assertNull(registered)

        isStarting = true
        back.isStarting = true
        back.onBackStarted(pressed)
        // The launch is over, and the press is not.
        back.isStarting = false
        assertEquals(back, registered)
        back.onBackInvoked()
        assertEquals(listOf(1, 0), listOf(ended, wentOn))
        assertNull(registered)

        // It went down before the phone asked.
        isStarting = true
        back.isStarting = true
        back.onBackInvoked()
        assertEquals(listOf(1, 1), listOf(ended, wentOn))
    }
}
