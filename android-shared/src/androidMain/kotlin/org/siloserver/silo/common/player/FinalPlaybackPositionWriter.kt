package org.siloserver.silo.common.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.port.PlaybackWriteScope
import org.siloserver.silo.watchtogether.WatchPartyPlaybackContext

/** A canceled preload has no server progress to supersede an older local resume point. */
fun PlaybackSessionManager.serverTrackedExitTime(sessionId: String?, room: WatchPartyPlaybackContext?): Long? {
    if (sessionId == null || room?.preparation != null || !isSequenced(sessionId)) return null
    return System.currentTimeMillis()
}

data class FinalPlaybackPosition(
    val scope: PlaybackWriteScope,
    val contentId: String,
    val fileId: Int,
    val positionSeconds: Double,
    val durationSeconds: Double?,
    /**
     * Set when the playback was a sequenced session, which the server tracks:
     * when it exited. Local samples saved for the title before then are stale
     * and are cleared instead of recording this one.
     */
    val serverTrackedAtMs: Long? = null,
    /** When the download or audiobook run this position belongs to started; see `UserItemStatePort.recordPosition`. */
    val runStartedAtMs: Long? = null,
    /** When the position was taken, so a write that runs late is not sent as newer. */
    val eventTimeMs: Long = System.currentTimeMillis(),
    /** A downloaded run's position at or past its end credits; see `UserItemStatePort.recordPosition`. */
    val reachedEndCredits: Boolean = false,
    /** Set for a run started without the server; see `UserItemStatePort.recordPosition`. */
    val placeKnownAtMs: Long? = null,
)

/**
 * Application-owned final-position queue. Submission never waits for Room.
 * Pending updates for the same identity and title collapse to the newest
 * snapshot, one for each playback run, or for each file outside a run.
 */
class FinalPlaybackPositionWriter(
    scope: CoroutineScope,
    private val scopeProvider: suspend () -> AuthScopeSnapshot?,
    private val write: suspend (FinalPlaybackPosition) -> Unit,
) {
    private data class Key(
        val scope: PlaybackWriteScope,
        val contentId: String,
        // Null in a run: an audiobook's run crosses files, and only its last place counts.
        val fileId: Int?,
        // Each run's last position is its own event.
        val runStartedAtMs: Long?,
    )

    private fun FinalPlaybackPosition.key() =
        Key(scope, contentId, fileId.takeIf { runStartedAtMs == null }, runStartedAtMs)

    private val lock = Any()
    private val pending = linkedMapOf<Key, FinalPlaybackPosition>()
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in wakeUp) {
                while (true) {
                    val batch = synchronized(lock) {
                        if (pending.isEmpty()) {
                            emptyList()
                        } else {
                            pending.values.toList().also { pending.clear() }
                        }
                    }
                    if (batch.isEmpty()) break
                    var requeued = false
                    batch.forEach { snapshot ->
                        try {
                            write(snapshot)
                        } catch (cancellation: CancellationException) {
                            // Put it back before unwinding: a cancelled drain must
                            // not be the reason a position disappears.
                            requeue(snapshot)
                            throw cancellation
                        } catch (_: Throwable) {
                            // The batch was removed from `pending` before the
                            // write, so swallowing a failure here dropped the
                            // user's final position outright — no retry, no
                            // re-queue, and this is the durable record that
                            // survives a server-side session reset.
                            requeue(snapshot)
                            requeued = true
                        }
                    }
                    if (requeued) {
                        // Back off rather than spinning the drain loop against a
                        // failing write. A later submit() also wakes us earlier.
                        delay(RETRY_DELAY_MS)
                        wakeUp.trySend(Unit)
                        break
                    }
                }
            }
        }
    }

    suspend fun captureScope(): PlaybackWriteScope? {
        val snapshot = scopeProvider() ?: return null
        val profileId = snapshot.profileId ?: return null
        return PlaybackWriteScope(
            serverId = snapshot.serverId,
            profileId = profileId,
            credentialGenerationId = snapshot.credentialGenerationId,
            identityGeneration = snapshot.identityGeneration,
        )
    }

    /**
     * Returns a failed write to the queue without displacing a newer intent.
     *
     * `putIfAbsent`, not `put`: while the write was in flight the user may have
     * submitted a later position for the same content, and that one is the
     * truth. Losing the older snapshot in that case is correct — losing it
     * because the write failed is not.
     */
    private fun requeue(snapshot: FinalPlaybackPosition) {
        synchronized(lock) {
            pending.putIfAbsent(snapshot.key(), snapshot)
        }
    }

    fun submit(snapshot: FinalPlaybackPosition): Boolean {
        if (!snapshot.isValid()) return false
        synchronized(lock) {
            pending[snapshot.key()] = snapshot
        }
        wakeUp.trySend(Unit)
        return true
    }
}

private const val RETRY_DELAY_MS = 5_000L

private fun FinalPlaybackPosition.isValid(): Boolean =
    contentId.isNotBlank() &&
        fileId > 0 &&
        positionSeconds.isFinite() &&
        positionSeconds >= 0.0 &&
        (durationSeconds == null || durationSeconds.isFinite() && durationSeconds > 0.0)
