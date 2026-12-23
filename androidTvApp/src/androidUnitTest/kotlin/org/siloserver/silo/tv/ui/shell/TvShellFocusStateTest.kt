package org.siloserver.silo.tv.ui.shell

import kotlin.test.Test
import kotlin.test.assertEquals

/** Back when the top bar was asked to take focus and never did. */
class TvShellFocusStateTest {

    /**
     * The stranding bug, reproduced on a Google TV Streamer: Back from content
     * asks the bar to take focus, the bar never reports taking it, and every
     * subsequent Back re-evaluates to the same request. Four consecutive
     * "focus request -> menu" with no "focused -> menu" between them, and Home
     * and exit unreachable for as long as it lasts.
     *
     * The escalation must never fire on Home, because MenuBack there means
     * EXIT: a bar that never answered would turn the second Back into a silent
     * app exit.
     */
    @Test
    fun aSecondBackGoesHomeWhenTheBarNeverTookFocusButNeverExitsFromHome() {
        val s = TvShellFocusState()
        assertEquals(TvShellBackAction.MoveFocusToMenu, s.onBack(onTabRoot = true))
        // The bar never answers: updateMenuFocused(true) never arrives.
        assertEquals(TvShellBackAction.MenuBack, s.onBack(onTabRoot = true))

        val home = TvShellFocusState()
        repeat(2) {
            assertEquals(TvShellBackAction.MoveFocusToMenu, home.onBack(onTabRoot = true, onHome = true))
        }
    }
}
