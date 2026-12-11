package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.model.catalog.MissingRun
import org.siloserver.silo.viewmodel.GapRequestState

/** A gap card offers TalkBack only the actions a press really takes, and stays focusable for the hero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvEpisodeGapCardSemanticsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val state = mutableStateOf(GapRequestState.None)
    private val followPending = mutableStateOf(false)
    private val requestingSeason = mutableStateOf<Int?>(null)

    private fun missing(episode: Int) =
        EpisodeGap(EpisodeListItem(contentId = "e$episode", seasonNumber = 3, episodeNumber = episode, airDate = "2026-01-01"), EpisodeGapKind.Missing)

    private val run = MissingRun(listOf(missing(7), missing(8), missing(9)))

    private fun show(kind: EpisodeGapKind, initial: GapRequestState) = show(
        EpisodeRailEntry.Gap(
            EpisodeGap(EpisodeListItem(contentId = "e9", seasonNumber = 3, episodeNumber = 9, airDate = "2026-01-01"), kind),
        ),
        initial,
    )

    private fun show(gap: EpisodeRailEntry, initial: GapRequestState) {
        state.value = initial
        composeRule.setContent {
            val rail = EpisodeGapRail(
                entries = listOf(gap),
                seasonPosters = emptyMap(),
                seriesPoster = null,
                hideStills = true,
                requestStates = { state.value },
                onRequest = {},
                followPending = followPending.value,
                toggleRun = {},
            )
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

    @Test
    fun someoneElsesRequestIsASwitch() {
        show(EpisodeGapKind.Missing, GapRequestState.NotifyMe)
        val card = composeRule.onNodeWithTag("card")
        card.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        state.value = GapRequestState.Notifying
        card.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
    }

    @Test
    fun aFocusedFollowCardKeepsItsPressWhileTheFollowIsInFlight() {
        // Dropping the press would swap the card's focus target, and on a
        // device focus then falls to the hero; the controller ignores a press
        // while a follow is in flight.
        show(EpisodeGapKind.Missing, GapRequestState.NotifyMe)
        composeRule.onNodeWithTag("card").requestFocus()
        followPending.value = true
        composeRule.onNodeWithTag("card").assertIsFocused().assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
            // TalkBack doesn't offer a press the controller ignores.
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
    }

    @Test
    fun aStackStillUnfoldsButOffersNoFollowWhileOneIsInFlight() {
        show(EpisodeRailEntry.Stack(run), GapRequestState.NotifyMe)
        val stack = composeRule.onNodeWithTag("card")
        stack.requestFocus()
        stack.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        followPending.value = true
        stack.assertIsFocused()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Disabled))
    }

    @Test
    fun aFoldCardsHeroOffersNoRequestOrFollow() {
        val shown = mutableStateOf<Pair<EpisodeRailEntry, GapRequestState>>(EpisodeRailEntry.Stack(run) to GapRequestState.NotifyMe)
        var hero: TvGapHero? = null
        composeRule.setContent {
            val (entry, requestState) = shown.value
            val rail = EpisodeGapRail(
                entries = listOf(entry),
                seasonPosters = emptyMap(),
                seriesPoster = null,
                hideStills = true,
                requestStates = { requestState },
                onRequest = {},
                toggleRun = {},
            )
            hero = rememberTvGapHero(entry, rail, episodeLabels = null)
        }
        // The stack carries the run's request or follow.
        composeRule.waitForIdle()
        assertNotNull(hero?.button?.onClick)
        for (requestState in listOf(GapRequestState.Requestable, GapRequestState.NotifyMe, GapRequestState.Notifying)) {
            for (atEnd in listOf(false, true)) {
                shown.value = EpisodeRailEntry.Fold(run, atEnd) to requestState
                composeRule.waitForIdle()
                assertNull("$requestState, atEnd $atEnd", hero?.button)
            }
        }
    }

    @Test
    fun theHeroFollowButtonKeepsItsPressWhileTheFollowIsInFlight() {
        // As for the card: a button that lost its press would lose focus to the hero overview.
        val entry = EpisodeRailEntry.Gap(
            EpisodeGap(EpisodeListItem(contentId = "e9", seasonNumber = 3, episodeNumber = 9, airDate = "2026-01-01"), EpisodeGapKind.Missing),
        )
        var hero: TvGapHero? = null
        composeRule.setContent {
            val rail = EpisodeGapRail(
                entries = listOf(entry),
                seasonPosters = emptyMap(),
                seriesPoster = null,
                hideStills = true,
                requestStates = { GapRequestState.Notifying },
                onRequest = {},
                followPending = true,
                toggleRun = {},
            )
            hero = rememberTvGapHero(entry, rail, episodeLabels = null)
        }
        composeRule.waitForIdle()
        assertNotNull(hero?.button?.onClick)
    }


    @Test
    fun aFocusedHeroButtonStaysInertWhenItsSeasonIsRefused() {
        // A refused request leaves the season no button; the focused one
        // stays, showing what it last showed, until focus leaves it.
        val button = mutableStateOf<TvGapHeroButton?>(TvGapHeroButton("Request Season 3", Icons.Filled.Add, onClick = {}))
        composeRule.setContent {
            Column {
                TvGapHeroActionButton(button.value, holdKey = "e9", modifier = Modifier.testTag("hero"))
                Box(Modifier.testTag("rail").focusable())
            }
        }
        composeRule.onNodeWithTag("hero").requestFocus()
        button.value = null
        composeRule.onNodeWithTag("hero")
            .assertIsFocused()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        composeRule.onNodeWithText("Request Season 3").assertExists()

        composeRule.onNodeWithTag("rail").requestFocus()
        composeRule.onNodeWithTag("hero").assertDoesNotExist()
    }

    @Test
    fun aHeroButtonRefusedWhileRequestingHoldsTheRequestItLastOffered() {
        // Request → Requesting… → refused: the held button shows the
        // request it offered, dimmed, not a frozen Requesting….
        val button = mutableStateOf<TvGapHeroButton?>(TvGapHeroButton("Request Season 3", Icons.Filled.Add, onClick = {}))
        composeRule.setContent {
            TvGapHeroActionButton(button.value, holdKey = "e9", modifier = Modifier.testTag("hero"))
        }
        composeRule.onNodeWithTag("hero").requestFocus()
        button.value = TvGapHeroButton("Requesting…", Icons.Filled.Add, onClick = null, requesting = true)
        composeRule.onNodeWithText("Requesting…").assertExists()
        button.value = null
        composeRule.onNodeWithTag("hero")
            .assertIsFocused()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ProgressBarRangeInfo))
        composeRule.onNodeWithText("Request Season 3").assertExists()
        composeRule.onNodeWithText("Requesting…").assertDoesNotExist()
    }

    @Test
    fun aHeldFollowButtonIsNotAnnouncedAsASwitch() {
        val button = mutableStateOf<TvGapHeroButton?>(
            TvGapHeroButton("Notify me", Icons.Filled.Add, onClick = {}, toggle = ToggleableState.Off),
        )
        composeRule.setContent {
            TvGapHeroActionButton(button.value, holdKey = "e9", modifier = Modifier.testTag("hero"))
        }
        val hero = composeRule.onNodeWithTag("hero")
        hero.requestFocus()
        hero.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        button.value = null
        hero.assertIsFocused()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
        composeRule.onNodeWithText("Notify me").assertExists()
    }

    @Test
    fun anUnfocusedHeroButtonGoesWhenItsSeasonIsRefused() {
        val button = mutableStateOf<TvGapHeroButton?>(TvGapHeroButton("Request Season 3", Icons.Filled.Add, onClick = {}))
        composeRule.setContent {
            TvGapHeroActionButton(button.value, holdKey = "e9", modifier = Modifier.testTag("hero"))
        }
        composeRule.onNodeWithTag("hero").assertIsNotFocused()
        button.value = null
        composeRule.onNodeWithTag("hero").assertDoesNotExist()
    }

    @Test
    fun theHeroButtonSpinsWhileItsFollowOrRequestIsInFlight() {
        val entry = EpisodeRailEntry.Gap(
            EpisodeGap(EpisodeListItem(contentId = "e9", seasonNumber = 3, episodeNumber = 9, airDate = "2026-01-01"), EpisodeGapKind.Missing),
        )
        state.value = GapRequestState.NotifyMe
        composeRule.setContent {
            val rail = EpisodeGapRail(
                entries = listOf(entry),
                seasonPosters = emptyMap(),
                seriesPoster = null,
                hideStills = true,
                requestStates = { state.value },
                onRequest = {},
                followPending = followPending.value,
                requestingSeason = requestingSeason.value,
                toggleRun = {},
            )
            TvGapHeroActionButton(rememberTvGapHero(entry, rail, episodeLabels = null).button, holdKey = "e9", modifier = Modifier.testTag("hero"))
        }
        val spinning = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
        val idle = SemanticsMatcher.keyNotDefined(SemanticsProperties.ProgressBarRangeInfo)
        val hero = composeRule.onNodeWithTag("hero")
        hero.requestFocus()
        hero.assert(idle)

        followPending.value = true
        hero.assertIsFocused().assert(spinning)

        followPending.value = false
        state.value = GapRequestState.Requestable
        hero.assertIsFocused().assert(idle)

        state.value = GapRequestState.Pending
        requestingSeason.value = 3
        hero.assertIsFocused().assert(spinning)

        // The request ended but every re-read failed: the season stays held,
        // with nothing in flight, so nothing spins.
        requestingSeason.value = null
        hero.assertIsFocused().assert(idle)
        composeRule.onNodeWithText("Requesting…").assertExists()

        state.value = GapRequestState.Requested
        hero.assertIsFocused().assert(idle)
    }
    @Test
    fun aGapHeroKeepsTheEpisodeTitleWithoutASynopsis() {
        // The Series hero's title block shows the show; the episode's name
        // otherwise only leads its synopsis, which spoiler settings can hide.
        val overview = mutableStateOf<String?>(null)
        composeRule.setContent {
            TvDetailHero(
                title = "The Long Night",
                seriesTitle = "Show",
                logoUrl = null,
                backdropUrl = null,
                backdropThumbhash = null,
                sourceTokens = emptyList(),
                ratingChip = null,
                overview = overview.value,
                tagline = null,
                factsLine = emptyList(),
                directorText = null,
                actions = {},
                compactSeries = true,
                namesEpisodeWithoutSynopsis = true,
            )
        }
        composeRule.onNodeWithText("The Long Night").assertExists()
        overview.value = " "
        composeRule.onNodeWithText("The Long Night").assertExists()
    }
}
