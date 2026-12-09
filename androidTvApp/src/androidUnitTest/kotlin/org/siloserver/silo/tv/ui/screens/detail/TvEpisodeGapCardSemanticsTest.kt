package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.viewmodel.GapRequestState

/** A gap card offers TalkBack only the actions a press really takes, and stays focusable for the hero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvEpisodeGapCardSemanticsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val state = mutableStateOf(GapRequestState.None)

    private fun show(kind: EpisodeGapKind, initial: GapRequestState) {
        state.value = initial
        val gap = EpisodeRailEntry.Gap(
            EpisodeGap(EpisodeListItem(contentId = "e9", seasonNumber = 3, episodeNumber = 9, airDate = "2026-01-01"), kind),
        )
        val rail = EpisodeGapRail(
            entries = listOf(gap),
            seasonPosters = emptyMap(),
            seriesPoster = null,
            hideStills = true,
            requestStates = { state.value },
            onRequest = {},
            toggleRun = {},
        )
        composeRule.setContent {
            TvEpisodeGapCard(gap, rail, onFoldedFromEnd = {}, modifier = Modifier.testTag("card"))
        }
    }

    private val focusable = SemanticsMatcher.keyIsDefined(SemanticsProperties.Focused)
    private val noActions = SemanticsMatcher("no click or long click") {
        SemanticsActions.OnClick !in it.config && SemanticsActions.OnLongClick !in it.config
    }

    @Test
    fun anUpcomingCardIsFocusableWithNoActions() {
        show(EpisodeGapKind.Upcoming, GapRequestState.None)
        composeRule.onNodeWithTag("card").assert(focusable).assert(noActions)
    }

    @Test
    fun aMissingCardThatCannotBeRequestedIsFocusableWithNoActions() {
        show(EpisodeGapKind.Missing, GapRequestState.None)
        for (shown in listOf(GapRequestState.None, GapRequestState.Pending, GapRequestState.Requested)) {
            state.value = shown
            composeRule.onNodeWithTag("card").assert(focusable).assert(noActions)
        }
    }

    @Test
    fun aFocusedCardKeepsFocusWhenItStopsOfferingItsRequest() {
        show(EpisodeGapKind.Missing, GapRequestState.Requestable)
        composeRule.onNodeWithTag("card").requestFocus()
        state.value = GapRequestState.Pending
        composeRule.onNodeWithTag("card").assertIsFocused().assert(noActions)
    }

    @Test
    fun aRequestableMissingCardOffersItsRequest() {
        show(EpisodeGapKind.Missing, GapRequestState.Requestable)
        composeRule.onNodeWithTag("card")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
    }
}
