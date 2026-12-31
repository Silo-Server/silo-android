package org.siloserver.silo.livetv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.isTvDisabled
import org.siloserver.silo.network.apiv2.isTvNotFound
import org.siloserver.silo.playback.SLOT_LENGTH_TOLERANCE_SECONDS
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/** How long a channel waits before it asks a server again that did not answer. The last one repeats. */
val RECOVERY_RETRY_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000)

/** A tune that answered `on_air`, with the fields that answer always carries. */
data class OnAirTune(
    val fileId: Int,
    /** The catalog item the file belongs to. */
    val mediaItemId: String,
    val startPositionSeconds: Double,
    val slotEndAtMs: Long,
    val program: TvProgram,
    /** This device's clock when the answer arrived. */
    val receivedAtMs: Long,
    /** Server time minus this device's clock at that moment. */
    val clockOffsetMs: Long,
) {
    /** Seconds into the file where the channel is at [nowMs] on this device's clock. */
    fun livePositionSeconds(nowMs: Long): Double =
        startPositionSeconds + (nowMs - receivedAtMs).coerceAtLeast(0L) / 1000.0

    /** When the tuned slot is over on this device's clock, with the slack added. */
    internal val slotEndsAtMs: Long get() = slotEndAtMs - clockOffsetMs + ChannelTuner.SLOT_END_SLACK_MS
}

sealed interface TunerState {
    val channelId: String

    data class Tuning(override val channelId: String) : TunerState

    /**
     * [playKey] names one play of one program. It changes exactly when the
     * player must start a new play, and the player hands it back with
     * [ChannelTuner.programEnded].
     */
    data class OnAir(override val channelId: String, val tune: OnAirTune, val playKey: String) : TunerState

    data class Unavailable(override val channelId: String, val reason: Reason) : TunerState {
        enum class Reason {
            NoProgram,

            /** The file ended before its slot did. */
            Between,
        }
    }

    /** The channel is not in the profile's lineup (withheld and missing read the same). */
    data class NotFound(override val channelId: String) : TunerState

    /** TV channels were turned off. */
    data class Disabled(override val channelId: String) : TunerState

    data class Failed(override val channelId: String) : TunerState
}

/**
 * Keeps one channel tuned. It holds no player and no interface state.
 *
 * One program follows another through one path. The end of a slot and the end
 * of a file both lead to the same tune, asked once: at most one tune is in
 * flight, an answer is applied only for the channel it was asked for, and a
 * file's end counts only for the play it came from ([TunerState.OnAir.playKey]).
 * So a late end from the program before, or a late answer for the channel
 * before, changes nothing.
 *
 * - The slot ends: tune. A new program gets a new play key.
 * - The file ends before its slot: nothing plays ([TunerState.Unavailable.Reason.Between])
 *   until the slot ends, then the same tune.
 * - The schedule may have changed, the app came back, the network came back:
 *   tune again. An answer that names the program already playing keeps its
 *   play key, so the player and the viewer's position are left alone.
 *
 * Call it from one thread (the main dispatcher of [scope]).
 */
