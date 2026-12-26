package org.siloserver.silo.tv.ui.screens.player

/** What one Back press does in the TV player. */
internal enum class TvPlayerBackStep {
    /** Something already took this press: a pill in the key bridge, or the buffering pill just now. */
    Answered,
    StopCleanSeek,
    CancelScrub,
    DismissIntroPrompt,
    DismissSegmentPrompt,
    DismissQualityOffer,
    KeepWatching,
    CloseHud,
    ClosePartyPanel,
    HideControls,
    OpenPartyPanel,
    Leave,
}

/** What the player's Back ladder reads. */
internal data class TvPlayerBackState(
    val cleanSeeking: Boolean,
    val scrubbing: Boolean,
    val introPromptTimed: Boolean,
    val segmentPromptTimed: Boolean,
    val bufferingPillVisible: Boolean,
    val qualityOffered: Boolean,
    val showNextUp: Boolean,
    /** Up Next covers an item that can still play on: not after its end, nor once the next one is starting or failed to. */
    val nextUpKeepsWatching: Boolean,
    val hudOpen: Boolean,
    val partyPanelOpen: Boolean,
    val showControls: Boolean,
    /** The item is on its first load, which draws no controls whatever [showControls] says. */
    val awaitingFirstFrame: Boolean,
    val paused: Boolean,
    val inWatchParty: Boolean,
    val showingError: Boolean,
)

/**
 * The player's Back ladder: the first step that applies, top to bottom.
 *
 * [pillAnsweredThisPress] and [bufferingPillTakesBack] act when they answer
 * true, so each is asked at most once and only when its rung is reached.
 *
 * An error screen replaces the video, the transport controls and the playback
 * menu, and their state stays as it was when the play failed: a play starts
 * with its controls marked visible, and a menu, scrub or hold-seek under way is
 * not ended by the failure. The steps that close those are skipped while an
 * error shows. A Back spent on one would change nothing a viewer can see, and
 * only the next press would leave.
 */
internal fun tvPlayerBackStep(
    state: TvPlayerBackState,
    pillAnsweredThisPress: () -> Boolean,
    bufferingPillTakesBack: () -> Boolean,
): TvPlayerBackStep {
    val playerShown = !state.showingError
    return when {
        pillAnsweredThisPress() -> TvPlayerBackStep.Answered
        playerShown && state.cleanSeeking -> TvPlayerBackStep.StopCleanSeek
        playerShown && state.scrubbing -> TvPlayerBackStep.CancelScrub
        // Below the seek/scrub entries deliberately: a Back during a scrub
        // belongs to the scrub. Above the overlays because the countdown is
        // the most transient thing on screen. Handled HERE and not only in
        // the legacy key bridge — on API 36 Back never reaches
        // dispatchKeyEvent, so a countdown Back would otherwise fall
        // through to hiding the controls or exiting the player. Only the
        // timed pills take Back, and only while on screen: the HUD and Up
        // Next do not compose them, and Back there belongs to them.
        // Consumed whatever dismiss returns: where the key bridge also sees
        // Back, it has already dismissed the pill by the time this runs,
        // and the press must not fall through to an exit.
        state.introPromptTimed && !state.hudOpen && !state.showNextUp -> TvPlayerBackStep.DismissIntroPrompt
        state.segmentPromptTimed && !state.hudOpen && !state.showNextUp -> TvPlayerBackStep.DismissSegmentPrompt
        // Same rank as the intro pill, while it is on screen (the HUD and
        // Up Next do not compose it). Falls through when the pill went
        // away first and did not consume the press.
        state.bufferingPillVisible && !state.hudOpen && !state.showNextUp && bufferingPillTakesBack() ->
            TvPlayerBackStep.Answered
        state.qualityOffered && !state.showControls -> TvPlayerBackStep.DismissQualityOffer
        // Back on Up Next is Keep Watching, as Menu is on Apple TV. With
        // nothing left to return to, or an error, it leaves, like Exit Playback.
        playerShown && state.showNextUp && state.nextUpKeepsWatching -> TvPlayerBackStep.KeepWatching
        state.showNextUp -> TvPlayerBackStep.Leave
        playerShown && state.hudOpen -> TvPlayerBackStep.CloseHud
        state.partyPanelOpen -> TvPlayerBackStep.ClosePartyPanel
        // While PLAYING, Back steps controls -> hidden before exiting.
        // While PAUSED, hiding controls would just strand a frozen frame,
        // so Back falls through to the exit (or room-leave) flow instead —
        // Apple parity (silo-apple f12a928).
        // A first load has not drawn them yet, so there is nothing to hide.
        playerShown && state.showControls && !state.awaitingFirstFrame && !state.paused -> TvPlayerBackStep.HideControls
        // In a party: Back opens the party panel over the retained
        // player (Leave, and for the host Stop and End). Never an exit.
        state.inWatchParty -> TvPlayerBackStep.OpenPartyPanel
        else -> TvPlayerBackStep.Leave
    }
}
