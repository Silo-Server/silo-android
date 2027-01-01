package org.siloserver.silo.common.remote

import android.os.SystemClock
import android.util.Log
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import org.siloserver.silo.cast.SiloCastPlaybackRequest
import org.siloserver.silo.common.player.AudioOutput
import org.siloserver.silo.common.player.AudioOutputPath
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.REMOTE_CHANNELS
import org.siloserver.silo.network.apiv2.REMOTE_DEVICES
import org.siloserver.silo.network.apiv2.REMOTE_DIRECT_START
import org.siloserver.silo.network.apiv2.REMOTE_GROUP
import org.siloserver.silo.network.apiv2.REMOTE_LAUNCH
import org.siloserver.silo.network.apiv2.REMOTE_MOVE
import org.siloserver.silo.network.apiv2.REMOTE_PLAYS_CHANNELS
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
    /** The film is over. The screen still says that it plays. */
    val ended: () -> Boolean = { false },
    /** The device took the sound away, for a call, another app or unplugged headphones. Nobody pressed Pause. */
    val interrupted: () -> Boolean = { false },
    /** The viewer can see it. Otherwise it may play on, but nothing here may start it or make it wait. */
    val visible: () -> Boolean = { true },
    /** Starts the picture this instant, ahead of [play], which also tells the screen. */
    val start: () -> Unit = {},
    /** Somebody pressed Play here after the sound was lost. False when it was not, or comes back by itself. */
    val regain: () -> Boolean = { false },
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

/** Also when they signed in anew since. */
private fun AuthScopeSnapshot.hasSameViewerAs(other: AuthScopeSnapshot) =
    serverId == other.serverId && accountId == other.accountId && profileId == other.profileId

/** The server says a screen cannot play the version the others play. */
internal const val VERSION_UNSUPPORTED = "version_unsupported"

/** Somebody at the other phone said no. */
internal const val DECLINED = "declined"

/** What a viewer asked for and did not get. */
data class RemoteFailure(
    val reason: String,
    /** Screens that did not start, by name. */
    val skipped: List<String> = emptyList(),
    /** Say so even after the picker or player that started it has closed. */
    val everywhere: Boolean = false,
    /** A channel did not come on. Playing on fewer screens is no way around that. */
    val channel: Boolean = false,
)

/** A channel change for every room of a playback, until the server settles it. */
data class RemoteTune(
    val operation: RemoteOperation,
    val channel: TvChannel,
    /** The channel it was asked on, and those asked for just before. The playback is the same on any of them. */
    val earlier: Set<String> = emptySet(),
) {
    /** While [source] still has the playback this was asked for. */
    fun isFor(source: RemoteDevice) = operation.sourceId == source.id &&
        (operation.sessionId == source.sessionId || names(source.channelId))

    /** The rooms are on [channelId] on their way. */
    fun names(channelId: String?) = channelId != null && (channelId == channel.id || channelId in earlier)
}

/** A title this device asked [device] to play. Its viewer may have to agree first. */
data class RemoteLaunch(val operation: RemoteOperation, val device: RemoteDevice)

/** This device ended [session] on another screen. The title goes on at [destination]. */
data class RemoteMove(val session: String, val destination: RemoteDevice)

