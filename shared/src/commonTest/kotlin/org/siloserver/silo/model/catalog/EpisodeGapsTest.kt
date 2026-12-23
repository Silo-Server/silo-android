package org.siloserver.silo.model.catalog

import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodeGapsTest {
    private fun episode(
        id: String,
        number: Int = 1,
        airDate: String? = null,
    ) = EpisodeListItem(
        contentId = id,
        seasonNumber = 1,
        episodeNumber = number,
        airDate = airDate,
    )

    /** The episode rail keys its cards by content id, so a repeated id crashes the page. */
    @Test
    fun anEpisodeIsNeverListedTwice() {
        val gaps = EpisodeGaps.split(
            unavailable = listOf(
                episode("twice", 1, "2026-11-01"),
                episode("twice", 1, "2026-11-01"),
                episode("once", 2, "2026-11-08"),
                episode("inLibrary", 3, "2026-11-15"),
            ),
            listed = listOf(episode("inLibrary", 3)),
            today = "2026-12-08",
        )
        assertEquals(listOf("twice", "once"), gaps.map { it.contentId })
    }
}
