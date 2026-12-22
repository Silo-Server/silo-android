package org.siloserver.silo.android.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.siloserver.silo.model.section.ProfileSectionSetting

class HomeRowOrderTest {
    @Test
    fun movingAcrossHiddenRowsKeepsTheirSlotsForWhenTheyReturn() {
        val rows = listOf("one", "hidden", "two", "three").map {
            ProfileSectionSetting(id = it, hidden = it == "hidden")
        }

        val moved = rows.moveVisibleRow(0, 2)
        assertEquals(listOf("two", "hidden", "three", "one"), moved.map { it.id })
        assertSame(rows[1], moved[1])
        assertEquals(rows, moved.moveVisibleRow(2, 0))
    }

    @Test
    fun noMoveIsPossibleWhenAllRowsAreHidden() {
        val rows = listOf(ProfileSectionSetting(id = "hidden", hidden = true))
        assertSame(rows, rows.moveVisibleRow(0, 1))
    }
}
