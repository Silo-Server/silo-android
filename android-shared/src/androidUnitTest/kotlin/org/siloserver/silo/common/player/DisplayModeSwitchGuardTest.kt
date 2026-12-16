package org.siloserver.silo.common.player

import android.view.KeyEvent
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A pause key that lands while HDMI re-handshakes after a mode switch left
 * playback paused behind a frozen frame; a real pause outside that window, or
 * any play key, must never be swallowed.
 */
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
    fun ignoresPauseKeysOnlyWhileTheLinkSettles() {
        DisplayModeSwitchGuard.markSwitched(nowMs = 10_000L)

        assertTrue(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PAUSE, true, nowMs = 10_500L))
        assertTrue(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, true, nowMs = 12_999L))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PAUSE, true, nowMs = 13_000L))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PAUSE, true, nowMs = 9_999L))
    }

    @Test
    fun neverTouchesPlayKeysOrInactivePlayback() {
        DisplayModeSwitchGuard.markSwitched(nowMs = 0L)

        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PLAY, true, nowMs = 100L))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PAUSE, isPlaying = false, nowMs = 100L))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, false, nowMs = 100L))
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_DPAD_CENTER, true, nowMs = 100L))
    }

    @Test
    fun doesNothingBeforeAnyModeSwitch() {
        assertFalse(DisplayModeSwitchGuard.shouldIgnorePauseKey(KeyEvent.KEYCODE_MEDIA_PAUSE, true, nowMs = 1_000L))
    }
}
