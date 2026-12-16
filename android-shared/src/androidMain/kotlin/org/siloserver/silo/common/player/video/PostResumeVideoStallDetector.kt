package org.siloserver.silo.common.player.video

/**
 * Detects the TV-specific failure where audio and the playback clock resume but
 * the video decoder/surface emits no new frames. Recovery is deliberately
 * bounded: one small non-zero seek, then one codec/surface re-prepare.
 */
class PostResumeVideoStallDetector(
    private val detectionGraceMs: Long = DEFAULT_DETECTION_GRACE_MS,
    private val verificationGraceMs: Long = DEFAULT_VERIFICATION_GRACE_MS,
    private val minimumPositionAdvanceMs: Long = DEFAULT_MINIMUM_POSITION_ADVANCE_MS,
    private val endGuardMs: Long = DEFAULT_END_GUARD_MS,
) {
    sealed interface Signal {
        data object SeekBack : Signal
        data object Reprepare : Signal
        data class Recovered(val correctionId: String) : Signal
        data class Failed(val correctionId: String) : Signal
    }

    private enum class Stage { IDLE, WATCHING_RESUME, VERIFYING_SEEK, VERIFYING_REPREPARE, EXHAUSTED }

    private var sessionKey: String? = null
    private var firstFrameRendered = false
    private var armedAfterPause = false
    private var needsBaseline = false
    private var stage = Stage.IDLE
    private var stageStartedAtMs = 0L
    private var baselinePositionMs = 0L
    private var baselineRenderedCount = 0
    private var baselineCountersToken: Any? = null

    fun onMounted(sessionKey: String) {
        if (this.sessionKey == sessionKey) return
        this.sessionKey = sessionKey
        firstFrameRendered = false
        armedAfterPause = false
        needsBaseline = false
        stage = Stage.IDLE
        stageStartedAtMs = 0L
        baselinePositionMs = 0L
        baselineRenderedCount = 0
        baselineCountersToken = null
    }

    /** Marks a frame after the caller verifies the analytics event's immutable mount key. */
    fun onFirstFrameRendered() {
        firstFrameRendered = true
    }

    /**
     * Arms post-resume watching for a deliberate pause or playback suppression,
     * even when it began while the player was already buffering (`isPlaying == false`).
     */
    fun onPauseOrSuppression(sessionKey: String) {
        if (sessionKey != this.sessionKey || !firstFrameRendered || stage == Stage.EXHAUSTED) return
        if (stage == Stage.IDLE) {
            armedAfterPause = true
        } else {
            needsBaseline = true
        }
    }

    /** Arms watching when the video surface is lost while playback may stay active (e.g. backgrounding). */
    fun onSurfaceLost(sessionKey: String) = onPauseOrSuppression(sessionKey)

    /**
     * Re-anchors any active recovery stage when foreground sampling restarts so
     * time spent in the background never immediately trips a stage deadline.
     */
    fun onSamplingStarted(sessionKey: String) {
        if (sessionKey != this.sessionKey || stage == Stage.IDLE || stage == Stage.EXHAUSTED) return
        needsBaseline = true
    }

    fun onIsPlayingChanged(
        sessionKey: String,
        isPlaying: Boolean,
        playWhenReady: Boolean,
        isSuppressed: Boolean = false,
    ) {
        if (sessionKey != this.sessionKey || !firstFrameRendered || stage == Stage.EXHAUSTED) return
        if (!isPlaying) {
            if (stage == Stage.IDLE) {
                // Ordinary mid-playback rebuffers/seeks keep playWhenReady=true and
                // unsuppressed; only a genuine pause or suppression arms recovery.
                if (!playWhenReady || isSuppressed) {
                    armedAfterPause = true
                }
            } else {
                needsBaseline = true
            }
        }
    }

    fun sample(
        sessionKey: String,
        nowMs: Long,
        playWhenReady: Boolean,
        isPlaying: Boolean,
        isReady: Boolean,
        currentPositionMs: Long,
        durationMs: Long,
        renderedOutputBufferCount: Int?,
        decoderCountersToken: Any? = null,
    ): Signal? {
        if (sessionKey != this.sessionKey || renderedOutputBufferCount == null || stage == Stage.EXHAUSTED) {
            return null
        }
        if (!playWhenReady || !isPlaying || !isReady) return null
        if (durationMs > 0 && durationMs - currentPositionMs <= endGuardMs) return null

        if (stage == Stage.IDLE) {
            if (!armedAfterPause) return null
            armedAfterPause = false
            beginStage(
                Stage.WATCHING_RESUME,
                nowMs,
                currentPositionMs,
                renderedOutputBufferCount,
                decoderCountersToken,
            )
            return null
        }
        if (needsBaseline) {
            beginStage(stage, nowMs, currentPositionMs, renderedOutputBufferCount, decoderCountersToken)
            return null
        }
        // Media3 allocates a fresh DecoderCounters instance whenever a video renderer
        // is re-enabled (such as after Reprepare). Re-baseline against the new instance
        // instead of comparing counts across instances (which can falsely fail when the
        // new count is lower, or falsely declare recovery when old=1 and new=2 wedges).
        val counterReplaced = (
            decoderCountersToken != null &&
                baselineCountersToken != null &&
                decoderCountersToken !== baselineCountersToken
            ) || renderedOutputBufferCount < baselineRenderedCount
        if (counterReplaced) {
            beginStage(stage, nowMs, currentPositionMs, renderedOutputBufferCount, decoderCountersToken)
            return null
        }
        if (baselineCountersToken == null && decoderCountersToken != null) {
            baselineCountersToken = decoderCountersToken
        }

        if (renderedOutputBufferCount > baselineRenderedCount) {
            val recovered = when (stage) {
                Stage.VERIFYING_SEEK -> "client_post_resume_video_recovery_v1"
                Stage.VERIFYING_REPREPARE -> "client_surface_recovery_v1"
                else -> null
            }
            stage = Stage.IDLE
            needsBaseline = false
            baselineCountersToken = null
            return recovered?.let(Signal::Recovered)
        }
        if (currentPositionMs < baselinePositionMs) {
            baselinePositionMs = currentPositionMs
        }
        if (currentPositionMs - baselinePositionMs < minimumPositionAdvanceMs) return null

        val elapsed = nowMs - stageStartedAtMs
        return when (stage) {
            Stage.WATCHING_RESUME -> if (elapsed >= detectionGraceMs) {
                beginStage(
                    Stage.VERIFYING_SEEK,
                    nowMs,
                    currentPositionMs,
                    renderedOutputBufferCount,
                    decoderCountersToken,
                )
                Signal.SeekBack
            } else null
            Stage.VERIFYING_SEEK -> if (elapsed >= verificationGraceMs) {
                beginStage(
                    Stage.VERIFYING_REPREPARE,
                    nowMs,
                    currentPositionMs,
                    renderedOutputBufferCount,
                    decoderCountersToken,
                )
                Signal.Reprepare
            } else null
            Stage.VERIFYING_REPREPARE -> if (elapsed >= verificationGraceMs) {
                stage = Stage.EXHAUSTED
                Signal.Failed("client_surface_recovery_v1")
            } else null
            Stage.IDLE, Stage.EXHAUSTED -> null
        }
    }

    private fun beginStage(
        stage: Stage,
        nowMs: Long,
        positionMs: Long,
        renderedCount: Int,
        countersToken: Any?,
    ) {
        this.stage = stage
        needsBaseline = false
        stageStartedAtMs = nowMs
        baselinePositionMs = positionMs
        baselineRenderedCount = renderedCount
        baselineCountersToken = countersToken
    }

    companion object {
        const val DEFAULT_DETECTION_GRACE_MS = 5_000L
        const val DEFAULT_VERIFICATION_GRACE_MS = 5_000L
        const val DEFAULT_MINIMUM_POSITION_ADVANCE_MS = 750L
        const val DEFAULT_END_GUARD_MS = 5_000L
        const val SEEK_BACK_MS = 250L
    }
}
