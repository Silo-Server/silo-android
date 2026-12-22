package org.siloserver.silo.common.remote

import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Where the leader is right now, on this device's clock. */
internal data class LeaderSample(val position: Double, val paused: Boolean)

/**
 * Brings a player in beside a leader that keeps playing. A player that starts late and then chases
 * is heard for as long as the chase lasts. This one stands still ahead of the leader and lets go
 * when the leader arrives.
 */
internal class LeaderCue(
    private val player: RemotePlayer,
    private val timings: SyncTimings,
    private val clock: () -> Long,
    private val leader: () -> LeaderSample?,
) {
    enum class End { Playing, LeaderPaused, Abandoned }

    /** Lets a player go that already stands still. [margin] is spare time for each seek ahead. */
    suspend fun release(margin: Double, abandoned: () -> Boolean = { false }, go: () -> Unit): End {
        var seeks = 0
        while (true) {
            if (abandoned()) return End.Abandoned
            val here = player.position()
            if (here == null) {
                delay(POLL_MS)
                continue
            }
            val lead = leader()
            if (lead?.paused == true) return End.LeaderPaused
            // The group ended while this screen got ready. It plays on alone.
            val wait = if (lead == null) 0.0 else here - timings.release - lead.position
            if (lead != null && (wait < -LATE_SECONDS || wait > MAX_WAIT_SECONDS) && seeks < MAX_SEEKS) {
                seeks++
                seekAhead(lead.position, margin, abandoned)
                continue
            }
            if (wait > MAX_WAIT_SECONDS || wait <= 0.0) {
                val began = clock()
                go()
                learnRelease(here, began)
                return End.Playing
            }
            // Short steps, because the leader can seek or pause while this screen waits.
            delay((wait * 1_000).toLong().coerceIn(1, STEP_MS))
        }
    }

    /** True once the picture stands where it was sent. */
    suspend fun seekAhead(leader: Double, margin: Double, abandoned: () -> Boolean = { false }): Boolean =
        seekTo(leader + timings.seek + margin, abandoned)?.let { timings.learnSeek(it); true } ?: false

    /** Seconds until the seek landed, or null when it did not. */
    suspend fun seekTo(target: Double, abandoned: () -> Boolean = { false }): Double? {
        val began = clock()
        player.seek(target, false)
        return withTimeoutOrNull(SEEK_TIMEOUT_MS) {
            while (!abandoned()) {
                val here = player.position()
                val exact = here != null && abs(here - target) < EXACT_SECONDS
                // A stream the server prepares again starts near the target, not on it.
                if (player.ready() && here != null && (exact || !player.seeking() && clock() - began >= SEEK_ISSUED_MS)) {
                    return@withTimeoutOrNull (clock() - began) / 1_000.0
                }
                delay(POLL_MS)
            }
            null
        }
    }

    /**
     * Closes a small gap by speed alone. False when this player keeps its speed whatever is asked.
     * It is one change of speed for as long as the gap needs. Each change shifts the position a player
     * reports by some milliseconds, so the readings in between do not tell when the gap is closed.
     */
    suspend fun nudge(behind: Double): Boolean {
        val began = clock()
        val change = speedChange(behind)
        val gaps = SteadyGap()
        try {
            player.setSpeed(1 + change)
            while (true) {
                delay(NUDGE_STEP_MS)
                val closed = change * (clock() - began) / 1_000.0
                if (abs(closed) >= abs(behind)) return true
                if (clock() - began >= SPEED_TAKEN_MS && player.speed() == 1.0) return false
                val left = gaps.add(gap() ?: return true, clock()) ?: continue
                // Some players report a speed they do not play at. A small change drowns in the noise.
                if (abs(closed) >= SPEED_MEASURED_SECONDS && abs(behind - left) < abs(closed) * SPEED_WORKS) return false
                // The leader's line moved to the other side of this screen.
                if (abs(left) > DriftCorrection.NUDGE_SECONDS && left > 0 != behind > 0) return true
            }
        } finally {
            player.setSpeed(null)
        }
    }

    /** Closes [behind] in about six seconds, and never faster than a listener would miss. */
    private fun speedChange(behind: Double): Double {
        val change = (abs(behind) / NUDGE_SECONDS).coerceIn(MIN_SPEED_CHANGE, MAX_SPEED_CHANGE)
        return if (behind > 0) change else -change
    }

    private fun gap(): Double? {
        val lead = leader()?.takeUnless { it.paused } ?: return null
        return player.position()?.let { lead.position - it }
    }

    private suspend fun learnRelease(from: Double, began: Long) {
        withTimeoutOrNull(MOVING_TIMEOUT_MS) {
            while (true) {
                val moved = (player.position() ?: return@withTimeoutOrNull) - from
                if (moved >= MOVED_SECONDS) {
                    timings.learnRelease((clock() - began) / 1_000.0 - moved)
                    return@withTimeoutOrNull
                }
                delay(POLL_MS)
            }
        }
    }

    companion object {
        /** Spare time on top of the expected start of a screen that joins. */
        const val START_MARGIN_SECONDS = 1.5
        const val START_SEEK_MARGIN_SECONDS = 1.0
        /** A screen that lets go this late stays there. Beyond it a seek is needed. */
        const val LATE_SECONDS = 0.1
        /** Beyond this a seek gets the screen playing sooner than waiting does. */
        private const val MAX_WAIT_SECONDS = 8.0
        private const val MAX_SEEKS = 2
        private const val STEP_MS = 200L
        private const val POLL_MS = 25L
        private const val EXACT_SECONDS = 0.2
        /** By now the player has begun a seek it was asked for. */
        const val SEEK_ISSUED_MS = 500L
        private const val SEEK_TIMEOUT_MS = 15_000L
        private const val MOVED_SECONDS = 0.1
        private const val MOVING_TIMEOUT_MS = 5_000L
        private const val NUDGE_SECONDS = 6.0
        private const val MIN_SPEED_CHANGE = 0.005
        private const val MAX_SPEED_CHANGE = 0.04
        private const val NUDGE_STEP_MS = 100L
        private const val SPEED_TAKEN_MS = 1_000L
        private const val SPEED_MEASURED_SECONDS = 0.15
        private const val SPEED_WORKS = 0.3
    }
}
