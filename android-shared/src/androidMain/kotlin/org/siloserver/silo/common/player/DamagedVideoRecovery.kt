package org.siloserver.silo.common.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import org.siloserver.silo.common.player.seek.PlaybackSeekDecision
import org.siloserver.silo.common.player.seek.decideSeek
import org.siloserver.silo.common.player.seek.sourcePositionForPlayer
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan

/**
 * A malformed sample leaves the extractor in its failed state. Reopen the original file with a fresh
 * extractor and skip past the damage, even if the same keyframe is selected again. Never spend the
 * network recovery budget on source damage.
 *
 * A hole in the file can span most of a minute (a dropped-block download leaves evenly spaced zero
 * runs across many GOPs), so each retry must jump further than the last instead of landing inside
 * the same damaged stretch: 5, 10, 20, 40 then 80 seconds, 155 seconds in total.
 */
class DamagedVideoRecovery {
    companion object {
        // On Shield, even four seconds of queued DTS-HD can freeze on frame one.
        internal const val MAX_READ_AHEAD_MS = 5_000L
        // Distance past the previous target (or the failed sample) for each attempt, in order.
        internal val SKIP_SECONDS = doubleArrayOf(5.0, 10.0, 20.0, 40.0, 80.0)
    }

    private var session: String? = null
    private var attempts = 0
    private var target = 0.0
    private var pendingMount: Long? = null
    private var renderedFrame = false
    private var lastFrameCount: Int? = null

    fun attempted(sessionId: String?): Boolean = sessionId == session && attempts > 0

    fun pending(mount: Long): Boolean = pendingMount == mount

    // A controller END can arrive after the old item was stopped. Only the
    // service player's current, ended replacement can exhaust a pending skip.
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun replacementEnded(player: Player?): Boolean {
        if (player?.playbackState != Player.STATE_ENDED) return false
        val tag = player.currentMediaItem?.localConfiguration?.tag as? SiloMediaTransformTag ?: return false
        return pendingMount != null && tag.mountToken == pendingMount
    }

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
        if (attempts >= SKIP_SECONDS.size || !playerSeconds.isFinite() || playerSeconds < 0) return null
        // Read-ahead can fail long before playback reaches the damaged frame.
        // Don't jump across good footage, or land on the end of the file.
        // During prepare, currentPosition may still describe the previous mount.
        val position = if (pendingMount != null) maxOf(target, playerSeconds) else playerSeconds
        val anchor = maxOf(position, sampleSeconds ?: position)
        if (anchor > position + MAX_READ_AHEAD_MS / 1000.0) return null
        val skip = SKIP_SECONDS[attempts]
        val next = if (attempts == 0) {
            anchor + skip
        } else if (pendingMount != null) {
            target + skip
        } else {
            anchor + skip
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
        lastFrameCount = null
    }

    fun onFrame(mount: Long, renderedFrames: Int? = null) {
        if (!pending(mount) || renderedFrame) return
        renderedFrame = true
        // A short final segment can end before the first position tick.
        lastFrameCount = renderedFrames?.coerceAtLeast(1)
    }

    // Audio can advance the clock while video is frozen. Take a fresh baseline
    // after the first frame of this mount, including when the decoder resets.
    fun resumed(mount: Long, playerSeconds: Double, renderedFrames: Int?): Boolean {
        if (!pending(mount) || !renderedFrame || renderedFrames == null) return false
        val previous = lastFrameCount
        lastFrameCount = renderedFrames
        if (previous == null || previous <= 0 || renderedFrames <= previous) return false
        if (!playerSeconds.isFinite() || playerSeconds < target + 0.5) return false
        pendingMount = null
        return true
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
fun Player.renderedVideoFrames(): Int? =
    (this as? androidx.media3.exoplayer.ExoPlayer)?.updatedVideoDecoderCounters()?.renderedOutputBufferCount

/** A seek into the damaged region can fail before the next video sample is read. */
fun PlaybackException.failedDamageSkip(): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> true
    PlaybackException.ERROR_CODE_DECODING_FAILED -> failedRendererTrackType() == C.TRACK_TYPE_VIDEO
    else -> failureClassification() == DolbyVisionTransformQuarantine.STUCK_PLAYBACK_CLASSIFICATION
}
