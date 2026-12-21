package org.siloserver.silo.common.remote

import android.os.SystemClock
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.REMOTE_DEVICES
import org.siloserver.silo.network.apiv2.REMOTE_GROUP
import org.siloserver.silo.network.apiv2.REMOTE_MOVE
import org.siloserver.silo.network.apiv2.RemoteCommand
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteOperation
import org.siloserver.silo.network.apiv2.RemotePresence
import org.siloserver.silo.network.apiv2.RemoteReceipt
import org.siloserver.silo.network.apiv2.RemoteResponse
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import org.siloserver.silo.network.apiv2.RemoteStart
import org.siloserver.silo.watchtogether.RoomClockEstimator

/** Values on the original media timeline, observed from the current native player. */
data class RemoteOutput(
    val content: String,
    val file: Int?,
    val session: String?,
    val position: Double,
    val duration: Double,
    val paused: Boolean,
    val audio: Int?,
    val subtitle: Int?,
    val presented: Boolean,
    val failed: Boolean,
    val attempt: String?,
    val eligible: Boolean,
    val buffering: Boolean = false,
    /** This player is replacing its episode with the next one, in place. */
    val advancing: Boolean = false,
) {
    val playing get() = eligible && !failed && presented && file != null && session != null
    fun presence(base: RemotePresence): RemotePresence {
        if (!playing) return base
        return base.copy(
            sessionId = session,
            contentId = content,
            position = position.coerceAtLeast(0.0),
            paused = paused,
            audioTrackId = audio?.takeIf { it >= 0 }?.let { "file:$file:audio:$it" },
            subtitleTrackId = subtitle?.takeIf { it >= 0 }?.let { "file:$file:subtitle:$it" },
            subtitlesOff = subtitle == -1,
        )
    }
}

/** A lease can be cancelled while the new player waits for its first frame. */
internal suspend fun RemoteStart.presentOrExit(
    output: StateFlow<RemoteOutput?>,
    exit: () -> Unit,
    present: suspend () -> RemoteOutput?,
): RemoteOutput? {
    var accepted = false
    try {
        val frame = present() ?: return null
        if (frame.attempt != attempt || !frame.playing || frame.content != contentId ||
            frame.file != fileId || frame.paused != paused
        ) return null
        accepted = true
        return frame
    } finally {
        // The outgoing screen may have been replaced during cancellation.
        if (!accepted && output.value?.attempt == attempt) exit()
    }
}

/**
 * `byViewer` is true when a person pressed something on any screen of the group. Catching up with
 * the others is not a sign that someone still watches here.
 */
class RemotePlayer(
    val play: (playing: Boolean, byViewer: Boolean) -> Unit,
    val seek: (seconds: Double, byViewer: Boolean) -> Unit,
    val exit: () -> Unit,
    val unsettledSeek: () -> Double? = { null },
    /** True until the last seek lands, however long the server needs to prepare it. */
    val seeking: () -> Boolean = { false },
    /** Episodes played in a row with nobody touching this screen. */
    val autoAdvances: () -> Int = { 0 },
)

/** What a viewer asked for and did not get. */
data class RemoteFailure(
    val reason: String,
    /** Screens that did not start, by name. */
    val skipped: List<String> = emptyList(),
    /** Say so even after the picker or player that started it has closed. */
    val everywhere: Boolean = false,
)

/** This device moved [session] between two other screens. [destination] now plays it. */
data class RemoteMove(val session: String, val destination: RemoteDevice)

data class RemoteState(
    val roster: RemoteSnapshot? = null,
    val observedAtMs: Long = 0,
    val move: Boolean = false,
    val group: Boolean = false,
    val invite: RemoteCommand? = null,
    /** A change of screens in progress. */
    val pending: RemoteOperation? = null,
    /** The shared Play, Pause or Seek the server has not settled. */
    val transport: RemoteOperation? = null,
    /** The latest Play or Pause asked for here, shown before the screens carry it out. */
    val intent: RemoteOperation? = null,
    /** This device's player is opening for another screen's request. */
    val starting: RemoteStart? = null,
    val failure: RemoteFailure? = null,
) {
    fun isPaused(source: RemoteDevice): Boolean =
        intent?.takeIf { it.sourceId == source.id && it.sessionId == source.sessionId }?.let { it.action == "pause" }
            ?: source.paused

    fun isGrouped(session: String?): Boolean =
        session != null && roster?.self?.let { it.sessionId == session && it.groupId != null } == true
}

private val transportActions = setOf("play", "pause", "seek")

/** Screens that leave a group lock its controls until they are gone. Ones that join do not. */
private val RemoteOperation.joinsScreens get() = action == "add" || action == "move"

