package org.siloserver.silo.common.remote

import kotlin.math.abs

/**
 * Decides when a follower seeks back to its leader. The leader plays on while a seek lands, so each
 * one aims ahead by what the last fell short. Times are elapsed realtime, positions are seconds.
 */
internal class DriftCorrection {
    private var session: String? = null
    private var lead = 0.0
    private var misses = 0
    private var commandSettlesAt = 0L
    private var nextSeekAt = 0L
    private var seekedAt: Long? = null

    /** Screens carry out a group command one by one. Let them all land before comparing them. */
    fun commandApplied(now: Long) {
        commandSettlesAt = now + SETTLE_MS
        nextSeekAt = 0L
        seekedAt = null
        misses = 0
    }

    fun commandSettling(now: Long): Boolean = now < commandSettlesAt

    /** Where to seek so that this player lands beside a leader that is at [leader] now. */
    fun aim(session: String?, now: Long, leader: Double, paused: Boolean): Double {
        follow(session)
        seekedAt = now
        nextSeekAt = now + SETTLE_MS
        return if (paused) leader else leader + lead
    }

    /** Null while the player should be left alone. Call only once its last seek has landed. */
    fun target(
        session: String?,
        now: Long,
        local: Double,
        leader: Double,
        paused: Boolean,
        duration: Double,
    ): Double? {
        follow(session)
        if (commandSettling(now) || now < nextSeekAt) return null
        val behind = leader - local
        val inStep = abs(behind) <= TOLERANCE_SECONDS
        seekedAt?.let { last ->
            seekedAt = null
            if (!paused) lead = (lead + behind).coerceIn(0.0, MAX_LEAD_SECONDS)
            misses = if (inStep) 0 else misses + 1
            // The first miss measured the landing time. Any later one means it keeps changing.
            if (misses > 1) nextSeekAt = last + (SETTLE_MS shl (misses - 1).coerceAtMost(8)).coerceAtMost(MAX_BACKOFF_MS)
        }
        if (inStep || now < nextSeekAt) return null
        // Seeking past the end would finish the title here before the leader does.
        if (duration > 0 && leader + lead > duration - END_MARGIN_SECONDS) return null
        return aim(session, now, leader, paused)
    }

    private fun follow(current: String?) {
        if (session == current) return
        session = current
        lead = 0.0
        misses = 0
        nextSeekAt = 0L
        seekedAt = null
    }

    private companion object {
        const val TOLERANCE_SECONDS = 1.0
        const val SETTLE_MS = 4_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val MAX_LEAD_SECONDS = 15.0
        const val END_MARGIN_SECONDS = 2.0
    }
}
