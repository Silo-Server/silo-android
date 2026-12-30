package org.siloserver.silo.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Test

class TvMenuButtonStyleTest {
    private fun style(available: Float) = tvMenuButtonStyle(
        available = available, others = 300f, labels = listOf(60f, 90f, 80f, 100f), icon = 28f, padding = 32f,
    )

    @Test
    fun iconsGoBeforeNames() {
        // 330 of names, 128 of padding, 300 for the rest of the row, and 112 for the icons.
        assertEquals(TvMenuButtonStyle.IconAndLabel, style(870f))
        assertEquals(TvMenuButtonStyle.Label, style(869f))
        assertEquals(TvMenuButtonStyle.Label, style(758f))
        assertEquals(TvMenuButtonStyle.Icon, style(757f))
    }
}
