package org.siloserver.silo.livetv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.isTvNotFound

/**
 * One play of one program on a channel: what the player starts. A new
 * [playKey] or [attempt] means a new player and a new playback session; the
 * one before is torn down first.
 */
data class ChannelPlay(
    val playKey: String,
    /** Bumped for each new try of the same play after a start that failed. */
    val attempt: Int,
    /** The catalog item the slot plays. */
    val contentId: String,
    val fileId: Int,
) {
    /** Names this try of this play. */
    val mountKey: String get() = "$playKey:$attempt"
}

/** A play that did not start, and when the channel may try again. */
data class ChannelStartFailure(
    val playKey: String,
    /** The same start may work in a moment; otherwise only the next program can. */
    val transient: Boolean,
    val notBeforeMs: Long,
)

/** What the channel screen shows. */
sealed interface ChannelPhase {
    data object Tuning : ChannelPhase

    /** [ChannelSessionState.play] is playing or starting. */
    data object Playing : ChannelPhase

    /** Nothing is scheduled now, or the profile may not play it. */
    data object NothingPlaying : ChannelPhase

    /** The file ended before its slot: wait for the next program. */
    data object BetweenPrograms : ChannelPhase

    /**
     * The play did not start; the channel tries again by itself, or goes on with the next program.
     * [reason] says why, in the viewer's language, when that is known. [noStream]: every stream is taken, and one
     * may come free.
     */
    data class StartFailed(val retrying: Boolean, val reason: String? = null, val noStream: Boolean = false) : ChannelPhase

    /** The server cannot be reached; the channel keeps trying. */
    data object Unreachable : ChannelPhase

    /** The channel is not in this profile's lineup. */
    data object ChannelGone : ChannelPhase

    /** Live TV is not available to this profile, or was turned off. */
    data object NotAvailable : ChannelPhase
}

data class ChannelSessionState(
    val channelId: String? = null,
    val phase: ChannelPhase = ChannelPhase.Tuning,
    val play: ChannelPlay? = null,
    /** The program the schedule names now. */
    val program: TvProgram? = null,
    /** When the tuned slot ends, on the server's clock. */
    val slotEndAtMs: Long? = null,
    val next: GuideCell? = null,
    /** The player is further behind the channel than a starting stream is. */
    val behindLive: Boolean = false,
    /** The viewer has the channel paused: what they paused stays, and nothing starts until Play. */
    val paused: Boolean = false,
    /** The profile zone's offsets as the channel's last schedule read gave them. */
    val utcOffsets: TvUtcOffsets = TvUtcOffsets.None,
)

/**
 * Watching one channel at a time: tunes it, hands the player one play per
 * program, and keeps the channel usable when nothing can play.
 *
 * It owns everything about a channel that is not a player: the tuner, what
 * happens when a play does not start, where the channel is now (the seek limit
 * and "behind live"), the remembered last channel, and now and next from the
 * channel's guide row. Both the phone and the TV channel screens drive it. Call
 * it from one thread.
 */
