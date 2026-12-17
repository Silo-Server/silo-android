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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.common.episodegaps.EpisodeGapStill
import org.siloserver.silo.common.episodegaps.GAP_PILL_TAG
import org.siloserver.silo.common.episodegaps.GapRequestChip
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.viewmodel.GapRequestState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
// Real text measurement: the default mode sizes text far smaller than a device does.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EpisodeGapPillTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aStaleRequestCanRefreshItsStatusWithoutPostingAgain() {
        val entry = EpisodeRailEntry.Gap(
            EpisodeGap(
                EpisodeListItem(contentId = "e5", seasonNumber = 3, episodeNumber = 5, airDate = "2020-01-01"),
                EpisodeGapKind.Missing,
            ),
        )
        val sending = mutableStateOf<Int?>(3)
        val state = mutableStateOf(GapRequestState.Pending)
        val reads = mutableListOf<Int>()
        composeRule.setContent {
            val rail = EpisodeGapRail(
                entries = listOf(entry),
                seasonPosters = emptyMap(),
                seriesPoster = null,
                hideStills = true,
                requestStates = { state.value },
                requestingSeason = sending.value,
                onRequest = { error("Refresh must never submit a request") },
                toggleRun = {},
                onRevisit = { reads += it },
            )
            EpisodeGapRailCard(entry, rail, cardWidth = 240.dp, reservesNowViewing = false)
        }
        composeRule.onNodeWithText("Refresh").assertDoesNotExist()
        composeRule.runOnIdle { sending.value = null }
        composeRule.onNodeWithText("Refresh").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(3), reads)
            state.value = GapRequestState.Requested
        }
        composeRule.onNodeWithText("Requested").assertExists()
        composeRule.onNodeWithText("Refresh").assertDoesNotExist()
    }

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
