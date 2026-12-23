package org.siloserver.silo.tv.ui.focus

import kotlin.test.Test
import kotlin.test.assertEquals

class TvReturnTargetTest {

    @Test
    fun `a return target waits for its page, resolves by identity, and gives up when told to`() {
        // An item on a later page is missing from page one exactly as a deleted
        // one is: settling early strands focus on a stand-in, and waiting with
        // no way to stop leaves nothing focused.
        val launched = TvReturnTarget(TvFlatSectionId, itemId = "z", sectionIndex = 0, itemIndex = 40)
        val firstPage = listOf(TvReturnSection(TvFlatSectionId, listOf("p", "q"), isComplete = false))
        assertEquals(TvReturnResolution.Pending, resolveTvReturnTarget(launched, firstPage))

        val withNextPage = listOf(
            TvReturnSection(TvFlatSectionId, listOf("p", "q", "y", "z"), isComplete = false),
        )
        assertEquals(
            TvReturnResolution.Exact(0, 3, TvFlatSectionId, "z"),
            resolveTvReturnTarget(launched, withNextPage),
        )

        assertEquals(
            TvReturnResolution.Nearest(0, 1, TvFlatSectionId, "q"),
            resolveTvReturnTarget(launched, firstPage, treatAbsenceAsFinal = true),
        )
    }
}
