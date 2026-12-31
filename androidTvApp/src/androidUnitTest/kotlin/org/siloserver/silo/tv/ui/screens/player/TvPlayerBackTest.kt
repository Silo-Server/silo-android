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
        nextUpKeepsWatching = false,
        hudOpen = false,
        partyPanelOpen = false,
        showControls = false,
        rowHasFocus = false,
        awaitingFirstFrame = false,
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
    fun aRowGoesBackToTheButtonsBeforeTheControlsClose() {
        val row = nothingUp.copy(showControls = true, rowHasFocus = true)
        assertEquals(TvPlayerBackStep.LeaveRow, step(row))
        assertEquals(TvPlayerBackStep.HideControls, step(row.copy(rowHasFocus = false)))
        assertEquals(TvPlayerBackStep.Leave, step(row.copy(showingError = true)))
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
}
