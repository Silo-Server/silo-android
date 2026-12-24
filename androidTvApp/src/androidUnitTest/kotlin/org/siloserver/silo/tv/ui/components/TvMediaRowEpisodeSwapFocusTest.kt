package org.siloserver.silo.tv.ui.components

import org.siloserver.silo.model.section.SectionItem
import kotlin.test.Test
import kotlin.test.assertEquals

class TvMediaRowEpisodeSwapFocusTest {
    private fun episode(number: Int) = SectionItem(
        contentId = "episode-s1-e$number",
        type = "episode",
        title = "Episode $number",
        seriesId = "series-1",
        seriesTitle = "Series",
        seasonNumber = 1,
        episodeNumber = number,
    )

    @Test
    fun episodesOfOneSeriesKeepDistinctKeys() {
        val keys = tvMediaRowSlotKeys(listOf(episode(1), episode(2)), keyEpisodesBySeries = true)

        assertEquals(2, keys.toSet().size)
    }
}
