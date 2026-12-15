package org.siloserver.silo.common.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.C
import org.siloserver.silo.common.player.seek.PlaybackSeekDecision
import org.siloserver.silo.common.player.seek.decideSeek
import org.siloserver.silo.common.player.seek.sourcePositionForPlayer
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan

/**
 * A malformed sample leaves the extractor in its failed state. Reopen the original file with a fresh
 * extractor, at most twice per playback session, even if the same keyframe is
 * selected again. Never spend the network recovery budget on source damage.
 */
class DamagedVideoRecovery {
    companion object {
        // On Shield, even four seconds of queued DTS-HD can freeze on frame one.
        internal const val MAX_READ_AHEAD_MS = 5_000L
    }

    private var session: String? = null
    private var attempts = 0
    private var target = 0.0
    private var pendingMount: Long? = null
    private var renderedFrame = false

    fun attempted(sessionId: String?): Boolean = sessionId == session && attempts > 0

    fun pending(mount: Long): Boolean = pendingMount == mount

    fun nextStart(
        sessionId: String?,
        plan: PlaybackExecutionPlan?,
        inRoom: Boolean,
        playerSeconds: Double,
        sampleSeconds: Double?,
        durationSeconds: Double,
    ): Double? {
        if (inRoom || sessionId.isNullOrBlank() || plan?.delivery != PlaybackDelivery.ORIGINAL_HTTP) return null
        if (sessionId != session) {
            session = sessionId
            attempts = 0
            pendingMount = null
        }
        if (attempts >= 2 || !playerSeconds.isFinite() || playerSeconds < 0) return null
        // Read-ahead can fail long before playback reaches the damaged frame.
        // Don't jump across good footage, or land on the end of the file.
        // During prepare, currentPosition may still describe the previous mount.
        val position = if (pendingMount != null) maxOf(target, playerSeconds) else playerSeconds
        val anchor = maxOf(position, sampleSeconds ?: position)
        if (anchor > position + MAX_READ_AHEAD_MS / 1000.0) return null
        val next = when {
            attempts == 0 -> anchor + 5.0
            pendingMount != null -> target + 10.0
            else -> anchor + 10.0
        }
        if (next <= playerSeconds || !next.isFinite()) return null
        val source = plan.timeline.sourcePositionForPlayer(next) ?: return null
        if (!durationSeconds.isFinite() || source >= durationSeconds - 1.0) return null
        if (plan.timeline.decideSeek(source) !is PlaybackSeekDecision.NativeSeek) return null
        target = next
        attempts++
        return next
    }

    fun cancelPending() {
        pendingMount = null
    }

    fun expectMount(mount: Long) {
        pendingMount = mount
        renderedFrame = false
    }

    fun onFrame(mount: Long) {
        if (pending(mount)) renderedFrame = true
    }

    /** A remount initially reports its requested start, even on a frozen frame. */
    fun resumed(mount: Long, playerSeconds: Double): Boolean {
        if (!pending(mount) || !renderedFrame || !playerSeconds.isFinite() || playerSeconds < target + 0.5) return false
        pendingMount = null
        return true
    }
}

/** A seek into the damaged region can fail before the next video sample is read. */
fun PlaybackException.failedDamageSkip(): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> true
    PlaybackException.ERROR_CODE_DECODING_FAILED -> failedRendererTrackType() == C.TRACK_TYPE_VIDEO
    else -> failureClassification() == DolbyVisionTransformQuarantine.STUCK_PLAYBACK_CLASSIFICATION
}
