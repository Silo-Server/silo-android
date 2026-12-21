package org.siloserver.silo.common.player

import android.view.InputDevice
import android.view.KeyCharacterMap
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
    fun ignoresOnlyASystemPauseWhilePlaybackIsRequested() {
        DisplayModeSwitchGuard.markSwitched(nowMs = 10_000L)

        assertTrue(ignored(key()))
        assertTrue(ignored(key(inputSource = InputDevice.SOURCE_HDMI)))
        assertFalse(ignored(key(inputSource = InputDevice.SOURCE_KEYBOARD, device = 3)))
        assertFalse(ignored(key(), controllerPackage = "com.android.bluetooth"))
        assertFalse(ignored(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertFalse(ignored(key(KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(key(), false, nowMs = 10_500L))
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
        inputSource: Int = InputDevice.SOURCE_UNKNOWN,
        device: Int = KeyCharacterMap.VIRTUAL_KEYBOARD,
    ) = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, code, 0, 0, device, 0, 0, inputSource)

    private fun ignored(event: KeyEvent, controllerPackage: String = "android", nowMs: Long = 10_500L) =
        DisplayModeSwitchGuard.shouldIgnorePauseKey(event, true, controllerPackage, nowMs)
}
