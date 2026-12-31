package org.siloserver.silo.tv.ui.screens.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvGroup
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvProgramKind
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

    @Test
    fun theCountIsOnlyShownWhenItIsKnown() {
        fun window(total: Int, held: Int) = ListWindow(total, 0, (1..held).map { OnNowEntry(TvChannel("$it", "$it"), null, null) }, "rev")
        val news = GuideFilter.Group("News")
        val groups = listOf(TvGroup("News", 300))
        assertNull(tvListCount(GuideFilter.All, null, groups, window(300, 40)))
        assertEquals(12, tvListCount(GuideFilter.All, null, groups, window(12, 12)))
        // A group says it before its rows are read, but not how many of them show one type.
        assertEquals(300, tvListCount(news, null, groups, null))
        assertNull(tvListCount(news, TvProgramKind.Movie, groups, window(90, 40)))
        assertEquals(9, tvListCount(news, TvProgramKind.Movie, groups, window(9, 9)))
    }

    @Test
    fun namesAreComparedWithoutCaseOrAccents() {
        assertEquals("cafe istanbul", folded("Café İSTANBUL"))
        assertEquals(folded("ÉLAN"), folded("élan"))
    }

    @Test
    fun aProgramThatStartsLeavesTheScheduleUnlessTheRemoteIsOnIt() {
        fun program(id: String, start: Long, end: Long) = OnNowProgram(TvProgram(id), null, start, end)
        val later = listOf(program("b", 10, 20), program("c", 20, 30))
        val entry = OnNowEntry(TvChannel("1", "One"), program("a", 0, 10), later.first(), upcoming = later)
        assertEquals(listOf("b", "c"), tvLaterPrograms(entry, null, 5).map { it.program.id })
        assertEquals(listOf("c"), tvLaterPrograms(entry, null, 10).map { it.program.id })
        assertEquals(listOf("b", "c"), tvLaterPrograms(entry, later.first(), 10).map { it.program.id })
    }
}
