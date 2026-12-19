package org.siloserver.silo.tv.ui.screens.player

import kotlin.test.Test
import kotlin.test.assertEquals

/** The TV player's Back ladder: which step one press takes, with a play on screen and with an error. */
class TvPlayerBackTest {
    private val nothingUp = TvPlayerBackState(
        cleanSeeking = false,
        scrubbing = false,
        introPromptTimed = false,
        segmentPromptTimed = false,
        bufferingPillVisible = false,
        qualityOffered = false,
        showNextUp = false,
        hudOpen = false,
        partyPanelOpen = false,
        showControls = false,
        paused = false,
        inWatchParty = false,
        showingError = false,
    )

    /** Everything a failed play can leave behind that an error screen does not draw. */
    private val leftBehind = nothingUp.copy(cleanSeeking = true, scrubbing = true, hudOpen = true, showControls = true)

    private fun step(
        state: TvPlayerBackState,
        pillAnswered: Boolean = false,
        bufferingPillTakesBack: Boolean = false,
    ) = tvPlayerBackStep(state, { pillAnswered }, { bufferingPillTakesBack })

    @Test
    fun aPlayStepsDownItsLadderInOrder() {
        val everything = nothingUp.copy(
            cleanSeeking = true,
            scrubbing = true,
            introPromptTimed = true,
            segmentPromptTimed = true,
            bufferingPillVisible = true,
            qualityOffered = true,
            partyPanelOpen = true,
            inWatchParty = true,
        )
        assertEquals(TvPlayerBackStep.Answered, step(everything, pillAnswered = true))
        assertEquals(TvPlayerBackStep.StopCleanSeek, step(everything))
        assertEquals(TvPlayerBackStep.CancelScrub, step(everything.copy(cleanSeeking = false)))
        val prompts = everything.copy(cleanSeeking = false, scrubbing = false)
        assertEquals(TvPlayerBackStep.DismissIntroPrompt, step(prompts))
        assertEquals(TvPlayerBackStep.DismissSegmentPrompt, step(prompts.copy(introPromptTimed = false)))
        val buffering = prompts.copy(introPromptTimed = false, segmentPromptTimed = false)
        assertEquals(TvPlayerBackStep.Answered, step(buffering, bufferingPillTakesBack = true))
        // A buffering pill that went away first leaves the press to the steps below.
        assertEquals(TvPlayerBackStep.DismissQualityOffer, step(buffering))
        assertEquals(TvPlayerBackStep.ClosePartyPanel, step(buffering.copy(qualityOffered = false)))
        assertEquals(TvPlayerBackStep.OpenPartyPanel, step(nothingUp.copy(inWatchParty = true)))
        assertEquals(TvPlayerBackStep.Leave, step(nothingUp))
    }

    @Test
    fun thePlaybackMenuAndUpNextComeBeforeThePrompts() {
        val prompts = nothingUp.copy(introPromptTimed = true, segmentPromptTimed = true, bufferingPillVisible = true)
        // Neither composes the prompts, so Back there is theirs.
        assertEquals(TvPlayerBackStep.CloseHud, step(prompts.copy(hudOpen = true), bufferingPillTakesBack = true))
        assertEquals(TvPlayerBackStep.Leave, step(prompts.copy(showNextUp = true), bufferingPillTakesBack = true))
        // A lower-quality offer still takes the press before Up Next does, with the controls down.
        assertEquals(TvPlayerBackStep.DismissQualityOffer, step(nothingUp.copy(qualityOffered = true, showNextUp = true)))
        // Up Next leaves the player even with the menu marked open and in a party.
        assertEquals(TvPlayerBackStep.Leave, step(nothingUp.copy(showNextUp = true, hudOpen = true, inWatchParty = true)))
        assertEquals(TvPlayerBackStep.CloseHud, step(nothingUp.copy(hudOpen = true, partyPanelOpen = true, showControls = true)))
    }

    @Test
    fun aPlayHidesItsControlsBeforeLeavingUnlessPaused() {
        val controlsUp = nothingUp.copy(showControls = true)
        assertEquals(TvPlayerBackStep.HideControls, step(controlsUp))
        assertEquals(TvPlayerBackStep.HideControls, step(controlsUp.copy(inWatchParty = true)))
        assertEquals(TvPlayerBackStep.Leave, step(controlsUp.copy(paused = true)))
        assertEquals(TvPlayerBackStep.OpenPartyPanel, step(controlsUp.copy(paused = true, inWatchParty = true)))
        // The lower-quality offer takes Back only with the controls down.
        assertEquals(TvPlayerBackStep.HideControls, step(controlsUp.copy(qualityOffered = true)))
        assertEquals(TvPlayerBackStep.DismissQualityOffer, step(nothingUp.copy(qualityOffered = true)))
    }

    @Test
    fun theBufferingPillIsAskedOnlyWhenItsRungIsReached() {
        var asked = 0
        val takes = { asked++; true }
        tvPlayerBackStep(nothingUp, { false }, takes)
        tvPlayerBackStep(nothingUp.copy(bufferingPillVisible = true, hudOpen = true), { false }, takes)
        tvPlayerBackStep(nothingUp.copy(bufferingPillVisible = true, scrubbing = true), { false }, takes)
        assertEquals(0, asked)
        tvPlayerBackStep(nothingUp.copy(bufferingPillVisible = true), { false }, takes)
        assertEquals(1, asked)
    }

    @Test
    fun anErrorScreenIsLeftOnTheFirstBackWhateverThePlayLeftBehind() {
        // A play starts with its controls marked visible; a start that fails shows the error over them.
        assertEquals(TvPlayerBackStep.Leave, step(nothingUp.copy(showControls = true, showingError = true)))
        assertEquals(TvPlayerBackStep.Leave, step(nothingUp.copy(hudOpen = true, showingError = true)))
        assertEquals(TvPlayerBackStep.Leave, step(nothingUp.copy(scrubbing = true, showingError = true)))
        assertEquals(TvPlayerBackStep.Leave, step(nothingUp.copy(cleanSeeking = true, showingError = true)))
        assertEquals(TvPlayerBackStep.Leave, step(leftBehind.copy(showingError = true)))
        // The same states with no error each take the press, which is why they must not under one.
        assertEquals(TvPlayerBackStep.StopCleanSeek, step(leftBehind))
    }

    @Test
    fun inAWatchPartyBackOnAnErrorScreenOpensThePartyPanel() {
        val error = leftBehind.copy(showingError = true, inWatchParty = true)
        assertEquals(TvPlayerBackStep.OpenPartyPanel, step(error))
        assertEquals(TvPlayerBackStep.ClosePartyPanel, step(error.copy(partyPanelOpen = true)))
    }

    @Test
    fun whatIsStillDrawnOverAnErrorKeepsItsBack() {
        val error = nothingUp.copy(showControls = true, showingError = true)
        assertEquals(TvPlayerBackStep.Answered, step(error, pillAnswered = true))
        assertEquals(TvPlayerBackStep.DismissIntroPrompt, step(error.copy(introPromptTimed = true)))
        assertEquals(TvPlayerBackStep.DismissSegmentPrompt, step(error.copy(segmentPromptTimed = true)))
        assertEquals(TvPlayerBackStep.Answered, step(error.copy(bufferingPillVisible = true), bufferingPillTakesBack = true))
        assertEquals(TvPlayerBackStep.DismissQualityOffer, step(error.copy(qualityOffered = true, showControls = false)))
    }
}
