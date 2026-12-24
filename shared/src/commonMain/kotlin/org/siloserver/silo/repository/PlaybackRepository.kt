package org.siloserver.silo.repository

import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackReplanRequestV3
import org.siloserver.silo.model.playback.PlaybackRouteEventV3
import org.siloserver.silo.model.playback.PlaybackStartRequestV3
import kotlinx.coroutines.CancellationException
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot

class PlaybackRepository(private val sequenced: SequencedPlayback) {
    suspend fun controlOwner(sessionId: String): Pair<AuthScopeSnapshot, String?>? = sequenced.controlOwner(sessionId)
    /** See [SequencedPlayback.attemptId]. */
    suspend fun attemptId(sessionId: String): String? = sequenced.attemptId(sessionId)
    fun isSequenced(sessionId: String): Boolean = sequenced.owns(sessionId)
    fun hasPendingReplan(sessionId: String): Boolean = sequenced.hasPendingReplan(sessionId)
    fun latestAcknowledgedReplan(sessionId: String): AcknowledgedReplanV3? = sequenced.latestAcknowledgedReplan(sessionId)
    /** See [SequencedPlayback.serverFeatures]. */
    fun playbackServerFeatures(playbackAttemptId: String): Set<String> = sequenced.serverFeatures(playbackAttemptId)
    /** [SequencedPlayback] answers null for a session it never journaled. */
    private fun unknownSession() = ApiResult.Error(0, "playback_unavailable", "This playback session is not owned by the app.")
    private suspend fun <T> guarded(block: suspend () -> ApiResult<T>): ApiResult<T> = try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { ApiResult.Error(0, "playback_storage", "Playback storage is unavailable.") }

    /** Starts a protocol-v3 playback attempt using the supplied client and route evidence. */
    suspend fun startPlaybackV3(
        request: PlaybackStartRequestV3,
        expectedMetadataOwner: AuthScopeSnapshot? = null,
        allowsLocalRoute: Boolean = false,
        /** See [SequencedPlayback.start]. */
        regularTransport: Boolean = false,
    ): ApiResult<PlaybackDecisionResponseV3> =
        guarded { sequenced.start(request, expectedMetadataOwner, allowsLocalRoute, regularTransport) }

    /** Requests a replacement protocol-v3 plan for an active [sessionId]. */
    suspend fun replanPlaybackV3(
        sessionId: String,
        request: PlaybackReplanRequestV3,
        /** See [SequencedPlayback.replan]. */
        transport: ReplanTransportContext? = null,
    ): ApiResult<PlaybackDecisionResponseV3> = guarded { sequenced.replan(sessionId, request, transport) }

    /** Re-dispatches an unresolved journaled replan for [sessionId] verbatim, or null if none is pending. */
    suspend fun settlePendingReplanV3(
        sessionId: String,
    ): ApiResult<PlaybackDecisionResponseV3>? = try {
        sequenced.settlePendingReplan(sessionId)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ApiResult.Error(0, "playback_storage", "Playback storage is unavailable.")
    }

    /**
     * Reports attempt-scoped telemetry under the original v2 admission
     * authority. [eventId]: see [SequencedPlayback.routeEvent].
     */
    suspend fun reportRouteEventV3(request: PlaybackRouteEventV3, eventId: String? = null): ApiResult<Unit> =
        guarded { sequenced.routeEvent(request, eventId) }

    /** Journals telemetry to send later without sending it. See [SequencedPlayback.saveRouteEvent]. */
    suspend fun saveRouteEventV3(request: PlaybackRouteEventV3, eventId: String): ApiResult<Unit> =
        guarded { sequenced.saveRouteEvent(request, eventId) }

    /** Sends the telemetry earlier launches left unsent. See [SequencedPlayback.replayRouteEvents]. */
    suspend fun replayRouteEventsV3(): ApiResult<Unit> =
        guarded { sequenced.replayRouteEvents(); ApiResult.Success(Unit) }

    /** Best-effort cold-start warmup of playback capabilities and the account ID. */
    suspend fun warmStartupMetadata() {
        try {
            sequenced.warmStartupMetadata()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort warmup only.
        }
    }

    /** Reports current playback position and paused state to the server. */
    suspend fun updateProgress(
        sessionId: String,
        position: Double,
        isPaused: Boolean,
    ): ApiResult<Unit> =
        guarded { sequenced.progress(sessionId, position, isPaused) ?: unknownSession() }

    /** Persists a sequenced stop (with optional final sample) without issuing network I/O. */
    suspend fun journalStopPlayback(
        sessionId: String,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit> =
        guarded { sequenced.journalStop(sessionId, finalPosition, finalIsPaused) ?: unknownSession() }

    /** Stops an active playback session, optionally embedding its final sample. */
    suspend fun stopPlayback(
        sessionId: String,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit> =
        guarded { sequenced.stop(sessionId, finalPosition, finalIsPaused) ?: unknownSession() }

    /** Forgets a session the server no longer has, without a stop. See [SequencedPlayback.dropLost]. */
    suspend fun dropLostPlayback(sessionId: String): ApiResult<Unit> =
        guarded { sequenced.dropLost(sessionId) ?: unknownSession() }
}