class ChannelSession(
    private val store: LiveTvStore,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow(ChannelSessionState())
    val state: StateFlow<ChannelSessionState> = _state.asStateFlow()

    private val tuner = ChannelTuner(scope, store::tune, ::onTunerState, now)
    private var tune: OnAirTune? = null
    private var returnJob: Job? = null
    private var rowJob: Job? = null

    /** The tuned channel's own guide row. */
    private var ownRow: GuideRow? = null

    /** The channel and window the last own-row read covered, whether or not it held cells. */
    private var ownRowChannelId: String? = null
    private var ownRowStartMs = 0L
    private var ownRowEndMs = 0L
    private var rememberJob: Job? = null
    private var retryJob: Job? = null
    private var behindJob: Job? = null
    private var startFailure: ChannelStartFailure? = null
    private var startFailures = 0
    private var attempt = 0

    /** What the player last reported for the current play; null until it reports. */
    private var playback: Pair<Double, Boolean>? = null

    /** Since when the current play has been playing without a break; null while it is not. */
    private var playingSinceMs: Long? = null

    /** Live TV was reported off while this channel was open. */
    private var turnedOff = false

    /** The lists as they were when the tune said the channel is gone; only newer ones can bring it back. */
    private var lineupWhenGone: TvLineup? = null
    private var listeners: Job? = null

    /** Follows the store for as long as the session lives. */
    private fun listen() {
        if (listeners == null) {
            listeners = scope.launch {
                launch { store.scheduleChanges.collect { tuner.scheduleMayHaveChanged(it) } }
                launch {
                    store.guideReloads.collect { refreshSchedule() }
                }
                launch {
                    var zone = store.chosenTimeZone.value
                    store.chosenTimeZone.collect { current ->
                        if (zone == current) return@collect
                        zone = current
                        _state.update { it.copy(utcOffsets = TvUtcOffsets.None) }
                        refreshSchedule()
                    }
                }
                launch { store.lineup.collect { onLineup() } }
                launch {
                    store.knownUnavailable.collect { gone ->
                        if (gone) {
                            turnedOff = true
                            tuner.stop()
                            dropPlay()
                            _state.update { it.copy(phase = ChannelPhase.NotAvailable, play = null) }
                        } else if (turnedOff) {
                            // Live TV is back on: the channel tunes again by itself.
                            turnedOff = false
                            _state.value.channelId?.let { id ->
                                _state.update { it.copy(phase = ChannelPhase.Tuning) }
                                store.ensureLineup()
                                tuner.start(id)
                            }
                        }
                    }
                }
                // The device's clock was set: the live point and the slot's end
                // were worked out against the old one. One tune corrects both;
                // a program still on air keeps its player.
                launch {
                    store.clockSteps.collect { resumed() }
                }
            }
        }
    }

    /**
     * Opens [channelId], also one the profile hid from its lists. [paused]: the viewer had paused it
     * before, so it is only tuned, and plays when they press Play.
     */
    fun open(channelId: String, paused: Boolean = false) {
        listen()
        store.ensureLineup()
        if (_state.value.channelId == channelId && _state.value.phase != ChannelPhase.ChannelGone) return
        log("livetv_channel channel=$channelId")
        dropPlay()
        returnJob?.cancel()
        startFailures = 0
        _state.value = ChannelSessionState(channelId = channelId, utcOffsets = _state.value.utcOffsets, paused = paused)
        tuner.start(channelId)
        ownRow = null
        ownRowChannelId = null
        // A row still being read is the channel before's; this one reads its own.
        refreshSchedule()
    }

    /** The viewer paused the channel or pressed Play, which takes up what went by meanwhile. */
    fun setPaused(paused: Boolean) {
        val current = _state.value
        if (current.channelId == null || current.paused == paused) return
        _state.update { it.copy(paused = paused) }
        if (!paused) tuner.state?.let(::onTunerState)
    }

    /** The app is in front again, the device woke, or the network came back: tune, and nothing else. */
    fun resumed() {
        tuner.verify()
        loadSchedule()
    }

    /**
     * The network is back. A play waiting to be tried again does not wait out
     * its delay, which grew while nothing could be reached.
     */
    fun networkReturned() {
        if (_state.value.channelId == null) return
        if (startFailure?.transient == true) {
            retryJob?.cancel()
            startFailure = null
            startFailures = 0
            attempt += 1
        }
        resumed()
    }

    fun close() {
        tuner.stop()
        dropPlay()
        listeners?.cancel()
        listeners = null
        turnedOff = false
        returnJob?.cancel()
        rowJob?.cancel()
        ownRow = null
        ownRowChannelId = null
        _state.value = ChannelSessionState()
    }

    /** Seconds into the tuned file where the channel is now; the furthest any seek may go. */
    fun livePositionSeconds(): Double = tune?.livePositionSeconds(now()) ?: 0.0

    /**
     * The player of [play] reached the end of its file. Only the play on
     * screen can say so: a player that failed to start, or one already
     * replaced, also stops, and that is not the end of a program.
     */
    fun playerEnded(play: ChannelPlay) {
        val current = _state.value
        if (current.phase != ChannelPhase.Playing || current.play?.mountKey != play.mountKey) return
        log("livetv_file_end play=${play.playKey}")
        tuner.programEnded(play.playKey)
    }

    /** The player of [play] reports where it is and whether it plays. */
    fun playerReported(play: ChannelPlay, positionSeconds: Double, playing: Boolean) {
        if (_state.value.play?.mountKey != play.mountKey) return
        playback = positionSeconds to playing
        // A play that keeps playing ends the run of failures. One that shows a
        // picture and breaks again at once does not, so its retries still back off.
        val since = if (playing) playingSinceMs ?: now().also { playingSinceMs = it } else null
        playingSinceMs = since
        if (since != null && now() - since >= STEADY_PLAY_MS) startFailures = 0
        refreshBehindLive()
    }

    /**
     * The play did not start, or broke while playing (a player error, a stream
     * that ended short of its file). A server error or an unreachable server
     * may pass: the same play is tried again, from where the channel is by
     * then, after a wait that grows with each failure in a row. A refusal
     * fails the same way until the schedule moves on, so it waits for the next
     * program, and never sooner than that wait.
     */
    fun playerStartFailed(play: ChannelPlay, transient: Boolean, reason: String? = null, noStream: Boolean = false) {
        if (_state.value.play?.mountKey != play.mountKey) return
        failStart(play.playKey, transient, reason, noStream)
    }

    private fun failStart(playKey: String, transient: Boolean, reason: String?, noStream: Boolean) {
        if (_state.value.paused) {
            // Nobody is waiting for the picture. Play asks for a new one.
            attempt += 1
            _state.update { it.copy(phase = ChannelPhase.Tuning, play = null) }
            return
        }
        val delayMs = START_RETRY_MS[minOf(startFailures, START_RETRY_MS.size - 1)]
        startFailures += 1
        val failure = ChannelStartFailure(playKey, transient, now() + delayMs)
        startFailure = failure
        log("livetv_start_failed play=$playKey attempt=$attempt transient=$transient")
        _state.update { it.copy(phase = ChannelPhase.StartFailed(retrying = transient, reason.takeUnless { transient }, noStream), play = null) }
        retryJob?.cancel()
        // A refusal that stands until the schedule moves on: one tune says
        // whether the server took the slot out (its file is gone), which
        // reads as nothing scheduled instead of a program that cannot play.
        if (!transient) tuner.verify()
        if (transient) {
            retryJob = scope.launch {
                waitUntil(failure.notBeforeMs)
                if (startFailure !== failure) return@launch
                startFailure = null
                attempt += 1
                // One tune first: a start the server refused because the file
                // is gone has taken the slot out of the schedule, and a start
                // that may work again begins where the channel is by now. The
                // answer that still names this program starts it.
                tuner.verify()
            }
        }
    }

    private fun onLineup() {
        val id = _state.value.channelId ?: return
        val lineup = store.lineup.value
        if (_state.value.phase != ChannelPhase.ChannelGone || !lineup.loaded || lineup === lineupWhenGone) return
        // The lineup changed since: the channel may be in it again.
        lineupWhenGone = lineup
        returnJob?.cancel()
        returnJob = scope.launch {
            var tries = 0
            while (true) {
                val answer = store.channel(id)
                if (_state.value.channelId != id || _state.value.phase != ChannelPhase.ChannelGone) return@launch
                if (answer is ApiResult.Success) {
                    _state.update { it.copy(phase = ChannelPhase.Tuning) }
                    tuner.start(id)
                    return@launch
                }
                if (answer.isTvNotFound()) return@launch
                // No answer yet whether it is back, and the lists may not change again to ask.
                delay(START_RETRY_MS[minOf(tries, START_RETRY_MS.size - 1)])
                tries += 1
            }
        }
    }

    private fun onTunerState(next: TunerState) {
        if (next.channelId != _state.value.channelId) return
        val shown = _state.value.play
        // What the viewer paused stays, whatever the schedule does meanwhile. Play takes it from there.
        if (_state.value.paused) when (next) {
            is TunerState.OnAir -> {
                if (shown == null) return noteOnAir(next.tune)
                if (shown.playKey != next.playKey) return
            }
            is TunerState.Unavailable, is TunerState.Failed -> return
            else -> Unit
        }
        when (next) {
            is TunerState.Tuning -> _state.update { it.copy(phase = ChannelPhase.Tuning) }
            is TunerState.OnAir -> {
                noteOnAir(next.tune)
                rememberAfterDwell(next.channelId)
                val failure = startFailure
                when {
                    // A re-tune that names the program already playing keeps
                    // its player and the viewer's position.
                    shown?.playKey == next.playKey -> Unit
                    // The failed play is still the one on air: its own retry decides.
                    failure?.playKey == next.playKey -> Unit
                    failure != null -> {
                        // The schedule moved on from the play that failed; the
                        // next program starts, never sooner than the wait.
                        retryJob?.cancel()
                        retryJob = scope.launch {
                            waitUntil(failure.notBeforeMs)
                            if (startFailure !== failure) return@launch
                            startFailure = null
                            (tuner.state as? TunerState.OnAir)?.let(::startPlay)
                        }
                    }
                    else -> startPlay(next)
                }
            }
            is TunerState.Unavailable -> {
                rememberJob?.cancel()
                dropPlay()
                val between = next.reason == TunerState.Unavailable.Reason.Between
                _state.update {
                    it.copy(
                        phase = if (between) ChannelPhase.BetweenPrograms else ChannelPhase.NothingPlaying,
                        play = null,
                        program = if (between) it.program else null,
                        slotEndAtMs = if (between) it.slotEndAtMs else null,
                    )
                }
            }
            is TunerState.NotFound -> {
                rememberJob?.cancel()
                dropPlay()
                _state.update { it.copy(phase = ChannelPhase.ChannelGone, play = null, program = null) }
                // The lists held may still name a channel the server no longer gives this profile.
                lineupWhenGone = store.lineup.value
                store.reloadLineup()
            }
            is TunerState.Disabled -> {
                dropPlay()
                _state.update { it.copy(phase = ChannelPhase.NotAvailable, play = null, program = null) }
            }
            is TunerState.Failed -> {
                dropPlay()
                _state.update { it.copy(phase = ChannelPhase.Unreachable, play = null) }
            }
        }
    }

    /** Names what is on now, and where the channel is in it. */
    private fun noteOnAir(onAir: OnAirTune) {
        tune = onAir
        store.noteClockOffset(onAir.clockOffsetMs)
        _state.update { it.copy(program = onAir.program, slotEndAtMs = onAir.slotEndAtMs) }
        refreshNext()
        if (!scheduleCovers(onAir.slotEndAtMs)) loadSchedule()
    }

    /** Hands the player the play of the tuned program. */
    private fun startPlay(onAir: TunerState.OnAir) {
        playback = null
        playingSinceMs = null
        val play = ChannelPlay(
            playKey = onAir.playKey,
            attempt = attempt,
            contentId = onAir.tune.mediaItemId,
            fileId = onAir.tune.fileId,
        )
        log("livetv_play_start play=${play.playKey} attempt=${play.attempt} file=${play.fileId}")
        _state.update { it.copy(phase = ChannelPhase.Playing, play = play, behindLive = false) }
        startBehindClock()
    }

    private fun dropPlay() {
        retryJob?.cancel()
        retryJob = null
        behindJob?.cancel()
        behindJob = null
        rememberJob?.cancel()
        rememberJob = null
        startFailure = null
        playback = null
        playingSinceMs = null
        tune = null
        if (_state.value.play != null) log("livetv_play_stop play=${_state.value.play?.playKey}")
    }

    // The player reports only while its own position moves. While it is
    // paused the channel still moves on, so a clock keeps the comparison current.
    private fun startBehindClock() {
        behindJob?.cancel()
        behindJob = scope.launch {
            while (true) {
                delay(1_000)
                refreshBehindLive()
            }
        }
    }

    private fun refreshBehindLive() {
        val behind = playback?.let { isBehindLive(it.first, livePositionSeconds()) } == true
        _state.update { if (it.behindLive == behind) it else it.copy(behindLive = behind) }
    }

    /** The channel is remembered once the viewer has stayed on it, so zapping writes nothing. */
    private fun rememberAfterDwell(channelId: String) {
        if (rememberJob?.isActive == true) return
        rememberJob = scope.launch {
            delay(LAST_CHANNEL_DWELL_MS)
            if (_state.value.channelId == channelId && tuner.state is TunerState.OnAir) {
                store.rememberLastChannel(channelId)
            }
        }
    }

    /** What the banner's "Next" reads from still reaches past [slotEndAtMs], and past now. */
    private fun scheduleCovers(slotEndAtMs: Long): Boolean {
        if (ownRowChannelId == null || ownRowChannelId != _state.value.channelId) return false
        val nowMs = store.serverNow()
        return ownRowStartMs <= nowMs && ownRowEndMs > maxOf(nowMs, slotEndAtMs)
    }

    /** From the half hour that holds now to a little past the end of the tuned slot. */
    private fun scheduleWindow(): Pair<Long, Long> {
        val nowMs = store.serverNow()
        val startMs = clampGuideStart(guideNowViewStart(nowMs), nowMs)
        val reachMs = maxOf(nowMs, _state.value.slotEndAtMs ?: nowMs) + CHANNEL_GUIDE_AHEAD_MS
        val endMs = (reachMs.floorDiv(GUIDE_STEP_MS) + 1) * GUIDE_STEP_MS
        return startMs to endMs.coerceIn(startMs + GUIDE_STEP_MS, startMs + GUIDE_WINDOW_MS)
    }

    /** An invalidation replaces any read started before the change. */
    private fun refreshSchedule() {
        rowJob?.cancel()
        rowJob = null
        loadSchedule()
    }

    /** Reads the tuned channel's own row. */
    private fun loadSchedule() {
        val id = _state.value.channelId ?: return
        if (rowJob?.isActive == true) return
        rowJob = scope.launch {
            val (startMs, endMs) = scheduleWindow()
            val answer = store.channelRow(id, startMs, endMs)
            if (answer is ApiResult.Success && _state.value.channelId == id) {
                ownRow = answer.data.page.items.firstOrNull()
                ownRowChannelId = id
                ownRowStartMs = startMs
                ownRowEndMs = endMs
                _state.update { it.copy(utcOffsets = it.utcOffsets.plus(answer.data.utcOffsets)) }
                refreshNext()
            }
        }
    }

    private fun refreshNext() {
        val row = ownRow?.takeIf { it.channel.id == _state.value.channelId }
        val next = nowAndNext(row, store.serverNow()).next
        _state.update { if (it.next == next) it else it.copy(next = next) }
    }

    private suspend fun waitUntil(atMs: Long) {
        while (true) {
            val remaining = atMs - now()
            if (remaining <= 0) return
            delay(minOf(remaining, 30_000L))
        }
    }

    private companion object {
        val START_RETRY_MS = longArrayOf(5_000, 15_000)
        // A play that has run this long is working; failures before it count as one run.
        const val STEADY_PLAY_MS = 30_000L

        // How far past the tuned slot the channel's own guide read reaches.
        const val CHANNEL_GUIDE_AHEAD_MS = 60 * 60 * 1000L
    }
}
