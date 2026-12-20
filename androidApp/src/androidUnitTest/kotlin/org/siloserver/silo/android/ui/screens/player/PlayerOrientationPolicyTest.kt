package org.siloserver.silo.android.ui.screens.player

import android.content.pm.ActivityInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerOrientationPolicyTest {
    @Test
    fun android16LargeScreensFollowTheDeviceOrientation() {
        assertFalse(supportsPlayerOrientationLock(sdkInt = 36, smallestScreenWidthDp = 600))
        assertFalse(supportsPlayerOrientationLock(sdkInt = 36, smallestScreenWidthDp = 840))
        assertFalse(supportsPlayerOrientationLock(sdkInt = 37, smallestScreenWidthDp = 600))
    }

    @Test
    fun phonesAndOlderAndroidReleasesKeepThePlayerLock() {
        assertTrue(supportsPlayerOrientationLock(sdkInt = 36, smallestScreenWidthDp = 599))
        assertTrue(supportsPlayerOrientationLock(sdkInt = 35, smallestScreenWidthDp = 840))
    }

    @Test
    fun lockingPinsTheCurrentOrientationAndAnExplicitTurnKeepsItLocked() {
        val free = PlayerRotation.fromPreference(false)
        val pinned = free.toggleLock()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, pinned.request)
        val portrait = pinned.rotate(landscape = true)
        assertTrue(portrait.locked)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, portrait.request)
        assertEquals(PlayerRotation.fromPreference(true), portrait.rotate(landscape = false))
        assertEquals(free, portrait.toggleLock())
    }

    @Test
    fun anExplicitTurnWhileFreeDoesNotEnableThePlayerLock() {
        val rotated = PlayerRotation.fromPreference(false).rotate(landscape = false)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, rotated.request)
        assertFalse(rotated.locked)
    }
}
