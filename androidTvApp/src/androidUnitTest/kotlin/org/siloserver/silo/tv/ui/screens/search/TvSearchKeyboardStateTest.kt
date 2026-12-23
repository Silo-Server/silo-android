package org.siloserver.silo.tv.ui.screens.search

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TvSearchKeyboardStateTest {
    private val opened = TvSearchKeyboardState(keyboardOpen = true)

    @Test
    fun imeDismissedByBackClosesTheField() {
        // Back while the IME is up is consumed by the IME, so the screen's
        // BackHandler never runs. The IME going away has to close the field,
        // or the editable field keeps swallowing D-pad Down.
        // show() is asynchronous, so the hidden IME in the first frames after
        // Select must not close the field it just opened.
        val shown = opened
            .onImeVisibilityChanged(imeVisible = false)
            .onImeVisibilityChanged(imeVisible = true)
        assertTrue(shown.keyboardOpen)

        val dismissed = shown.onImeVisibilityChanged(imeVisible = false)
        assertFalse(dismissed.keyboardOpen)
        assertFalse(dismissed.imeSeen)
    }
}
