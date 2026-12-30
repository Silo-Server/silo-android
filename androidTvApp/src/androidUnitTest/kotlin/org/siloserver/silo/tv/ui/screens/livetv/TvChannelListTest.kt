package org.siloserver.silo.tv.ui.screens.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.viewmodel.GuideFilter

class TvChannelListTest {
    private fun groups(count: Int) = (1..count).map { GuideFilter.Group("Group $it") }

    @Test
    fun aSectionNamesItsEntriesUntilThereAreTooMany() {
        val few = groups(MOST_NAMES)
        assertEquals(few.map { TvListMenuEntry.Listed(it) }, tvListNames(few, GuideFilter.All, TvListMenuEntry.EveryGroup))

        val many = groups(MOST_NAMES + 1)
        assertEquals(listOf(TvListMenuEntry.EveryGroup), tvListNames(many, GuideFilter.All, TvListMenuEntry.EveryGroup))
        assertEquals(
            listOf(TvListMenuEntry.Listed(many[7]), TvListMenuEntry.EveryGroup),
            tvListNames(many, many[7], TvListMenuEntry.EveryGroup),
        )
    }
}
