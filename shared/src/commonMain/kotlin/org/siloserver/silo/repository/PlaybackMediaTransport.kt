package org.siloserver.silo.repository

import org.siloserver.silo.model.playback.MediaTransportBinding
import org.siloserver.silo.network.AuthScopeSnapshot

/**
 * Asks Silo Direct which `media_transport` a start or a user-intent replan
 * sends (contract v1 step 6). [SequencedPlayback] asks only for an attempt
 * that can use Direct, when it encodes the body; the Android apps answer
 * through their Silo Direct coordinator.
 */
fun interface PlaybackMediaTransport {
    /**
     * Before a start's journal lock is taken: waits until [advise] for
     * [scope] can answer at once, so the wait for Silo Direct to find a path
     * holds up no other session's requests. Asks no advice. Cancelling the
     * start here ends the wait, and nothing is sent.
     */
    suspend fun awaitDirect(scope: AuthScopeSnapshot) = Unit

    /**
     * The advice for a start that [scope] sends, after [awaitDirect]. Not eligible unless a
     * Direct client exists and its account is [scope]'s own durable login,
     * or the device is Direct only and [scope] is that login.
     */
    suspend fun advise(scope: AuthScopeSnapshot): MediaTransportAdvice

    /**
     * [advise] for a request that must not wait for Silo Direct: a retry the
     * app makes itself or a replan it starts on its own. The answer is the
     * one the client gives now. [recovery]: a replan the app starts on its
     * own, which is no new choice of path, so how fast the paths measured
     * does not enter into it.
     */
    suspend fun adviseWithoutWait(scope: AuthScopeSnapshot, recovery: Boolean = false): MediaTransportAdvice = advise(scope)

    /**
     * The advice for a start that [scope] sends to a server that cannot
     * serve Silo Direct to it (no header-authenticated media), so never
     * [MediaTransportAdvice.Send]. A Direct-only device follows Silo rule 5
     * there too: [MediaTransportAdvice.LocalOnly] or
     * [MediaTransportAdvice.Stop]. Everything else is not eligible.
     * [decided]: the start already waited for [scope] before its journal lock
     * ([awaitDirect] or [awaitRuleFive]), so the wait for its stored path and
     * client is not made again.
     */
    suspend fun adviseWithoutDirect(scope: AuthScopeSnapshot, decided: Boolean = false): MediaTransportAdvice = MediaTransportAdvice.NotEligible

    /**
     * [awaitDirect] for a Watch Party start, which asks Silo Direct on a
     * Direct-only device alone: the one wait such a start makes, before its
     * journal lock, and only while [followsRuleFive] answers true. It waits
     * as [awaitDirect] does for the stored connection path and the client,
     * never for Direct on an Automatic device. Asks no advice. Answers
     * whether it made that wait for [scope] (false: the start did not follow
     * rule 5 then, and nothing was waited for).
     */
    suspend fun awaitRuleFive(scope: AuthScopeSnapshot): Boolean = false

    /**
     * Whether a start [scope] sends must follow Silo rule 5, as the setting
     * stands now: its account's connection path is Direct only, or not known
     * yet. Waits for nothing and asks the client nothing, so it may be read
     * under the journal lock, before the advice and again after it. A Watch
     * Party start asks Silo Direct only while this holds before the advice,
     * and keeps the answer only while it still holds after. A start that may
     * ask and goes out with no answer from Silo Direct is marked: Local-only
     * ([org.siloserver.silo.model.playback.PlaybackPlanV3.localOnlyScope])
     * when this held at both reads, else unanswered
     * ([org.siloserver.silo.model.playback.PlaybackPlanV3.unansweredScope]).
     */
    fun followsRuleFive(scope: AuthScopeSnapshot): Boolean = false

    companion object {
        /** No Silo Direct: every request goes out without `media_transport`. */
        val None = PlaybackMediaTransport { MediaTransportAdvice.NotEligible }
    }
}

sealed interface MediaTransportAdvice {
    /** No client for this identity: the request goes out as it did before Silo Direct. */
    data object NotEligible : MediaTransportAdvice

    /** Send [transport]; [binding] names the client that answered. */
    data class Send(val transport: String, val binding: MediaTransportBinding) : MediaTransportAdvice

    /** A direct-only device has no path: send nothing (Silo rule 5). */
    data object Stop : MediaTransportAdvice

    /**
     * A direct-only device with no usable client, on its active Local route:
     * the request goes out as [NotEligible]'s does, and each plan of the
     * attempt plays only on a URL that route covers (Silo rule 5).
     */
    data object LocalOnly : MediaTransportAdvice
}

/**
 * What the app knows about a replan it sends, for its `media_transport`
 * (contract v1 step 6): whether the user asked for it (a track, quality or
 * output change the user made, which asks Silo Direct again), the
 * `media_transport` of the plan the player is on, which every replan the app
 * starts itself sends, and [actionTransport], the `media_transport` of a
 * Silo Direct `replan` action this replan answers, which it sends instead of
 * either.
 */
data class ReplanTransportContext(
    val userIntent: Boolean,
    val renderedTransport: String?,
    val actionTransport: String? = null,
)

/**
 * The error code a start or replan answers when Silo Direct held it back: a
 * stop advice, or a Direct-only device whose plan the bundle cannot run.
 */
const val DIRECT_UNAVAILABLE_ERROR = "direct_unavailable"

/**
 * The message that goes with [DIRECT_UNAVAILABLE_ERROR] until a screen
 * renders that code with its own string: the text the apps already show, and
 * translate, when playback is unavailable, so no new English reaches a screen.
 */
const val PLAYBACK_UNAVAILABLE_MESSAGE = "Playback is unavailable right now."