/** At most one play/pause and one seek. A newer intent takes its place at the tail. */
internal class GroupTransportQueue {
    private data class Item(val self: RemoteDevice, val command: RemoteOperation) {
        fun matches(current: RemoteDevice?, source: RemoteDevice?) =
            current != null && current.id == self.id && current.sessionId == self.sessionId &&
                current.groupId == self.groupId && source?.id == command.sourceId &&
                source?.sessionId == command.sessionId
    }
    private val items = ArrayDeque<Item>()
    private var pendingPlayback: Item? = null
    private var submittedSeek: Item? = null

    /** The latest Play or Pause the server has not settled. */
    val playbackIntent: RemoteOperation?
        get() = (items.lastOrNull { it.command.action != "seek" } ?: pendingPlayback)?.command

    // A wire operation names the leader but not the local session or group that sent it.
    // A phone that controls the group without playing has neither.
    fun submitted(self: RemoteDevice, command: RemoteOperation) {
        if (command.action == "seek") submittedSeek = Item(self, command)
        pendingPlayback = if (command.action == "play" || command.action == "pause") Item(self, command) else null
    }

    fun requestedPlayback(self: RemoteDevice, source: RemoteDevice): String? {
        val queued = items.lastOrNull { it.command.action != "seek" && it.matches(self, source) }
        val latest = queued ?: pendingPlayback?.takeIf { it.matches(self, source) }
        return latest?.command?.action
    }

    fun toggleAction(self: RemoteDevice, source: RemoteDevice, paused: Boolean): String {
        return when (requestedPlayback(self, source)) {
            "play" -> "pause"
            "pause" -> "play"
            else -> if (paused) "play" else "pause"
        }
    }

    fun offer(self: RemoteDevice, source: RemoteDevice, action: String, position: Double?): Boolean {
        if (action !in transportActions) return false
        if (action == "seek" && (position == null || !position.isFinite() || position < 0)) return false
        val command = RemoteOperation(UUID.randomUUID().toString(), action, source.id, source.sessionId, position = position)
        items.removeAll { (it.command.action == "seek") == (action == "seek") }
        items.addLast(Item(self, command))
        return true
    }

    fun clear() {
        items.clear()
        pendingPlayback = null
        submittedSeek = null
    }

    /** The receipt confirms dispatch. The player still has to land on the target. */
    fun requestedSeek(
        self: RemoteDevice,
        source: RemoteDevice,
        pending: RemoteOperation?,
        unsettled: Double?,
    ): Double? {
        items.lastOrNull { it.command.action == "seek" && it.matches(self, source) }?.let {
            return it.command.position
        }
        val request = submittedSeek?.takeIf { it.matches(self, source) }?.command ?: return null
        val target = request.position ?: return null
        if (pending?.id == request.id || (unsettled != null && abs(unsettled - target) < 0.001)) return target
        submittedSeek = null
        return null
    }

    /** Retires controls whose group is gone. [held] keeps the rest waiting even though the last one [settled]. */
    fun next(
        roster: RemoteSnapshot,
        settled: Boolean,
        failedId: String? = null,
        held: Boolean = false,
    ): RemoteOperation? {
        if (items.isEmpty() && pendingPlayback == null && submittedSeek == null) return null
        val self = roster.self
        fun Item.current() = matches(self, roster.devices.find {
            it.id == command.sourceId && it.leader && it.groupId != null &&
                (this.self.groupId == null || it.groupId == this.self.groupId)
        })
        if (settled || pendingPlayback?.current() == false) pendingPlayback = null
        if (submittedSeek?.current() == false || submittedSeek?.command?.id == failedId) submittedSeek = null
        items.removeAll { !it.current() }
        return if (settled && !held) items.removeFirstOrNull()?.command else null
    }
}

