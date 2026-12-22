package org.siloserver.silo.common.remote

import android.os.SystemClock
import android.util.Log
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToLong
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
import org.siloserver.silo.network.apiv2.REMOTE_DIRECT_START
import org.siloserver.silo.network.apiv2.REMOTE_GROUP
import org.siloserver.silo.network.apiv2.REMOTE_MOVE
import org.siloserver.silo.network.apiv2.REMOTE_SAMPLE_TIME
import org.siloserver.silo.network.apiv2.RemoteCommand
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteGroup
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
            frame.file != fileId || !joining && frame.paused != paused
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
    /** Where the picture is right now. Null while the player cannot say, such as between two streams. */
    val position: () -> Double? = { null },
    /** The player could move this instant. */
    val ready: () -> Boolean = { true },
    /** Starts the picture this instant, ahead of [play], which also tells the screen. */
    val start: () -> Unit = {},
    /** Stops or frees the picture for a moment. Play and Pause stay as the viewer left them. */
    val hold: (Boolean) -> Unit = {},
    /** Null when this player always corrects itself by standing still. A null speed is the usual one. */
    val speeds: ((Double?) -> Unit)? = null,
    /** The speed the sound path really plays at. */
    val speed: () -> Double = { 1.0 },
    val play: (playing: Boolean, byViewer: Boolean) -> Unit,
    val seek: (seconds: Double, byViewer: Boolean) -> Unit,
    val exit: () -> Unit,
    val unsettledSeek: () -> Double? = { null },
    /** True until the last seek lands, however long the server needs to prepare it. */
    val seeking: () -> Boolean = { false },
    /** Episodes played in a row with nobody touching this screen. */
    val autoAdvances: () -> Int = { 0 },
) {
    fun setSpeed(value: Double?) { speeds?.invoke(value) }
}

/** What a viewer asked for and did not get. */
data class RemoteFailure(
    val reason: String,
    /** Screens that did not start, by name. */
    val skipped: List<String> = emptyList(),
    /** Say so even after the picker or player that started it has closed. */
    val everywhere: Boolean = false,
)

/** This device ended [session] on another screen. The title goes on at [destination]. */
data class RemoteMove(val session: String, val destination: RemoteDevice)

data class RemoteState(
    val roster: RemoteSnapshot? = null,
    /** When the server wrote [roster], in elapsed realtime. */
    val observedAtMs: Long = 0,
    val move: Boolean = false,
    val group: Boolean = false,
    val invite: RemoteCommand? = null,
    /** The rooms a picker on this device controls. */
    val rooms: RoomsState = RoomsState(),
    /** Stop everywhere, until the server settles it. */
    val stopping: RemoteOperation? = null,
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

    /** The start [attempt] belongs to still waits for the others to arrive. */
    fun isCueing(attempt: String?): Boolean = starting?.let { it.joining && it.attempt == attempt } == true

    fun isGrouped(session: String?): Boolean =
        session != null && roster?.self?.let { it.sessionId == session && it.groupId != null } == true
}

/** Screens the picker can switch: the free ones, and those of the playback it controls. */
fun RemoteSnapshot.rooms(state: RoomsState): List<RemoteDevice> =
    devices.filter { it.idle || it.id in state.playing || it.id in state.on }.distinctBy { it.id }

private val transportActions = setOf("play", "pause", "seek")

/**
 * At most one play/pause and one seek. A newer intent takes its place at the tail. A control is for
 * the playback, not for the screen that happened to lead it when the viewer tapped.
 */
internal class GroupTransportQueue {
    private data class Item(val self: RemoteDevice, val source: RemoteDevice, val command: RemoteOperation) {
        fun heldBy(current: RemoteDevice?) = current != null && current.id == self.id &&
            current.sessionId == self.sessionId && (self.groupId == null || current.groupId == self.groupId)

        fun matches(current: RemoteDevice?, leader: RemoteDevice?) = heldBy(current) && leader != null &&
            leader.contentId == source.contentId &&
            (if (source.groupId != null) leader.groupId == source.groupId else leader.id == source.id)

        /** The same control for whichever screen leads that playback now. */
        fun readdressed(roster: RemoteSnapshot): Item? {
            if (!heldBy(roster.self)) return null
            val seen = if (source.groupId != null) source else roster.devices.find { it.id == source.id } ?: return null
            val leader = roster.leaderOf(seen)?.takeIf { it.contentId == source.contentId } ?: return null
            return copy(source = leader, command = command.copy(sourceId = leader.id, sessionId = leader.sessionId))
        }
    }
    private val items = ArrayDeque<Item>()
    private var pendingPlayback: Item? = null
    private var submittedSeek: Item? = null

