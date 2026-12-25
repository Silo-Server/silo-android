package org.siloserver.silo.android.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Test

class CatchUpTabNameWidthTest {
    private fun widths(room: Int, vararg names: String) = tabNameWidths(names.toList(), room) { it.length }

    @Test
    fun theWidestNamesWrapFirstAndNoWordBreaks() {
        assertEquals(listOf(13, 6, 9), widths(28, "Previously on", "So far", "Just said"))
        assertEquals(listOf(6, 13, 7), widths(26, "Before", "In earlier episodes", "Earlier"))
        // A name that can still give way does, once the widest is down to its two lines.
        assertEquals(listOf(10, 6, 7), widths(23, "In earlier episodes", "Before", "Just before"))
        assertEquals(listOf(10, 6, 6), widths(5, "In earlier episodes", "Before", "Just before"))
    }
}
