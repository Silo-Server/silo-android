package org.siloserver.silo.android.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.episodegaps.EpisodeGapStill
import org.siloserver.silo.common.episodegaps.GAP_PILL_TAG
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeListItem
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EpisodeGapPillTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * A pill whose text is longer than the card (en-XA, long translations)
     * keeps clear of the card's edges instead of running into the outline.
     */
    @Test
    fun aLongPillStaysInsideTheCard() {
        val gap = EpisodeGap(
            EpisodeListItem(contentId = "e5", seasonNumber = 51, episodeNumber = 5, airDate = "2026-10-21"),
            EpisodeGapKind.Missing,
        )
        composeRule.setContent {
            EpisodeGapStill(
                gap = gap,
                art = null,
                modifier = Modifier.size(width = 200.dp, height = 112.dp),
                pillText = "[Åîŕéð »[Öçţ one] 21, 2026 one two« one two three four five]".repeat(4),
            )
        }
        val pill = composeRule.onNodeWithTag(GAP_PILL_TAG).getUnclippedBoundsInRoot()
        assertTrue(pill.left >= 8.dp, "pill starts at ${pill.left}")
        assertTrue(pill.right <= 192.dp, "pill ends at ${pill.right}")
    }
}
