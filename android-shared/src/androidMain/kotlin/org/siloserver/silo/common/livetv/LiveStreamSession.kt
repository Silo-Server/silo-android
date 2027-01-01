package org.siloserver.silo.common.livetv

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.livetv.RECOVERY_RETRY_MS
import org.siloserver.silo.network.apiv2.TvHevc
import org.siloserver.silo.network.apiv2.TvStreamAnswer
import org.siloserver.silo.network.apiv2.TvStreamApi
import org.siloserver.silo.network.apiv2.TvStreamSession
import org.siloserver.silo.network.apiv2.TvStreamStalls

/** Why a live channel is not playing and does not start again by itself. */
enum class LiveStop {
    NoStreamSource,
    NoStreamServer,
    NoStreamAccount,
    NoStream,
    ConversionOff,
    ConversionLimit,
    Unsupported,

    /** The server may not connect to the address the channel comes from. */
    SourceRefused,
    RepeatingClip,
    ChannelGone,
    Disabled,
    StoppedByAdmin,
    Replaced,
    AccessChanged,
    SignedOut,
    Stopped,
    Failed,

    /** The source of the channel asked for did not answer. Only a change away from a channel that plays ends here. */
    SourceDown,

    /** Ten minutes of trying to reach the server, or the channel through it. */
    ServerUnreachable,
    NotAnswering;

    /** The channel itself was turned down, so a viewer who came from another one goes back to it. */
    val refusesChange: Boolean
        get() = when (this) {
            Disabled, SignedOut, Replaced, Stopped, ServerUnreachable, NotAnswering -> false
            else -> true
        }
}

sealed interface LiveSessionState {
    val channelId: String?

    data object Idle : LiveSessionState {
        override val channelId: String? = null
    }

    data class Tuning(override val channelId: String) : LiveSessionState

    data class Playing(override val channelId: String) : LiveSessionState

    /** The picture stopped and is being brought back. [notAnswering]: the server answers, the channel's source does not. */
    data class Recovering(override val channelId: String, val notAnswering: Boolean) : LiveSessionState

    /** [started] is false when the channel never showed a picture: the change to it was refused. */
    data class Stopped(override val channelId: String, val why: LiveStop, val started: Boolean) : LiveSessionState
}

/** Why Play went to live instead of on from where the viewer had paused. */
enum class MovedToLive {
    /** The pause was longer than the channel keeps. */
    PausedTooLong,

    /** The stream ended during the pause for another reason, and a new one plays. */
    Restarted,
}

/** What one session's viewer has waited for since it began. */
private class StallCount(private val now: () -> Long) {
    private var count = 0
    private var stalledMs = 0L
    private var since: Long? = null

    /** When the last one that is over began. */
    @Volatile var lastAt: Long? = null
        private set

    fun begin() {
        if (since == null) since = now()
    }

    fun end() {
        val total = totals()
        if (total.count > count) lastAt = since
        since = null
        count = total.count
        stalledMs = total.stalledMs
    }

    /** With the one that still lasts, so a session that ends in a stall has reported it. */
    fun totals(): TvStreamStalls {
        val lasting = since?.let { now() - it }?.takeIf { it >= LEAST_STALL_MS } ?: return TvStreamStalls(count, stalledMs)
        return TvStreamStalls(count + 1, stalledMs + lasting)
    }

    private companion object {
        /** Nobody notices less. */
        const val LEAST_STALL_MS = 250L
    }
}

/** Hears which sessions a player has the server hold, and for which viewing. */
internal interface LiveStreamLedger {
    fun starts(attempt: String, viewing: String?)

    /** [session] is null when the start was refused. */
    fun answered(attempt: String, session: String?)

    fun unanswered(attempt: String)

    /** The server ended it. */
    fun ended(session: String)
}

/** The player as the session sees it. */
internal interface LivePicture {
    /** Plays [url] from where its playlist says to start. [closeToLive]: it may start nearer to live than it is to stay. */
    fun load(url: String, closeToLive: Boolean)

    /** Stops loading and keeps the last frame. */
    fun halt()
}

