package org.siloserver.silo.tv.ui.screens.livetv

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TvGuideAccessFocusTest {
    @Test
    fun onlyAnExplicitDenialHandsFocusToHomeAndBackToTheRestoredTab() {
        val focus = TvGuideAccessFocus()
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = false))
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = true))
        assertTrue(focus.requestHeader(notAvailable = true, hasLiveTab = false))
        assertFalse(focus.requestHeader(notAvailable = true, hasLiveTab = false))
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = false))
        assertTrue(focus.requestHeader(notAvailable = false, hasLiveTab = true))
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = true))
    }

    @Test
    fun restoredUndoTakesFocusInsteadOfTheTabWithoutReplayingTheHeaderRequest() {
        val focus = TvGuideAccessFocus()
        assertTrue(focus.requestHeader(notAvailable = true, hasLiveTab = false, undoVisible = true))
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = true, undoVisible = true))
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = true))
    }

    @Test
    fun movingElsewhereWhileDeniedCancelsOnlyThatReturn() {
        val focus = TvGuideAccessFocus()
        assertTrue(focus.requestHeader(notAvailable = true, hasLiveTab = false))
        focus.onNavigation()
        assertFalse(focus.requestHeader(notAvailable = false, hasLiveTab = true))
        assertTrue(focus.requestHeader(notAvailable = true, hasLiveTab = false))
        assertTrue(focus.requestHeader(notAvailable = false, hasLiveTab = true))
    }
}