    /** The latest Play or Pause the server has not settled. */
    val playbackIntent: RemoteOperation?
        get() = (items.lastOrNull { it.command.action != "seek" } ?: pendingPlayback)?.command

    // A wire operation names the leader but not the local session or group that sent it.
    // A phone that controls the group without playing has neither.
    fun submitted(self: RemoteDevice, source: RemoteDevice, command: RemoteOperation) {
        if (command.action == "seek") submittedSeek = Item(self, source, command)
        pendingPlayback = if (command.action == "play" || command.action == "pause") Item(self, source, command) else null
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
        items.addLast(Item(self, source, command))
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

    /** Retires controls whose playback is gone. [held] keeps the rest waiting even though the last one [settled]. */
    fun next(
        roster: RemoteSnapshot,
        settled: Boolean,
        failedId: String? = null,
        held: Boolean = false,
    ): RemoteOperation? {
        if (items.isEmpty() && pendingPlayback == null && submittedSeek == null) return null
        pendingPlayback = if (settled) null else pendingPlayback?.readdressed(roster)
        submittedSeek = submittedSeek?.takeIf { it.command.id != failedId }?.readdressed(roster)
        val waiting = items.mapNotNull { it.readdressed(roster) }
        items.clear()
        items.addAll(waiting)
        if (!settled || held) return null
        val item = items.removeFirstOrNull() ?: return null
        submitted(item.self, item.source, item.command)
        return item.command
    }
}

/** One foreground controller per Android process. All mutations run on Main. */
class RemoteDevices(
    private val api: PlaybackV2Api,
    private val tokens: TokenManager,
    private val identity: IdentityTransitionBarrier,
    private val metadata: DeviceMetadataProvider,
    private val lifecycle: PlaybackSessionLifecycle,
    private val timings: SyncTimings = SyncTimings(),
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
        extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val moves = completedMoves.asSharedFlow()
    private val pickerOpen = MutableStateFlow(false)
    /**
     * The rooms picker is on screen. It lives above the player, which can close or open underneath it
     * when this device leaves or joins. While it is open it reports its own progress and errors.
     */
    val picker = pickerOpen.asStateFlow()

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
            val base = RemotePresence(
                label, if (tv) "android_tv" else "android", features = if (tv) listOf(REMOTE_DIRECT_START) else null,
            )
            var backoff = 1_000L
            while (currentCoroutineContext().isActive) {
                val capabilities = api.capabilities(scope)
                if (capabilities is ApiResult.Success) {
                    val caps = capabilities.data
                    if (!caps.allowed || REMOTE_DEVICES !in caps.features) return@collectLatest
                    if (!scope.isSameIdentityAs(tokens.snapshotCurrentScope())) return@collectLatest
                    coroutineScope {
                        val active = Connection(this, scope, base, canOpen, open, sampleTime = REMOTE_SAMPLE_TIME in caps.features)
                        connection = active
                        mutable.value = RemoteState(
                            move = REMOTE_MOVE in caps.features,
                            group = REMOTE_GROUP in caps.features,
                        )
                        try {
                            val polling = launch { active.poll() }
                            val following = launch { active.keepUp() }
                            active.disabled.join()
                            polling.cancel()
                            following.cancel()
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

    /** Opens the picker for the player on [session], or for whatever plays when it is null. */
    fun openPicker(session: String?) {
        val roster = mutable.value.roster ?: return
        val source = roster.controlSources(session).firstOrNull() ?: return
        // What went wrong last time says nothing about what the viewer picks now.
        dismissFailure()
        pickerOpen.value = true
        control(source)
    }

    fun closePicker() { pickerOpen.value = false }

    /** Points the picker at the playback on [source]. */
    fun control(source: RemoteDevice) { connection?.change { roster -> control(source, roster) } }

    /** The room joins or leaves. False when it is the last one that plays. */
    fun turn(room: String, on: Boolean): Boolean {
        if (!mutable.value.group) return on && playOnly(room)
        return connection?.change { turn(room, on) } == true
    }

    /** Everything plays there and nowhere else. */
    fun playOnly(room: String): Boolean = connection?.change { set(setOf(room)) } != null

    fun playEverywhere(on: Boolean) {
        val roster = mutable.value.roster ?: return
        val tvs = roster.rooms(mutable.value.rooms).filter { it.isTv }.mapTo(linkedSetOf()) { it.id }
        connection?.change { everywhere(tvs, on, home = roster.selfId) }
    }

    /** Exactly the rooms of a saved group that are around. */
    fun playGroup(group: RemoteGroup) {
        val roster = mutable.value.roster ?: return
        val around = roster.rooms(mutable.value.rooms).mapTo(hashSetOf()) { it.id }
        connection?.change { set(group.deviceIds.filterTo(linkedSetOf()) { it in around }) }
    }

    fun saveGroup(name: String, rooms: List<String>, groupId: String? = null) {
        connection?.submit(operation("save_group", targets = rooms, name = name, groupId = groupId))
    }

    fun deleteGroup(groupId: String) { connection?.submit(operation("delete_group", groupId = groupId)) }

    /** Also ends whatever is still joining or moving. */
    fun stopEverywhere() {
        val active = connection ?: return
        active.forgetTransport()
        active.change { forgetWishes() }
        active.stop()
    }

    private fun operation(
        action: String, source: RemoteDevice? = null, targets: List<String>? = null, name: String? = null, groupId: String? = null,
    ) = RemoteOperation(UUID.randomUUID().toString(), action, source?.id, source?.sessionId, targets, name = name, groupId = groupId)

    /** The picker's Play or Pause for a whole group, whether or not this device plays in it. */
    fun toggle(source: RemoteDevice) {
        val here = playsAlone(source)
        if (here != null) here.play(output.value?.paused == true, true)
        else steer(source, position = null) { self, leader -> toggleAction(self, leader, leader.paused) }
    }

    fun jump(source: RemoteDevice, deltaSeconds: Int) = seek(source, positionOf(source) + deltaSeconds)

    fun seek(source: RemoteDevice, seconds: Double) {
        val target = seconds.coerceAtLeast(0.0)
        val here = playsAlone(source)
        if (here != null) here.seek(target, true) else steer(source, target) { _, _ -> "seek" }
    }

    /** Where [source]'s playback is now, or where the viewer just sent it. */
    fun positionOf(source: RemoteDevice): Double {
        val current = mutable.value
        val here = playsAlone(source)
        if (here != null) return here.unsettledSeek() ?: here.position() ?: output.value?.position ?: source.position
        val leader = current.roster?.leaderOf(source) ?: return source.position
        val asked = current.roster.self?.let {
            connection?.transportQueue?.requestedSeek(it, leader, current.transport, player?.unsettledSeek?.invoke())
        }
        return asked ?: leader.jumpPosition(0, SystemClock.elapsedRealtime() - current.observedAtMs)
    }

    /** This device's own player, which knows about a tap before the server does. */
    internal val playing: StateFlow<RemoteOutput?> get() = output

    /** The length of what plays here. The server does not name it for other screens. */
    fun durationHere(content: String?): Double? =
        output.value?.takeIf { it.content == content && it.duration > 0 }?.duration

    /** This device's own player, when no other screen is involved. */
    private fun playsAlone(source: RemoteDevice): RemotePlayer? =
        player?.takeIf { source.groupId == null && source.id == mutable.value.roster?.selfId && output.value?.session == source.sessionId }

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
        val sampleTime: Boolean,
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
        private val plan = RoomsPlan(SystemClock::elapsedRealtime) { UUID.randomUUID().toString() }
        private var retry: Job? = null
        private val drift = DriftCorrection(timings)
        private var correction: Job? = null
        /** True from the moment this player is told to stop until the server has its answer. */
        private val leaving = MutableStateFlow(false)
        private var loggedEvent = ""
        private var loggedAt = 0L
        /** The session whose sound path keeps its speed whatever is asked. */
        private var fixedSpeed: String? = null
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
            plan.clear()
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

        /** A player that stops pauses first. The rest of its group must not take that for a pause of their own. */
        private suspend fun awaitDeparture() {
            withTimeoutOrNull(DEPARTURE_MS) { leaving.first { !it } }
        }

        suspend fun poll() {
            wake.collectLatest {
                // The server answers at once while it waits for this device to carry something out.
                var immediate = true
                var backoff = 1_000L
                while (current()) {
                    awaitNextEpisode()
                    awaitDeparture()
                    val revision = mutable.value.roster?.revision ?: 0
                    val prompt = immediate || mutable.value.roster?.commands?.isNotEmpty() == true
                    val report = output.value?.takeIf { it.playing }?.let {
                        val (position, at) = read(it)
                        it.copy(position = position).presence(base).copy(sampledAtMs = at)
                    } ?: base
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
                        if (prompt) {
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

        /** A follower compares itself every second. The next snapshot can be a long poll away. */
        suspend fun keepUp() {
            while (current()) {
                delay(FOLLOW_MS)
                if (mutable.value.roster?.commands?.isEmpty() == true && running?.isActive != true) realign(catchUpOnly = true)
            }
        }

        /**
         * This player's position and when that was, in server time. An older server counts from when it
         * handles the request. It gets the position this player will have by then, and no time.
         */
        private fun read(frame: RemoteOutput): Pair<Double, Long?> {
            val here = position()
            val offset = clock.estimate.offsetMs
            if (sampleTime && offset != null) {
                val age = if (here == null) SystemClock.elapsedRealtime() - lastNotice else 0
                return (here ?: frame.position) to System.currentTimeMillis() + offset - age
            }
            val underWay = if (frame.paused || frame.buffering) 0.0 else (clock.estimate.rttMs ?: 0) / 2_000.0
            return (if (here == null) frame.position else here + underWay) to null
        }

        /** Where the picture is. The player's own reports are up to half a second old. */
        private fun position(): Double? = player?.position?.invoke()?.takeIf { output.value?.session != null }

        /** Changes what the viewer wants, shows it at once, and asks for whatever can be asked for now. */
        fun <T> change(change: RoomsPlan.(RemoteSnapshot) -> T): T? {
            val roster = mutable.value.roster ?: return null
            val result = plan.change(roster)
            changeRooms()
            return result
        }

        private fun changeRooms() {
            val current = mutable.value
            plan.next(current.move, current.group).forEach { request ->
                send(request, { plan.accepted(request.id) }) { reason, conflict ->
                    report(plan.rejected(request.id, conflict, reason))
                    changeRooms()
                }
            }
            mutable.value = mutable.value.copy(rooms = plan.state)
            retry?.cancel()
            retry = plan.nextRetryAt?.let { at ->
                work.launch {
                    delay((at - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                    changeRooms()
                }
            }
        }

        /** Rows of an open picker say it themselves. Otherwise it has to reach the viewer wherever they are. */
        private fun report(failed: List<RoomsPlan.Failure>) {
            if (failed.isEmpty() || pickerOpen.value) return
            val names = failed.mapNotNull { f -> mutable.value.roster?.devices?.find { it.id == f.room }?.name }
            val shown = mutable.value.failure?.takeIf { it.everywhere }?.skipped.orEmpty()
            fail(RemoteFailure(failed.first().reason, (shown + names).distinct(), everywhere = true))
        }

        fun submit(request: RemoteOperation) = send(request) { reason, _ -> fail(RemoteFailure(reason)) }

        /** The server refuses to stop a group while a screen is leaving it, which takes a moment. */
        fun stop(tries: Int = STOP_TRIES) {
            val source = mutable.value.rooms.source ?: return
            val request = operation("stop_all", source)
            mutable.value = mutable.value.copy(stopping = request, failure = null)
            send(request) { reason, conflict ->
                if (mutable.value.stopping?.id != request.id) return@send
                if (conflict && tries > 1) {
                    work.launch {
                        delay(STOP_RETRY_MS)
                        if (mutable.value.stopping?.id == request.id) stop(tries - 1)
                    }
                } else {
                    mutable.value = mutable.value.copy(stopping = null)
                    fail(RemoteFailure(reason, everywhere = true))
                }
            }
        }

        /** True when the group owns this command, sent now or after the one before it. */
        fun steer(self: RemoteDevice, source: RemoteDevice, action: String, position: Double?): Boolean {
            if (!transportQueue.offer(self, source, action, position)) return false
            val current = mutable.value
            val roster = current.roster ?: return false
            val next = if (current.transport == null) transportQueue.next(roster, settled = true, held = holdsTransport()) else null
            publishTransport(current.transport, next)
            return true
        }

        private fun holdsTransport() = mutable.value.stopping != null || plan.leaderLeaves

        private fun publishTransport(inFlight: RemoteOperation?, next: RemoteOperation?) {
            mutable.value = mutable.value.copy(transport = next ?: inFlight, intent = transportQueue.playbackIntent)
            if (next == null) return
            send(next) { reason, _ ->
                if (mutable.value.transport?.id != next.id) return@send
                transportQueue.clear()
                mutable.value = mutable.value.copy(transport = null, intent = null)
                fail(RemoteFailure(reason))
            }
        }

        private fun send(
            request: RemoteOperation,
            accepted: () -> Unit = {},
            rejected: (reason: String, conflict: Boolean) -> Unit,
        ) {
            work.launch {
                if (!current()) return@launch
                var response = api.remoteOperation(scope, request)
                if (response is ApiResult.NetworkError && current()) response = api.remoteOperation(scope, request)
                if (!current() || refused(response)) return@launch
                if (response is ApiResult.Success) {
                    accepted()
                    receive(response.data)
                } else {
                    val error = response as? ApiResult.Error
                    rejected(error?.error ?: "failed", error?.code == 409)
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
            val observedAt = stampedAt(snapshot)
            fun receipt(operation: RemoteOperation?) = snapshot.operations
                .find { it.id == operation?.id && (it.status == "completed" || it.status == "failed") }
            val stopped = receipt(before.stopping)
            val steered = receipt(before.transport)
            mutable.value = before.copy(
                roster = snapshot,
                observedAtMs = observedAt,
                stopping = before.stopping.takeIf { stopped == null },
            )
            if (stopped?.status == "failed") fail(RemoteFailure(stopped.reason ?: "failed", everywhere = true))
            report(plan.observe(snapshot))
            changeRooms()
            plan.departures()?.let { (ended, destination) ->
                if (destination.id != snapshot.selfId) ended.forEach { completedMoves.tryEmit(RemoteMove(it, destination)) }
            }
            if (steered?.status == "failed") fail(RemoteFailure(steered.reason ?: "failed"))
            val inFlight = before.transport.takeIf { steered == null }
            val next = transportQueue.next(
                snapshot,
                settled = inFlight == null,
                failedId = steered?.takeIf { it.status == "failed" }?.id,
                held = holdsTransport(),
            )
            publishTransport(inFlight, next)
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
                realign()
                return true
            }
            stopCorrecting()
            if (running?.isActive == true && runningId == command.id) return true
            // A response can deliver the next stage before the next long poll.
            val previous = running
            runningId = command.id
            running = work.launch {
                previous?.join()
                if (!current() || !offered(command)) return@launch
                try {
                    answer(command, replies[command.id] ?: execute(command, snapshot, observedAt) ?: return@launch)
                } finally {
                    leaving.value = false
                }
            }
            return true
        }

        private suspend fun answer(command: RemoteCommand, response: RemoteResponse) {
            if (!current()) return
            fun abandon() {
                if (response.result != "started" || stopComes(response.sessionId)) return
                if (output.value?.session == response.sessionId) player?.exit?.invoke()
            }
            // Stop everywhere can withdraw a start in the moment its picture appears.
            if (!offered(command)) return abandon()
            replies[command.id] = response
            if (response.result == "started" && command.joinsGroup) joined = command.id
            if (replies.size > 64) replies.remove(replies.keys.first())
            val reply = api.remoteRespond(scope, response)
            if (!current() || refused(reply)) return
            when (reply) {
                is ApiResult.Success -> receive(reply.data)
                is ApiResult.Error -> if (reply.code == 404 || reply.code == 409) {
                    // The start was taken back meanwhile. The next snapshot says whether a stop goes with it.
                    if (reply.code == 404) awaitNextSnapshot()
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

        /**
         * The server took back a start after this screen had taken its stream. It asks for a proper
         * stop then, even of a player that still loads. Without one there is nothing to answer.
         */
        private fun stopComes(session: String?) = mutable.value.roster?.commands?.any {
            it.action == "stop" && it.sessionId != null && (session == null || it.sessionId == session)
        } == true

        private suspend fun awaitNextSnapshot() {
            val seen = mutable.value.roster
            wake.value++
            withTimeoutOrNull(SNAPSHOT_MS) { mutable.first { it.roster !== seen } }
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
                if (!plan.asked(cmd.operationId, snap.selfId) && base.platform == "android") {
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
                val asked = consent.remove(cmd.operationId)
                val allowed = base.platform != "android" || if (cmd.followsEpisode) cmd.operationId in following else asked
                if (!allowed) return failed
                // Nobody asked this TV whether it is free, so it says so now.
                if (cmd.action == "start" && cmd.operationAction == "add" && !asked && (player != null || !canOpen())) {
                    return RemoteResponse(cmd.id, "declined")
                }
                // The source can receive a restore while its navigation exit is still animating.
                if (cmd.action == "restore" && player != null) {
                    withTimeoutOrNull(2_000L) { output.first { it == null } }
                }
                val budget = cmd.startBudgetMs(nowMs()).coerceAtMost(START_BUDGET_MS)
                if (!current() || !live() || player != null || !canOpen() || budget <= 0) return failed
                fun leader() = groupLeader(cmd) ?: cmd.projectedPosition(snap.serverMs, nowMs())?.let { LeaderSample(it, cmd.paused) }
                // A player that joins opens ahead of the others and stands still until they arrive.
                val opening = leader()?.takeIf { cmd.joinsGroup }?.let {
                    val ahead = if (it.paused) 0.0 else timings.start + LeaderCue.START_MARGIN_SECONDS
                    start.copy(position = it.position + ahead, paused = true)
                } ?: start
                mutable.value = mutable.value.copy(starting = opening)
                val mounted = try {
                    opening.presentOrExit(output, exit = { if (offered(cmd) || !stopComes(output.value?.session)) player?.exit?.invoke() }) {
                        val began = SystemClock.elapsedRealtime()
                        open(opening)
                        withTimeoutOrNull(budget) {
                            val frame = mounted(opening, cmd)
                            if (frame == null || !opening.joining) return@withTimeoutOrNull frame
                            timings.learnStart((SystemClock.elapsedRealtime() - began) / 1_000.0)
                            join(opening, cmd, ::leader)
                        }?.takeIf { live() }
                    }
                } finally {
                    if (mutable.value.starting === opening) mutable.value = mutable.value.copy(starting = null)
                    if (retained?.second?.attempt == start.attempt &&
                        (output.value?.attempt != start.attempt || output.value?.playing != true)
                    ) retained = null
                }
                if (mounted == null) {
                    if (!offered(cmd) && stopComes(output.value?.session)) return null
                    // The source gets its video back once this player has let go of the stream.
                    withTimeoutOrNull(2_000L) { output.first { it?.attempt != start.attempt } }
                    return failed
                }
                drift.joined(SystemClock.elapsedRealtime())
                if (opening.joining) logSync("joined", leader())
                val (position, at) = read(mounted)
                return RemoteResponse(cmd.id, "started", position, at, mounted.session)
            }
            val owner = player ?: return failed
            cmd.executeAtMs?.let {
                withTimeoutOrNull((it - nowMs()).coerceIn(0, cmd.remainingMs(nowMs()))) { mutable.first { !offered(cmd) } }
            }
            // A player that still loads learns its session in a moment.
            if (cmd.action == "stop" && output.value?.session == null) {
                withTimeoutOrNull(cmd.remainingMs(nowMs())) {
                    combine(output, mutable) { frame, _ -> frame == null || frame.session != null || frame.failed || !offered(cmd) }.first { it }
                }
            }
            if (!current() || !live()) return failed
            val source = output.value ?: return failed
            // Autoplay got here first. Closing the player now would take away the episode the group is on.
            if (cmd.followsEpisode && (source.advancing || source.session != cmd.sessionId)) return null
            if (!source.playing && cmd.action != "stop" || owner !== player || source.session != cmd.sessionId ||
                source.content != cmd.contentId || source.file.toString() != cmd.fileId
            ) return failed
            when (cmd.action) {
                "play", "pause" -> owner.play(cmd.action == "play", cmd.id != matching)
                "seek" -> owner.seek(cmd.position?.takeIf { it.isFinite() && it >= 0 } ?: return failed, true)
                "yield", "stop" -> {
                    val session = source.session ?: return failed
                    val (here, at) = read(source)
                    lifecycle.reportPosition(here, source.duration, source.paused, session)
                    val autoAdvances = owner.autoAdvances()
                    leaving.value = true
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
                    return RemoteResponse(cmd.id, "ended", here, at, session)
                }
                else -> return failed
            }
            drift.commandApplied(SystemClock.elapsedRealtime())
            return RemoteResponse(cmd.id, "applied", sessionId = source.session)
        }

        /** Waits for the first picture, or for a player that is ready but shows none until it plays. */
        private suspend fun mounted(start: RemoteStart, cmd: RemoteCommand): RemoteOutput? {
            var attached = false
            var readySince: Long? = null
            while (offered(cmd)) {
                val frame = output.value
                if (frame?.attempt == start.attempt) attached = true
                if (attached && (frame?.attempt != start.attempt || frame.failed || frame.playing)) return frame
                val standing = start.joining && attached && frame?.session != null && player?.position?.invoke() != null &&
                    player?.ready?.invoke() == true
                readySince = if (standing) readySince ?: SystemClock.elapsedRealtime() else null
                if (readySince != null && SystemClock.elapsedRealtime() - readySince >= NO_PICTURE_MS) return frame
                withTimeoutOrNull(NO_PICTURE_MS / 4) {
                    combine(output, mutable) { now, _ -> now != frame || !offered(cmd) }.first { it }
                }
            }
            return null
        }

        /** Comes in beside the leader, and returns once the picture moves. */
        private suspend fun join(start: RemoteStart, cmd: RemoteCommand, leader: () -> LeaderSample?): RemoteOutput? {
            val owner = player ?: return null
            fun gone() = !offered(cmd) || player !== owner || output.value?.let { it.attempt != start.attempt || it.failed } != false
            // Somebody at this screen may press Play first. Then nothing holds it any longer.
            val cue = LeaderCue(owner, timings, SystemClock::elapsedRealtime) { if (output.value?.paused == false) null else leader() }
            fun go() {
                owner.start()
                owner.play(true, false)
            }
            while (cue.release(LeaderCue.START_SEEK_MARGIN_SECONDS, ::gone, ::go) == LeaderCue.End.LeaderPaused) {
                val frame = output.value ?: return null
                if (frame.playing) {
                    // Wait beside it. The server tells this screen when to play.
                    leader()?.let { if (abs((owner.position() ?: frame.position) - it.position) > MEET_SECONDS) cue.seekTo(it.position, ::gone) }
                    return output.value?.takeUnless { gone() }
                }
                // No picture to show for a pause yet. It comes in when the others go on.
                delay(NO_PICTURE_MS)
            }
            return output.first { gone() || it?.playing == true && !it.paused }?.takeUnless { gone() }
        }

        /** The screen a joining player comes in beside, from the roster, which keeps up with it. */
        private fun groupLeader(cmd: RemoteCommand): LeaderSample? {
            val roster = mutable.value.roster ?: return null
            val playing = roster.devices.filter {
                it.id != roster.selfId && it.sessionId != null && it.contentId == cmd.contentId && it.fileId == cmd.fileId
            }
            return (playing.find { it.name == cmd.sourceName } ?: playing.find { it.leader } ?: playing.firstOrNull())
                ?.let { sample(roster.leaderOf(it) ?: it) }
        }

        private fun sample(device: RemoteDevice) = LeaderSample(
            device.jumpPosition(0, SystemClock.elapsedRealtime() - mutable.value.observedAtMs), device.paused,
        )

        /**
         * When the server wrote [snapshot], on this device's own clock. A long poll itself is not
         * latency: the server stamps the snapshot as it leaves.
         */
        private fun stampedAt(snapshot: RemoteSnapshot): Long {
            val now = SystemClock.elapsedRealtime()
            val wallNow = System.currentTimeMillis()
            clock.checkContinuity(wallNow, now)
            val transit = clock.estimate.offsetMs?.let { wallNow + it - snapshot.serverMs } ?: 0
            return now - transit.coerceIn(0, MAX_TRANSIT_MS)
        }

        /** This player's own place in a group, when it follows another screen on the same title. */
        private fun followed(): Pair<RemoteDevice, RemoteDevice>? {
            val roster = mutable.value.roster ?: return null
            val here = roster.self?.takeIf { it.groupId != null && !it.leader } ?: return null
            val leader = roster.leaderOf(here) ?: return null
            val local = output.value?.takeIf { it.playing && it.session == here.sessionId } ?: return null
            if (leader.fileId != local.file.toString() || leader.contentId != local.content) return null
            return here to leader
        }

        /** [catchUpOnly] leaves Play and Pause alone, because only a new snapshot says something new about them. */
        private fun realign(catchUpOnly: Boolean = false) {
            val pair = followed()
            // It leads now, or left the group. Nothing may keep holding its picture.
            if (pair == null || asleep) {
                if (mutable.value.roster?.self?.leader == true) logSync("leads", null)
                // A nudge ends too: the leader keeps the usual speed.
                return stopCorrecting()
            }
            // This viewer switched the leader off. What it does last is not for the others.
            if (plan.leaderLeaves) return
            val (here, leader) = pair
            val local = output.value ?: return
            // The follower can acknowledge its scheduled pause before the leader reports it.
            if (transportQueue.requestedPlayback(here, leader) != null) return
            if (drift.commandSettling(SystemClock.elapsedRealtime())) return
            if (local.paused != leader.paused) {
                if (catchUpOnly) return
                stopCorrecting()
                player?.play?.invoke(!leader.paused, false)
            }
            // Another seek would discard the stream the server is preparing for the last one.
            if (correction?.isActive == true || local.buffering || player?.seeking?.invoke() == true) return
            if (transportQueue.requestedSeek(here, leader, mutable.value.transport, player?.unsettledSeek?.invoke()) != null) return
            val owner = player ?: return
            val lead = sample(leader)
            val step = drift.step(
                local.session, SystemClock.elapsedRealtime(), owner.position() ?: local.position, lead.position, lead.paused,
                local.duration, canNudge = owner.speeds != null && fixedSpeed != local.session,
            )
            logSync(step?.let { "correcting_${it.name.lowercase()}" } ?: "follows", lead)
            if (step == null) return
            correction = work.launch { correct(owner, step, local.session) }
        }

        private suspend fun correct(owner: RemotePlayer, step: DriftCorrection.Step, session: String?) {
            fun lead() = followed()?.let { sample(it.second) }
            val cue = LeaderCue(owner, timings, SystemClock::elapsedRealtime, ::lead)
            var measured = true
            try {
                when (step) {
                    DriftCorrection.Step.Meet -> lead()?.let { cue.seekTo(it.position) }
                    DriftCorrection.Step.Nudge -> if (!cue.nudge()) {
                        // Nothing was corrected. The next look uses pauses and seeks.
                        fixedSpeed = session
                        measured = false
                    }
                    DriftCorrection.Step.Hold, DriftCorrection.Step.SeekAhead -> withTimeoutOrNull(CORRECTION_MS) {
                        owner.hold(true)
                        if (step == DriftCorrection.Step.SeekAhead) {
                            lead()?.let { cue.seekAhead(it.position, DriftCorrection.SEEK_MARGIN_SECONDS) }
                        }
                        cue.release(DriftCorrection.SEEK_MARGIN_SECONDS) { owner.hold(false) }
                    }
                }
            } finally {
                owner.hold(false)
                if (measured) {
                    drift.corrected(SystemClock.elapsedRealtime())
                    // The server lets a TV lead once it reports that it has caught up.
                    wake.value++
                }
            }
        }

        /**
         * How well the screens match, for judging it on real devices. Two logs with synchronized
         * clocks also give the gap without trusting this device's own estimate of its leader.
         */
        private fun logSync(event: String, leader: LeaderSample?) {
            val now = SystemClock.elapsedRealtime()
            if (event == loggedEvent && now - loggedAt < LOG_MS) return
            val here = position() ?: return
            loggedEvent = event
            loggedAt = now
            fun ms(seconds: Double) = (seconds * 1_000).roundToLong()
            Log.i(
                TAG,
                "remote_sync event=$event at_ms=${System.currentTimeMillis()} position_ms=${ms(here)} " +
                    "gap_ms=${leader?.let { ms(here - it.position) }} paused=${output.value?.paused} start_ms=${ms(timings.start)} " +
                    "seek_ms=${ms(timings.seek)} release_ms=${ms(timings.release)} rtt_ms=${clock.estimate.rttMs}",
            )
        }

        private fun stopCorrecting() {
            correction?.cancel()
            correction = null
        }
    }

    private companion object {
        const val TAG = "RemoteDevices"
        const val START_BUDGET_MS = 85_000L
        const val FOLLOW_MS = 1_000L
        const val LOG_MS = 5_000L
        const val FAILURE_SHOWN_MS = 8_000L
        /** As long as the server remembers a group between two episodes. */
        const val EPISODE_GAP_MS = 20_000L
        const val SLEEP_ATTEMPTS = 3
        const val SLEEP_ATTEMPT_MS = 2_500L
        const val SLEEP_RETRY_MS = 500L
        const val STOP_TRIES = 6
        const val STOP_RETRY_MS = 500L
        /** Some sound paths show no picture until they play. A ready player waits this long for one. */
        const val NO_PICTURE_MS = 1_000L
        const val MEET_SECONDS = 0.1
        const val MAX_TRANSIT_MS = 2_000L
        const val SNAPSHOT_MS = 5_000L
        const val DEPARTURE_MS = 5_000L
        const val CORRECTION_MS = 20_000L
    }
}