/**
 * One player's live session, from the pick of a channel to the stop. It holds
 * no player.
 *
 * - A pick never waits for the start before it. The server drops that player's
 *   unfinished start, and a session it still makes is stopped when it lands.
 * - The session that was playing is kept alive until the new channel is ready,
 *   so a refused change can go back to it.
 * - Trouble that can pass is tried again after 1, 2, 4, 8 and then every 15
 *   seconds, and at once when the network returns. The session is read first;
 *   one that is gone is started anew and joins live. After ten minutes it stops.
 * - While the viewer has it paused, nothing starts again by itself: a phone left
 *   paused would take a stream back for good. Play starts a new session, at live.
 * - Trouble that cannot pass, and an end somebody chose, stop it with a reason.
 *
 * Call it from the main thread.
 */
internal class LiveStreamSession(
    private val scope: CoroutineScope,
    /** Outlives the player: a session nobody watches is stopped here. */
    private val cleanup: CoroutineScope,
    private val end: suspend (TvStreamApi, String) -> Unit,
    private val picture: LivePicture,
    private val now: () -> Long,
    private val onState: (LiveSessionState) -> Unit,
    private val onSession: (TvStreamSession) -> Unit = {},
    private val limits: suspend () -> TvHevc? = { null },
    /** The picture is back after a pause, and at live. */
    private val onMovedToLive: (MovedToLive) -> Unit = {},
    private val ledger: LiveStreamLedger? = null,
) {
    /** One pick of a channel, with what its recovery has to remember. */
    private class Watch(
        val channelId: String,
        val canGoBack: Boolean,
        val viewing: () -> String?,
        val connect: suspend () -> TvStreamApi?,
    ) {
        /** Sent again only while its answer is missing, so the repeat finds the session the first one made. */
        var attempt: Attempt? = null
        var omitHevc = false

        /** The requests of this attempt, until one of them is answered. The first can still land after a repeat. */
        val flights = mutableListOf<Deferred<TvStreamAnswer>>()
        var failures = 0
        var troubleSince: Long? = null
        var playingSince: Long? = null
        var started = false

        /** The viewer asked for this start, so a pause pressed while it tunes doesn't hold it back. */
        var asked = true

        /** The viewer pressed Play and the picture isn't back yet. True when the pause outlasted what the channel keeps. */
        var outlasted: Boolean? = null

        /** When the viewer changed to this channel, for as long as an earlier start may still arrive after this one. */
        var pickedAt: Long? = null
        var restarts = 0
    }

    private class Attempt(val replacing: String?, val hevc: TvHevc?, val id: String = newId())
    private var openingHevc = false
    private var heldHevc = false
    private var shown = false
    private var replacing: String? = null

    private class Trouble(val why: LiveStop? = null, val notAnswering: Boolean = false, val retryAfterMs: Long = 0)

    private val player = newId()
    private var api: TvStreamApi? = null
    private var watch: Watch? = null
    private var job: Job? = null

    /** The session whose picture is or was on, whatever channel is being tuned. A change of channel replaces it. */
    private var held: TvStreamSession? = null

    /** A start the server has answered and not finished. */
    private var opening: TvStreamSession? = null

    /** The stalls of the session [countedId], the last one that was ready. */
    @Volatile private var stalls = StallCount(now)
    private var countedId: String? = null

    /** Starts nobody waits for any more, until their sessions are stopped. */
    private val abandoned = mutableListOf<Job>()
    private val releasing = mutableListOf<Job>()

    /** Sessions a start of this player named to be replaced. While that start can still arrive, their end is its doing. */
    private val givenUp = mutableSetOf<String>()
    private val troubles = Channel<Trouble>(Channel.CONFLATED)
    private val endings = MutableSharedFlow<String>(extraBufferCapacity = 8)
    private val paused = MutableStateFlow(false)

    /** The session the viewer paused last, and how long the channel keeps that place, also while the app is away. */
    private var pausedSession: String? = null
    private var keptUntil = Long.MAX_VALUE

    var state: LiveSessionState = LiveSessionState.Idle
        private set(value) {
            field = value
            onState(value)
        }

    /**
     * [canGoBack]: another channel was playing, so a refusal ends this pick at once instead of being tried again.
     * [startPaused]: the viewer had it paused when the app went away. It starts when they press Play.
     */
    fun watch(
        channelId: String,
        canGoBack: Boolean,
        startPaused: Boolean = false,
        viewing: () -> String? = { null },
        connect: suspend () -> TvStreamApi?,
    ) {
        if (watch?.channelId == channelId && state !is LiveSessionState.Stopped) return
        begin(
            Watch(channelId, canGoBack, viewing, connect).also {
                it.asked = !startPaused
                it.started = startPaused
                it.pickedAt = now()
            },
        )
    }

    /** The viewer's own try, with a fresh ten minutes. */
    fun retry() {
        val last = watch ?: return
        begin(Watch(last.channelId, canGoBack = false, last.viewing, last.connect).also {
            it.started = last.started
            it.omitHevc = last.omitHevc
        })
    }

    /** True from [hold] to the next pick. */
    var isHeld = false
        private set

    /** The channel that opens is let go of. What played before it keeps its session, to go back to or be replaced. */
    fun hold() {
        val left = watch ?: return
        watch = null
        isHeld = true
        picture.halt()
        job?.cancel()
        val connection = api ?: return
        abandon(connection, left)
        opening?.let { release(connection, it.id) }
        opening = null
        job = scope.launch { keepingAlive(connection, held) { awaitCancellation() } }
    }

    fun leave() {
        isHeld = false
        val left = watch
        watch = null
        job?.cancel()
        val connection = api
        api = null
        if (connection != null) {
            left?.let { abandon(connection, it) }
            for (gone in listOfNotNull(opening, held)) release(connection, gone.id)
        }
        opening = null
        held = null
        givenUp.clear()
        state = LiveSessionState.Idle
    }

    fun setPaused(value: Boolean) {
        val resumed = paused.value && !value
        paused.value = value
        if (value) {
            stalls.end()
            pausedSession = held?.id
            keptUntil = held?.let { now() + it.keptMs } ?: Long.MAX_VALUE
        }
        val current = watch ?: return
        if (!resumed) return
        if (current.started) current.outlasted = now() >= keptUntil
        val session = held?.takeIf { it.channelId == current.channelId } ?: return
        api?.let { scope.launch { resume(it, session, current) } }
    }

    /**
     * Only a heartbeat ends the pause on the server, and the pause may be about to run out. It also tells
     * of a stream that ended since the last one, before the viewer sees the picture stop.
     */
    private suspend fun resume(connection: TvStreamApi, session: TvStreamSession, current: Watch) {
        val answer = ask { connection.heartbeat(session.id, false) }
        if (watch !== current || held?.id != session.id) return
        when {
            answer is TvStreamAnswer.Refused && answer.sessionGone -> troubles.trySend(Trouble())
            // It goes on from where it was paused.
            answer is TvStreamAnswer.Session && current.outlasted == false -> current.outlasted = null
        }
    }

    /** What is waiting out a delay, or hangs on a connection that is gone, is tried again now. */
    fun networkReturned() {
        val current = watch ?: return
        if (state !is LiveSessionState.Recovering && state !is LiveSessionState.Tuning) return
        current.failures = 0
        run(current)
    }

    /** The server ended the session [id], which can be another player's. */
    fun sessionEnded(id: String) {
        endings.tryEmit(id)
    }

    fun pictureStarted() {
        stalls.end()
        val current = watch ?: return
        current.started = true
        if (current.playingSince == null) current.playingSince = now()
        state = LiveSessionState.Playing(current.channelId)
        val outlasted = current.outlasted ?: return
        current.outlasted = null
        if (outlasted) onMovedToLive(MovedToLive.PausedTooLong)
        else if (held?.id != pausedSession) onMovedToLive(MovedToLive.Restarted)
    }

    /** The player ran out of video, without the viewer's doing. It counts until the picture is back or [stallEnded]. */
    fun stallBegan() = stalls.begin()

    /** The viewer went elsewhere. */
    fun stallEnded() = stalls.end()

    /** When the last stall of this session began that is over and was long enough to report. For any thread. */
    val lastStallAt: Long? get() = stalls.lastAt

    private fun stallsOf(session: TvStreamSession) = stalls.totals().takeIf { countedId == session.id }

    /** The picture stands still. It may go on by itself; [pictureBroke] says it will not. */
    fun pictureStalled() {
        if (state is LiveSessionState.Playing) recovering()
    }

    fun frameShown() {
        shown = true
    }

    /** A ready player need not have rendered its first frame yet. */
    fun failedBeforeFrame(): Boolean {
        val current = watch ?: return false
        val session = held ?: return false
        if (!heldHevc || shown || session.id == replacing || session.channelId != current.channelId) return false
        current.omitHevc = true
        replacing = session.id
        picture.halt()
        recovering()
        run(current)
        return true
    }

    fun pictureBroke() {
        if (state is LiveSessionState.Playing) recovering()
        troubles.trySend(Trouble())
    }

    private fun recovering(notAnswering: Boolean = false) {
        val current = watch ?: return
        state = LiveSessionState.Recovering(current.channelId, notAnswering)
    }

    private fun begin(next: Watch) {
        val left = watch
        watch = next
        isHeld = false
        // Before the pause ends: the channel before may be waiting for Play, and this is not it.
        job?.cancel()
        api?.let { connection -> left?.let { abandon(connection, it) } }
        picture.halt()
        stalls.end()
        paused.value = !next.asked
        state = LiveSessionState.Tuning(next.channelId)
        run(next)
    }

    private fun run(current: Watch) {
        job?.cancel()
        job = scope.launch { follow(current) }
    }

    private suspend fun follow(current: Watch) {
        val connection = api ?: current.connect()?.also { api = it } ?: return stopped(current, LiveStop.Failed)
        while (true) {
            if (!current.asked) awaitPlay(current)
            current.asked = false
            val trouble = play(connection, current)
            if (trouble.why != null) return stopped(current, trouble.why)
            if (trouble.notAnswering && current.canGoBack && !current.started) return stopped(current, LiveStop.SourceDown)
            val playingSince = current.playingSince
            current.playingSince = null
            if (playingSince != null && now() - playingSince >= STEADY_MS) {
                current.failures = 0
                current.troubleSince = null
            }
            if (paused.value) continue
            val since = current.troubleSince ?: now().also { current.troubleSince = it }
            val left = GIVE_UP_MS - (now() - since)
            if (left <= 0) {
                return stopped(current, if (trouble.notAnswering) LiveStop.NotAnswering else LiveStop.ServerUnreachable)
            }
            recovering(trouble.notAnswering)
            val wait = maxOf(RECOVERY_RETRY_MS[minOf(current.failures, RECOVERY_RETRY_MS.lastIndex)], trouble.retryAfterMs)
            current.failures++
            delay(minOf(wait, left))
        }
    }

    /** Holds a paused channel as it is, with Play to go on. */
    private suspend fun awaitPlay(current: Watch) {
        if (!paused.value) return
        state = LiveSessionState.Playing(current.channelId)
        paused.first { !it }
        current.failures = 0
        current.troubleSince = null
        state = LiveSessionState.Tuning(current.channelId)
    }

    private fun stopped(current: Watch, why: LiveStop) {
        picture.halt()
        // After a refused change the viewer goes back to the channel before it, so its session stays.
        val goesBack = current.canGoBack && !current.started && why.refusesChange
        val gone = listOfNotNull(opening, held?.takeUnless { goesBack && it.channelId != current.channelId })
        opening = null
        if (held in gone) held = null
        api?.let { connection -> gone.forEach { release(connection, it.id) } }
        // The next try belongs to whoever is signed in by then.
        if (why == LiveStop.SignedOut) api = null
        state = LiveSessionState.Stopped(current.channelId, why, current.started)
    }

    /** Brings the picture up and stays with it until something ends it. */
    private suspend fun play(connection: TvStreamApi, current: Watch): Trouble {
        open(connection, current)?.let { return it }
        val session = held ?: return Trouble()
        val playlist = connection.playlist(session) ?: return Trouble(LiveStop.Failed)
        while (troubles.tryReceive().isSuccess) Unit
        picture.load(playlist, closeToLive = session.quickStart)
        return coroutineScope {
            launch {
                while (true) {
                    val live = held ?: break
                    // The next heartbeat learns why a session ended. One the server says is over gets it at once.
                    withTimeoutOrNull(live.beatMs) { endings.first { it == live.id } }
                    beat(connection, live)?.let { troubles.send(it) }
                }
            }
            troubles.receive().also { coroutineContext.cancelChildren() }
        }
    }

    /** Leaves a ready session of the channel in [held], or says why there is none. */
    private suspend fun open(connection: TvStreamApi, current: Watch): Trouble? {
        // Back on the channel that was playing: the start for the other one would end it once ready.
        opening?.takeIf { it.channelId != current.channelId && held?.channelId == current.channelId }?.let { passed ->
            drop(passed)
            release(connection, passed.id)
        }
        val kept = sessionOf(current)
        if (kept != null) {
            when (val answer = ask { connection.read(kept.id) }) {
                is TvStreamAnswer.Session -> take(answer.session)?.let { if (it.why != null) return it }
                is TvStreamAnswer.Refused -> if (answer.sessionGone) gone(kept) else return trouble(answer)
                TvStreamAnswer.NoAnswer -> return Trouble()
            }
        }
        if (sessionOf(current)?.state == "ready") return null
        val before = held
        return keepingAlive(connection, before) {
            val refused = if (sessionOf(current) == null) start(connection, current, before) else null
            refused ?: untilReady(connection, current)
        }
    }

    private fun sessionOf(current: Watch): TvStreamSession? =
        listOfNotNull(opening, held?.takeUnless { it.id == replacing }).firstOrNull { it.channelId == current.channelId }

    private suspend fun untilReady(connection: TvStreamApi, current: Watch): Trouble? {
        val readyBy = now() + START_LIMIT_MS
        var beatAt = now() + (sessionOf(current)?.beatMs ?: 0)
        var askedAt = now() - POLL_MS
        while (true) {
            val session = sessionOf(current) ?: return Trouble()
            if (session.state == "ready") return null
            if (now() >= readyBy) {
                if (session.state == "starting") {
                    drop(session)
                    release(connection, session.id)
                }
                return Trouble(notAnswering = true)
            }
            // A server that holds the read answers when the channel is ready. Any other is asked once a second.
            delay(askedAt + POLL_MS - now())
            askedAt = now()
            val beat = askedAt >= beatAt
            if (beat) beatAt = askedAt + session.beatMs
            val hold = ((beatAt - askedAt) / 1_000).coerceIn(1, HOLD_READ_SECONDS).toInt()
            when (val answer = ask {
                if (beat) connection.heartbeat(session.id, paused.value, stallsOf(session)) else connection.read(session.id, hold)
            }) {
                is TvStreamAnswer.Session -> take(answer.session)?.let { return it }
                is TvStreamAnswer.Refused -> return if (answer.sessionGone) ended(connection, session) else trouble(answer)
                TvStreamAnswer.NoAnswer -> return Trouble()
            }
        }
    }

    private suspend fun start(connection: TvStreamApi, current: Watch, before: TvStreamSession?): Trouble? {
        // A stop on its way frees the stream this start may need.
        withTimeoutOrNull(ANSWER_MS) { releasing.toList().joinAll() }
        releasing.clear()
        val attempt = current.attempt ?: run {
            val hevc = if (current.omitHevc) null else negotiate(connection)
            Attempt(before?.id, hevc).also { current.attempt = it }
        }
        // The pick before this one. The server lets go of it for the new start.
        val passed = opening
        opening = null
        before?.let { givenUp += it.id }
        ledger?.starts(attempt.id, current.viewing())
        val flight = cleanup.async {
            var sent = false
            val answer = withTimeoutOrNull(START_ANSWER_MS) {
                connection.start(current.channelId, player, attempt.id, attempt.replacing, attempt.hevc) {
                    (watch === current && current.attempt === attempt).also { if (it) sent = true }
                }
            } ?: TvStreamAnswer.NoAnswer
            if (answer == TvStreamAnswer.NoAnswer && sent) ledger?.unanswered(attempt.id)
            else ledger?.answered(attempt.id, (answer as? TvStreamAnswer.Session)?.session?.id)
            answer
        }
        current.flights += flight
        val answer = try {
            flight.await()
        } finally {
            // Stopped here too: the new start may never get to the server.
            passed?.let { release(connection, it.id) }
        }
        if (answer == TvStreamAnswer.NoAnswer) return Trouble()
        current.flights.clear()
        current.attempt = null
        if (answer is TvStreamAnswer.Session) return take(answer.session, attempt.hevc != null)
        return trouble(answer as TvStreamAnswer.Refused)
    }

    private suspend fun negotiate(connection: TvStreamApi): TvHevc? {
        // A slow codec enumeration must not hold up the tune.
        val probe = scope.async {
            runCatching { limits()?.takeIf { connection.takesHevc() } }.getOrNull()
        }
        return try {
            withTimeoutOrNull(500L) { probe.await() }
        } finally {
            probe.cancel()
        }
    }

    /** The channel before keeps its session while the change away from it is undecided. */
    private suspend fun <T> keepingAlive(connection: TvStreamApi, session: TvStreamSession?, block: suspend () -> T): T =
        coroutineScope {
            if (session != null) launch {
                while (true) {
                    delay(session.beatMs)
                    ask { connection.heartbeat(session.id, false, stallsOf(session)) }
                }
            }
            block().also { coroutineContext.cancelChildren() }
        }

    /** Stops what the starts of a channel the viewer has left still make. */
    private fun abandon(connection: TvStreamApi, left: Watch) {
        abandoned.removeAll { !it.isActive }
        for (flight in left.flights) abandoned += cleanup.launch {
            val made = (flight.await() as? TvStreamAnswer.Session)?.session ?: return@launch
            if (made.id != held?.id && made.id != opening?.id) end(connection, made.id)
        }
    }

    private fun release(connection: TvStreamApi, id: String) {
        releasing += cleanup.launch { end(connection, id) }
    }

    private suspend fun beat(connection: TvStreamApi, session: TvStreamSession): Trouble? =
        when (val answer = ask { connection.heartbeat(session.id, paused.value, stallsOf(session)) }) {
            is TvStreamAnswer.Session -> take(answer.session)
            is TvStreamAnswer.Refused -> when {
                answer.sessionGone -> ended(connection, session)
                // Anything else in passing is left to the picture, which may be playing on.
                else -> trouble(answer).takeIf { it.why != null }
            }
            TvStreamAnswer.NoAnswer -> null
        }

    /** Asks an ended session for its reason. */
    private suspend fun ended(connection: TvStreamApi, session: TvStreamSession): Trouble {
        val answer = ask { connection.read(session.id) }
        if (answer is TvStreamAnswer.Session) return take(answer.session) ?: Trouble()
        if (answer is TvStreamAnswer.Refused) gone(session)
        return Trouble()
    }

    /** Keeps the session as it is now; one that ended is let go and answered with what its end means. */
    private fun take(
        session: TvStreamSession,
        hevc: Boolean = if (session.id == opening?.id) openingHevc else heldHevc,
    ): Trouble? {
        drop(session)
        if (session.state == "ended") {
            ledger?.ended(session.id)
            session.refusal?.let { return trouble(TvStreamAnswer.Refused(it)) }
            val why = endedBecause(session.endReason)
            return Trouble(why.takeUnless { it == LiveStop.Replaced && (session.id in givenUp || overtaken()) })
        }
        watch?.let { if (now() - (it.pickedAt ?: 0) >= OVERTAKING_MS) it.pickedAt = null }
        // It outlived every start that named it, so a later end is another player's doing.
        if (watch?.pickedAt == null && abandoned.none { it.isActive }) givenUp -= session.id
        // One that was playing stays the one to replace while its source is dialed again.
        if (session.state == "starting") {
            opening = session
            openingHevc = hevc
        } else {
            // The server ended the one before for it.
            held?.let { ledger?.ended(it.id) }
            held = session
            heldHevc = hevc
            replacing = null
            if (countedId != session.id) {
                countedId = session.id
                shown = false
                stalls = StallCount(now)
            }
        }
        onSession(session)
        return null
    }

    /**
     * Quick starts can reach the server the wrong way round, and it ends the last pick as replaced. That pick is
     * started again, a few times at most. When it ended is not known, so what counts is when it was last seen alive.
     */
    private fun overtaken(): Boolean {
        val current = watch ?: return false
        return current.pickedAt != null && current.restarts++ < MAX_RESTARTS
    }

    /** The server has no such session. */
    private fun gone(session: TvStreamSession) {
        drop(session)
        ledger?.ended(session.id)
    }

    private fun drop(session: TvStreamSession) {
        if (opening?.id == session.id) opening = null
        if (held?.id == session.id) held = null
    }

    private fun trouble(answer: TvStreamAnswer.Refused) = Trouble(
        why = refusedBecause(answer),
        notAnswering = answer.type == "dependency_unavailable",
        retryAfterMs = answer.retryAfterSeconds * 1_000L,
    )

    private suspend fun ask(call: suspend () -> TvStreamAnswer): TvStreamAnswer =
        withTimeoutOrNull(ANSWER_MS) { call() } ?: TvStreamAnswer.NoAnswer

    private val TvStreamSession.beatMs get() = heartbeatSeconds.coerceAtLeast(1) * 1_000L

    /** A channel that keeps nothing can still be paused, and then plays on at live. */
    private val TvStreamSession.keptMs get() = if (timeshiftSeconds > 0) timeshiftSeconds * 1_000L else NOTHING_KEPT_PAUSE_MS

    companion object {
        internal const val GIVE_UP_MS = 10 * 60_000L

        /** After this long with a picture, earlier failures stop counting. */
        internal const val STEADY_MS = 30_000L

        /** The server ends a paused session after this long when the channel keeps nothing. */
        private const val NOTHING_KEPT_PAUSE_MS = 30 * 60_000L

        /** How long after a change of channel an earlier start can still arrive. */
        private const val OVERTAKING_MS = 10_000L
        private const val MAX_RESTARTS = 3
        internal const val POLL_MS = 1_000L

        /** Shorter than [ANSWER_MS], which gives up on an answer. */
        private const val HOLD_READ_SECONDS = 8L

        /** The server gives up on a source sooner, and may take 5 seconds more to load the viewer's extra buffer. */
        internal const val START_LIMIT_MS = 50_000L

        /** The server answers a start in about three seconds. One held up on the way is still heard, to stop what it made. */
        private const val START_ANSWER_MS = 35_000L
        private const val ANSWER_MS = 10_000L
        private const val STREAM_LIMIT = "tv_stream_limit_reached"

        private fun newId() = UUID.randomUUID().toString()

        private val TvStreamAnswer.Refused.sessionGone
            get() = type == "tv_session_ended" || status == 404 || status == 410

        /**
         * Null when the channel may be started again without the viewer. A reason this app doesn't know is not one
         * of those: `outranked` is one, where a new start would only ask for the stream that was just given away.
         */
        internal fun endedBecause(reason: String?): LiveStop? = when (reason) {
            null, "expired", "ingest_ended", "upstream_lost", "server_stopping", "source_changed" -> null
            "stopped_by_admin" -> LiveStop.StoppedByAdmin
            "replaced" -> LiveStop.Replaced
            "access_changed" -> LiveStop.AccessChanged
            "signed_out", "profile_changed" -> LiveStop.SignedOut
            "repeating_clip" -> LiveStop.RepeatingClip
            "unsupported_source" -> LiveStop.Unsupported
            else -> LiveStop.Stopped
        }

        /** Null when the same start may work in a moment. */
        internal fun refusedBecause(answer: TvStreamAnswer.Refused): LiveStop? = when (answer.type) {
            STREAM_LIMIT -> when (answer.reason) {
                "source" -> LiveStop.NoStreamSource
                "server" -> LiveStop.NoStreamServer
                "account" -> LiveStop.NoStreamAccount
                "conversion_off" -> LiveStop.ConversionOff
                "conversion_limit" -> LiveStop.ConversionLimit
                else -> LiveStop.NoStream
            }
            "tv_unsupported_source" -> LiveStop.Unsupported
            "tv_source_refused" -> LiveStop.SourceRefused
            "tv_stream_stopped" -> LiveStop.StoppedByAdmin
            "not_found" -> LiveStop.ChannelGone
            "capability_disabled", "capability_unsupported" -> LiveStop.Disabled
            "identity_changed" -> LiveStop.SignedOut
            "playback_not_allowed" -> LiveStop.AccessChanged
            "dependency_unavailable" -> LiveStop.RepeatingClip.takeIf { answer.reason == "repeating_clip" }
            // Asked again with what the server has now.
            "installation_changed", "idempotency_conflict", "invalid_response" -> null
            else -> when (answer.status) {
                401 -> LiveStop.SignedOut
                403 -> LiveStop.AccessChanged
                404 -> LiveStop.ChannelGone
                in 400..499 -> LiveStop.Failed.takeUnless { answer.status == 408 || answer.status == 429 }
                else -> null
            }
        }
    }
}
