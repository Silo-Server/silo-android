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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

class RemotePlayer(
    val play: (Boolean) -> Unit,
    val seek: (Double) -> Unit,
    val exit: () -> Unit,
    val unsettledSeek: () -> Double? = { null },
)

data class RemoteState(
    val roster: RemoteSnapshot? = null,
    val observedAtMs: Long = 0,
    val move: Boolean = false,
    val group: Boolean = false,
    val invite: RemoteCommand? = null,
    val pending: RemoteOperation? = null,
    val error: String? = null,
) {
    fun isGrouped(session: String?): Boolean =
        session != null && roster?.self?.let { it.sessionId == session && it.groupId != null } == true
}

internal fun RemoteDevice.correctionTarget(localPosition: Double, elapsedMs: Long): Double? =
    jumpPosition(0, elapsedMs).takeIf { abs(localPosition - it) > 1.0 }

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

    // A wire operation names the leader but not the local session or group that sent it.
    fun submitted(self: RemoteDevice?, command: RemoteOperation) {
        if (command.action == "seek" && self?.groupId != null) submittedSeek = Item(self, command)
        pendingPlayback = if (self?.groupId != null && (command.action == "play" || command.action == "pause")) {
            Item(self, command)
        } else null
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
        if (action != "play" && action != "pause" && action != "seek") return false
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

    fun next(roster: RemoteSnapshot, settled: Boolean, failedId: String? = null): RemoteOperation? {
        if (items.isEmpty() && pendingPlayback == null && submittedSeek == null) return null
        val self = roster.self
        val source = self?.sessionId?.let { roster.controlSources(it).singleOrNull() }
        if (settled || pendingPlayback?.matches(self, source) == false) pendingPlayback = null
        if (submittedSeek?.matches(self, source) == false || submittedSeek?.command?.id == failedId) submittedSeek = null
        items.removeAll { !it.matches(self, source) }
        return if (settled) items.removeFirstOrNull()?.command else null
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
    private var launch: RemoteStart? = null
    private var lastNotice = 0L
    private var retained: Pair<Long, RemoteStart>? = null

    fun attach(owner: RemotePlayer) {
        connection?.transportQueue?.clear()
        player = owner
        playerGeneration = identity.generation.value
        output.value = null
    }

    fun detach(owner: RemotePlayer) {
        if (player !== owner) return
        connection?.transportQueue?.clear()
        player = null
        output.value = null
        wake.value++
    }

    fun report(owner: RemotePlayer, sample: RemoteOutput) {
        if (player !== owner || playerGeneration != identity.generation.value) return
        val previous = output.value
        if (previous?.session != sample.session || sample.failed) connection?.transportQueue?.clear()
        output.value = sample
        val now = SystemClock.elapsedRealtime()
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

    fun dismissError() { mutable.value = mutable.value.copy(error = null) }

    /** A restored navigation entry cannot relaunch an old command. */
    fun pendingStart(id: String): RemoteStart? {
        val active = launch?.takeIf { it.commandId == id }
        if (active != null) retained = identity.generation.value to active
        return retained?.takeIf { it.first == identity.generation.value && it.second.commandId == id }?.second
    }

    suspend fun foreground(tv: Boolean, canOpen: () -> Boolean, open: (RemoteStart) -> Unit) {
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
            val name = metadata.current()?.name?.trim()?.take(120)?.takeIf { it.isNotEmpty() } ?: return@collectLatest
            val base = RemotePresence(name, if (tv) "android_tv" else "android")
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
                            active.poll()
                        } finally {
                            if (connection === active) {
                                connection = null
                                answer = null
                                launch = null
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

    fun request(
        action: String,
        source: RemoteDevice? = null,
        targets: List<String>? = null,
        position: Double? = null,
        name: String? = null,
        groupId: String? = null,
    ) {
        val active = connection ?: return
        val current = mutable.value
        if (current.pending != null) return
        if (action == "move" && !current.move) return
        if (action != "move" && !current.group) return
        val request = RemoteOperation(
            UUID.randomUUID().toString(), action, source?.id, source?.sessionId, targets, position, name, groupId,
        )
        mutable.value = current.copy(pending = request, error = null)
        active.submit(request)
    }

    fun jump(source: RemoteDevice, deltaSeconds: Int) {
        val current = mutable.value
        val session = source.sessionId ?: return
        val leader = current.roster?.controlSources(session)?.singleOrNull() ?: return
        if (leader.groupId == null || leader.groupId != source.groupId) return
        val elapsedMs = SystemClock.elapsedRealtime() - current.observedAtMs
        request("seek", leader, position = leader.jumpPosition(deltaSeconds, elapsedMs))
    }

    fun allowsAutomaticSkip(session: String?): Boolean {
        val current = mutable.value
        if (current.isGrouped(session)) return false
        // An incoming Add can start inside a marker before its first frame confirms membership.
        val attempt = output.value?.takeIf { it.session == session }?.attempt ?: return true
        return current.roster?.commands?.none {
            it.operationAction == "add" && it.action == "start" && it.playbackAttemptId == attempt
        } != false
    }

    fun relativeSeekOrigin(session: String?, live: Double): Double {
        val current = mutable.value
        val roster = current.roster ?: return live
        val self = roster.self?.takeIf { session != null && it.sessionId == session && it.groupId != null } ?: return live
        val source = roster.controlSources(session).singleOrNull() ?: return live
        return connection?.transportQueue?.requestedSeek(self, source, current.pending, player?.unsettledSeek?.invoke()) ?: live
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
        if (mutable.value.pending != null) return active.transportQueue.offer(self, source, action, position)
        request(action, source, position = position)
        return true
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
        val transportQueue = GroupTransportQueue()
        private var running: Job? = null
        private var runningId: String? = null
        private var lastCorrection = 0L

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
            launch = null
            replies.clear()
            consent.clear()
            transportQueue.clear()
            lastCorrection = 0L
            clock = RoomClockEstimator()
            val before = mutable.value
            mutable.value = RemoteState(move = before.move, group = before.group)
        }

        suspend fun poll() {
            wake.collectLatest {
                var immediate = true
                var backoff = 1_000L
                while (current()) {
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
                        delay(backoff)
                        backoff = (backoff * 2).coerceAtMost(15_000)
                        immediate = true
                    }
                }
            }
        }

        fun submit(request: RemoteOperation) {
            transportQueue.submitted(mutable.value.roster?.self, request)
            work.launch {
                if (!current()) return@launch
                var response = api.remoteOperation(scope, request)
                if (response is ApiResult.NetworkError && current()) response = api.remoteOperation(scope, request)
                if (!current()) return@launch
                if (response is ApiResult.Success) receive(response.data)
                else if (mutable.value.pending?.id == request.id) {
                    val reason = (response as? ApiResult.Error)?.error ?: "failed"
                    // No authoritative receipt: do not replay an intent behind a later operation.
                    transportQueue.clear()
                    mutable.value = mutable.value.copy(pending = null, error = reason)
                }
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
            val receipt = snapshot.operations.find { it.id == before.pending?.id }
            val settled = receipt?.status == "completed" || receipt?.status == "failed"
            val next = transportQueue.next(snapshot, settled, receipt?.takeIf { it.status == "failed" }?.id)
            val observedAt = SystemClock.elapsedRealtime()
            mutable.value = before.copy(
                roster = snapshot,
                observedAtMs = observedAt,
                pending = if (settled) next else before.pending,
                error = if (receipt?.status == "failed") receipt.reason ?: "failed" else before.error,
            )
            if (next != null) submit(next)
            val command = snapshot.commands.firstOrNull()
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
                if (!current() || mutable.value.roster?.commands?.none { it.id == command.id } != false) return@launch
                val response = replies[command.id] ?: execute(command, snapshot, observedAt).also {
                    replies[command.id] = it
                    if (replies.size > 64) replies.remove(replies.keys.first())
                }
                if (!current()) return@launch
                val reply = api.remoteRespond(scope, response)
                if (!current()) return@launch
                when (reply) {
                    is ApiResult.Success -> receive(reply.data)
                    is ApiResult.Error -> if (reply.code == 409 && response.result == "started" &&
                        output.value?.session == response.sessionId
                    ) player?.exit?.invoke()
                    else -> Unit
                }
                // A failed response stays cached until the server redelivers
                // the command. Preserve the poll backoff during an outage.
                if (reply is ApiResult.Success) wake.value++
            }
            return true
        }

        private suspend fun execute(cmd: RemoteCommand, snap: RemoteSnapshot, observedAt: Long): RemoteResponse {
            fun nowMs(): Long = clock.estimate.offsetMs?.let { offset -> System.currentTimeMillis() + offset }
                ?: (snap.serverMs + SystemClock.elapsedRealtime() - observedAt)
            fun live() = cmd.remainingMs(nowMs()) > 0 && mutable.value.roster?.commands?.any { it.id == cmd.id } == true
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
                val start = cmd.playbackStart() ?: return failed
                if (base.platform == "android" && !consent.remove(cmd.operationId)) return failed
                // The source can receive a restore while its navigation exit is still animating.
                if (cmd.action == "restore" && player != null) {
                    withTimeoutOrNull(2_000L) { output.first { it == null } }
                }
                if (!current() || !live() || player != null || !canOpen()) return failed
                launch = start
                val mounted = try {
                    start.presentOrExit(output, exit = { player?.exit?.invoke() }) {
                        open(start)
                        var attached = false
                        val budget = (cmd.remainingMs(nowMs()) - 1_000).coerceAtMost(89_000)
                        withTimeoutOrNull(budget) {
                            combine(output, mutable) { frame, state ->
                                if (frame?.attempt == start.attempt) attached = true
                                val offered = state.roster?.commands?.any { it.id == cmd.id } == true
                                val finished = !offered || (attached &&
                                    (frame?.attempt != start.attempt || frame.failed || frame.playing))
                                finished to frame
                            }.first { it.first }.second
                        }?.takeIf { live() }
                    }
                } finally {
                    if (launch === start) launch = null
                    if (retained?.second?.attempt == start.attempt &&
                        (output.value?.attempt != start.attempt || output.value?.playing != true)
                    ) retained = null
                } ?: return failed
                val target = cmd.projectedPosition(snap.serverMs, nowMs()) ?: return failed
                if (cmd.operationAction == "add" && abs(mounted.position - target) > 0.35) {
                    player?.seek?.invoke(target)
                }
                return RemoteResponse(cmd.id, "started", mounted.position, mounted.session)
            }
            val owner = player ?: return failed
            cmd.executeAtMs?.let {
                delay((it - nowMs()).coerceIn(0, cmd.remainingMs(nowMs())))
            }
            if (!current() || !live()) return failed
            val source = output.value ?: return failed
            if (!source.playing || owner !== player || source.session != cmd.sessionId ||
                source.content != cmd.contentId || source.file.toString() != cmd.fileId
            ) return failed
            when (cmd.action) {
                "play", "pause" -> owner.play(cmd.action == "play")
                "seek" -> owner.seek(cmd.position?.takeIf { it.isFinite() && it >= 0 } ?: return failed)
                "yield", "stop" -> {
                    val session = source.session ?: return failed
                    lifecycle.reportPosition(source.position, source.duration, source.paused, session)
                    owner.play(false)
                    val stopped = lifecycle.stopForRemote(session)
                    if (owner === player && output.value?.session == session) owner.exit()
                    if (!stopped) return failed
                    if (cmd.action == "yield") {
                        consent.add(cmd.operationId)
                        if (consent.size > 16) consent.remove(consent.first())
                    }
                    return RemoteResponse(cmd.id, "ended", source.position, session)
                }
                else -> return failed
            }
            return RemoteResponse(cmd.id, "applied", sessionId = source.session)
        }

        private fun realign(snapshot: RemoteSnapshot, observedAt: Long) {
            val here = snapshot.self?.takeIf { it.groupId != null && !it.leader } ?: return
            val leader = snapshot.devices.find { it.groupId == here.groupId && it.leader } ?: return
            val local = output.value?.takeIf { it.playing && it.session == here.sessionId } ?: return
            if (leader.fileId != local.file.toString() || leader.contentId != local.content) return
            // The follower can acknowledge its scheduled pause before the leader reports it.
            if (transportQueue.requestedPlayback(here, leader) != null) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastCorrection < 4_000) return
            if (local.paused != leader.paused) player?.play?.invoke(!leader.paused)
            if (transportQueue.requestedSeek(here, leader, mutable.value.pending, player?.unsettledSeek?.invoke()) != null) return
            // Include transit time when our estimate is valid. A long poll
            // itself is not latency: the server stamps the outgoing snapshot.
            val wallNow = System.currentTimeMillis()
            clock.checkContinuity(wallNow, now)
            val elapsed = clock.estimate.offsetMs?.let { wallNow + it - snapshot.serverMs } ?: (now - observedAt)
            leader.correctionTarget(local.position, elapsed)?.let { target ->
                lastCorrection = now
                player?.seek?.invoke(target)
            }
        }
    }
}
