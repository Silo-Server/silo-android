package org.siloserver.silo.android.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.common.episodegaps.EpisodeGapStill
import org.siloserver.silo.common.episodegaps.GAP_PILL_TAG
import org.siloserver.silo.common.episodegaps.GapRequestChip
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.viewmodel.GapRequestState
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
// Real text measurement: the default mode sizes text far smaller than a device does.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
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

    /**
     * When the pill and the Request chip don't both fit (the largest text
     * size on the phone card), the pill moves up clear of the chip, a
     * stack's air-date line included.
     */
    @Test
    fun aPillKeepsClearOfTheChip() {
        val gap = EpisodeGap(
            EpisodeListItem(contentId = "e5", seasonNumber = 51, episodeNumber = 5, airDate = "2026-10-21"),
            EpisodeGapKind.Missing,
        )
        val card = mutableStateOf<Pair<String, String?>>("Aired Oct 21, 2026" to null)
        composeRule.setContent {
            val (pillText, subtext) = card.value
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                EpisodeGapStill(
                    gap = gap,
                    art = null,
                    // The phone rail's card.
                    modifier = Modifier.size(width = 240.dp, height = 135.dp),
                    pillText = pillText,
                    pillSubtext = subtext,
                    accessory = { GapRequestChip(GapRequestState.Requestable, Modifier.testTag("chip")) },
                )
            }
        }
        for (shown in listOf("Aired Oct 21, 2026" to null, "6 missing" to "Oct 21 – Dec 2, 2026")) {
            card.value = shown
            composeRule.waitForIdle()
            val pill = composeRule.onNodeWithTag(GAP_PILL_TAG).getUnclippedBoundsInRoot()
            val chip = composeRule.onNodeWithTag("chip").getUnclippedBoundsInRoot()
            val overlaps = pill.left < chip.right && chip.left < pill.right && pill.top < chip.bottom && chip.top < pill.bottom
            assertFalse(overlaps, "$shown: pill $pill overlaps chip $chip")
            assertTrue(pill.top >= 0.dp, "$shown: pill starts at ${pill.top}")
        }
    }
}