class ChannelTuner(
    private val scope: CoroutineScope,
    private val tune: suspend (channelId: String) -> ApiResult<TvTune>,
    private val onState: (TunerState) -> Unit,
    /** This device's wall clock; slot ends are timed against it, not a timer's count. */
    private val now: () -> Long,
) {
    /** The play the tuner last handed to the player. */
    private class Broadcast(val programId: String, val fileId: Int, val playKey: String) {
        /** The player reached the end of this play's file. */
        var ended = false
    }

    var state: TunerState? = null
        private set
    private var broadcast: Broadcast? = null
    private var askJob: Job? = null

    /** A tune is in flight. */
    private var asking = false

    /** Bumped by [start] and [stop]; an answer from before it is dropped. */
    private var generation = 0

    /** Ask once more when the tune in flight lands: something changed after it left. */
    private var askAgain = false
    private var timerJob: Job? = null
    private var dueAtMs: Long? = null
    private var eventJob: Job? = null
    private var errorCount = 0
    private var playCount = 0

    /** Tunes [channelId], dropping whatever was tuned before. */
    fun start(channelId: String) {
        reset()
        setState(TunerState.Tuning(channelId))
        ask()
    }

    fun stop() {
        reset()
        state = null
    }

    /**
     * Checks the channel again: the app is in front again, the device woke,
     * the network is back. Also catches a slot that ended while timers were
     * not running. A tuned program that the answer still names plays on.
     */
    fun verify() {
        val current = state ?: return
        if (current is TunerState.NotFound) return
        ask()
    }

    /**
     * The schedule may have changed. Events that arrive close together are
     * answered by one tune, and none of them cuts a tune in flight short.
     *
     * A schedule rebuild keeps the slots that already started, the one on air
     * included, so while a program plays its answer cannot differ and nothing
     * is asked: the tune at the end of the slot finds what follows. A change
     * to the lineup can take the channel itself away, or bring back one that
     * was gone, and is always asked about.
     */
    fun scheduleMayHaveChanged(lineupChanged: Boolean) {
        val current = state ?: return
        // Only a change to the lineup can bring back a channel that left it.
        if (current is TunerState.NotFound && !lineupChanged) return
        val playing = current is TunerState.OnAir && broadcast?.ended == false
        if (playing && !lineupChanged) return
        if (eventJob != null) return
        // The tune at the end of the slot is about to ask anyway.
        dueAtMs?.let { if (it - now() <= EVENT_SETTLE_MS) return }
        eventJob = scope.launch {
            delay(EVENT_SETTLE_MS)
            eventJob = null
            if (asking) askAgain = true else ask()
        }
    }

    /** The player reached the end of the file of the play named [playKey]. */
    fun programEnded(playKey: String) {
        val current = state as? TunerState.OnAir ?: return
        val playing = broadcast ?: return
        // An end that outlived its program says nothing about this one.
        if (playing.playKey != playKey || playing.ended) return
        playing.ended = true
        // The tune in flight decides what follows.
        if (asking) return
        val slotEndsAtMs = current.tune.slotEndsAtMs
        val nowMs = now()
        if (nowMs >= slotEndsAtMs) {
            ask()
            return
        }
        // The tune already due at the end of the slot is moments away: the
        // picture holds its last frame instead of a card for a moment.
        if (slotEndsAtMs - nowMs <= BETWEEN_GRACE_MS) return
        // The file is shorter than its slot. The tune already due at the
        // slot's end brings the next program.
        setState(TunerState.Unavailable(current.channelId, TunerState.Unavailable.Reason.Between))
        schedule(slotEndsAtMs)
    }

    private fun reset() {
        generation += 1
        askJob?.cancel()
        askJob = null
        asking = false
        askAgain = false
        broadcast = null
        errorCount = 0
        clearTimer()
        eventJob?.cancel()
        eventJob = null
    }

    private fun setState(next: TunerState) {
        state = next
        onState(next)
    }

    private fun clearTimer() {
        timerJob?.cancel()
        timerJob = null
        dueAtMs = null
    }

    /** Asks again at [atMs] on this device's clock, however long the device sleeps before then. */
    private fun schedule(atMs: Long) {
        clearTimer()
        dueAtMs = atMs
        timerJob = scope.launch {
            // A delay does not count the time a device sleeps, so the due time
            // is checked against the wall clock at least every tick.
            while (true) {
                val remaining = atMs - now()
                if (remaining <= 0) break
                delay(minOf(TIMER_TICK_MS, remaining))
            }
            timerJob = null
            dueAtMs = null
            ask()
        }
    }

    /** Sends one tune, unless one is already on its way. */
    private fun ask() {
        val channelId = state?.channelId ?: return
        if (asking) return
        asking = true
        clearTimer()
        val asked = generation
        askJob = scope.launch {
            val answer = try {
                tune(channelId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ApiResult.NetworkError(e)
            }
            // A start or stop since this tune left: the answer is for a
            // channel that is no longer the tuned one.
            if (asked != generation) return@launch
            asking = false
            when (answer) {
                is ApiResult.Success -> applyAnswer(channelId, answer.data)
                else -> applyFailure(channelId, answer)
            }
            if (askAgain) {
                askAgain = false
                ask()
            }
        }
    }

    private fun applyFailure(channelId: String, failure: ApiResult<TvTune>) {
        if (failure.isTvNotFound()) {
            broadcast = null
            setState(TunerState.NotFound(channelId))
            return
        }
        if (failure.isTvDisabled()) {
            broadcast = null
            setState(TunerState.Disabled(channelId))
            return
        }
        val delayMs = RECOVERY_RETRY_MS[minOf(errorCount, RECOVERY_RETRY_MS.lastIndex)]
        errorCount += 1
        val retryAtMs = now() + delayMs
        // A failed re-tune leaves a program that is still playing alone: the
        // stream carries its own authorization and the next tune decides.
        val playing = state is TunerState.OnAir && broadcast?.ended == false
        if (!playing) setState(TunerState.Failed(channelId))
        schedule(retryAtMs)
    }

    private fun applyAnswer(channelId: String, answer: TvTune) {
        errorCount = 0
        val nowMs = now()
        val tune = onAirFrom(answer, nowMs)
        if (tune == null) {
            val seconds = (answer.retryAfterSeconds ?: MAX_RETRY_AFTER_SECONDS).coerceIn(1, MAX_RETRY_AFTER_SECONDS)
            broadcast = null
            setState(TunerState.Unavailable(channelId, TunerState.Unavailable.Reason.NoProgram))
            schedule(nowMs + seconds * 1000L)
            return
        }

        // An answer that still names a slot this device thinks is over (the
        // clocks disagree by more than the slack) is asked again no sooner
        // than the minimum.
        val nextAskAtMs = maxOf(tune.slotEndsAtMs, nowMs + MIN_RETUNE_MS)
        var playing = broadcast
        val same = playing != null && playing.programId == tune.program.id && playing.fileId == tune.fileId
        if (playing != null && same && playing.ended) {
            // The file is over and the schedule still names it: nothing plays
            // until the slot ends.
            setState(TunerState.Unavailable(channelId, TunerState.Unavailable.Reason.Between))
            schedule(nextAskAtMs)
            return
        }
        if (playing == null || !same) {
            playCount += 1
            playing = Broadcast(tune.program.id, tune.fileId, "tv:$channelId:${tune.program.id}:$playCount")
            broadcast = playing
        }
        setState(TunerState.OnAir(channelId, tune, playing.playKey))
        schedule(nextAskAtMs)
    }

    companion object {
        // The tune after a slot ends waits this long past the boundary, so the
        // server's clock has crossed it too.
        internal const val SLOT_END_SLACK_MS = 400L
        internal const val MIN_RETUNE_MS = 1_000L
        internal const val TIMER_TICK_MS = 30_000L

        // Schedule events that arrive within this long are answered by one tune.
        internal const val EVENT_SETTLE_MS = 1_500L

        // A file that ends this close to the end of its slot is the ordinary
        // case of a slot as long as its file, or of a version a little shorter.
        internal const val BETWEEN_GRACE_MS = (SLOT_LENGTH_TOLERANCE_SECONDS * 1_000).toLong() + SLOT_END_SLACK_MS
        private const val MAX_RETRY_AFTER_SECONDS = 300

        internal fun onAirFrom(answer: TvTune, receivedAtMs: Long): OnAirTune? {
            if (answer.status != TvTune.STATUS_ON_AIR) return null
            val program = answer.program ?: return null
            val fileId = answer.fileId?.toIntOrNull()?.takeIf { it > 0 && it.toString() == answer.fileId } ?: return null
            val mediaItemId = answer.mediaItemId?.takeIf { it.isNotBlank() } ?: return null
            val slotEndAtMs = answer.slotEndAt?.let(::parseRfc3339ToEpochMillis) ?: return null
            val serverTimeMs = parseRfc3339ToEpochMillis(answer.serverTime) ?: return null
            return OnAirTune(
                fileId = fileId,
                mediaItemId = mediaItemId,
                startPositionSeconds = answer.startPositionSeconds?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                slotEndAtMs = slotEndAtMs,
                program = program,
                receivedAtMs = receivedAtMs,
                clockOffsetMs = serverTimeMs - receivedAtMs,
            )
        }
    }
}

/**
 * The furthest a channel play may be sought to: the channel's own position.
 * Every seek path clamps through this one function, so no input (scrub, skip
 * keys, a media session or remote command, a chapter jump) passes the live
 * point. A target that is not a number is refused.
 */
fun clampSeekToLive(targetSeconds: Double, liveSeconds: Double): Double? {
    if (!targetSeconds.isFinite()) return null
    val ceiling = if (liveSeconds.isFinite()) liveSeconds.coerceAtLeast(0.0) else 0.0
    return targetSeconds.coerceIn(0.0, ceiling)
}

/** Further behind the channel than this reads as "paused or rewound", not as a stream starting. */
const val BEHIND_LIVE_SECONDS = 20.0

fun isBehindLive(positionSeconds: Double, liveSeconds: Double): Boolean =
    liveSeconds - positionSeconds > BEHIND_LIVE_SECONDS
