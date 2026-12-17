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
     * The advice for a request that [scope] sends. Not eligible unless a
     * Direct client exists and its account is [scope]'s own durable login.
     */
    suspend fun advise(scope: AuthScopeSnapshot): MediaTransportAdvice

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
}

/** The error code a start or replan answers when [MediaTransportAdvice.Stop] held it back. */
const val DIRECT_UNAVAILABLE_ERROR = "direct_unavailable"
