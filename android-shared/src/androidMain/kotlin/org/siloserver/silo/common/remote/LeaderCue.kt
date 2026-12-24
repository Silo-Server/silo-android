package org.siloserver.silo.common.remote

import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Where the leader is right now, on this device's clock. Not [steady] while it may still load or land. */
internal data class LeaderSample(val position: Double, val paused: Boolean, val steady: Boolean = true)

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

    /** Lets a player go that already stands still. [margin] is spare time for each seek ahead, or null to never seek. */
    suspend fun release(margin: Double?, abandoned: () -> Boolean = { false }, go: () -> Unit): End {
        var seeks = 0
        val asked = clock()
        while (true) {
            if (abandoned()) return End.Abandoned
            val here = player.position()
            if (here == null) {
                delay(POLL_MS)
                continue
            }
            val lead = leader()
            if (lead?.paused == true) return End.LeaderPaused
            // Nobody knows yet from where it plays on. One that takes too long is met wherever it lands.
            if (lead?.steady == false && clock() - asked < UNSTEADY_MS) {
                delay(POLL_MS)
                continue
            }
            // The group ended while this screen got ready. It plays on alone.
            val wait = if (lead == null) 0.0 else here - timings.release - lead.position
            if (lead != null && margin != null && (wait < -LATE_SECONDS || wait > MAX_WAIT_SECONDS) && seeks < MAX_SEEKS) {
                seeks++
                seekAhead(lead.position, margin, abandoned)
                continue
            }
            if (wait > MAX_WAIT_SECONDS || wait <= 0.0) {
                val began = clock()
                go()
                player.startLag(here, began, clock)?.let(timings::learnRelease)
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
        var left: Double? = null
        try {
            player.setSpeed(1 + change)
            while (true) {
                delay(NUDGE_STEP_MS)
                val closed = change * (clock() - began) / 1_000.0
                val done = abs(closed) >= abs(behind)
                if (clock() - began >= SPEED_TAKEN_MS && player.speed() == 1.0) return false
                left = gaps.add(gap() ?: return true, clock()) ?: left
                // Some players report a speed they do not play at. A small change drowns in the noise until it is over.
                val worked = left?.let { (behind - it) / closed >= SPEED_WORKS } ?: true
                if (!worked && (done || abs(closed) >= SPEED_MEASURED_SECONDS)) return false
                // The leader's line moved to the other side of this screen.
                if (done || left != null && abs(left) > DriftCorrection.NUDGE_SECONDS && left > 0 != behind > 0) return true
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
        val lead = leader()?.takeIf { !it.paused && it.steady } ?: return null
        return player.position()?.let { lead.position - it }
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
        private const val UNSTEADY_MS = 20_000L
        private const val STEP_MS = 200L
        const val POLL_MS = 25L
        private const val EXACT_SECONDS = 0.2
        /** By now the player has begun a seek it was asked for. */
        const val SEEK_ISSUED_MS = 500L
        private const val SEEK_TIMEOUT_MS = 15_000L
        const val MOVED_SECONDS = 0.1
        const val MOVING_TIMEOUT_MS = 5_000L
        private const val NUDGE_SECONDS = 6.0
        private const val MIN_SPEED_CHANGE = 0.005
        private const val MAX_SPEED_CHANGE = 0.04
        private const val NUDGE_STEP_MS = 100L
        private const val SPEED_TAKEN_MS = 2_000L
        private const val SPEED_MEASURED_SECONDS = 0.15
        private const val SPEED_WORKS = 0.3
    }
}

/** Seconds between telling this player at [began] to go on from [from], and a picture that moves. Null when it does not. */
internal suspend fun RemotePlayer.startLag(from: Double, began: Long, clock: () -> Long): Double? =
    withTimeoutOrNull(LeaderCue.MOVING_TIMEOUT_MS) {
        var moved = 0.0
        while (moved < LeaderCue.MOVED_SECONDS) {
            delay(LeaderCue.POLL_MS)
            moved = (position() ?: return@withTimeoutOrNull null) - from
        }
        (clock() - began) / 1_000.0 - moved
    }
