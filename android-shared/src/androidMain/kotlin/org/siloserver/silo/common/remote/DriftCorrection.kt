package org.siloserver.silo.common.remote

import kotlin.math.abs

/**
 * How far a follower is from its leader. One reading is off by some milliseconds, and the leader's
 * line jumps whenever it reports again, so only readings that agree count.
 */
internal class SteadyGap {
    private val readings = ArrayDeque<Double>()
    private var waitingSince: Long? = null

    /** The player was moved, or stands still. */
    fun clear() {
        readings.clear()
        waitingSince = null
    }

    /** Only the leader's line is new. How long this player has been unsteady still counts. */
    fun renew() = readings.clear()

    /** Null until enough readings agree. A player whose clock never settles gets its median in the end. */
    fun add(gap: Double, now: Long): Double? {
        val since = waitingSince ?: now.also { waitingSince = it }
        val patient = now - since < PATIENCE_MS
        if (patient && readings.isNotEmpty() && abs(gap - readings.last()) > JUMP_SECONDS) readings.clear()
        readings.addLast(gap)
        if (readings.size > READINGS) readings.removeFirst()
        if (readings.size < READINGS) return null
        if (patient) waitingSince = now
        return readings.sorted()[READINGS / 2]
    }

    private companion object {
        const val READINGS = 5
        const val JUMP_SECONDS = 0.05
        const val PATIENCE_MS = 3_000L
    }
}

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
    private var interval = INTERVAL_MS
    /** This screen just started, resumed or jumped. A short stop now goes unnoticed. Later it would not. */
    private var freshUntil = 0L

    /**
     * Screens carry out a group command one by one. Until they all have, the leader can still be shown
     * where it was before, which is far away. A small gap is already the real one.
     */
    fun commandApplied(now: Long) {
        commandSettlesAt = now + SETTLE_MS
        nextAt = now + FIRST_LOOK_MS
        correctedAt = null
        misses = 0
        freshUntil = now + FRESH_MS
    }

    /** This screen just came in. Whatever its start missed is put right at once, so that it can lead. */
    fun joined(now: Long) {
        commandApplied(now)
        commandSettlesAt = now
        nextAt = now
    }

    fun commandSettling(now: Long): Boolean = now < commandSettlesAt

    /** A correction by [step] ended. Measure again after a while, and wait longer after each miss. */
    fun corrected(now: Long, step: Step) {
        correctedAt = now
        // Nobody hears a change of speed, so it may follow up sooner.
        interval = if (step == Step.Nudge) NUDGE_INTERVAL_MS else INTERVAL_MS
        nextAt = now + interval
        freshUntil = 0L
    }

    /** Null while the player should be left alone. Call only once its last seek has landed. */
    fun step(
        session: String?,
        now: Long,
        /** Seconds this screen is behind its leader, from [SteadyGap]. */
        behind: Double,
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
        if (now < nextAt || commandSettling(now) && abs(behind) > SETTLING_SECONDS) return null
        val ahead = -behind
        val step = when {
            paused -> Step.Meet.takeIf { abs(behind) > MEET_SECONDS }
            canNudge && abs(behind) <= NUDGE_LIMIT_SECONDS -> Step.Nudge.takeIf { abs(behind) > NUDGE_SECONDS }
            behind >= BEHIND_SECONDS || ahead >= HOLD_LIMIT_SECONDS -> Step.SeekAhead
            // A player that needs longer to start again than it is ahead ends up behind. A little is
            // better than before. More would have to be made up by a seek.
            now < freshUntil && ahead >= FRESH_SECONDS && timings.release < FRESH_GAIN * ahead -> Step.Hold
            ahead >= AHEAD_SECONDS && timings.release <= ahead + LeaderCue.LATE_SECONDS -> Step.Hold
            else -> null
        }
        correctedAt?.let { last ->
            correctedAt = null
            misses = if (step == null || step == Step.Nudge) 0 else misses + 1
            if (misses > 0) nextAt = last + (interval shl misses.coerceAtMost(8)).coerceAtMost(MAX_INTERVAL_MS)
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
        /** A stop shorter than this cannot be timed. */
        const val FRESH_SECONDS = 0.06
        const val FRESH_GAIN = 1.5
        /** A few frames. A player that had to seek starts about as much later when the group goes on. */
        const val MEET_SECONDS = 0.15
        const val NUDGE_SECONDS = 0.03
        const val NUDGE_LIMIT_SECONDS = 0.4
        private const val SETTLING_SECONDS = 1.0
        private const val SETTLE_MS = 4_000L
        private const val FRESH_MS = 10_000L
        private const val FIRST_LOOK_MS = 700L
        private const val INTERVAL_MS = 10_000L
        private const val NUDGE_INTERVAL_MS = 4_000L
        private const val MAX_INTERVAL_MS = 60_000L
        private const val END_MARGIN_SECONDS = 2.0
    }
}
