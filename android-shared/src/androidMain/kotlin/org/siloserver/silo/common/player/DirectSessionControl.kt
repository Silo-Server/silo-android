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
     * Has the screen playing [route] start its ordinary network-failure
     * recovery, a replan that sends [mediaTransport] whatever the plan on
     * screen carries, and waits for it. [requireHttp11] pins the session's
     * media to HTTP/1.1 from that replan on.
     */
    suspend fun replanForDirect(route: PlaybackRoute, mediaTransport: String, requireHttp11: Boolean): DirectReplanOutcome

    /** Stops [route]'s session, closing the route, and leaves its screen on the `direct_unavailable` error. False when it is not playing. */
    suspend fun stopForDirect(route: PlaybackRoute): Boolean

    /** Opens [route]'s plan again and has its screen mount the new URLs. False when it is not playing or could not be opened. */
    suspend fun reopenForDirect(route: PlaybackRoute): Boolean
}

/** How a [DirectSessionControl.replanForDirect] ended. */
enum class DirectReplanOutcome {
    /** The route is no session's. */
    NOT_PLAYING,

    /** A replan for that session is already under way: it answers this one too. */
    BUSY,

    /** No screen plays the session, or it could not start a recovery now. */
    DECLINED,

    /** The replan's plan was adopted and opened. */
    OPENED,

    /** The replan failed, or did not finish in time. */
    FAILED,
}

/**
 * The video screen playing [PlaybackSessionManager]'s session: the phone and
 * TV players register themselves while they live. Each call names the
 * session it is for and does nothing (false) for another.
 */
interface DirectRecoveryTarget {
    /** Starts the screen's ordinary network-failure recovery replan of [sessionId] now. */
    suspend fun recoverForDirect(sessionId: String): Boolean

    /** Stops [sessionId] and shows the `direct_unavailable` error the start path uses. */
    suspend fun stopForDirect(sessionId: String): Boolean

    /** Mounts [reopened], [sessionId]'s plan on its new URLs. */
    suspend fun remountForDirect(sessionId: String, reopened: VideoRouteReturn.Reopened): Boolean
}
