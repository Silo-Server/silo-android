package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RoomsLayoutTest {
    private fun layout(width: Int, height: Int, fold: WindowFold?) = roomsLayout(width.dp, height.dp, fold, largeText = false, rtl = false)

    @Test fun nothingLiesAcrossAFoldThatLeavesTwoNarrowPanes() {
        // In a window this narrow neither pane has room for half the picker, so one pane takes all of it.
        val even = assertIs<RoomsLayout.Stacked>(layout(500, 800, WindowFold(vertical = true, from = 250.dp, size = 0.dp)))
        assertEquals(262.dp to 0.dp, even.left to even.right)
        val uneven = assertIs<RoomsLayout.Stacked>(layout(500, 800, WindowFold(vertical = true, from = 300.dp, size = 20.dp)))
        assertEquals(0.dp to 212.dp, uneven.left to uneven.right, "the wider pane")
    }

    @Test fun aWindowWithoutAFoldUsesAllOfItsWidth() {
        val phone = assertIs<RoomsLayout.Stacked>(layout(412, 892, null))
        assertEquals(0.dp to 0.dp, phone.left to phone.right)
        assertIs<RoomsLayout.Beside>(layout(852, 883, WindowFold(vertical = true, from = 426.dp, size = 0.dp)))
    }
}
