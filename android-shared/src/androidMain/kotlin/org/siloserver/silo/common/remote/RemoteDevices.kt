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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.player.AudioOutput
import org.siloserver.silo.common.player.AudioOutputPath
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
    /** The device took the sound away, for a call, another app or unplugged headphones. Nobody pressed Pause. */
    val interrupted: () -> Boolean = { false },
    /** Starts the picture this instant, ahead of [play], which also tells the screen. False when it was told to already. */
    val start: () -> Boolean = { false },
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
    /** This screen asks whether somebody still watches, and plays nothing more until they say so. */
    val asksIfWatching: () -> Boolean = { false },
    /** How the sound leaves this device. Null until it plays. */
    val audio: () -> AudioOutput? = { null },
    /** The TV changes its display mode. It shows black meanwhile, and its sound can stop. */
    val displaySettles: () -> Boolean = { false },
) {
    fun setSpeed(value: Double?) { speeds?.invoke(value) }

    /** Media3 plays a bitstream and tunneled sound at the usual speed, whatever it is asked. */
    val changesSpeed: Boolean
        get() = speeds != null && audio()?.let { it.path == AudioOutputPath.Pcm && !it.tunneled } != false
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
    /** The viewer asked for something here that is not carried out yet. */
    val unfinished get() = stopping != null || rooms.on != rooms.playing

    fun isPaused(source: RemoteDevice): Boolean =
        intent?.takeIf { it.sourceId == source.id && it.sessionId == source.sessionId }?.let { it.action == "pause" }
            ?: source.paused

    /** The start [attempt] belongs to still waits for the others to arrive. */
    fun isCueing(attempt: String?): Boolean = starting?.let { it.joining && it.attempt == attempt } == true

    /** Also while the player restarts [content] on a new session. */
    fun isGroupedOn(content: String?): Boolean =
        content != null && roster?.self?.let { it.contentId == content && it.groupId != null } == true

    fun isGrouped(session: String?): Boolean =
        session != null && roster?.self?.let { it.sessionId == session && it.groupId != null } == true
}

/** Screens the picker can switch: the free ones, and those of the playback it controls. */
fun RemoteSnapshot.rooms(state: RoomsState): List<RemoteDevice> =
    devices.filter { it.idle || it.id in state.playing || it.id in state.on }.distinctBy { it.id }

