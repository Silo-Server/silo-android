package org.siloserver.silo.common.player

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DisplayModeSwitchGuardTest {
    @Before
    fun setUp() = DisplayModeSwitchGuard.setSoloPlaybackActive(true)

    @After
    fun tearDown() = DisplayModeSwitchGuard.setSoloPlaybackActive(false)

    @Test
    fun aRoomNeitherInheritsNorStartsAPauseWindow() {
        DisplayModeSwitchGuard.markSwitched(nowMs = 100L)
        DisplayModeSwitchGuard.setSoloPlaybackActive(false)
        assertFalse(DisplayModeSwitchGuard.isSettling(nowMs = 200L))
        DisplayModeSwitchGuard.markSwitched(nowMs = 300L)
        assertFalse(DisplayModeSwitchGuard.isSettling(nowMs = 400L))
    }

    @Test
    fun ignoresOnlyDedicatedHdmiPauseDuringActivePlayback() {
        DisplayModeSwitchGuard.markSwitched(nowMs = 10_000L)

        assertTrue(ignored(key()))
        assertFalse(ignored(key(inputSource = InputDevice.SOURCE_DPAD)))
        assertFalse(ignored(key(inputSource = InputDevice.SOURCE_KEYBOARD)))
        assertFalse(ignored(key(inputSource = InputDevice.SOURCE_UNKNOWN)))
        assertFalse(ignored(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertFalse(ignored(key(KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(key(), isPlaying = false, nowMs = 10_500L))
    }

    @Test
    fun onlyFiltersInsideTheThreeSecondWindow() {
        assertFalse(ignored(key()))
        DisplayModeSwitchGuard.markSwitched(nowMs = 10_000L)
        assertFalse(ignored(key(), nowMs = 9_999L))
        assertTrue(ignored(key(), nowMs = 12_999L))
        assertFalse(ignored(key(), nowMs = 13_000L))
    }

    private fun key(
        code: Int = KeyEvent.KEYCODE_MEDIA_PAUSE,
        inputSource: Int = InputDevice.SOURCE_HDMI,
    ) = KeyEvent(KeyEvent.ACTION_DOWN, code).apply { source = inputSource }

    private fun ignored(event: KeyEvent, nowMs: Long = 10_500L) =
        DisplayModeSwitchGuard.shouldIgnorePauseKey(event, isPlaying = true, nowMs = nowMs)
}