data class RemoteState(
    val roster: RemoteSnapshot? = null,
    /** When the server wrote [roster], in elapsed realtime. */
    val observedAtMs: Long = 0,
    val move: Boolean = false,
    val group: Boolean = false,
    /** The server can start a title on a screen that only has the app open. */
    val launch: Boolean = false,
    /** The server knows TV channels. */
    val channels: Boolean = false,
    val invite: RemoteCommand? = null,
    /** Another device was asked to play something, and has not said yet whether it does. */
    val asking: RemoteLaunch? = null,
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
    val tuning: RemoteTune? = null,
    val failure: RemoteFailure? = null,
) {
    /** The viewer asked for something here that is not carried out yet. */
    val unfinished get() = stopping != null || asking != null || tuning != null || rooms.on != rooms.playing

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

/** Screens the picker can switch: the free ones that can play it, and those of the playback it controls. */
fun RemoteSnapshot.rooms(state: RoomsState): List<RemoteDevice> = devices.filter {
    it.idle && (it.channels || state.source?.channelId == null) || it.id in state.playing || it.id in state.on
}.distinctBy { it.id }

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
            leader.playingId == source.playingId &&
            (if (source.groupId != null) leader.groupId == source.groupId else leader.id == source.id)

        /** The same control for whichever screen leads that playback now. */
        fun readdressed(roster: RemoteSnapshot): Item? {
            if (!heldBy(roster.self)) return null
            val seen = if (source.groupId != null) source else roster.devices.find { it.id == source.id } ?: return null
            val leader = roster.leaderOf(seen)?.takeIf { it.playingId == source.playingId } ?: return null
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

    /** Forgets all that was asked of the playback [control] is for, and returns what of it was not sent yet. */
    fun drop(control: RemoteOperation): List<RemoteOperation> {
        val asked = (items + listOfNotNull(pendingPlayback, submittedSeek)).find { it.command.id == control.id } ?: return emptyList()
        fun Item.goesToo() = matches(asked.self, asked.source)
        pendingPlayback = pendingPlayback?.takeUnless { it.goesToo() }
        submittedSeek = submittedSeek?.takeUnless { it.goesToo() }
        val waited = items.filter { it.goesToo() }
        items.removeAll(waited)
        return waited.map { it.command }
    }

    /** [control] was sent, and its playback is still there. */
    fun hasSent(control: RemoteOperation) = listOfNotNull(pendingPlayback, submittedSeek).any { it.command.id == control.id }

    /** What was asked for and not sent yet, oldest first. */
    fun waiting(): List<RemoteOperation> = items.map { it.command }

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

/** Why a request came to nothing. [conflict] means the server is busy with another change: ask again. */
private class Refusal(val reason: String, val conflict: Boolean, val unreachable: Boolean)

/**
 * Stop everywhere is for this title on these screens, however long the server needs. It never stops
 * anything else. [changes] are the requests that can still bring the title to one of them.
 */
private class Ending(
    val content: String?,
    val rooms: Set<String>,
    val changes: Set<String>,
    val until: Long,
    /**
     * What each room played at that moment, or null when it had given the title up already. Started again
     * by a person, the same title is something else. Rooms it can still arrive in are not listed.
     */
    private val sessions: Map<String, String?>,
) {
    val stopped = mutableSetOf<String?>()

    /** The screens that lead what was to be stopped, wherever that went. */
    fun playing(roster: RemoteSnapshot): RemoteDevice? {
        val restored = roster.operations.any { it.id in changes && (it.reason == "restored" || it.reason == VERSION_UNSUPPORTED) }
        return roster.devices.filter {
            it.id in rooms && it.sessionId != null && it.playingId == content &&
                (it.id !in sessions || it.sessionId == sessions[it.id] || restored)
        }.mapNotNull(roster::leaderOf).firstOrNull { it.sessionId !in stopped }
    }

    /** The server refuses to stop a title while it moves, so it can take more than one. */
    var request: RemoteOperation? = null
}

/**
 * The group a start joins. The command does not name it, and its screens change while this one loads:
 * a TV that is there sooner takes the lead, and the first screen can be switched off. So it is
 * remembered by whoever is in it at the moment.
 */
private class Joining(private val cmd: RemoteCommand, private val writtenAtMs: Long) {
    private var screens = emptySet<String>()
    val found get() = screens.isNotEmpty()

    private fun away(group: List<RemoteDevice>, nowMs: Long): Double =
        cmd.projectedPosition(writtenAtMs, nowMs)?.let { abs(leads(group).position - it) } ?: Double.MAX_VALUE

    /** The screen to come in beside. */
    fun leader(roster: RemoteSnapshot): RemoteDevice? {
        val groups = roster.devices
            .filter { it.id != roster.selfId && it.sessionId != null && it.contentId == cmd.contentId && it.fileId == cmd.fileId }
            .groupBy { it.groupId ?: it.id }.values
        val group = groups.find { group -> group.any { it.id in screens } } ?: only(groups, roster.serverMs) ?: nearest(groups, roster.serverMs)
        val leader = group?.let(::leads) ?: return null
        screens = roster.devices.filter { it.id == leader.id || it.groupId != null && it.groupId == leader.groupId }.mapTo(hashSetOf()) { it.id }
        return leader
    }

    private fun leads(group: List<RemoteDevice>) = group.find { it.leader } ?: group.first()

    /**
     * Other groups can play the same file. The right one is where the command is, and plays or stands
     * still like it. Names are not unique.
     */
    private fun nearest(groups: Collection<List<RemoteDevice>>, nowMs: Long): List<RemoteDevice>? =
        groups.filter { away(it, nowMs) < SAME_PLAYBACK_SECONDS }
            .minWithOrNull(compareBy({ group -> group.none { it.name == cmd.sourceName } }, { leads(it).paused != cmd.paused }, { away(it, nowMs) }))

    /** With one group to choose from the command may be late, but not later than a start can be. */
    private fun only(groups: Collection<List<RemoteDevice>>, nowMs: Long): List<RemoteDevice>? =
        groups.singleOrNull()?.takeIf { !found && leads(it).paused == cmd.paused && away(it, nowMs) <= LATEST_SECONDS }

    private companion object {
        const val SAME_PLAYBACK_SECONDS = 5.0
        /** As long as the server waits for a start. */
        const val LATEST_SECONDS = 90.0
    }
}

/**
 * A `tune` that named [from]. The server goes on naming that until it hears what became of it, so a newer command
 * with this name is meant for this screen too. Not once its viewer has gone on to a channel outside [viewings].
 */
private class Tuned(val from: String, val viewings: Set<String>)

/**
 * What the server and this device have told each other, for one viewer. A break in the connection, or an activity
 * made anew, changes none of it.
 */
private class Exchange(val generation: Long) {
    var selfId: String? = null
    /** Of the last snapshot. The server ignores a report that is older than an answer it took. */
    var revision = 0L
    /** Answers about channels, by command. The server asks again until it has them. */
    val answers = linkedMapOf<String, RemoteResponse>()
    /** The operations this screen may start for, by its viewer's word or because it played before. */
    val consent = linkedSetOf<String>()
    /** The last `tune` taken here. */
    var lastTune: Tuned? = null
    /** This phone stopped for a channel change, and starts again without being asked, until then. */
    var returnsUntil = 0L
    /** What last went wrong for this viewer, and when. It can name their rooms. */
    var latestFailure: Pair<RemoteFailure, Long>? = null
    /** When this screen went, until it is back. */
    var goneSince: Long? = null
        private set

    /** The server may send a `start` that this screen would carry out without asking anybody. */
    val expectsStart get() = consent.isNotEmpty() || SystemClock.elapsedRealtime() < returnsUntil

    fun goes() { goneSince = SystemClock.elapsedRealtime() }

    /** An activity made anew goes on. An app that had really gone opens nothing by itself. */
    fun comesBack() {
        val since = goneSince ?: return
        goneSince = null
        if (SystemClock.elapsedRealtime() - since < REBUILT_WITHIN_MS) return
        consent.clear()
        returnsUntil = 0
    }

    /** The server knows this device by another ID now, and nothing of what was before. */
    fun restart() {
        selfId = null
        revision = 0
        answers.clear()
        consent.clear()
        lastTune = null
        returnsUntil = 0
    }

    fun agree(operation: String) {
        consent.add(operation)
        if (consent.size > 16) consent.remove(consent.first())
    }

    companion object {
        /** As long as an activity takes to be made anew, with some to spare. */
        const val REBUILT_WITHIN_MS = 2_000L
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
    private val answers: RemotePermissions = RemotePermissions(),
    private val releases: RemoteChannelReleases = NoReleases,
    /** Outlives the app's screens, for the last word to the server. */
    private val lasting: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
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
    private var channelPlayer: RemoteChannelPlayer? = null
    /** Whose channel it is. The next viewer's devices must not hear of it. */
    private var channelGeneration = -1L
    /** As [channelGeneration], for the last few viewings. Live TV can report one of them again after the viewer has changed. */
    private val viewers = LinkedHashMap<String, Long>(VIEWINGS_KEPT, 0.75f, true)
    private val shownChannel = MutableStateFlow<RemoteChannel?>(null)
    /**
     * [shownChannel] as the server hears of it. A viewing stays here until the server has confirmed that its streams
     * are free, also when the next one is on the screen already.
     */
    private val channel = MutableStateFlow<RemoteChannel?>(null)
    private val channelStarts = MutableStateFlow<RemoteChannelStart?>(null)
    /** A channel another device opens here, until Live TV takes it with [takeChannelStart]. */
    val channelStart = channelStarts.asStateFlow()
    private val wake = MutableStateFlow(0L)
    private var connection: Connection? = null
    private var exchange = Exchange(-1)
    /** The last word of the connection before, until it is said. A new connection for the same viewer speaks for itself. */
    private var farewell: Pair<AuthScopeSnapshot, Job>? = null
    private var answer: CompletableDeferred<RemoteAnswer>? = null
    private val remembered = MutableStateFlow(emptyList<RemotePermission>())
    /** Whose answers [remembered] holds. They can be read and taken back while Remote is out of reach. */
    private var answersOf: AuthScopeSnapshot? = null
    /** The devices this one no longer asks its viewer about, while it is connected. */
    val permissions = remembered.asStateFlow()
    private var lastNotice = 0L
    /** The player loads what it already played again, on the same session. The others still go by it. */
    private var reloads = false
    private var retained: Pair<Long, RemoteStart>? = null
    /**
     * This player was paused for itself although its group plays on: by a sleep timer, or by its viewer
     * while the server was out of reach. A restart on a new session stays asleep.
     */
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
        reloads = !sample.playing && sample.eligible && !sample.failed && !sample.advancing && sample.session != null &&
            previous?.session == sample.session && previous.content == sample.content && (previous.playing || reloads)
        if (sample.playing && !sample.paused) asleep = false
        // Somebody is still watching, so the others may know about this screen again.
        if (!owner.asksIfWatching()) connection?.showAgain()
        val now = SystemClock.elapsedRealtime()
        advancingSince = if (sample.advancing) advancingSince ?: now else null
        // One that stands still has not jumped.
        val stood = previous?.paused != false || sample.position == previous.position
        val expected = if (stood) 0.0 else (now - lastNotice) / 1000.0 * owner.speed()
        lastNotice = now
        if (previous == null || previous.session != sample.session || previous.playing != sample.playing ||
            previous.paused != sample.paused || previous.audio != sample.audio || previous.subtitle != sample.subtitle ||
            abs(sample.position - previous.position - expected) > 1.0
        ) wake.value++
    }

    fun attach(owner: RemoteChannelPlayer) { channelPlayer = owner }

    /** [viewing] belongs to who uses this device now, also when its picture comes after they left. */
    fun opens(viewing: String) { viewerOf(viewing) }

    private fun viewerOf(viewing: String): Long {
        val viewer = viewers.getOrPut(viewing) { identity.generation.value }
        if (viewers.size > VIEWINGS_KEPT) viewers.remove(viewers.keys.first())
        return viewer
    }

    /** [returns]: the screen is only built anew, and its channel plays on. */
    fun detach(owner: RemoteChannelPlayer, returns: Boolean = false) {
        if (channelPlayer !== owner) return
        if (!returns) report(owner, null)
        channelPlayer = null
    }

    /** [shown] is what has a picture, also while the next channel opens over it. Another viewer's is nobody's business here. */
    fun report(owner: RemoteChannelPlayer, shown: RemoteChannel?) {
        if (channelPlayer !== owner) return
        val now = shown?.takeIf { viewerOf(it.viewing) == identity.generation.value }
        if (shownChannel.value == now) return
        if (now != null) {
            channelGeneration = viewerOf(now.viewing)
            connection?.returnsNoMore()
        }
        shownChannel.value = now
        if (channel.value?.viewing == now?.viewing) {
            connection?.keeps()
        } else {
            connection?.forgetTransport()
            // Its stream is only free once the server has answered the stop.
            if (connection?.letGo() == true) return
            // The next connection goes on with that.
            if (channel.value?.let { releases.isOpen(it.viewing) } == true) return
        }
        channel.value = now
        wake.value++
    }

    /**
     * Ends the channel here while the login it plays under still counts: the next one could not stop its stream. The
     * other devices know by the time this returns.
     */
    suspend fun endChannel() {
        channelPlayer?.stop()
        val viewing = channel.value?.viewing ?: return
        awaitFreed(setOf(viewing))
        if (channel.value?.viewing == viewing) channel.value = null
        connection?.say()
    }

    /** Returns once the server has confirmed that no stream of [viewings] is left. [beforeTry] comes before each try. */
    private suspend fun awaitFreed(viewings: Set<String>, beforeTry: suspend () -> Unit = {}) {
        var wait = STOP_RETRY_MS
        while (true) {
            beforeTry()
            if (viewings.all { releases.released(it) }) return
            delay(wait)
            wait = (wait * 2).coerceAtMost(STOP_RETRY_MAX_MS)
        }
    }

    fun takeChannelStart(start: RemoteChannelStart) { channelStarts.compareAndSet(start, null) }

    fun confirm(id: String, reply: RemoteAnswer) {
        val invite = mutable.value.invite?.takeIf { it.id == id } ?: return
        if (answer?.complete(reply) != true || reply != RemoteAnswer.Always && reply != RemoteAnswer.Never) return
        val device = invite.requestedBy ?: return
        changeAnswers { answers.remember(it, RemotePermission(device, invite.requestedByName ?: device, allowed = reply == RemoteAnswer.Always)) }
    }

    /** The next request of [device] is put to the viewer again. */
    fun askAgain(device: String) = changeAnswers { answers.forget(it, device) }

    private fun changeAnswers(change: (AuthScopeSnapshot) -> Unit) {
        val scope = answersOf ?: return
        change(scope)
        remembered.value = answers.of(scope)
    }

    fun dismissFailure() {
        exchange.latestFailure = null
        mutable.value = mutable.value.copy(failure = null)
    }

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
        /** The app is on the screen, whatever plays there. */
        isVisible: () -> Boolean = { true },
        /** Brings Live TV to the screen, which takes [channelStart]. Null where there is none. */
        openChannels: (() -> Unit)? = null,
        open: (RemoteStart) -> Unit,
    ) {
        identity.generation.collectLatest { generation ->
            // A navigating player can outlive its profile and issue a final sample.
            // Never register it or a retained launch with the next viewer.
            if (generation != playerGeneration) output.value = null
            if (generation != channelGeneration) {
                shownChannel.value = null
                channel.value = null
            }
            if (generation != exchange.generation) exchange = Exchange(generation)
            exchange.comesBack()
            channelStarts.value = null
            if (retained?.first != generation) retained = null
            answersOf = null
            remembered.value = emptyList()
            // A transition publishes its generation before replacing credentials.
            identity.withCurrentGeneration(generation) { true } ?: return@collectLatest
            val scope = tokens.snapshotCurrentScope()?.takeIf {
                it.credentialGenerationId == null && !it.profileId.isNullOrBlank()
            } ?: return@collectLatest
            answersOf = scope
            remembered.value = answers.of(scope)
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
                        val channels = REMOTE_CHANNELS in caps.features && openChannels != null
                        val shown = if (channels) base.copy(features = base.features.orEmpty() + REMOTE_PLAYS_CHANNELS) else base
                        val active = Connection(this, scope, shown, canOpen, isVisible, open, openChannels.takeIf { channels }, sampleTime = REMOTE_SAMPLE_TIME in caps.features)
                        farewell?.let { (left, saying) -> if (left.hasSameViewerAs(scope)) saying.cancel() }
                        connection = active
                        active.resumeParting()
                        mutable.value = RemoteState(
                            move = REMOTE_MOVE in caps.features,
                            group = REMOTE_GROUP in caps.features,
                            launch = REMOTE_LAUNCH in caps.features,
                            channels = channels,
                        )
                        try {
                            val polling = launch { active.poll() }
                            val following = launch { active.keepUp() }
                            active.disabled.join()
                            polling.cancel()
                            following.cancel()
                        } finally {
                            val isOff = active.disabled.isCompleted && !active.disabled.isCancelled
                            active.close()
                            if (connection === active) {
                                connection = null
                                answer = null
                                if (!isOff) active.takeLeave()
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

    /** Nothing plays any more. What went wrong may be why, and the viewer has yet to read it where they are now. */
    internal fun closeEmptyPicker() {
        closePicker()
        // A channel that stopped here says so in its own place.
        if (channelPlayer?.viewing != null) return dismissFailure()
        val (failure, at) = exchange.latestFailure ?: return
        if (failure.everywhere && SystemClock.elapsedRealtime() - at < FAILURE_RECALLED_MS) connection?.fail(failure.copy())
    }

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

    /**
     * Starts [title] on a phone or tablet that has the app open. Whoever holds it is asked first. Its
     * subtitle is the server's number for it, not the place in the list of the film page.
     */
    fun launch(device: RemoteDevice, title: SiloCastPlaybackRequest) {
        val file = title.fileId ?: return
        connection?.launch(device, RemoteOperation(
            UUID.randomUUID().toString(), "launch", targetIds = listOf(device.id),
            position = title.resumePosition?.takeUnless { title.startFromBeginning } ?: 0.0,
            contentId = title.contentId, fileId = file.toString(),
            audioTrackId = title.audioTrackIndex?.takeIf { it >= 0 }?.let { "file:$file:audio:$it" },
            subtitleTrackId = title.subtitleTrackIndex?.takeIf { it >= 0 }?.let { "file:$file:subtitle:$it" },
            subtitlesOff = true.takeIf { title.subtitleTrackIndex == -1 },
        ))
    }

    /** As [launch], for a channel. */
    fun launch(device: RemoteDevice, channel: TvChannel) {
        connection?.launch(device, RemoteOperation(
            UUID.randomUUID().toString(), "launch", targetIds = listOf(device.id), channelId = channel.id,
        ))
    }

    /** Changes the channel in every room of the playback on [source]. The newest channel wins. */
    fun tune(source: RemoteDevice, channel: TvChannel) { connection?.tune(source, channel) }

    /**
     * As [tune], where the playback on [session] has several rooms. False where it is one screen's own matter.
     * [onChannel] is what that screen shows or opens.
     */
    fun tuneRooms(session: String?, onChannel: String?, channel: TvChannel): Boolean {
        val current = mutable.value
        val devices = current.roster?.devices
        if (session == null || devices == null || !current.channels) return false
        // The rooms are out of the group while they change channel. The playback is still theirs.
        val source = devices.find { it.sessionId == session && it.channelId != null }
            ?.takeIf { it.groupId != null || current.tuning?.isFor(it) == true }
            // Until they have, the server doesn't know the viewing that opens on the screen.
            ?: current.tuning?.takeIf { asked -> asked.names(onChannel) && devices.none { it.sessionId == session } }
                ?.let { asked -> devices.find { it.id == asked.operation.sourceId } }
            ?: return false
        tune(source, channel)
        return true
    }

    /** The channel that the rooms of the playback on [session] are changing to. */
    fun tuningTo(session: String?): String? = mutable.value.let { now ->
        now.tuning?.takeIf { asked -> now.roster?.devices.orEmpty().any { it.sessionId == session && asked.isFor(it) } }?.channel?.id
    }

    private fun operation(
        action: String, source: RemoteDevice? = null, targets: List<String>? = null, name: String? = null, groupId: String? = null,
    ) = RemoteOperation(UUID.randomUUID().toString(), action, source?.id, source?.sessionId, targets, name = name, groupId = groupId)

    /** The picker's Play or Pause for a whole group, whether or not this device plays in it. */
    fun toggle(source: RemoteDevice) {
        val here = playsAlone(source)
        val live = channelPlayer?.takeIf { source.groupId == null && channel.value?.viewing == source.sessionId }
        if (here != null) here.play(output.value?.paused == true, true)
        else if (live != null) live.setPlaying(channel.value?.paused == true)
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
    internal val playingChannel: StateFlow<RemoteChannel?> get() = channel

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
        if (mutable.value.isGrouped(session) && player?.regain?.invoke() == true) return true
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
        val isVisible: () -> Boolean,
        val open: (RemoteStart) -> Unit,
        val openChannels: (() -> Unit)?,
        val sampleTime: Boolean,
    ) {
        // Retire work for a former lease without cancelling the foreground sync loop.
        private val work = CoroutineScope(jobs.coroutineContext + Job(jobs.coroutineContext[Job]))
        /** Server time against this device's uptime. Unlike the wall clock, nobody sets that one. */
        private var clock = newClock()
        private fun newClock() = RoomClockEstimator(maxSamples = CLOCK_SAMPLES)
        private val replies = linkedMapOf<String, RemoteResponse>()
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
        private val endings = mutableListOf<Ending>()
        private var askedAt = 0L
        /** The line of the screen this one goes by. */
        private val line = LeaderLine()
        private var tracked: RemoteDevice? = null
        private var steadying: Job? = null
        private var joining: Joining? = null
        /** Where the last shared Play or seek was meant to take the leader, in server time. */
        private var meant: Line? = null
        /** By then it has said where it is, and may well be where it was meant to be. */
        private var meantUntilMs = 0L
        private val reports = Reports()
        /** Extra reports that are still on their way. */
        private var telling = 0
        private var timedAt = 0L
        private var wasVisible = true
        /** A Pause is coming, so a picture that waits for its leader keeps standing until then. */
        private var pauseComes = false
        /** The commands this player was told to stop by, until the server has the answer. */
        private val leaving = MutableStateFlow(emptySet<String>())
        private var loggedEvent = ""
        private var loggedAt = 0L
        /** The session whose sound path keeps its speed whatever is asked. */
        private var fixedSpeed: String? = null
        /** Changes of speed in a row that did nothing, and the session they were for. One can be a busy moment. */
        private var idleNudges = 0
        private var nudged: String? = null
        /** The session of a player that asks whether somebody still watches, while its group went on without it. */
        private var leftBehind: String? = null
        private var running: Job? = null
        private var runningId: String? = null
        /** Answers on their way to the server, which can take longer than the next command may wait. */
        private val delivering = mutableMapOf<String, Job>()
        /** The channel a command opens here. */
        private var opening: RemoteChannelStart? = null
        private var parting: Job? = null
        /** Something else plays here now. */
        fun returnsNoMore() { exchange.returnsUntil = 0 }
        /** The viewing the server does not take: this profile can no longer see its channel. */
        private var refusedViewing: String? = null
        private var tuneRetry: Job? = null

        private suspend fun current(): Boolean {
            currentCoroutineContext().ensureActive()
            return connection === this && scope.isSameIdentityAs(tokens.snapshotCurrentScope())
        }

        private fun renewLease() {
            work.coroutineContext.cancelChildren()
            running = null
            runningId = null
            delivering.clear()
            leaving.value = emptySet()
            parting = null
            exchange.restart()
            answer?.cancel()
            answer = null
            replies.clear()
            following.clear()
            joined = null
            matching = null
            stopKeeping()
            transportQueue.clear()
            endings.clear()
            plan.clear()
            clock = newClock()
            val before = mutable.value
            mutable.value = RemoteState(move = before.move, group = before.group, launch = before.launch, channels = before.channels)
            resumeParting()
        }

        /** A channel was left before this connection, and the server has yet to confirm its stop. */
        fun resumeParting() {
            if (channel.value?.viewing != shownChannel.value?.viewing) letGo()
        }

        fun close() {
            stopKeeping()
            work.coroutineContext[Job]?.cancel()
            disabled.cancel()
        }

        /**
         * The app goes, or another viewer comes: this screen plays nothing, and carries out nothing it was asked for.
         * Without this the server counts on it until its lease runs out, and the other rooms wait.
         */
        fun takeLeave() {
            val left = exchange
            val told = channel.value?.viewing
            val unanswered = mutable.value.roster?.commands.orEmpty().filter { it.channelId != null }
            // After the `stop` of a channel change comes a `start`.
            val startComes = playedHere() == null && (left.expectsStart || unanswered.any { it.action == "stop" && it.operationAction == "tune" })
            if (told == null && unanswered.isEmpty() && !startComes) return
            val viewings = setOfNotNull(told, opening?.viewing)
            left.goes()
            farewell = scope to lasting.launch {
                val freed = withTimeoutOrNull(STOP_ANSWER_MS) { awaitFreed(viewings) } != null
                withTimeoutOrNull(FAREWELL_MS) {
                    for (command in unanswered) {
                        val answer = left.answers[command.id]?.takeIf(::stillHolds) ?: lastAnswer(command, over = if (freed) viewings else emptySet())
                        left.answers[command.id] = answer
                        (api.remoteRespond(scope, answer) as? ApiResult.Success)?.let { left.revision = it.data.revision }
                    }
                    if (!freed) return@withTimeoutOrNull
                    if (exchange === left && channel.value?.viewing == told) channel.value = null
                    api.remoteSync(scope, base.copy(revision = left.revision, waitMs = 0))
                    if (startComes) refuseStarts(left)
                }
            }
        }

        /** The app has gone between the `stop` and the `start` of a channel change, and the other rooms wait for its answer. */
        private suspend fun refuseStarts(left: Exchange) {
            delay(Exchange.REBUILT_WITHIN_MS)
            // An activity made anew carries out the start.
            if (left.goneSince == null) return
            while (true) {
                val result = api.remoteSync(scope, base.copy(revision = left.revision, waitMs = FAREWELL_MS.toInt()))
                if (result !is ApiResult.Success) {
                    delay(UNREACHED_MS)
                    continue
                }
                left.revision = result.data.revision
                for (command in result.data.commands.filter { it.action == "start" || it.action == "restore" }) {
                    val answer = left.answers.getOrPut(command.id) { RemoteResponse(command.id, "failed") }
                    (api.remoteRespond(scope, answer) as? ApiResult.Success)?.let { left.revision = it.data.revision }
                }
            }
        }

        /** What was answered before this screen went. It starts nothing any more, and what it started has gone with it. */
        private fun stillHolds(given: RemoteResponse): Boolean =
            given.result != "ready" && (given.result != "started" || given.sessionId == shownChannel.value?.viewing)

        /** Nothing that was still asked for happens any more, except that the channels in [over] have ended. */
        private fun lastAnswer(command: RemoteCommand, over: Set<String>): RemoteResponse {
            val stops = command.action == "stop" || command.action == "yield"
            return if (stops && command.sessionId in over) RemoteResponse(command.id, "ended", sessionId = command.sessionId)
            else RemoteResponse(command.id, "failed")
        }

        fun forgetTransport() {
            transportQueue.clear()
            mutable.value = mutable.value.copy(intent = null)
        }

        fun fail(failure: RemoteFailure) {
            exchange.latestFailure = failure to SystemClock.elapsedRealtime()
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
            withTimeoutOrNull(DEPARTURE_MS) { leaving.first { it.isEmpty() } }
        }

        suspend fun poll() {
            wake.collectLatest {
                // The server answers at once while it waits for this device to carry something out.
                var immediate = true
                var backoff = 1_000L
                while (current()) {
                    awaitNextEpisode()
                    awaitDeparture()
                    // The next question comes in a moment. A long one would only be cut off by it.
                    if (!immediate && steadying?.isActive == true) delay(ASK_MS * 2)
                    settle()
                    val revision = exchange.revision
                    val prompt = immediate || mutable.value.roster?.commands?.isNotEmpty() == true
                    val request = presence().copy(revision = revision, waitMs = if (immediate) 0 else if (tracked == null) 10_000 else FOLLOW_WAIT_MS)
                    val sent = SystemClock.elapsedRealtime()
                    val result = api.remoteSync(scope, request)
                    if (!current()) return@collectLatest
                    if (result is ApiResult.Success) {
                        val next = result.data
                        // Only the current sync request can renew a lease. An old operation
                        // response must never switch this connection back to a retired id.
                        val former = exchange.selfId
                        val renewed = former != null && next.selfId.isNotBlank() && former != next.selfId
                        if (renewed) renewLease()
                        if (prompt) record(sent, next)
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
                        immediate = true
                        if (retired(result) || hidden(result, request)) continue
                        delay(backoff)
                        backoff = (backoff * 2).coerceAtMost(15_000)
                    }
                }
            }
        }

        /** Slow answers say little about the server's clock. A busy moment must not push out the fast ones. */
        private fun record(sent: Long, answer: RemoteSnapshot) {
            val received = SystemClock.elapsedRealtime()
            val best = clock.estimate.rttMs
            if (best != null && received - sent > best + SLOWER_MS && received - timedAt < SLOW_SAMPLE_MS) return
            timedAt = received
            clock.record(sent, answer.serverMs, answer.serverMs, received, received)
        }

        private fun presence(): RemotePresence {
            channel.value?.takeIf { playedHere() == null && openChannels != null && it.viewing != refusedViewing }
                ?.let { return it.presence(base) }
            val frame = playedHere()?.takeIf { it.session != leftBehind } ?: return base
            val report = reports.next(read(frame))
            // A stream can end before the length it promises. The others go by that length.
            val position = if (report.playing || frame.paused) report.position else maxOf(report.position, frame.duration)
            return frame.copy(position = position, paused = !report.playing).presence(base).copy(sampledAtMs = report.serverMs)
        }

        /** What plays here, also while it has no picture for a moment. */
        private fun playedHere(): RemoteOutput? = output.value?.let { if (reloads) it.copy(presented = true, buffering = true) else it }?.takeIf { it.playing }

        /** The server has closed the session that is loading again. It hears of the next one. */
        private fun retired(result: ApiResult<*>): Boolean {
            if (!reloads || (result as? ApiResult.Error)?.code != 409) return false
            reloads = false
            return true
        }

        /** A channel can be taken from a profile while it plays. This screen is free to the others then. */
        private fun hidden(result: ApiResult<*>, sent: RemotePresence): Boolean {
            if (sent.channelId == null || (result as? ApiResult.Error)?.code != 404) return false
            refusedViewing = sent.sessionId
            return true
        }

        /** The server hears of what is on the screen now once it has confirmed the end of the viewing before. */
        fun letGo(): Boolean {
            val last = channel.value?.viewing ?: return false
            if (parting?.isActive == true) return true
            parting = work.launch {
                val since = SystemClock.elapsedRealtime()
                val freed = launch { awaitFreed(setOf(last)) }
                // A new channel can't stay a secret for as long as a stream that may still be taken.
                fun patience() = if (shownChannel.value != null) STOP_ANSWER_MS else STOP_GIVEN_UP_MS
                while (freed.isActive && SystemClock.elapsedRealtime() - since < patience()) withTimeoutOrNull(LOOK_MS) { freed.join() }
                freed.cancel()
                if (channel.value?.viewing == last) hearOfShown()
            }
            return true
        }

        /** The channel is back on the screen. */
        fun keeps() { parting?.cancel() }

        private fun hearOfShown() {
            channel.value = shownChannel.value
            wake.value++
        }

        /** Says once how this screen is now. */
        suspend fun say() { api.remoteSync(scope, presence().copy(revision = exchange.revision, waitMs = 0)) }

        fun showAgain() {
            if (leftBehind == null) return
            leftBehind = null
            wake.value++
        }

        /** Others go by what this screen said last, and that no longer holds: it stalled, landed or jumped. */
        private fun owesReport(): Boolean {
            val owner = player ?: return false
            val frame = playedHere()?.takeIf { leaving.value.isEmpty() } ?: return false
            val roster = mutable.value.roster ?: return false
            val self = roster.self?.takeIf { it.sessionId == frame.session } ?: return false
            val leads = self.groupId != null && self.leader
            // Alone, only a room that is about to join goes by it.
            if (!leads && (self.groupId != null || roster.devices.size < 2 || owner.speed() != 1.0)) return false
            val tolerance = if (!leads) ALONE_SECONDS else if (frame.paused) STILL_SECONDS else TOLD_SECONDS
            return reports.due(read(frame), tolerance, busy = telling > 0, loads = frame.loads())
        }

        /**
         * Says where this screen is without waiting for the answer to the last report. On a slow network
         * a leader that loads would go quiet otherwise, and the others would take it for one that plays.
         */
        private fun tell() {
            if (telling >= MAX_TELLING) return
            telling++
            work.launch {
                try {
                    val sent = SystemClock.elapsedRealtime()
                    val result = api.remoteSync(scope, presence().copy(revision = exchange.revision, waitMs = 0))
                    if (!current() || refused(result)) return@launch
                    if (retired(result)) wake.value++
                    // Out of reach, there is no point in asking five times a second.
                    if (result !is ApiResult.Success) return@launch delay(UNREACHED_MS)
                    record(sent, result.data)
                    receive(result.data)
                } finally {
                    telling--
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
            if (pauseComes) return
            standstill.letGo()
            owner.hold(false)
        }

        /** The Pause is here, or does not come after all. */
        private fun stopKeeping() {
            if (!pauseComes) return
            pauseComes = false
            player?.let(::letGo)
        }

        /** A follower keeps comparing itself, and a leader keeps its word. The next snapshot can be a long poll away. */
        suspend fun keepUp() {
            while (current()) {
                val plays = output.value?.playing == true
                delay(if (mutable.value.roster?.self?.groupId != null) LOOK_MS else if (plays) ALONE_LOOK_MS else IDLE_LOOK_MS)
                val visible = player?.visible?.invoke() != false
                // It was left alone out of sight. A new snapshot says what it missed.
                if (visible && !wasVisible) wake.value++
                wasVisible = visible
                if (settle() && mutable.value.roster?.commands?.isEmpty() == true && running?.isActive != true) realign(catchUpOnly = true)
                if (owesReport()) tell()
            }
        }

        /**
         * This player's position and when that was. An older server counts from when it handles the
         * request. It gets the position this player will have by then, and no time.
         */
        private fun read(frame: RemoteOutput): Report {
            val now = SystemClock.elapsedRealtime()
            val offset = clock.estimate.offsetMs?.takeIf { sampleTime }
            // Nobody paused it, but it plays nothing more.
            val over = standstill.silentLine == null && player?.ended?.invoke() == true
            fun report(position: Double, age: Long = 0) = Report(position, now - age, offset?.plus(now - age), playing = !frame.paused && !over)
            standstill.silentLine?.let { return report(it.at(now)) }
            val here = place()
            val stands = frame.paused || over || frame.loads()
            if (offset != null) return report(here ?: frame.position, age = if (here == null && !stands) now - lastNotice else 0)
            val underWay = if (stands) 0.0 else (clock.estimate.rttMs ?: 0) / 2_000.0
            return report(if (here == null) frame.position else here + underWay)
        }

        /** It is on its way to a picture that moves. */
        private fun RemoteOutput.loads() = buffering || player?.let { it.seeking() || !it.ready() && !it.ended() } == true

        /** Where the picture is. The player's own reports are up to half a second old. */
        private fun position(): Double? = player?.position?.invoke()?.takeIf { output.value?.session != null }

        /** Where the picture is or is being sent. The old place says nothing while the server prepares another stream. */
        private fun place(): Double? {
            val here = position()
            val target = player?.unsettledSeek?.invoke() ?: return here
            return here?.takeIf { abs(it - target) < LANDING_SECONDS } ?: target
        }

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
                send(request, { plan.accepted(request.id) }) { refusal ->
                    report(plan.rejected(request.id, refusal.conflict, refusal.reason))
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

        fun submit(request: RemoteOperation) = send(request, ::forgetRefusal) { fail(RemoteFailure(it.reason)) }

        fun launch(device: RemoteDevice, request: RemoteOperation) {
            mutable.value = mutable.value.copy(asking = RemoteLaunch(request, device), failure = null)
            sendLaunch(request, giveUpAt = SystemClock.elapsedRealtime() + LAUNCH_RETRY_MS)
        }

        /** Without an answer the server may have it all the same. It takes a request it knows only once, so ask again. */
        private fun sendLaunch(request: RemoteOperation, giveUpAt: Long) {
            send(request) {
                if (!it.unreachable || SystemClock.elapsedRealtime() >= giveUpAt) return@send notLaunched(request, it.reason)
                work.launch {
                    delay(LAUNCH_RETRY_EVERY_MS)
                    if (current() && mutable.value.asking?.operation?.id == request.id) sendLaunch(request, giveUpAt)
                }
            }
        }

        /** Nothing here shows the phone that was asked, so it has to be named. */
        private fun notLaunched(request: RemoteOperation, reason: String) {
            val asked = mutable.value.asking?.takeIf { it.operation.id == request.id } ?: return
            mutable.value = mutable.value.copy(asking = null)
            fail(RemoteFailure(reason, listOf(asked.device.name), everywhere = true, channel = asked.operation.channelId != null))
        }

        /** The phone plays, so this one can control it from here on. */
        private fun launched(asked: RemoteLaunch) {
            mutable.value = mutable.value.copy(asking = null)
            // Unless its viewer has gone on to something else.
            val session = mutable.value.roster?.devices
                ?.find { it.id == asked.device.id && it.playingId == asked.operation.playingId }?.sessionId
            // The picker controls one playback at a time. It must not drop rooms that still change on another.
            val settled = mutable.value.rooms.let { it.on == it.playing && !it.moving }
            if (session != null && player == null && !pickerOpen.value && settled) openPicker(session)
        }

        fun tune(source: RemoteDevice, channel: TvChannel) {
            tuneRetry?.cancel()
            val before = mutable.value.tuning?.takeIf { it.isFor(source) }
            // Out of the group while they change channel, they still belong together.
            val rooms = mutable.value.roster?.roomsWith(source).orEmpty() + if (before != null) plan.tuned else emptySet()
            // The picker may be for another playback, which goes on as it is.
            if (mutable.value.rooms.source?.let { it.id in rooms } != false) forgetTransport()
            val request = RemoteOperation(UUID.randomUUID().toString(), "tune", source.id, source.sessionId, channelId = channel.id)
            dismissFailure()
            plan.tunes(request.id, rooms)
            val earlier = before?.earlier.orEmpty() + setOfNotNull(before?.channel?.id, source.channelId)
            mutable.value = mutable.value.copy(tuning = RemoteTune(request, channel, earlier))
            sendTune(request, giveUpAt = SystemClock.elapsedRealtime() + TUNE_PATIENCE_MS)
        }

        /** A 409 means that the source has just gone on to another viewing. The next snapshot names it. */
        private fun sendTune(request: RemoteOperation, giveUpAt: Long) {
            fun wanted() = mutable.value.tuning?.operation?.id == request.id
            send(request) { refusal ->
                if (!wanted()) return@send
                if (!refusal.conflict || SystemClock.elapsedRealtime() >= giveUpAt) return@send tuned(RemoteFailure(refusal.reason, everywhere = true))
                tuneRetry = work.launch {
                    delay(STOP_RETRY_MS)
                    awaitNextSnapshot()
                    val source = mutable.value.roster?.devices?.find { it.id == request.sourceId && it.channelId != null }
                    if (!wanted()) return@launch
                    if (source == null) return@launch tuned(RemoteFailure(refusal.reason, everywhere = true))
                    val again = request.copy(id = UUID.randomUUID().toString(), sessionId = source.sessionId)
                    plan.tunes(again.id, plan.tuned)
                    mutable.value = mutable.value.let { it.copy(tuning = it.tuning?.copy(operation = again)) }
                    sendTune(again, giveUpAt)
                }
            }
        }

        private fun tuned(failure: RemoteFailure?) {
            plan.tunes(null, emptySet())
            mutable.value = mutable.value.copy(tuning = null)
            if (failure != null) fail(failure.copy(channel = true))
        }

        fun stop() {
            val rooms = plan.state
            val source = rooms.source ?: return
            val moves = plan.underWay
            val involved = rooms.playing + source.id + moves.keys
            val asked = Ending(
                source.playingId, involved, moves.values.toSet(),
                until = SystemClock.elapsedRealtime() + STOP_PATIENCE_MS,
                sessions = (involved - plan.arriving).associateWith { room -> mutable.value.roster?.devices?.find { it.id == room }?.sessionId },
            )
            dismissFailure()
            endings.removeAll { it.content == asked.content }
            endings += asked
            stop(source, asked)
        }

        /** While the title is between two screens the stop waits, and goes to the one it arrives on, whatever the viewer controls by then. */
        private fun stop(source: RemoteDevice, asked: Ending) {
            val request = operation("stop_all", source)
            asked.request = request
            showStopping()
            fun waits() = asked in endings && asked.request === request
            send(request) { refusal ->
                if (!waits()) return@send
                if (!refusal.conflict && !asked.moves() || SystemClock.elapsedRealtime() >= asked.until) {
                    endings -= asked
                    showStopping()
                    return@send fail(RemoteFailure(refusal.reason, everywhere = true))
                }
                work.launch {
                    delay(STOP_RETRY_MS)
                    // Between two screens there is nothing to stop yet.
                    withTimeoutOrNull(asked.until - SystemClock.elapsedRealtime()) {
                        mutable.first { !waits() || it.roster?.let(asked::playing) != null || !asked.moves() }
                    }
                    if (!waits()) return@launch
                    mutable.value.roster?.let(asked::playing)?.let { return@launch stop(it, asked) }
                    endings -= asked
                    showStopping()
                    // Without a move its stream has only just started again. The viewer has to press once more.
                    val playsOn = mutable.value.roster?.devices?.any { it.id in asked.rooms && it.sessionId != null && it.playingId == asked.content }
                    if (asked.changes.isEmpty() && playsOn == true) fail(RemoteFailure(refusal.reason, everywhere = true))
                }
            }
        }

        private fun showStopping() { mutable.value = mutable.value.copy(stopping = endings.lastOrNull()?.request) }

        /** It may still arrive on another screen. */
        private fun Ending.moves(): Boolean = plan.underWay.values.any { it in changes } ||
            mutable.value.roster?.operations?.any { it.id in changes && it.status == "pending" } == true

        /** A stop that still waits gives way to a room the viewer switches on for the same title. */
        private fun dropStop() {
            val rooms = plan.state
            if (rooms.joining.isNotEmpty() && endings.removeAll { it.content == rooms.source?.playingId }) showStopping()
        }

        /** True when the group owns this command, sent now or after the one before it. */
        fun steer(self: RemoteDevice, source: RemoteDevice, action: String, position: Double?): Boolean {
            if (!transportQueue.offer(self, source, action, position)) return false
            // Whoever presses Play on this device wants to hear it here.
            if (action == "play" && self.groupId != null && self.groupId == source.groupId) player?.regain?.invoke()
            val current = mutable.value
            val roster = current.roster ?: return false
            val pressed = transportQueue.waiting().last()
            val next = if (current.transport == null) transportQueue.next(roster, settled = true, held = ::holdsBack) else null
            publishTransport(current.transport, next)
            // The server can vanish with the control before this one still open. Then nothing comes of this one either.
            if (next?.id != pressed.id) work.launch {
                wake.value++
                withTimeoutOrNull(REACH_MS) { mutable.first { it.roster !== roster } }
                    ?: transportQueue.waiting().filter(::isOwn).let { own ->
                        own.forEach(::giveUp)
                        carryOutHere(own)
                    }
            }
            return true
        }

        /** A playback that is about to stop or to change its leader takes no other control. */
        private fun holdsBack(source: RemoteDevice): Boolean {
            val current = mutable.value
            return endings.any { it.content == source.playingId } ||
                plan.leaderLeaves && source.playingId == current.rooms.source?.playingId
        }

        /** The control that was refused before has worked now. */
        private fun forgetRefusal() {
            if (mutable.value.failure?.everywhere == false) mutable.value = mutable.value.copy(failure = null)
        }

        private fun publishTransport(inFlight: RemoteOperation?, next: RemoteOperation?) {
            mutable.value = mutable.value.copy(transport = next ?: inFlight, intent = transportQueue.playbackIntent)
            if (next == null) return
            val here = isOwn(next)
            send(next, ::forgetRefusal, patienceMs = if (here) REACH_MS else null) { refusal ->
                if (mutable.value.transport?.id != next.id) return@send
                fail(RemoteFailure(refusal.reason))
                val controls = listOf(next) + giveUp(next)
                mutable.value.roster?.let { publishTransport(null, transportQueue.next(it, settled = true, held = ::holdsBack)) }
                if (refusal.unreachable && here) carryOutHere(controls)
            }
        }

        /** Nothing more comes of [control], nor of what else was asked of its playback. Another one keeps its own. */
        private fun giveUp(control: RemoteOperation): List<RemoteOperation> {
            val waited = transportQueue.drop(control)
            mutable.value = mutable.value.let {
                it.copy(transport = it.transport?.takeIf(transportQueue::hasSent), intent = transportQueue.playbackIntent)
            }
            return waited
        }

        /** A control for the group this screen plays in. */
        private fun isOwn(control: RemoteOperation): Boolean {
            val roster = mutable.value.roster ?: return false
            val session = output.value?.session ?: channel.value?.viewing
            val self = roster.self?.takeIf { it.groupId != null && it.sessionId == session } ?: return false
            return roster.devices.any { it.id == control.sourceId && it.groupId == self.groupId }
        }

        /**
         * The group may be out of reach, but the viewer in front of this screen pressed a button. Only the
         * last Play or Pause counts, and the last seek.
         */
        private fun carryOutHere(controls: List<RemoteOperation>) {
            controls.filter(::isOwn).associateBy { it.action == "seek" }.values.forEach(::carryOutHere)
        }

        private fun carryOutHere(control: RemoteOperation) {
            if (player == null && control.action != "seek") channelPlayer?.setPlaying(control.action == "play")
            val owner = player ?: return
            if (control.action == "seek") return control.position?.let { owner.seek(it, true) } ?: Unit
            // Once the server is back the group's state counts again. It must not end this Pause.
            asleep = control.action == "pause"
            if (asleep) owner.play(false, true) else resume(owner, byViewer = true)
        }

        private fun resume(owner: RemotePlayer, byViewer: Boolean) {
            // The screen passes nothing on to the player while it is off.
            if (!owner.visible()) owner.start()
            owner.play(true, byViewer)
        }

        /** [patienceMs] is for a request that something has to come of soon. */
        private fun send(
            request: RemoteOperation,
            accepted: () -> Unit = {},
            patienceMs: Long? = null,
            rejected: (Refusal) -> Unit,
        ) {
            work.launch {
                if (!current()) return@launch
                suspend fun ask(): ApiResult<RemoteSnapshot> {
                    val response = api.remoteOperation(scope, request)
                    return if (response is ApiResult.NetworkError && current()) api.remoteOperation(scope, request) else response
                }
                val response = if (patienceMs == null) ask() else withTimeoutOrNull(patienceMs) { ask() }
                if (!current() || response != null && refused(response)) return@launch
                if (response is ApiResult.Success) {
                    accepted()
                    receive(response.data)
                } else {
                    val error = response as? ApiResult.Error
                    rejected(Refusal(error?.error ?: "failed", error?.code == 409, unreachable = error == null || error.code >= 500))
                }
                wake.value++
            }
        }

        private fun receive(snapshot: RemoteSnapshot): Boolean {
            if (snapshot.selfId.isBlank() || exchange.selfId?.let { it != snapshot.selfId } == true) return false
            val before = mutable.value
            val last = before.roster
            if (last != null && (last.selfId != snapshot.selfId || last.revision > snapshot.revision ||
                    (last.revision == snapshot.revision && last.serverMs > snapshot.serverMs))
            ) return false
            exchange.selfId = snapshot.selfId
            exchange.revision = snapshot.revision
            val observedAt = stampedAt(snapshot)
            fun receipt(operation: RemoteOperation?) = snapshot.operations
                .find { it.id == operation?.id && (it.status == "completed" || it.status == "failed") }
            val stopped = endings.filter { receipt(it.request) != null }
            val steered = receipt(before.transport)
            mutable.value = before.copy(
                roster = snapshot,
                observedAtMs = observedAt,
            )
            trackLeader(snapshot)
            for (asked in stopped) {
                val receipt = receipt(asked.request)
                asked.stopped += asked.request?.sessionId
                // It can play on another screen as well, which the server does not count to the first.
                val left = asked.playing(snapshot).takeIf { receipt?.status == "completed" }
                if (left != null) stop(left, asked) else endings -= asked
                if (receipt?.status == "failed") fail(RemoteFailure(receipt.reason ?: "failed", everywhere = true))
            }
            if (stopped.isNotEmpty()) showStopping()
            receipt(before.tuning?.operation)?.let {
                // Somebody else changed the channel again, or stopped it. That is no failure of this one.
                val failed = it.reason != CANCELLED && (it.status == "failed" || !it.skipped.isNullOrEmpty())
                tuned(if (failed) RemoteFailure(it.reason ?: "failed", it.skipped.orEmpty(), everywhere = true) else null)
            }
            // The screen it was asked of plays something else by now: a film, or a channel its viewer picked.
            mutable.value.tuning?.let { asked ->
                val source = snapshot.devices.find { it.id == asked.operation.sourceId }
                if (source?.sessionId != null && !asked.isFor(source)) tuned(null)
            }
            report(plan.observe(snapshot))
            changeRooms()
            plan.departures()?.let { (ended, destination) ->
                if (destination.id != snapshot.selfId) ended.forEach { completedMoves.tryEmit(RemoteMove(it, destination)) }
            }
            before.asking?.let { asked ->
                val receipt = receipt(asked.operation)
                val id = asked.operation.id
                when {
                    receipt?.status == "completed" -> launched(asked)
                    receipt != null -> notLaunched(asked.operation, receipt.reason ?: "failed")
                    // The server lists it for a while after it ended. A device that slept through that never hears.
                    last?.operations?.any { it.id == id } == true && snapshot.operations.none { it.id == id } ->
                        mutable.value = mutable.value.copy(asking = null)
                }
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
            // Withdrawn, or replaced by a newer one that has to be asked right away.
            mutable.value.invite?.let { invite ->
                if (snapshot.commands.none { it.id == invite.id }) answer?.complete(RemoteAnswer.Decline)
            }
            if (command == null) {
                if (settle()) realign()
                return true
            }
            if (runningId != command.id) {
                if (command.action == "pause") pauseComes = true else stopKeeping()
                stopCorrecting()
            }
            if (running?.isActive == true && runningId == command.id || delivering[command.id]?.isActive == true) return true
            // A response can deliver the next stage before the next long poll.
            val previous = running
            runningId = command.id
            running = work.launch {
                try {
                    previous?.join()
                    if (!current() || !offered(command)) return@launch
                    deliver(command, answerTo(command) ?: execute(command, snapshot, observedAt) ?: return@launch)
                } finally {
                    if (delivering[command.id]?.isActive != true) leaving.value -= command.id
                    if (runningId == command.id) stopKeeping()
                }
            }
            return true
        }

        /** What was answered before, as far as it still holds. */
        private fun answerTo(command: RemoteCommand): RemoteResponse? {
            if (command.channelId == null) return replies[command.id]
            val given = exchange.answers[command.id] ?: return null
            val shown = shownChannel.value?.viewing
            return if (given.result == "started" && given.sessionId != shown) RemoteResponse(command.id, "failed", sessionId = shown) else given
        }

        private fun remember(command: RemoteCommand, response: RemoteResponse) {
            val given = if (command.channelId == null) replies else exchange.answers
            given[command.id] = response
            if (given.size > 64) given.remove(given.keys.first())
        }

        /** The server can take a minute to take an answer. The next command does not wait for that. */
        private fun deliver(command: RemoteCommand, response: RemoteResponse) {
            val delivery = work.launch {
                try {
                    answer(command, response)
                } finally {
                    leaving.value -= command.id
                }
            }
            delivering.values.removeAll { !it.isActive }
            delivering[command.id] = delivery
        }

        private suspend fun answer(command: RemoteCommand, response: RemoteResponse) {
            if (!current()) return
            suspend fun abandon() {
                // A channel change that was replaced needs nothing. What replaces it says what to do.
                if (command.action == "tune") return
                if (response.result != "started" || stopComes(response.sessionId)) return
                if (output.value?.session == response.sessionId) player?.exit?.invoke()
                if (command.channelId != null && channelPlayer?.viewing == response.sessionId) channelPlayer?.stop()
            }
            // Stop everywhere can withdraw a start in the moment its picture appears.
            if (!offered(command)) return abandon()
            remember(command, response)
            if (response.result == "started" && command.joinsGroup) joined = command.id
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
                        remember(command, RemoteResponse(command.id, "failed"))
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

        /** Null when nobody answers in time. */
        private suspend fun ask(cmd: RemoteCommand, nowMs: Long): RemoteAnswer? {
            val decision = CompletableDeferred<RemoteAnswer>()
            answer = decision
            mutable.value = mutable.value.copy(invite = cmd)
            val reply = withTimeoutOrNull((cmd.remainingMs(nowMs) - 500).coerceAtMost(29_000)) { decision.await() }
            answer = null
            mutable.value = mutable.value.copy(invite = null)
            return reply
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
            if (cmd.channelId != null && cmd.action in openingActions && channel.value != null && shownChannel.value == null) {
                withTimeoutOrNull(STOP_ANSWER_MS) { channel.first { it == null } }
            }
            // Withdrawn meanwhile, or too late.
            if (!current() || !live()) return failed
            if (cmd.action == "offer") {
                if (player != null || channel.value != null || !canOpen()) return failed
                if (!plan.asked(cmd.operationId, snap.selfId) && base.platform == "android") {
                    val reply = remembered.value.find { it.device == cmd.requestedBy }
                        ?.let { if (it.allowed) RemoteAnswer.Always else RemoteAnswer.Never } ?: ask(cmd, nowMs())
                    if (reply == RemoteAnswer.Never || reply == RemoteAnswer.Decline) return RemoteResponse(cmd.id, DECLINED)
                    if (reply == null || !live() || !canOpen() || player != null) return failed
                }
                exchange.agree(cmd.operationId)
                return RemoteResponse(cmd.id, "ready")
            }
            if (cmd.channelId != null) return executeChannel(cmd, ::nowMs, ::live)
            if (cmd.action == "start" || cmd.action == "restore") {
                val start = cmd.playbackStart()?.copy(autoAdvances = following[cmd.operationId] ?: 0) ?: return failed
                val asked = exchange.consent.remove(cmd.operationId)
                val allowed = base.platform != "android" || if (cmd.followsEpisode) cmd.operationId in following else asked
                if (!allowed) return failed
                // Nobody asked this TV whether it is free, so it says so now.
                if (cmd.action == "start" && cmd.operationAction == "add" && !asked && (player != null || !canOpen())) {
                    return RemoteResponse(cmd.id, "declined")
                }
                val budget = cmd.startBudgetMs(nowMs()).coerceAtMost(START_BUDGET_MS)
                if (!current() || !live() || player != null || !canOpen() || budget <= 0) return failed
                val group = Joining(cmd, snap.serverMs)
                joining = group
                trackLeader(snap)
                fun leader() = mutable.value.roster?.let(group::leader)?.let(::sample)
                    ?: cmd.projectedPosition(snap.serverMs, nowMs())?.let { LeaderSample(it, cmd.paused, steady = !group.found) }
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
                    joining = null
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
                val here = reports.next(read(mounted))
                return RemoteResponse(cmd.id, "started", here.position, here.serverMs, mounted.session)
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
            // Out of sight nothing starts by itself. The screen says so, and the others go on without it.
            val pressedHere = cmd.operationId == mutable.value.transport?.id
            if (cmd.action == "play" && source.paused && !owner.visible() && !pressedHere) return failed
            meant = cmd.executeAtMs?.let { at -> cmd.position?.let { Line(it, at) } }?.takeIf { !cmd.paused }
            meantUntilMs = (cmd.executeAtMs ?: 0) + if (cmd.action == "seek") LANDS_WITHIN_MS else STARTS_WITHIN_MS
            line.reset()
            when (cmd.action) {
                "play" -> {
                    val from = owner.position().takeIf { source.paused && !owner.interrupted() }
                    val began = SystemClock.elapsedRealtime()
                    resume(owner, byViewer = cmd.id != matching)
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
                    reports.restart()
                    if (!source.paused && !silent && owner.visible() && followed() != null && roomLeft) park(owner, jump)
                    else owner.seek(target, true)
                }
                "yield", "stop" -> {
                    val session = source.session ?: return failed
                    if (cmd.followsEpisode && owner.asksIfWatching()) {
                        leftBehind = session
                        return failed
                    }
                    val here = read(source)
                    lifecycle.reportPosition(here.position, source.duration, source.paused, session)
                    val autoAdvances = owner.autoAdvances()
                    leaving.value += cmd.id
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
                        exchange.agree(cmd.operationId)
                    }
                    return RemoteResponse(cmd.id, "ended", here.position, here.serverMs, session)
                }
                else -> return failed
            }
            drift.commandApplied(SystemClock.elapsedRealtime())
            landing?.cancel()
            val self = mutable.value.roster?.self
            if (self?.groupId != null && !self.leader) {
                landing = work.launch { askWhere() }
                return RemoteResponse(cmd.id, "applied", sessionId = source.session)
            }
            // The others go by this screen, so it says where it really is from the start.
            val here = reports.next(read(source.copy(paused = cmd.paused))).takeIf { it.serverMs != null }
            return RemoteResponse(cmd.id, "applied", here?.position, here?.serverMs, source.session)
        }

        private suspend fun executeChannel(cmd: RemoteCommand, nowMs: () -> Long, live: () -> Boolean): RemoteResponse? {
            fun failed(reason: String? = null) =
                RemoteResponse(cmd.id, "failed", sessionId = shownChannel.value?.viewing.takeIf { cmd.action == "tune" }, reason = reason)
            if (cmd.action == "start" || cmd.action == "restore") {
                val asked = exchange.consent.remove(cmd.operationId)
                val returns = cmd.operationAction == "tune" && SystemClock.elapsedRealtime() < exchange.returnsUntil
                exchange.returnsUntil = 0
                if (base.platform == "android" && !asked && !returns) return failed()
                val free = player == null && channel.value == null && channelPlayer?.viewing == null && canOpen()
                if (!free) {
                    val added = cmd.action == "start" && cmd.operationAction == "add" && !asked
                    return if (added) RemoteResponse(cmd.id, DECLINED) else failed()
                }
                return openChannel(cmd, nowMs, ::failed)
            }
            val named = cmd.sessionId ?: return failed()
            val tuned = exchange.lastTune?.takeIf { it.from == named }
            val now = channelPlayer?.viewing
            val shown = shownChannel.value?.viewing
            when (cmd.action) {
                "tune" -> {
                    // What opens here, or else what is on the screen. The viewer may have picked it.
                    val isMeant = now != null && (now == named || tuned != null && now in tuned.viewings)
                    if (!isMeant || !isVisible()) {
                        opening?.let { channelPlayer?.giveUp(it) }
                        return failed()
                    }
                    exchange.lastTune = Tuned(named, tuned?.viewings.orEmpty() + listOfNotNull(named, now, shown, cmd.nextViewing))
                    return openChannel(cmd, nowMs, ::failed)
                }
                "yield", "stop" -> return stopChannel(cmd, named, nowMs)
                "play", "pause" -> {
                    cmd.executeAtMs?.let {
                        withTimeoutOrNull((it - nowMs()).coerceIn(0, cmd.remainingMs(nowMs()))) { mutable.first { !offered(cmd) } }
                    }
                    val owner = channelPlayer
                    // Not when the viewer has gone on to another channel, or is on the way to one.
                    if (!current() || !live() || owner == null || owner.viewing != named || shownChannel.value?.viewing != named) return failed()
                    when {
                        cmd.action == "pause" -> owner.setPlaying(false)
                        mutable.value.isGrouped(named) -> owner.goLive()
                        else -> owner.setPlaying(true)
                    }
                    return RemoteResponse(cmd.id, "applied", sessionId = named)
                }
                else -> return failed()
            }
        }

        /**
         * Ends [named] and whatever a `tune` from it opened here. Null while the server has not confirmed every stop:
         * a stream may still be taken then, and the server goes by what this screen reports.
         */
        private suspend fun stopChannel(cmd: RemoteCommand, named: String, nowMs: () -> Long): RemoteResponse? {
            val viewings = exchange.lastTune?.takeIf { it.from == named }?.viewings.orEmpty() + named
            fun playsHere() = channelPlayer?.viewing in viewings
            val nothing = channelPlayer?.viewing == null && channel.value == null
            val wasHere = shownChannel.value?.viewing in viewings || channel.value?.viewing in viewings || viewings.any(releases::isOpen)
            if (!nothing && !wasHere && !playsHere()) return RemoteResponse(cmd.id, "failed")
            if (playsHere()) {
                // Only what played here may come back without a question.
                if (cmd.operationAction == "tune") exchange.returnsUntil = SystemClock.elapsedRealtime() + RETURNS_WITHIN_MS
                if (cmd.action == "yield") {
                    exchange.agree(cmd.operationId)
                }
            }
            withTimeoutOrNull(cmd.remainingMs(nowMs())) {
                // The viewer may have gone on to another channel, which is not stopped. When that one is refused, this one is back.
                awaitFreed(viewings) { if (playsHere()) channelPlayer?.stop() }
            } ?: return null
            exchange.lastTune = null
            if (channel.value?.viewing in viewings) {
                parting?.cancel()
                channel.value = shownChannel.value?.takeIf { it.viewing !in viewings }
            }
            return RemoteResponse(cmd.id, "ended", sessionId = named)
        }

        /** Live TV opens the channel as if its viewer had picked it. Null when the server withdrew the command meanwhile. */
        private suspend fun openChannel(cmd: RemoteCommand, nowMs: () -> Long, failed: (String?) -> RemoteResponse): RemoteResponse? {
            val viewing = cmd.nextViewing ?: return failed(null)
            val budget = cmd.startBudgetMs(nowMs()).coerceAtMost(START_BUDGET_MS)
            val show = openChannels?.takeIf { budget > 0 } ?: return failed(null)
            val start = RemoteChannelStart(viewing, cmd.channelId ?: return failed(null)) {
                offered(cmd) && cmd.remainingMs(nowMs()) > 0 && isVisible()
            }
            refusedViewing = null
            opening = start
            channelStarts.value = start
            try {
                if (cmd.action != "tune") show()
                val end = withTimeoutOrNull(budget) {
                    combine(start.end, mutable) { end, _ -> end to offered(cmd) }.first { (end, offered) -> end != null || !offered }.first
                }
                if (end == RemoteChannelStart.End.Shown && isOnScreen(viewing, cmd, nowMs)) return RemoteResponse(cmd.id, "started", sessionId = viewing)
                if (offered(cmd)) {
                    // Nothing may start later by itself, and the answer names what is back.
                    channelPlayer?.giveUp(start)
                    withTimeoutOrNull(SETTLES_WITHIN_MS.coerceAtMost(cmd.remainingMs(nowMs()))) { start.end.first { it != null } }
                    // What opened here may have taken the last stream.
                    withTimeoutOrNull(STOP_ANSWER_MS.coerceAtMost(cmd.remainingMs(nowMs()))) { awaitFreed(setOf(viewing)) }
                    return failed((end as? RemoteChannelStart.End.Refused)?.reason)
                }
                // A command that takes the place of this one says what to do with the channel. Without one it is over.
                if (cmd.action == "tune") {
                    if (mutable.value.roster?.commands?.none { it.action == "tune" || it.action == "stop" || it.action == "yield" } != false) {
                        channelPlayer?.giveUp(start)
                    }
                } else if (channelPlayer?.viewing == viewing && !stopComes(viewing)) channelPlayer?.stop()
                return null
            } finally {
                takeChannelStart(start)
                // This device left its others, or went to the background.
                if (!work.isActive) channelPlayer?.giveUp(start)
            }
        }

        /**
         * The picture of [viewing] is there, and the server has answered the stop of what it replaced. That one's stream
         * may stay taken for a while, which is no reason to keep the picture from the others. This is the only answer
         * that goes without the server's confirmation.
         */
        private suspend fun isOnScreen(viewing: String, cmd: RemoteCommand, nowMs: () -> Long): Boolean {
            fun shows() = shownChannel.value?.viewing == viewing
            // The report is a moment behind the picture.
            withTimeoutOrNull(SNAPSHOT_MS) { shownChannel.first { shows() } } ?: return false
            withTimeoutOrNull(STOP_ANSWER_MS.coerceAtMost(cmd.remainingMs(nowMs()))) {
                combine(channel, shownChannel, mutable) { told, _, _ -> told?.viewing == viewing || !shows() || !offered(cmd) }.first { it }
            }
            if (!shows() || !offered(cmd)) return false
            if (channel.value?.viewing != viewing) {
                parting?.cancel()
                hearOfShown()
            }
            return true
        }

        /** Seconds this follower stopped before its leader. The command says where that one goes on. */
        private fun behindStoppedLeader(cmd: RemoteCommand): Double {
            if (followed() == null || output.value?.paused != true) return 0.0
            val behind = (cmd.position ?: return 0.0) - (position() ?: return 0.0)
            return behind.takeIf { abs(it) <= MAX_HEAD_START_SECONDS } ?: 0.0
        }

        /** Keeps the line of the screen this one goes by, in a group or about to join one. */
        private fun trackLeader(snapshot: RemoteSnapshot) {
            val here = snapshot.self
            // Every screen plays a channel at its own live point.
            val leader = joining?.leader(snapshot)
                ?: here?.takeIf { it.groupId != null && !it.leader && it.channelId == null }?.let(snapshot::leaderOf)
            val before = tracked
            tracked = leader
            if (leader == null || leader.paused || leader.id != before?.id || leader.sessionId != before.sessionId || leader.fileId != before.fileId) {
                line.reset()
            }
            if (leader == null || leader.paused) return
            val offset = leader.position - snapshot.serverMs / 1_000.0
            // The server shows a leader exactly where it was meant to be until it says where it really is.
            val promised = snapshot.serverMs < meantUntilMs && meant?.let { abs(it.position - it.since / 1_000.0 - offset) < EXACT_SECONDS } == true
            if (line.add(offset, snapshot.serverMs, promised) && steadying?.isActive != true) steadying = work.launch { awaitSteadyLeader() }
        }

        /** Not for ever: one that never plays on is left to the usual poll. */
        private suspend fun awaitSteadyLeader() {
            withTimeoutOrNull(CORRECTION_MS) {
                while (tracked?.paused == false && !line.steady && line.doubtMs < CORRECTION_MS) {
                    delay(ASK_MS)
                    awaitNextSnapshot()
                }
            }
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
            // It can still be shown where it was before, however steady that is.
            fun lead() = followed()?.second?.let(::sample)?.let { shown ->
                val reached = shown.position in target - LANDING_SECONDS..jump.at(SystemClock.elapsedRealtime()) + LANDING_SECONDS
                shown.copy(steady = shown.steady && reached)
            }
            hold(owner, jump)
            owner.seek(target + PARK_SECONDS, true)
            correction = work.launch {
                try {
                    withTimeoutOrNull(CORRECTION_MS) {
                        delay(LeaderCue.SEEK_ISSUED_MS)
                        while (owner.seeking() || !owner.ready()) delay(LOOK_MS)
                        LeaderCue(owner, timings, SystemClock::elapsedRealtime, ::lead)
                            .release(DriftCorrection.SEEK_MARGIN_SECONDS) { letGo(owner) }
                    }
                } finally {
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
                // The screen went off meanwhile. A sound out of a pocket is not what anybody asked for.
                if (attached && player?.visible?.invoke() == false) return null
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
            fun gone() = !offered(cmd) || player !== owner || !owner.visible() ||
                output.value?.let { it.attempt != start.attempt || it.failed } != false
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

        private fun sample(device: RemoteDevice) = LeaderSample(
            device.jumpPosition(0, SystemClock.elapsedRealtime() - mutable.value.observedAtMs), device.paused, line.steady,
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
            // The leader is done. This screen may be a little behind, and plays its last moments too.
            if (leader.paused && !local.paused && local.duration > 0 && leader.position > local.duration - LANDING_SECONDS) return
            val now = SystemClock.elapsedRealtime()
            val visible = player?.visible?.invoke() != false
            if (local.paused != leader.paused) {
                gap.clear()
                if (catchUpOnly || drift.commandSettling(now)) return
                stopCorrecting()
                if (visible || leader.paused) player?.play?.invoke(!leader.paused, false)
            }
            if (!visible) {
                gap.clear()
                return stopCorrecting()
            }
            // Another seek would discard the stream the server is preparing for the last one.
            if (correction?.isActive == true || local.buffering || player?.seeking?.invoke() == true) return gap.clear()
            // Whatever that costs is put right once, when it is over.
            if (player?.displaySettles?.invoke() == true) {
                drift.joined(now)
                return gap.clear()
            }
            if (transportQueue.requestedSeek(here, leader, mutable.value.transport, unsettledSeek()) != null) return
            val owner = player ?: return
            val lead = sample(leader)
            if (!lead.paused && !lead.steady) return gap.clear()
            if (nudged != local.session) idleNudges = 0
            nudged = local.session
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
        const val ALONE_LOOK_MS = 250L
        /** The server does not tell a follower about jumps of less than a second, so it asks more often than others. */
        const val FOLLOW_WAIT_MS = 5_000
        const val IDLE_LOOK_MS = 1_000L
        const val LOG_MS = 5_000L
        const val FAILURE_SHOWN_MS = 8_000L
        /** The other rooms may have to come back first, and the picker closes a moment after the last of them. */
        const val FAILURE_RECALLED_MS = 60_000L
        const val FAREWELL_MS = 10_000L
        const val LAUNCH_RETRY_MS = 30_000L
        const val LAUNCH_RETRY_EVERY_MS = 2_000L
        /** As long as the server remembers a group between two episodes. */
        const val EPISODE_GAP_MS = 20_000L
        const val SLEEP_ATTEMPTS = 3
        const val SLEEP_ATTEMPT_MS = 2_500L
        const val SLEEP_RETRY_MS = 500L
        /** As long as a screen has to start. */
        const val STOP_PATIENCE_MS = 100_000L
        const val STOP_RETRY_MS = 500L
        const val STOP_RETRY_MAX_MS = 4_000L
        /** A source that changes channel names its new viewing by then. */
        const val TUNE_PATIENCE_MS = 10_000L
        /** As long as the server waits for the rooms to stop and the source to change channel, with some to spare. */
        const val RETURNS_WITHIN_MS = 120_000L
        const val STOP_ANSWER_MS = 10_000L
        /** A channel that comes back after a refused change has its picture by then. */
        const val SETTLES_WITHIN_MS = 30_000L
        /** The server ends a session nobody has reported on for as long. */
        const val STOP_GIVEN_UP_MS = 90_000L
        const val CANCELLED = "cancelled"
        const val VIEWINGS_KEPT = 16
        /** Some sound paths show no picture until they play. A ready player waits this long for one. */
        const val NO_PICTURE_MS = 1_000L
        const val MEET_SECONDS = 0.1
        const val MISSED_SECONDS = 0.5
        /** Long enough for most leaders to land and say so. */
        const val PARK_SECONDS = 0.9
        const val EXACT_SECONDS = 0.001
        const val LANDS_WITHIN_MS = 6_000L
        const val STARTS_WITHIN_MS = 2_500L
        const val MAX_HEAD_START_SECONDS = 0.3
        const val LANDING_SECONDS = 2.0
        /** Until a leader plays on for certain. It sends its reports about this fast. */
        const val ASK_MS = 150L
        /** After each other: for a leader that lands at once, soon, and late. */
        val ASK_AGAIN_MS = listOf(700L, 1_300L, 3_000L)
        const val RECENT_MS = 1_000L
        const val STOPPED_MS = 100L
        const val MAX_IDLE_NUDGES = 3
        /** How far off the last report may be before the others hear of it. */
        const val TOLD_SECONDS = 0.05
        const val STILL_SECONDS = 0.01
        const val ALONE_SECONDS = 0.25
        const val MAX_TELLING = 3
        const val UNREACHED_MS = 2_000L
        /** An answer this much slower than the best one says less about the server's clock. */
        const val SLOWER_MS = 5L
        const val SLOW_SAMPLE_MS = 5_000L
        /** A press at this screen has to do something by then, with or without the server. */
        const val REACH_MS = 2_500L
        const val MAX_TRANSIT_MS = 2_000L
        const val SNAPSHOT_MS = 5_000L
        const val DEPARTURE_MS = 5_000L
        const val CLOSING_MS = 2_000L
        const val CORRECTION_MS = 20_000L
    }
}