private val transportActions = setOf("play", "pause", "seek")
private val openingActions = setOf("offer", "start", "restore")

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

    /** Retires controls whose playback is gone. [held] keeps those for a playback waiting even though the last one [settled]. */
    fun next(
        roster: RemoteSnapshot,
        settled: Boolean,
        failedId: String? = null,
        held: (source: RemoteDevice) -> Boolean = { false },
    ): RemoteOperation? {
        if (items.isEmpty() && pendingPlayback == null && submittedSeek == null) return null
        pendingPlayback = if (settled) null else pendingPlayback?.readdressed(roster)
        submittedSeek = submittedSeek?.takeIf { it.command.id != failedId }?.readdressed(roster)
        val waiting = items.mapNotNull { it.readdressed(roster) }
        items.clear()
        items.addAll(waiting)
        if (!settled) return null
        val item = items.firstOrNull { !held(it.source) } ?: return null
        items.remove(item)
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
    /** True while this device should stay connected to see through what its viewer asked for. */
    val unfinished = mutable.map { it.unfinished }.distinctUntilChanged()
    private val output = MutableStateFlow<RemoteOutput?>(null)
    private var player: RemotePlayer? = null
    private var playerGeneration = -1L
    /** A player that was told to close and still fades out. */
    private var closing: RemotePlayer? = null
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
        closing = null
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
        val expected = if (previous?.paused == false) (now - lastNotice) / 1000.0 * owner.speed() else 0.0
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
        active.change { stop() }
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
            connection?.transportQueue?.requestedSeek(it, leader, current.transport, unsettledSeek())
        }
        return asked ?: leader.jumpPosition(0, SystemClock.elapsedRealtime() - current.observedAtMs)
    }

    /** This device's own player, which knows about a tap before the server does. */
    internal val playing: StateFlow<RemoteOutput?> get() = output

    /** The length of [source]'s file, when that plays here too. The server does not name it for other screens. */
    fun durationHere(source: RemoteDevice): Double? = output.value
        ?.takeIf { it.content == source.contentId && it.file?.toString() == source.fileId && it.duration > 0 }?.duration

    private fun unsettledSeek(): Double? = connection?.jumpedTo ?: player?.unsettledSeek?.invoke()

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
            if (!transport(now.session, "pause")) return sleepsAlone()
            withTimeoutOrNull(SLEEP_ATTEMPT_MS) {
                combine(output, mutable) { frame, state -> frame?.paused != false || state.intent == null }.first { it }
            }
            // The player reports a pause it was just told to make a moment later.
            delay(SLEEP_RETRY_MS)
        }
        val last = output.value ?: return false
        return last.paused || sleepsAlone()
    }

    /** Its group would resume it, now or once the roster shows a player that has just restarted. */
    private fun sleepsAlone(): Boolean {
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
        return connection?.transportQueue?.requestedSeek(self, source, current.transport, unsettledSeek()) ?: live
    }

    /** True when group ownership forbids executing this command on the local player alone. */
    fun transport(session: String?, action: String, position: Double? = null): Boolean {
        if (session == null) return false
        return routeGroupCommand(session, action, position) != null
    }

    /**
     * A second press can arrive before the player applies the first group command. On a screen that
     * lost its sound the press is for that screen: the others still play.
     */
    fun routeGroupToggle(session: String?, paused: Boolean): Boolean? {
        // During a call it plays by itself once the call ends, so the press is for the group.
        if (mutable.value.isGrouped(session) && player?.let { it.interrupted() && it.start() } == true) return true
        return routeGroupCommand(session, null) { self, source -> toggleAction(self, source, paused) }
    }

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
        /** Server time against this device's uptime. Unlike the wall clock, nobody sets that one. */
        private var clock = newClock()
        private fun newClock() = RoomClockEstimator(maxSamples = CLOCK_SAMPLES)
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
        private val gap = SteadyGap()
        private var correction: Job? = null
        private val standstill = Standstill()
        val jumpedTo get() = standstill.waitsAfter?.position
        private var landing: Job? = null
        /** What Stop everywhere is for, however long the server needs. It never stops anything else. */
        private var stoppedContent: String? = null
        private var askedAt = 0L
        /** Where the last shared Play or seek was meant to take the leader, in server time. */
        private var meant: Line? = null
        /** By then it has said where it is, and may well be where it was meant to be. */
        private var meantUntilMs = 0L
        /** The last look fell into a change of the display mode. */
        private var displaySettled = true
        /** True from the moment this player is told to stop until the server has its answer. */
        private val leaving = MutableStateFlow(false)
        private var loggedEvent = ""
        private var loggedAt = 0L
        /** The session whose sound path keeps its speed whatever is asked. */
        private var fixedSpeed: String? = null
        /** Changes of speed in a row that did nothing. One can be a busy moment. */
        private var idleNudges = 0
        /** The session of a player that asks whether somebody still watches, while its group went on without it. */
        private var leftBehind: String? = null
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
            clock = newClock()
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
                    settle()
                    val revision = mutable.value.roster?.revision ?: 0
                    val prompt = immediate || mutable.value.roster?.commands?.isNotEmpty() == true
                    val report = output.value?.takeIf { it.playing && it.session != leftBehind }?.let {
                        val (position, at) = read(it)
                        it.copy(position = position).presence(base).copy(sampledAtMs = at)
                    } ?: base
                    val request = report.copy(revision = revision, waitMs = if (immediate) 0 else 10_000)
                    val sent = SystemClock.elapsedRealtime()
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
                            val received = SystemClock.elapsedRealtime()
                            clock.record(sent, next.serverMs, next.serverMs, received, received)
                        }
                        if (!receive(next) || renewed) {
                            // Repeated rejected revisions or lease changes can return immediately.
                            delay(backoff)
                            backoff = (backoff * 2).coerceAtMost(15_000)
                            immediate = true
                            continue
                        }
                        if (next.commands.isNotEmpty()) delay(750)
                        else if (!immediate && next.revision == revision && SystemClock.elapsedRealtime() - sent < 500) delay(500)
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

        /** Ends a standstill that is over. False while the device keeps this player silent: then nothing may move it. */
        private fun settle(): Boolean {
            val now = SystemClock.elapsedRealtime()
            val owner = player
            val frame = output.value
            val leads = mutable.value.roster?.self?.leader == true
            val next = standstill.look(
                Place(
                    frame?.content, mutable.value.isGroupedOn(frame?.content), leads, paused = frame?.paused != false,
                    silent = owner?.interrupted?.invoke() == true, position(),
                ),
                now,
            )
            when (next) {
                Standstill.Next.Nothing -> Unit
                Standstill.Next.LetGo -> {
                    stopCorrecting()
                    owner?.hold?.invoke(false)
                }
                is Standstill.Next.CatchUp -> {
                    drift.joined(now)
                    gap.clear()
                    // The others follow a leader, so it goes back to where they are.
                    val target = next.line.at(now)
                    val here = owner?.position?.invoke()
                    if (leads && here != null && target - here > MISSED_SECONDS) owner.seek(target + timings.seek, false)
                }
            }
            if (standstill.silentLine == null) return true
            stopCorrecting()
            return false
        }

        private fun hold(owner: RemotePlayer, jump: Line? = null) {
            standstill.wait(jump)
            owner.hold(true)
        }

        private fun letGo(owner: RemotePlayer) {
            standstill.letGo()
            owner.hold(false)
        }

        /** A follower keeps comparing itself. The next snapshot can be a long poll away. */
        suspend fun keepUp() {
            while (current()) {
                delay(if (followed() == null) IDLE_LOOK_MS else LOOK_MS)
                val settled = player?.displaySettles?.invoke() != true
                // The others go by where this screen was before.
                if (settled && !displaySettled) wake.value++
                displaySettled = settled
                if (settle() && mutable.value.roster?.commands?.isEmpty() == true && running?.isActive != true) realign(catchUpOnly = true)
            }
        }

        /**
         * This player's position and when that was, in server time. An older server counts from when it
         * handles the request. It gets the position this player will have by then, and no time.
         */
        private fun read(frame: RemoteOutput): Pair<Double, Long?> {
            val now = SystemClock.elapsedRealtime()
            val offset = clock.estimate.offsetMs
            standstill.silentLine?.let { return it.at(now) to offset?.takeIf { sampleTime }?.plus(now) }
            val here = position()
            if (sampleTime && offset != null) {
                val age = if (here == null) now - lastNotice else 0
                return (here ?: frame.position) to now + offset - age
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
            dropStop()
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
            val names = failed.filter { !it.leaving }.mapNotNull { f -> mutable.value.roster?.devices?.find { it.id == f.room }?.name }
            val shown = mutable.value.failure?.takeIf { it.everywhere }?.skipped.orEmpty()
            fail(RemoteFailure(failed.first().reason, (shown + names).distinct(), everywhere = true))
        }

        fun submit(request: RemoteOperation) = send(request, ::forgetRefusal) { reason, _ -> fail(RemoteFailure(reason)) }

        fun stop() {
            val source = mutable.value.rooms.source ?: return
            stoppedContent = source.contentId
            stop(source, until = SystemClock.elapsedRealtime() + STOP_PATIENCE_MS)
        }

        /**
         * The server refuses to stop a title while it moves. The stop then waits, and goes to the screen
         * it arrives on.
         */
        private fun stop(source: RemoteDevice, until: Long) {
            val request = operation("stop_all", source)
            mutable.value = mutable.value.copy(stopping = request, failure = null)
            fun waits() = mutable.value.stopping?.id == request.id
            send(request) { reason, conflict ->
                if (!waits()) return@send
                if (!conflict && !plan.changing || SystemClock.elapsedRealtime() >= until) {
                    mutable.value = mutable.value.copy(stopping = null)
                    return@send fail(RemoteFailure(reason, everywhere = true))
                }
                work.launch {
                    delay(STOP_RETRY_MS)
                    // Between two screens there is nothing to stop yet.
                    withTimeoutOrNull(until - SystemClock.elapsedRealtime()) {
                        mutable.first { !waits() || it.rooms.playing.isNotEmpty() || !plan.changing }
                    }
                    if (!waits()) return@launch
                    val rooms = mutable.value.rooms
                    val playing = rooms.source?.takeIf { rooms.playing.isNotEmpty() && it.contentId == stoppedContent }
                    if (playing == null) mutable.value = mutable.value.copy(stopping = null) else stop(playing, until)
                }
            }
        }

        /** A stop that still waits gives way to a newer choice: another title, or a room to play in. */
        private fun dropStop() {
            val rooms = plan.state
            if (mutable.value.stopping == null || rooms.source?.contentId == stoppedContent && rooms.joining.isEmpty()) return
            mutable.value = mutable.value.copy(stopping = null)
        }

        /** True when the group owns this command, sent now or after the one before it. */
        fun steer(self: RemoteDevice, source: RemoteDevice, action: String, position: Double?): Boolean {
            if (!transportQueue.offer(self, source, action, position)) return false
            val current = mutable.value
            val roster = current.roster ?: return false
            val next = if (current.transport == null) transportQueue.next(roster, settled = true, held = ::holdsBack) else null
            publishTransport(current.transport, next)
            return true
        }

        /** A playback that is about to stop or to change its leader takes no other control. */
        private fun holdsBack(source: RemoteDevice): Boolean {
            val current = mutable.value
            return current.stopping != null && source.contentId == stoppedContent ||
                plan.leaderLeaves && source.contentId == current.rooms.source?.contentId
        }

        /** The control that was refused before has worked now. */
        private fun forgetRefusal() {
            if (mutable.value.failure?.everywhere == false) mutable.value = mutable.value.copy(failure = null)
        }

        private fun publishTransport(inFlight: RemoteOperation?, next: RemoteOperation?) {
            mutable.value = mutable.value.copy(transport = next ?: inFlight, intent = transportQueue.playbackIntent)
            if (next == null) return
            send(next, ::forgetRefusal) { reason, _ ->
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
                held = ::holdsBack,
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
                if (settle()) realign()
                return true
            }
            if (runningId != command.id) stopCorrecting()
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
            fun nowMs(): Long = clock.estimate.offsetMs?.let { offset -> SystemClock.elapsedRealtime() + offset }
                ?: (snap.serverMs + SystemClock.elapsedRealtime() - observedAt)
            fun live() = cmd.remainingMs(nowMs()) > 0 && offered(cmd)
            val failed = RemoteResponse(cmd.id, "failed")
            if (!live()) return failed
            // The last player here can still be on its way out: a room switched off and on again, or the
            // source of a move that comes back.
            if (player != null && (player === closing && cmd.action in openingActions || cmd.action == "restore")) {
                withTimeoutOrNull(CLOSING_MS) { output.first { player == null } }
            }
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
                val budget = cmd.startBudgetMs(nowMs()).coerceAtMost(START_BUDGET_MS)
                if (!current() || !live() || player != null || !canOpen() || budget <= 0) return failed
                val group = joinedScreens(cmd, snap)
                fun leader() = groupLeader(cmd, group) ?: cmd.projectedPosition(snap.serverMs, nowMs())?.let { LeaderSample(it, cmd.paused) }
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
            // A screen that needs a moment to move starts that much earlier. So does a follower that stopped a
            // little behind, and one that stopped a little ahead starts later.
            val early = if (cmd.action == "play") ((timings.resume + behindStoppedLeader(cmd)) * 1_000).roundToLong() else 0
            cmd.executeAtMs?.let {
                withTimeoutOrNull((it - early - nowMs()).coerceIn(0, cmd.remainingMs(nowMs()))) { mutable.first { !offered(cmd) } }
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
            settle()
            meant = cmd.executeAtMs?.let { at -> cmd.position?.let { Line(it, at) } }?.takeIf { !cmd.paused }
            meantUntilMs = (cmd.executeAtMs ?: 0) + if (cmd.action == "seek") LANDS_WITHIN_MS else STARTS_WITHIN_MS
            when (cmd.action) {
                "play" -> {
                    val from = owner.position().takeIf { source.paused && !owner.interrupted() }
                    val began = SystemClock.elapsedRealtime()
                    owner.play(true, cmd.id != matching)
                    if (from != null) work.launch { owner.startLag(from, began, SystemClock::elapsedRealtime)?.let(timings::learnResume) }
                }
                "pause" -> {
                    // It stands where it lost its sound. The others take their place from it.
                    standstill.silentLine?.let { owner.seek(cmd.position ?: it.at(SystemClock.elapsedRealtime()), false) }
                    standstill.paused()
                    owner.play(false, cmd.id != matching)
                }
                "seek" -> {
                    val target = cmd.position?.takeIf { it.isFinite() && it >= 0 } ?: return failed
                    val jump = Line(target, SystemClock.elapsedRealtime())
                    val silent = standstill.silentLine != null
                    val roomLeft = target + PARK_SECONDS + timings.seek < source.duration
                    standstill.jumped(jump)
                    if (!source.paused && !silent && followed() != null && roomLeft) park(owner, jump)
                    else owner.seek(target, true)
                }
                "yield", "stop" -> {
                    val session = source.session ?: return failed
                    if (cmd.followsEpisode && owner.asksIfWatching()) {
                        leftBehind = session
                        return failed
                    }
                    val (here, at) = read(source)
                    lifecycle.reportPosition(here, source.duration, source.paused, session)
                    val autoAdvances = owner.autoAdvances()
                    leaving.value = true
                    owner.play(false, false)
                    val stopped = lifecycle.stopForRemote(session)
                    if (owner === player && output.value?.session == session) {
                        closing = owner
                        owner.exit()
                    }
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
            landing?.cancel()
            landing = work.launch {
                if (snap.self?.leader == true) sayWhere(owner, cmd.position.takeIf { cmd.action == "seek" }, cmd.paused) else askWhere()
            }
            return RemoteResponse(cmd.id, "applied", sessionId = source.session)
        }

        /** Seconds this follower stopped before its leader. The command says where that one goes on. */
        private fun behindStoppedLeader(cmd: RemoteCommand): Double {
            if (followed() == null || output.value?.paused != true) return 0.0
            val behind = (cmd.position ?: return 0.0) - (position() ?: return 0.0)
            return behind.takeIf { abs(it) <= MAX_HEAD_START_SECONDS } ?: 0.0
        }

        /**
         * The server shows a leader exactly where it was meant to be until it says where it really is. That
         * exact place is hardly ever the real one.
         */
        private fun isMeantOnly(leader: RemoteDevice): Boolean {
            val line = meant ?: return false
            val serverMs = mutable.value.roster?.serverMs ?: return false
            return !leader.paused && serverMs < meantUntilMs &&
                abs(line.at(maxOf(serverMs, line.since)) - leader.position) < EXACT_SECONDS
        }

        /**
         * The others follow the line this leader was meant to take, until it says where it really is.
         * That is known once its picture stands still, or moves as fast as the clock.
         */
        private suspend fun sayWhere(owner: RemotePlayer, target: Double?, paused: Boolean) {
            withTimeoutOrNull(CORRECTION_MS) {
                while (true) {
                    if (owner.interrupted()) break
                    val from = owner.position()
                    val began = SystemClock.elapsedRealtime()
                    delay(SETTLED_MS)
                    val here = owner.position() ?: continue
                    val expected = if (paused) 0.0 else (SystemClock.elapsedRealtime() - began) / 1_000.0
                    val landed = target == null || abs(here - target) < LANDING_SECONDS
                    if (from != null && landed && owner.ready() && !owner.seeking() && abs(here - from - expected) < SETTLED_SECONDS) break
                }
            }
            wake.value++
        }

        /** The server does not wake a follower when its leader lands less than a second off. */
        private suspend fun askWhere() {
            for (wait in ASK_AGAIN_MS) {
                delay(wait)
                wake.value++
            }
        }

        /**
         * The others jump at the same moment and land at different ones. This follower stands still a
         * little further on, until its leader arrives there.
         */
        private fun park(owner: RemotePlayer, jump: Line) {
            val target = jump.position
            val expected = Line(target, jump.since + (timings.seek * 1_000).toLong())
            // Until the leader says where it landed, the server shows it where it was before, or where it was
            // meant to be. Then this screen reckons with its own time to land.
            fun lead() = followed()?.second?.let { leader ->
                val now = SystemClock.elapsedRealtime()
                val shown = sample(leader)
                val landed = !isMeantOnly(leader) && abs(jump.at(now) - shown.position) < LANDING_SECONDS
                if (shown.paused || landed) shown
                else LeaderSample(expected.at(now).coerceAtLeast(target), paused = false)
            }
            hold(owner, jump)
            owner.seek(target + PARK_SECONDS, true)
            correction = work.launch {
                val asking = launch {
                    while (true) {
                        delay(PARK_ASK_MS)
                        awaitNextSnapshot()
                    }
                }
                try {
                    withTimeoutOrNull(CORRECTION_MS) {
                        delay(LeaderCue.SEEK_ISSUED_MS)
                        while (owner.seeking() || !owner.ready()) delay(LOOK_MS)
                        LeaderCue(owner, timings, SystemClock::elapsedRealtime, ::lead)
                            .release(DriftCorrection.SEEK_MARGIN_SECONDS) { letGo(owner) }
                    }
                } finally {
                    asking.cancel()
                    letGo(owner)
                    gap.clear()
                }
            }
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

        /**
         * The screens a start joins, by ID. The command does not name their group, and another group can
         * play the same file. Both were written in the same moment, so the right one is where the command is.
         */
        private fun joinedScreens(cmd: RemoteCommand, snap: RemoteSnapshot): Set<String> {
            val position = cmd.position ?: return emptySet()
            fun away(group: List<RemoteDevice>) = abs((group.find { it.leader } ?: group.first()).position - position)
            val near = snap.devices.filter { it.id != snap.selfId && it.plays(cmd) }.groupBy { it.groupId ?: it.id }.values
                .filter { away(it) < SAME_PLAYBACK_SECONDS }
            val group = near.filter { group -> group.any { it.name == cmd.sourceName } }.minByOrNull(::away) ?: near.minByOrNull(::away)
            return group.orEmpty().mapTo(hashSetOf()) { it.id }
        }

        private fun RemoteDevice.plays(cmd: RemoteCommand) =
            sessionId != null && contentId == cmd.contentId && fileId == cmd.fileId

        /** The screen a joining player comes in beside, from the roster, which keeps up with it. */
        private fun groupLeader(cmd: RemoteCommand, group: Set<String>): LeaderSample? {
            val roster = mutable.value.roster ?: return null
            val playing = roster.devices.filter { it.id in group && it.plays(cmd) }
            return (playing.find { it.leader } ?: playing.firstOrNull())?.let { sample(roster.leaderOf(it) ?: it) }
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
            val transit = clock.estimate.offsetMs?.let { now + it - snapshot.serverMs } ?: 0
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
            val now = SystemClock.elapsedRealtime()
            if (local.paused != leader.paused) {
                gap.clear()
                if (catchUpOnly || drift.commandSettling(now)) return
                stopCorrecting()
                player?.play?.invoke(!leader.paused, false)
            }
            // Another seek would discard the stream the server is preparing for the last one.
            if (correction?.isActive == true || local.buffering || player?.seeking?.invoke() == true) return gap.clear()
            // Whatever that costs is put right once, when it is over.
            if (player?.displaySettles?.invoke() == true) {
                drift.joined(now)
                return gap.clear()
            }
            if (transportQueue.requestedSeek(here, leader, mutable.value.transport, unsettledSeek()) != null) return
            if (isMeantOnly(leader)) return gap.clear()
            val owner = player ?: return
            val lead = sample(leader)
            val behind = gap.add(lead.position - (owner.position() ?: local.position), now) ?: return
            val step = drift.step(
                local.session, now, behind, lead.position, lead.paused,
                local.duration, canNudge = owner.changesSpeed && fixedSpeed != local.session,
            )
            logSync(step?.let { "correcting_${it.name.lowercase()}" } ?: "follows", lead, step)
            if (step == null) {
                if (abs(behind) <= DriftCorrection.NUDGE_SECONDS) idleNudges = 0
                return
            }
            // The leader's line can be ten seconds old. Nothing moves before a new one confirms it.
            if (now - mutable.value.observedAtMs > RECENT_MS) {
                if (now - askedAt > RECENT_MS) {
                    askedAt = now
                    gap.renew()
                    wake.value++
                }
                return
            }
            correction = work.launch { correct(owner, step, behind, local.session) }
        }

        private suspend fun correct(owner: RemotePlayer, step: DriftCorrection.Step, behind: Double, session: String?) {
            fun lead() = followed()?.let { sample(it.second) }
            val cue = LeaderCue(owner, timings, SystemClock::elapsedRealtime, ::lead)
            var measured = true
            try {
                when (step) {
                    DriftCorrection.Step.Meet -> lead()?.let { cue.seekTo(it.position) }
                    DriftCorrection.Step.Nudge -> {
                        measured = cue.nudge(behind)
                        idleNudges = if (measured) 0 else idleNudges + 1
                        // From now on it is corrected by pauses and seeks.
                        if (idleNudges >= MAX_IDLE_NUDGES) fixedSpeed = session
                    }
                    DriftCorrection.Step.Hold -> withTimeoutOrNull(CORRECTION_MS) {
                        hold(owner)
                        // The player stops a little later than it is told to. Only then it shows where.
                        delay(STOPPED_MS)
                        cue.release(margin = null) { letGo(owner) }
                    }
                    DriftCorrection.Step.SeekAhead -> withTimeoutOrNull(CORRECTION_MS) {
                        hold(owner)
                        lead()?.let { cue.seekAhead(it.position, DriftCorrection.SEEK_MARGIN_SECONDS) }
                        cue.release(DriftCorrection.SEEK_MARGIN_SECONDS) { letGo(owner) }
                    }
                }
            } finally {
                letGo(owner)
                gap.clear()
                if (measured) {
                    drift.corrected(SystemClock.elapsedRealtime(), step)
                    // The server lets a TV lead once it reports that it has caught up.
                    wake.value++
                }
            }
        }

        /**
         * How well the screens match, for judging it on real devices. Two logs with synchronized
         * clocks also give the gap without trusting this device's own estimate of its leader.
         */
        private fun logSync(event: String, leader: LeaderSample?, step: DriftCorrection.Step? = null) {
            val now = SystemClock.elapsedRealtime()
            if (event == loggedEvent && now - loggedAt < LOG_MS) return
            val here = position() ?: return
            loggedEvent = event
            loggedAt = now
            fun ms(seconds: Double) = (seconds * 1_000).roundToLong()
            val path = when (step) {
                null -> "none"
                DriftCorrection.Step.Nudge -> "speed"
                DriftCorrection.Step.Hold -> "stop"
                DriftCorrection.Step.SeekAhead, DriftCorrection.Step.Meet -> "seek"
            }
            val sound = player?.audio?.invoke()
            Log.i(
                TAG,
                "remote_sync event=$event at_ms=${System.currentTimeMillis()} position_ms=${ms(here)} " +
                    "gap_ms=${leader?.let { ms(here - it.position) }} path=$path audio=${sound?.path?.name?.lowercase()} " +
                    "tunneled=${sound?.tunneled} display_settling=${player?.displaySettles?.invoke()} " +
                    "paused=${output.value?.paused} start_ms=${ms(timings.start)} " +
                    "seek_ms=${ms(timings.seek)} release_ms=${ms(timings.release)} resume_ms=${ms(timings.resume)} rtt_ms=${clock.estimate.rttMs}",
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
        const val CLOCK_SAMPLES = 40
        const val LOOK_MS = 100L
        const val IDLE_LOOK_MS = 1_000L
        const val LOG_MS = 5_000L
        const val FAILURE_SHOWN_MS = 8_000L
        /** As long as the server remembers a group between two episodes. */
        const val EPISODE_GAP_MS = 20_000L
        const val SLEEP_ATTEMPTS = 3
        const val SLEEP_ATTEMPT_MS = 2_500L
        const val SLEEP_RETRY_MS = 500L
        /** As long as a screen has to start. */
        const val STOP_PATIENCE_MS = 100_000L
        const val STOP_RETRY_MS = 500L
        /** Some sound paths show no picture until they play. A ready player waits this long for one. */
        const val NO_PICTURE_MS = 1_000L
        const val MEET_SECONDS = 0.1
        const val MISSED_SECONDS = 0.5
        /** Long enough for most leaders to land and say so. */
        const val PARK_SECONDS = 0.9
        const val PARK_ASK_MS = 300L
        const val EXACT_SECONDS = 0.005
        const val LANDS_WITHIN_MS = 6_000L
        const val STARTS_WITHIN_MS = 1_500L
        const val MAX_HEAD_START_SECONDS = 0.3
        const val LANDING_SECONDS = 2.0
        /** After each other: for a leader that lands at once, soon, and late. */
        val ASK_AGAIN_MS = listOf(700L, 1_300L, 3_000L)
        const val RECENT_MS = 1_000L
        const val STOPPED_MS = 100L
        const val MAX_IDLE_NUDGES = 3
        const val SETTLED_MS = 200L
        const val SETTLED_SECONDS = 0.05
        const val MAX_TRANSIT_MS = 2_000L
        const val SNAPSHOT_MS = 5_000L
        const val DEPARTURE_MS = 5_000L
        const val CLOSING_MS = 2_000L
        const val SAME_PLAYBACK_SECONDS = 5.0
        const val CORRECTION_MS = 20_000L
    }
}
