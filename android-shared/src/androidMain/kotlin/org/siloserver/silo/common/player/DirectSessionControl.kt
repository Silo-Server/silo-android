package org.siloserver.silo.common.player

/**
 * What Silo Direct's plan actions (contract v1 step 8) ask of the video
 * session playing a route. [PlaybackSessionManager] answers for the sessions
 * it plays; a route it does not hold is not playing.
 */
interface DirectSessionControl {
    /** Whether [route] is the live route of a session played here. */
    fun isPlaying(route: PlaybackRoute): Boolean

    /**
     * Keeps a `replan` action's order for [route]'s session: its next
     * failure-recovery replan sends [mediaTransport] whatever the plan on
     * screen carries, and from then on [requireHttp11] pins the session's
     * media to HTTP/1.1. Has the screen start that recovery now, or as soon
     * as the work it is doing ends, and waits, with no timeout, for the
     * order's end. Cancelling the call (its client went away) drops it.
     *
     * With [whenBufferLow] the route still serves the plan, only too slowly.
     * A replan throws the buffer away, so the recovery starts once the screen
     * has played most of what it holds ([DirectRecoveryTarget.playsOnFromBuffer]).
     */
    suspend fun replanForDirect(
        route: PlaybackRoute,
        mediaTransport: String,
        requireHttp11: Boolean,
        whenBufferLow: Boolean = false,
    ): DirectReplanOutcome

    /** Stops [route]'s session, closing the route, and leaves its screen on the `direct_unavailable` error. False when it is not playing. */
    suspend fun stopForDirect(route: PlaybackRoute): Boolean

    /**
     * Opens [route]'s plan again and signals its screen to mount the new URLs
     * ([PlaybackSessionManager.routeChanges]), or to recover when it could
     * not be opened. False when it is not playing or could not be opened.
     */
    suspend fun reopenForDirect(route: PlaybackRoute): Boolean
}

/** How a [DirectSessionControl.replanForDirect] ended. */
enum class DirectReplanOutcome {
    /** The route is no session's. */
    NOT_PLAYING,

    /** An order for the same route is already kept: it answers this one too. */
    BUSY,

    /** The replan's plan was adopted and opened. */
    OPENED,

    /** The session ended or lost its route first: that close answered the action. */
    ENDED,

    /** A replan that carried the order failed for good. */
    FAILED,
}

/**
 * The video screen playing [PlaybackSessionManager]'s session: the phone and
 * TV players register themselves while they live. Each call names the
 * session it is for and does nothing (false) for another.
 */
interface DirectRecoveryTarget {
    /**
     * Starts the screen's ordinary network-failure recovery replan of
     * [sessionId] now ([directRecoveryDecision]). False when it cannot now;
     * the screen then calls [PlaybackSessionManager.directRecoveryMayStart]
     * when the work in its way ends.
     */
    suspend fun recoverForDirect(sessionId: String): Boolean

    /** Whether what [sessionId]'s player holds keeps it going without a faster path for now. */
    suspend fun playsOnFromBuffer(sessionId: String): Boolean

    /** Stops [sessionId] and shows the `direct_unavailable` error the start path uses. */
    suspend fun stopForDirect(sessionId: String): Boolean

    /**
     * Stops [sessionId] and starts its content again where it played, on the
     * screen's loading state: an ordinary start, which ends in the
     * `direct_unavailable` stop when it is refused. False, with nothing
     * changed, when the screen shows another session or an error.
     */
    suspend fun restartForDirect(sessionId: String): Boolean
}

/**
 * Whether a screen takes [DirectRecoveryTarget.restartForDirect], the same on
 * phone and TV: only for the session it shows, with no error on it, and with a
 * load to start again.
 */
fun directRestartAccepted(showsSession: Boolean, showsError: Boolean, hasLoad: Boolean): Boolean =
    showsSession && !showsError && hasLoad

/** What a screen does with a Silo Direct `replan` action's recovery ([DirectRecoveryTarget.recoverForDirect]). */
enum class DirectRecoveryDecision {
    /** Start the failure recovery now. */
    START,

    /** Not now: the order waits for the work in the way to end, or for the session to end. */
    WAIT,
}

/**
 * The screen's rule for a `replan` action's recovery, the same on phone and
 * TV. A screen showing another session, or an error, starts nothing; one
 * whose recovery, server seek or load is in flight waits for it (a running
 * failure recovery takes the order itself, see
 * [PlaybackSessionManager.directRecoveryMayStart]). The load owns the
 * session's source until it commits, so no recovery starts beside it; the
 * screen asks the manager again as each of these ends.
 */
fun directRecoveryDecision(
    showsSession: Boolean,
    showsError: Boolean,
    recoveryRunning: Boolean,
    seekInFlight: Boolean,
    loadInFlight: Boolean,
): DirectRecoveryDecision =
    if (showsSession && !showsError && !recoveryRunning && !seekInFlight && !loadInFlight) {
        DirectRecoveryDecision.START
    } else {
        DirectRecoveryDecision.WAIT
    }
