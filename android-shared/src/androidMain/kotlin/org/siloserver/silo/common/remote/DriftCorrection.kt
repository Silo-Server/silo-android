package org.siloserver.silo.common.remote

import kotlin.math.abs

/**
 * Decides when a follower moves back beside its leader, and how. Times are elapsed realtime,
 * positions are seconds. A person hears two rooms apart well before they see it, so the limits are
 * small. They are looser behind than ahead: a short pause costs nothing, a seek freezes the picture.
 */
internal class DriftCorrection(private val timings: SyncTimings) {
    enum class Step {
        /** Stand still until the leader arrives. */
        Hold,
        /** Seek past the leader, then stand still until it arrives. */
        SeekAhead,
        /** Change speed by an amount nobody hears. */
        Nudge,
        /** The leader is paused: go where it is. */
        Meet,
    }

    private var session: String? = null
    private var misses = 0
    private var commandSettlesAt = 0L
    private var nextAt = 0L
    private var correctedAt: Long? = null

    /** Screens carry out a group command one by one. Let them all land before comparing them. */
    fun commandApplied(now: Long) {
        commandSettlesAt = now + SETTLE_MS
        nextAt = 0L
        correctedAt = null
        misses = 0
    }

    /** This screen just came in. Whatever its start missed is put right at once, so that it can lead. */
    fun joined(now: Long) {
        commandApplied(now)
        commandSettlesAt = now + JOIN_SETTLE_MS
    }

    fun commandSettling(now: Long): Boolean = now < commandSettlesAt

    /** The last correction ended. Measure again after a while, and wait longer after each miss. */
    fun corrected(now: Long) {
        correctedAt = now
        nextAt = now + INTERVAL_MS
    }

    /** Null while the player should be left alone. Call only once its last seek has landed. */
    fun step(
        session: String?,
        now: Long,
        local: Double,
        leader: Double,
        paused: Boolean,
        duration: Double,
        canNudge: Boolean,
    ): Step? {
        if (this.session != session) {
            this.session = session
            misses = 0
            nextAt = 0L
            correctedAt = null
        }
        if (commandSettling(now) || now < nextAt) return null
        val behind = leader - local
        val step = when {
            paused -> Step.Meet.takeIf { abs(behind) > BEHIND_SECONDS }
            canNudge && abs(behind) <= NUDGE_LIMIT_SECONDS -> Step.Nudge.takeIf { abs(behind) > NUDGE_SECONDS }
            behind >= BEHIND_SECONDS || behind <= -HOLD_LIMIT_SECONDS -> Step.SeekAhead
            // A player that needs longer to start again than it is ahead would end up as far behind.
            behind <= -AHEAD_SECONDS && timings.release < -2 * behind -> Step.Hold
            else -> null
        }
        correctedAt?.let { last ->
            correctedAt = null
            misses = if (step == null) 0 else misses + 1
            if (misses > 0) nextAt = last + (INTERVAL_MS shl misses.coerceAtMost(8)).coerceAtMost(MAX_INTERVAL_MS)
        }
        if (step == null || now < nextAt) return null
        // Seeking past the end would finish the title here before the leader does.
        val lead = timings.seek + SEEK_MARGIN_SECONDS + END_MARGIN_SECONDS
        return step.takeUnless { it == Step.SeekAhead && duration > 0 && leader + lead > duration }
    }

    companion object {
        const val AHEAD_SECONDS = 0.15
        const val HOLD_LIMIT_SECONDS = 1.5
        const val BEHIND_SECONDS = 0.25
        const val SEEK_MARGIN_SECONDS = 0.5
        const val NUDGE_SECONDS = 0.12
        const val NUDGE_SETTLED_SECONDS = 0.04
        const val NUDGE_LIMIT_SECONDS = 1.0
        private const val SETTLE_MS = 4_000L
        private const val JOIN_SETTLE_MS = 1_000L
        private const val INTERVAL_MS = 10_000L
        private const val MAX_INTERVAL_MS = 60_000L
        private const val END_MARGIN_SECONDS = 2.0
    }
}