/** One foreground controller per Android process. All mutations run on Main. */
class RemoteDevices(
    private val api: PlaybackV2Api,
    private val tokens: TokenManager,
    private val identity: IdentityTransitionBarrier,
    private val metadata: DeviceMetadataProvider,
    private val lifecycle: PlaybackSessionLifecycle,
) {
    private val mutable = MutableStateFlow(RemoteState())
    val state = mutable.asStateFlow()
    private val output = MutableStateFlow<RemoteOutput?>(null)
    private var player: RemotePlayer? = null
    private var playerGeneration = -1L
    private val wake = MutableStateFlow(0L)
    private var connection: Connection? = null
    private var answer: CompletableDeferred<Boolean>? = null
    private var lastNotice = 0L
    private var retained: Pair<Long, RemoteStart>? = null
    /** A sleep timer paused this player although its group plays on. A restart on a new session stays asleep. */
    private var asleep = false
    private var advancingSince: Long? = null
    private val completedMoves = MutableSharedFlow<RemoteMove>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val moves = completedMoves.asSharedFlow()
    /** The picker reports its own progress and errors while it is open. */
    internal val openPickers = MutableStateFlow(0)

    fun attach(owner: RemotePlayer) {
        connection?.forgetTransport()
        asleep = false
        player = owner
        playerGeneration = identity.generation.value
        output.value = null
    }

    fun detach(owner: RemotePlayer) {
        if (player !== owner) return
        connection?.forgetTransport()
        player = null
        output.value = null
        asleep = false
        advancingSince = null
        wake.value++
    }

    fun report(owner: RemotePlayer, sample: RemoteOutput) {
        if (player !== owner || playerGeneration != identity.generation.value) return
        val previous = output.value
        if (previous?.session != sample.session || sample.failed) connection?.forgetTransport()
        output.value = sample
        if (sample.playing && !sample.paused) asleep = false
        val now = SystemClock.elapsedRealtime()
        advancingSince = if (sample.advancing) advancingSince ?: now else null
        val expected = if (previous?.paused == false) (now - lastNotice) / 1000.0 else 0.0
        lastNotice = now
        if (previous == null || previous.session != sample.session || previous.playing != sample.playing ||
            previous.paused != sample.paused || previous.audio != sample.audio || previous.subtitle != sample.subtitle ||
            abs(sample.position - previous.position - expected) > 1.0
        ) wake.value++
    }

    fun confirm(id: String, accept: Boolean) {
        if (mutable.value.invite?.id == id) answer?.complete(accept)
    }

    fun dismissFailure() { mutable.value = mutable.value.copy(failure = null) }

    /** A restored navigation entry cannot relaunch an old command. */
    fun pendingStart(id: String): RemoteStart? {
        val active = mutable.value.starting?.takeIf { it.commandId == id }
        if (active != null) retained = identity.generation.value to active
        return retained?.takeIf { it.first == identity.generation.value && it.second.commandId == id }?.second
    }

    /** [name] is what other screens call this one, when it differs from the device model. */
    suspend fun foreground(
        tv: Boolean,
        name: String? = null,
        canOpen: () -> Boolean,
        open: (RemoteStart) -> Unit,
    ) {
        identity.generation.collectLatest { generation ->
            // A navigating player can outlive its profile and issue a final sample.
            // Never register it or a retained launch with the next viewer.
            if (generation != playerGeneration) output.value = null
            if (retained?.first != generation) retained = null
            // A transition publishes its generation before replacing credentials.
            identity.withCurrentGeneration(generation) { true } ?: return@collectLatest
            val scope = tokens.snapshotCurrentScope()?.takeIf {
                it.credentialGenerationId == null && !it.profileId.isNullOrBlank()
            } ?: return@collectLatest
            val label = (name ?: metadata.current()?.name)?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
                ?: return@collectLatest
            val base = RemotePresence(label, if (tv) "android_tv" else "android")
            var backoff = 1_000L
            while (currentCoroutineContext().isActive) {
                val capabilities = api.capabilities(scope)
                if (capabilities is ApiResult.Success) {
                    val caps = capabilities.data
                    if (!caps.allowed || REMOTE_DEVICES !in caps.features) return@collectLatest
                    if (!scope.isSameIdentityAs(tokens.snapshotCurrentScope())) return@collectLatest
                    coroutineScope {
                        val active = Connection(this, scope, base, canOpen, open)
                        connection = active
                        mutable.value = RemoteState(
                            move = REMOTE_MOVE in caps.features,
                            group = REMOTE_GROUP in caps.features,
                        )
                        try {
                            val polling = launch { active.poll() }
                            active.disabled.join()
                            polling.cancel()
                        } finally {
                            active.close()
                            if (connection === active) {
                                connection = null
                                answer = null
                                mutable.value = RemoteState()
                            }
                        }
                    }
                    return@collectLatest
                }
                if (capabilities is ApiResult.Error && capabilities.code in 400..499) return@collectLatest
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    /** Changes which screens play, or the saved groups. */
    fun request(
        action: String,
        source: RemoteDevice? = null,
        targets: List<String>? = null,
        name: String? = null,
        groupId: String? = null,
    ) {
        val active = connection ?: return
        val current = mutable.value
        // Stop everywhere also ends an add or move that is still in progress.
        if (current.pending != null && !(action == "stop_all" && current.pending.joinsScreens)) return
        if (action == "move" && !current.move) return
        if (action != "move" && !current.group) return
        val request = RemoteOperation(
            UUID.randomUUID().toString(), action, source?.id, source?.sessionId, targets, name = name, groupId = groupId,
        )
        mutable.value = current.copy(pending = request, failure = null)
        if (action == "stop_all") active.forgetTransport()
        active.submit(request)
    }

    /** The picker's Play or Pause for a whole group, whether or not this device plays in it. */
    fun toggle(source: RemoteDevice) = steer(source, position = null) { self, leader ->
        toggleAction(self, leader, leader.paused)
    }

    fun jump(source: RemoteDevice, deltaSeconds: Int) {
        val current = mutable.value
        val roster = current.roster ?: return
        val leader = roster.leaderOf(source) ?: return
        val elapsedMs = SystemClock.elapsedRealtime() - current.observedAtMs
        val asked = roster.self?.let {
            connection?.transportQueue?.requestedSeek(it, leader, current.transport, player?.unsettledSeek?.invoke())
        }
        val target = asked?.let { (it + deltaSeconds).coerceAtLeast(0.0) } ?: leader.jumpPosition(deltaSeconds, elapsedMs)
        steer(source, target) { _, _ -> "seek" }
    }

    private fun RemoteSnapshot.leaderOf(source: RemoteDevice): RemoteDevice? =
        devices.find { it.leader && it.groupId != null && it.groupId == source.groupId && it.sessionId != null }

    private inline fun steer(
        source: RemoteDevice,
        position: Double?,
        resolve: GroupTransportQueue.(RemoteDevice, RemoteDevice) -> String,
    ) {
        val active = connection ?: return
        val current = mutable.value
        if (!current.group) return
        val self = current.roster?.self ?: return
        val leader = current.roster.leaderOf(source) ?: return
        active.steer(self, leader, active.transportQueue.resolve(self, leader), position)
    }

    /**
     * Pauses the whole group for a sleep timer. False when this player must pause itself: it plays
     * alone, or the group could not be reached. It then stays paused until the viewer acts.
     */
    suspend fun pauseForSleep(): Boolean {
        repeat(SLEEP_ATTEMPTS) {
            val now = output.value ?: return false
            if (now.paused) return true
            if (!transport(now.session, "pause")) return false
            withTimeoutOrNull(SLEEP_ATTEMPT_MS) {
                combine(output, mutable) { frame, state -> frame?.paused != false || state.intent == null }.first { it }
            }
            // The player reports a pause it was just told to make a moment later.
            delay(SLEEP_RETRY_MS)
        }
        val last = output.value ?: return false
        if (last.paused) return true
        asleep = true
        return false
    }

    fun allowsAutomaticSkip(session: String?): Boolean {
        val current = mutable.value
        if (current.isGrouped(session)) return false
        // An incoming Add can start inside a marker before its first frame confirms membership.
        val attempt = output.value?.takeIf { it.session == session }?.attempt ?: return true
        return current.roster?.commands?.none {
            it.joinsGroup && it.playbackAttemptId == attempt
        } != false
    }

    fun relativeSeekOrigin(session: String?, live: Double): Double {
        val current = mutable.value
        val roster = current.roster ?: return live
        val self = roster.self?.takeIf { session != null && it.sessionId == session && it.groupId != null } ?: return live
        val source = roster.controlSources(session).singleOrNull() ?: return live
        return connection?.transportQueue?.requestedSeek(self, source, current.transport, player?.unsettledSeek?.invoke()) ?: live
    }

    /** True when group ownership forbids executing this command on the local player alone. */
    fun transport(session: String?, action: String, position: Double? = null): Boolean {
        if (session == null) return false
        return routeGroupCommand(session, action, position) != null
    }

    /** A second press can arrive before the player applies the first group command. */
    fun routeGroupToggle(session: String?, paused: Boolean): Boolean? =
        routeGroupCommand(session, null) { self, source -> toggleAction(self, source, paused) }

    /** Null means local control, true means submitted or queued for this same group. */
    fun routeGroupCommand(session: String?, action: String, position: Double? = null): Boolean? =
        routeGroupCommand(session, position) { _, _ -> action }

    private inline fun routeGroupCommand(
        session: String?,
        position: Double?,
        resolve: GroupTransportQueue.(RemoteDevice, RemoteDevice) -> String,
    ): Boolean? {
        if (session == null) return null
        val roster = mutable.value.roster ?: return null
        val self = roster.self?.takeIf { it.groupId != null && it.sessionId == session } ?: return null
        val active = connection ?: return false
        if (!mutable.value.group) return false
        val source = roster.controlSources(session).singleOrNull() ?: return false
        val action = active.transportQueue.resolve(self, source)
        return active.steer(self, source, action, position)
    }

    private inner class Connection(
        jobs: CoroutineScope,
        val scope: AuthScopeSnapshot,
        val base: RemotePresence,
        val canOpen: () -> Boolean,
        val open: (RemoteStart) -> Unit,
    ) {
        // Retire work for a former lease without cancelling the foreground sync loop.
        private val work = CoroutineScope(jobs.coroutineContext + Job(jobs.coroutineContext[Job]))
        private var clock = RoomClockEstimator()
        private val replies = linkedMapOf<String, RemoteResponse>()
        private val consent = linkedSetOf<String>()
        /**
         * Episode changes this screen yielded to. Each may name another episode before one starts.
         * The value is the unattended streak that the next player continues.
         */
        private val following = mutableMapOf<String, Int>()
        /** The start this screen just answered, until the server has taken the answer. */
        private var joined: String? = null
        /** The Play or Pause that only matches this screen to the group it joined. */
        private var matching: String? = null
        val transportQueue = GroupTransportQueue()
        /** Completes when the server turns Remote off. */
        val disabled = Job(jobs.coroutineContext[Job])
        private val drift = DriftCorrection()
        private var running: Job? = null
        private var runningId: String? = null

        private suspend fun current(): Boolean {
            currentCoroutineContext().ensureActive()
            return connection === this && scope.isSameIdentityAs(tokens.snapshotCurrentScope())
        }

        private fun renewLease() {
            work.coroutineContext.cancelChildren()
            running = null
            runningId = null
            answer?.cancel()
            answer = null
            replies.clear()
            consent.clear()
            following.clear()
            joined = null
            matching = null
            transportQueue.clear()
            clock = RoomClockEstimator()
            val before = mutable.value
            mutable.value = RemoteState(move = before.move, group = before.group)
        }

        fun close() {
            work.coroutineContext[Job]?.cancel()
            disabled.cancel()
        }

        fun forgetTransport() {
            transportQueue.clear()
            mutable.value = mutable.value.copy(intent = null)
        }

        private fun fail(failure: RemoteFailure) {
            mutable.value = mutable.value.copy(failure = failure)
            work.launch {
                delay(FAILURE_SHOWN_MS)
                if (mutable.value.failure === failure) mutable.value = mutable.value.copy(failure = null)
            }
        }

        private fun offered(command: RemoteCommand) =
            mutable.value.roster?.commands?.any { it.id == command.id } == true

        /** The server keeps no roster while Remote is off. Capabilities say when it is back. */
        private fun refused(result: ApiResult<*>): Boolean {
            if ((result as? ApiResult.Error)?.error != "capability_disabled") return false
            disabled.complete()
            return true
        }

        /**
         * A group outlives an episode only while its screens stay in it. One that loads the next
         * episode in place would report idle in between, and leave.
         */
        private suspend fun awaitNextEpisode() {
            val since = advancingSince ?: return
            if (mutable.value.roster?.self?.groupId == null) return
            withTimeoutOrNull(EPISODE_GAP_MS - (SystemClock.elapsedRealtime() - since)) {
                output.first { it?.advancing != true }
            }
        }

        suspend fun poll() {
            wake.collectLatest {
                var immediate = true
                var backoff = 1_000L
                while (current()) {
                    awaitNextEpisode()
                    val revision = mutable.value.roster?.revision ?: 0
                    val report = output.value?.presence(base) ?: base
                    val request = report.copy(revision = revision, waitMs = if (immediate) 0 else 10_000)
                    val sent = System.currentTimeMillis()
                    val result = api.remoteSync(scope, request)
                    if (!current()) return@collectLatest
                    if (result is ApiResult.Success) {
                        val next = result.data
                        // Only the current sync request can renew a lease. An old operation
                        // response must never switch this connection back to a retired id.
                        val former = mutable.value.roster?.selfId
                        val renewed = former != null && next.selfId.isNotBlank() && former != next.selfId
                        if (renewed) renewLease()
                        if (immediate) {
                            clock.record(sent, next.serverMs, next.serverMs, System.currentTimeMillis(), SystemClock.elapsedRealtime())
                        }
                        if (!receive(next) || renewed) {
                            // Repeated rejected revisions or lease changes can return immediately.
                            delay(backoff)
                            backoff = (backoff * 2).coerceAtMost(15_000)
                            immediate = true
                            continue
                        }
                        if (next.commands.isNotEmpty()) delay(750)
                        else if (!immediate && next.revision == revision && System.currentTimeMillis() - sent < 500) delay(500)
                        immediate = false
                        backoff = 1_000
                    } else {
                        if (refused(result)) return@collectLatest
                        delay(backoff)
                        backoff = (backoff * 2).coerceAtMost(15_000)
                        immediate = true
                    }
                }
            }
        }

        fun submit(request: RemoteOperation) = send(request) { reason ->
            if (mutable.value.pending?.id != request.id) return@send
            // No authoritative receipt: do not replay an intent behind a later operation.
            transportQueue.clear()
            mutable.value = mutable.value.copy(pending = null, intent = null)
            fail(RemoteFailure(reason, everywhere = request.joinsScreens))
        }

        /** True when the group owns this command, sent now or after the one before it. */
        fun steer(self: RemoteDevice, source: RemoteDevice, action: String, position: Double?): Boolean {
            if (!transportQueue.offer(self, source, action, position)) return false
            val current = mutable.value
            val roster = current.roster ?: return false
            val next = if (current.transport == null) transportQueue.next(roster, settled = true, held = holdsTransport()) else null
            publishTransport(self, current.transport, next)
            return true
        }

        private fun holdsTransport() = mutable.value.pending?.joinsScreens == false

        private fun publishTransport(self: RemoteDevice?, inFlight: RemoteOperation?, next: RemoteOperation?) {
            if (next != null && self != null) transportQueue.submitted(self, next)
            mutable.value = mutable.value.copy(transport = next ?: inFlight, intent = transportQueue.playbackIntent)
            if (next == null) return
            send(next) { reason ->
                if (mutable.value.transport?.id != next.id) return@send
                transportQueue.clear()
                mutable.value = mutable.value.copy(transport = null, intent = null)
                fail(RemoteFailure(reason))
            }
        }

        private fun send(request: RemoteOperation, rejected: (String) -> Unit) {
            work.launch {
                if (!current()) return@launch
                var response = api.remoteOperation(scope, request)
                if (response is ApiResult.NetworkError && current()) response = api.remoteOperation(scope, request)
                if (!current() || refused(response)) return@launch
                if (response is ApiResult.Success) receive(response.data)
                else rejected((response as? ApiResult.Error)?.error ?: "failed")
                wake.value++
            }
        }

        private fun receive(snapshot: RemoteSnapshot): Boolean {
            if (snapshot.selfId.isBlank()) return false
            val before = mutable.value
            val last = before.roster
            if (last != null && (last.selfId != snapshot.selfId || last.revision > snapshot.revision ||
                    (last.revision == snapshot.revision && last.serverMs > snapshot.serverMs))
            ) return false
            val observedAt = SystemClock.elapsedRealtime()
            fun receipt(operation: RemoteOperation?) = snapshot.operations
                .find { it.id == operation?.id && (it.status == "completed" || it.status == "failed") }
            val changed = receipt(before.pending)
            val steered = receipt(before.transport)
            mutable.value = before.copy(
                roster = snapshot,
                observedAtMs = observedAt,
                pending = before.pending.takeIf { changed == null },
            )
            if (changed != null && before.pending != null) settle(before.pending, changed, snapshot)
            if (steered?.status == "failed") fail(RemoteFailure(steered.reason ?: "failed"))
            val inFlight = before.transport.takeIf { steered == null }
            val next = transportQueue.next(
                snapshot,
                settled = inFlight == null,
                failedId = steered?.takeIf { it.status == "failed" }?.id,
                held = holdsTransport(),
            )
            publishTransport(snapshot.self, inFlight, next)
            following.keys.retainAll { id -> snapshot.commands.any { it.operationId == id } }
            val command = snapshot.commands.firstOrNull()
            // The server takes a start and matches the new screen to the group in one step, so both
            // show in the same snapshot. Nothing else marks that command: nobody pressed anything.
            if (joined != null && snapshot.commands.none { it.id == joined }) {
                matching = command?.takeIf { it.action in transportActions }?.id
                joined = null
            }
            if (command == null) {
                if (mutable.value.invite != null) answer?.complete(false)
                realign(snapshot, observedAt)
                return true
            }
            if (running?.isActive == true && runningId == command.id) return true
            // A response can deliver the next stage before the next long poll.
            val previous = running
            runningId = command.id
            running = work.launch {
                previous?.join()
                if (!current() || !offered(command)) return@launch
                val response = replies[command.id] ?: execute(command, snapshot, observedAt) ?: return@launch
                if (!current()) return@launch
                fun abandon() {
                    if (response.result == "started" && output.value?.session == response.sessionId) player?.exit?.invoke()
                }
                // Stop everywhere can withdraw a start in the moment its picture appears.
                if (!offered(command)) return@launch abandon()
                replies[command.id] = response
                if (response.result == "started" && command.joinsGroup) joined = command.id
                if (replies.size > 64) replies.remove(replies.keys.first())
                val reply = api.remoteRespond(scope, response)
                if (!current() || refused(reply)) return@launch
                when (reply) {
                    is ApiResult.Success -> receive(reply.data)
                    is ApiResult.Error -> if (reply.code == 404 || reply.code == 409) {
                        abandon()
                        // A player that had to restart plays another attempt than the assigned one, which
                        // the server never takes. Say it failed, or the source waits for the deadline.
                        if (reply.code == 409 && response.result == "started") {
                            replies[command.id] = RemoteResponse(command.id, "failed")
                        }
                    }
                    else -> Unit
                }
                // A failed response stays cached until the server redelivers
                // the command. Preserve the poll backoff during an outage.
                if (reply is ApiResult.Success) wake.value++
            }
            return true
        }

        private fun settle(request: RemoteOperation, receipt: RemoteReceipt, snapshot: RemoteSnapshot) {
            val skipped = receipt.skipped.orEmpty()
            // The viewer cancelled it with Stop everywhere.
            if (receipt.reason == "cancelled") return
            if (receipt.status == "failed" || skipped.isNotEmpty()) {
                fail(RemoteFailure(receipt.reason ?: "failed", skipped, everywhere = request.joinsScreens))
            } else if (request.action == "move" && request.sourceId != snapshot.selfId) {
                val destination = snapshot.devices.find { it.id == request.targetIds?.singleOrNull() }
                val session = request.sessionId
                if (destination?.sessionId != null && session != null && destination.id != snapshot.selfId) {
                    completedMoves.tryEmit(RemoteMove(session, destination))
                }
            }
        }

        /** Null when the server withdrew the command, or this player already did what it asks. */
        private suspend fun execute(cmd: RemoteCommand, snap: RemoteSnapshot, observedAt: Long): RemoteResponse? {
            fun nowMs(): Long = clock.estimate.offsetMs?.let { offset -> System.currentTimeMillis() + offset }
                ?: (snap.serverMs + SystemClock.elapsedRealtime() - observedAt)
            fun live() = cmd.remainingMs(nowMs()) > 0 && offered(cmd)
            val failed = RemoteResponse(cmd.id, "failed")
            if (!live()) return failed
            if (cmd.action == "offer") {
                if (player != null || !canOpen()) return RemoteResponse(cmd.id, "declined")
                val pull = mutable.value.pending?.let { it.id == cmd.operationId && it.targetIds?.contains(snap.selfId) == true } == true
                if (!pull && base.platform == "android") {
                    val decision = CompletableDeferred<Boolean>()
                    answer = decision
                    mutable.value = mutable.value.copy(invite = cmd)
                    val approved = withTimeoutOrNull((cmd.remainingMs(nowMs()) - 500).coerceAtMost(29_000)) { decision.await() } == true
                    answer = null
                    mutable.value = mutable.value.copy(invite = null)
                    if (!approved || !live() || !canOpen() || player != null) return RemoteResponse(cmd.id, "declined")
                }
                consent.add(cmd.operationId)
                if (consent.size > 16) consent.remove(consent.first())
                return RemoteResponse(cmd.id, "ready")
            }
            if (cmd.action == "start" || cmd.action == "restore") {
                val start = cmd.playbackStart()?.copy(autoAdvances = following[cmd.operationId] ?: 0) ?: return failed
                val allowed = base.platform != "android" ||
                    if (cmd.followsEpisode) cmd.operationId in following else consent.remove(cmd.operationId)
                if (!allowed) return failed
                // The source can receive a restore while its navigation exit is still animating.
                if (cmd.action == "restore" && player != null) {
                    withTimeoutOrNull(2_000L) { output.first { it == null } }
                }
                val budget = cmd.startBudgetMs(nowMs()).coerceAtMost(START_BUDGET_MS)
                if (!current() || !live() || player != null || !canOpen() || budget <= 0) return failed
                mutable.value = mutable.value.copy(starting = start)
                val mounted = try {
                    start.presentOrExit(output, exit = { player?.exit?.invoke() }) {
                        open(start)
                        var attached = false
                        withTimeoutOrNull(budget) {
                            combine(output, mutable) { frame, state ->
                                if (frame?.attempt == start.attempt) attached = true
                                val finished = state.roster?.commands?.none { it.id == cmd.id } != false || (attached &&
                                    (frame?.attempt != start.attempt || frame.failed || frame.playing))
                                finished to frame
                            }.first { it.first }.second
                        }?.takeIf { live() }
                    }
                } finally {
                    if (mutable.value.starting === start) mutable.value = mutable.value.copy(starting = null)
                    if (retained?.second?.attempt == start.attempt &&
                        (output.value?.attempt != start.attempt || output.value?.playing != true)
                    ) retained = null
                }
                if (mounted == null) {
                    // The source gets its video back once this player has let go of the stream.
                    withTimeoutOrNull(2_000L) { output.first { it?.attempt != start.attempt } }
                    return failed
                }
                val target = cmd.projectedPosition(snap.serverMs, nowMs()) ?: return failed
                if (cmd.joinsGroup && abs(mounted.position - target) > 0.35) {
                    val aim = drift.aim(mounted.session, SystemClock.elapsedRealtime(), target, start.paused)
                    player?.seek?.invoke(aim, false)
                }
                return RemoteResponse(cmd.id, "started", mounted.position, mounted.session)
            }
            val owner = player ?: return failed
            cmd.executeAtMs?.let {
                withTimeoutOrNull((it - nowMs()).coerceIn(0, cmd.remainingMs(nowMs()))) { mutable.first { !offered(cmd) } }
            }
            if (!current() || !live()) return failed
            val source = output.value ?: return failed
            // Autoplay got here first. Closing the player now would take away the episode the group is on.
            if (cmd.followsEpisode && (source.advancing || source.session != cmd.sessionId)) return null
            if (!source.playing || owner !== player || source.session != cmd.sessionId ||
                source.content != cmd.contentId || source.file.toString() != cmd.fileId
            ) return failed
            when (cmd.action) {
                "play", "pause" -> owner.play(cmd.action == "play", cmd.id != matching)
                "seek" -> owner.seek(cmd.position?.takeIf { it.isFinite() && it >= 0 } ?: return failed, true)
                "yield", "stop" -> {
                    val session = source.session ?: return failed
                    lifecycle.reportPosition(source.position, source.duration, source.paused, session)
                    val autoAdvances = owner.autoAdvances()
                    owner.play(false, false)
                    val stopped = lifecycle.stopForRemote(session)
                    if (owner === player && output.value?.session == session) owner.exit()
                    if (!stopped) {
                        if (cmd.action == "yield") fail(RemoteFailure("failed", everywhere = true))
                        return failed
                    }
                    if (cmd.followsEpisode) {
                        // Autoplay would have counted this episode, had this screen got there first.
                        following[cmd.operationId] = autoAdvances + 1
                    } else if (cmd.action == "yield") {
                        consent.add(cmd.operationId)
                        if (consent.size > 16) consent.remove(consent.first())
                    }
                    return RemoteResponse(cmd.id, "ended", source.position, session)
                }
                else -> return failed
            }
            drift.commandApplied(SystemClock.elapsedRealtime())
            return RemoteResponse(cmd.id, "applied", sessionId = source.session)
        }

        private fun realign(snapshot: RemoteSnapshot, observedAt: Long) {
            val here = snapshot.self?.takeIf { it.groupId != null && !it.leader } ?: return
            val leader = snapshot.devices.find { it.groupId == here.groupId && it.leader } ?: return
            val local = output.value?.takeIf { it.playing && it.session == here.sessionId } ?: return
            if (leader.fileId != local.file.toString() || leader.contentId != local.content) return
            if (asleep) return
            // The follower can acknowledge its scheduled pause before the leader reports it.
            if (transportQueue.requestedPlayback(here, leader) != null) return
            val now = SystemClock.elapsedRealtime()
            if (drift.commandSettling(now)) return
            if (local.paused != leader.paused) player?.play?.invoke(!leader.paused, false)
            // Another seek would discard the stream the server is preparing for the last one.
            if (local.buffering || player?.seeking?.invoke() == true) return
            if (transportQueue.requestedSeek(here, leader, mutable.value.transport, player?.unsettledSeek?.invoke()) != null) return
            // Include transit time when our estimate is valid. A long poll
            // itself is not latency: the server stamps the outgoing snapshot.
            val wallNow = System.currentTimeMillis()
            clock.checkContinuity(wallNow, now)
            val elapsed = clock.estimate.offsetMs?.let { wallNow + it - snapshot.serverMs } ?: (now - observedAt)
            drift.target(
                local.session, now, local.position, leader.jumpPosition(0, elapsed), leader.paused, local.duration,
            )?.let { player?.seek?.invoke(it, false) }
        }
    }

    private companion object {
        const val START_BUDGET_MS = 85_000L
        const val FAILURE_SHOWN_MS = 8_000L
        /** As long as the server remembers a group between two episodes. */
        const val EPISODE_GAP_MS = 20_000L
        const val SLEEP_ATTEMPTS = 3
        const val SLEEP_ATTEMPT_MS = 2_500L
        const val SLEEP_RETRY_MS = 500L
    }
}
