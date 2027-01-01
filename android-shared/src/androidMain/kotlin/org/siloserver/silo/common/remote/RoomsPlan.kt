package org.siloserver.silo.common.remote

import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteOperation
import org.siloserver.silo.network.apiv2.RemoteSnapshot

/** What a picker shows for the playback it controls. */
data class RoomsState(
    /** The screen that leads, or the last one known while a move is between two screens. */
    val source: RemoteDevice? = null,
    /** Screens that play now. */
    val playing: Set<String> = emptySet(),
    /** Screens that should play, as the viewer last asked. */
    val on: Set<String> = emptySet(),
    /** Why a screen did not do what was asked of it. */
    val failures: Map<String, RoomFailure> = emptyMap(),
    val moving: Boolean = false,
) {
    val joining: Set<String> get() = on - playing
}

/** [leaving] when the screen would not stop, as opposed to one that did not start. */
data class RoomFailure(val reason: String, val leaving: Boolean = false)

/**
 * The rooms a viewer wants to play together, and the requests that get there.
 *
 * The viewer never waits: a wish shows at once, and any number can be open. Each room has at most
 * one request of its own under way, so the rooms cannot hold each other up. A wish that changes
 * back before its request settled is undone by the opposite request. Main thread only.
 */
internal class RoomsPlan(private val clock: () -> Long, private val newId: () -> String) {
    data class Failure(val room: String, val reason: String, val leaving: Boolean = false)

    /** [session] is what the room played when it was asked to stop. */
    private class Change(
        val operation: RemoteOperation,
        val on: Boolean,
        val session: String? = null,
        /** The add this remove is to undo. The server can refuse that, and then the room still joins. */
        val undoes: Change? = null,
    ) {
        /** The server knows this request, so another one about the same room cannot overtake it. */
        var accepted = false
    }
    private data class Busy(val tries: Int, val retryAt: Long)

    private var source: RemoteDevice? = null
    private var playing = emptySet<String>()
    private var sessions = emptyMap<String, String>()
    private val departed = linkedMapOf<String, String>()
    private val wishes = linkedMapOf<String, Boolean>()
    private val changes = mutableMapOf<String, Change>()
    private val busy = mutableMapOf<String, Busy>()
    private val failures = linkedMapOf<String, RoomFailure>()
    /** Rooms the account had no stream left for, while the viewer switches another one off. */
    private val waiting = linkedSetOf<String>()
    private var beforeEverywhere: Set<String>? = null

    /** The request that changes the channel in every room. Until it is settled the rooms are out of the group, but still this playback's. */
    private var tuning: String? = null

    /** The rooms it is for. */
    var tuned = emptySet<String>()
        private set

    private val on get() = playing.filterTo(linkedSetOf()) { wishes[it] != false } + wishes.filterValues { it }.keys

    val state get() = RoomsState(source, playing, on, failures.toMap(), changes.values.any { it.operation.action == "move" })

    /** Play, Pause and Seek name the leader. While it leaves they wait for the next one. */
    val leaderLeaves get() = source?.let { changes[it.id]?.operation?.action } == "remove"

    /** When a busy room can be asked again. One whose request is out, or that waits for another room, has no time of its own. */
    val nextRetryAt: Long?
        get() = busy.filterKeys { it in wishes && changes[it]?.on != wishes[it] }.values.map { it.retryAt }.filter { it > clock() }.minOrNull()

    fun asked(operationId: String, room: String) = changes[room]?.operation?.id == operationId

    fun clear() {
        source = null
        playing = emptySet()
        sessions = emptyMap()
        departed.clear()
        changes.clear()
        stop()
    }

    /**
     * Everything stops, and nothing that was asked for before is wanted any more. Requests that are
     * under way stay known, because a title that still moves has to be found where it arrives.
     */
    fun stop() {
        wishes.clear()
        busy.clear()
        failures.clear()
        waiting.clear()
        beforeEverywhere = null
    }

    fun tunes(operationId: String?, rooms: Set<String>) {
        tuning = operationId
        tuned = rooms
    }

    /** The requests that are still under way, by room. */
    val underWay: Map<String, String> get() = changes.mapValues { it.value.operation.id }

    /** Rooms the title can still arrive in, also when the viewer has changed their mind since. */
    val arriving: Set<String> get() = changes.filterValues { it.on || it.undoes != null }.keys

    /** Control the playback [source] belongs to. Wishes about another one are dropped. */
    fun control(source: RemoteDevice, roster: RemoteSnapshot) {
        if (source.id !in playing) {
            clear()
            this.source = source
            playing = setOf(source.id)
        }
        failures.clear()
        follow(roster)
    }

    /** False when nothing changes: the last room that is on stays on. Stopping is a choice of its own. */
    fun turn(room: String, on: Boolean): Boolean {
        val now = this.on
        if (on == room in now || !on && now.size == 1) return false
        beforeEverywhere = null
        wish(room, on)
        return true
    }

    /** Exactly these rooms play. */
    fun set(rooms: Set<String>) {
        beforeEverywhere = null
        if (rooms.isEmpty()) return
        rooms.forEach { wish(it, true) }
        (on - rooms).forEach { wish(it, false) }
    }

    /** Switching everywhere off brings back the rooms from before. */
    fun everywhere(tvs: Set<String>, on: Boolean, home: String?) {
        val now = this.on
        if (on) {
            set(now + tvs)
            beforeEverywhere = now
        } else {
            val back = beforeEverywhere?.intersect(now)?.takeIf { it.isNotEmpty() && !it.containsAll(tvs) }
            set(back ?: setOfNotNull(home?.takeIf { it in now } ?: source?.id ?: now.firstOrNull()))
        }
    }

    private fun wish(room: String, on: Boolean) {
        failures.remove(room)
        busy.remove(room)
        waiting.remove(room)
        wishes[room] = on
    }

    /** Takes in what the server says. Returns what went wrong since. */
    fun observe(roster: RemoteSnapshot): List<Failure> {
        follow(roster)
        val failed = mutableListOf<Failure>()
        var settled = false
        for ((room, change) in changes.toMap()) {
            val receipt = roster.operations.find { it.id == change.operation.id }
            val finished = receipt?.status == "completed" || receipt?.status == "failed"
            val arrived = change.on && room in playing
            if (!finished && !arrived && !(change.accepted && receipt == null)) continue
            changes.remove(room)
            val undone = change.undoes?.takeIf { add -> roster.operations.any { it.id == add.operation.id && it.status == "pending" } }
            if (undone != null && receipt?.status == "failed") {
                changes[room] = undone
                busy[room] = Busy(1, clock() + MAX_RETRY_MS)
                continue
            }
            settled = true
            val done = if (change.on) arrived else room !in playing
            if (done && !change.on && change.session != null) departed[room] = change.session
            if (done || receipt == null || wishes[room] != change.on) continue
            if (receipt.reason == "cancelled") {
                // Somebody else took it back.
                wishes.remove(room)
                continue
            }
            if (waitsForStream(room, change, receipt.reason)) continue
            // A move that failed leaves its source playing. Only the destination is to blame.
            if (change.operation.action == "move" && !change.on) wishes.remove(room)
            else failed += fail(room, receipt.reason ?: "failed", leaving = !change.on)
        }
        // A screen that settled is free again, and so is the server's lock on the group.
        if (settled) busy.replaceAll { _, wait -> wait.copy(retryAt = clock()) }
        val known = roster.devices.mapTo(hashSetOf()) { it.id }
        wishes.entries.removeAll { (room, on) -> room !in changes && (on == room in playing || room !in known) }
        // Playback ended. The next title is a new choice.
        if (playing.isEmpty() && changes.isEmpty()) wishes.clear()
        waiting.retainAll { wishes[it] == true }
        keepOnePlaying()
        failures.keys.retainAll(known)
        return failed
    }

    /** Sessions that ended because the viewer sent the title elsewhere, and the TV that leads it now. */
    fun departures(): Pair<List<String>, RemoteDevice>? {
        val to = source?.takeIf { it.id in playing } ?: return null
        departed.remove(to.id)
        val ended = departed.values.toList()
        departed.clear()
        return (ended to to).takeIf { ended.isNotEmpty() && to.isTv }
    }

    fun accepted(operationId: String) {
        changes.values.filter { it.operation.id == operationId }.forEach { it.accepted = true }
    }

    /** The server refused a request. [conflict] means the room is busy with another change: ask again. */
    fun rejected(operationId: String, conflict: Boolean, reason: String): List<Failure> {
        val rooms = changes.filterValues { it.operation.id == operationId }
        rooms.keys.forEach(changes::remove)
        val failed = mutableListOf<Failure>()
        for ((room, change) in rooms) {
            val tries = (busy[room]?.tries ?: 0) + 1
            fun later() = Busy(tries, clock() + (RETRY_MS shl (tries - 1).coerceAtMost(8)).coerceAtMost(MAX_RETRY_MS))
            if (change.undoes != null && room !in playing) {
                changes[room] = change.undoes
                if (wishes[room] == false) busy[room] = later()
                continue
            }
            if (wishes[room] != change.on || change.on == room in playing) continue
            when {
                waitsForStream(room, change, reason) -> Unit
                conflict && tries <= MAX_TRIES -> busy[room] = later()
                change.operation.action == "move" && !change.on -> wishes.remove(room)
                else -> failed += fail(room, reason, leaving = !change.on)
            }
        }
        keepOnePlaying()
        return failed
    }

    /** The viewer trades one room for another. The stream of the old one is the one to use. */
    private fun waitsForStream(room: String, change: Change, reason: String?): Boolean {
        if (reason != STREAM_LIMIT || change.operation.action != "add" || playing.none { wishes[it] == false }) return false
        return waiting.add(room)
    }

    private fun fail(room: String, reason: String, leaving: Boolean): Failure {
        wishes.remove(room)
        busy.remove(room)
        waiting.remove(room)
        failures[room] = RoomFailure(reason, leaving)
        return Failure(room, reason, leaving)
    }

    /** The rooms that were to take over did not. The ones that play stay on. */
    private fun keepOnePlaying() {
        if (on.isEmpty()) wishes.values.removeAll { !it }
    }

    /** The requests that bring the rooms closer to what the viewer wants, ready to send. */
    fun next(canMove: Boolean, canGroup: Boolean): List<RemoteOperation> {
        val from = source?.takeIf { it.id in playing } ?: return emptyList()
        val wanted = wishes.filter { it.value && it.key !in playing }.keys
        // Without a stream to spare, one room hands its own to the first that waits for it.
        val target = wanted.singleOrNull() ?: wanted.firstOrNull { it in waiting }
        if (canMove && changes.isEmpty() && from.groupId == null && target != null && wishes[from.id] == false && ready(target)) {
            val move = operation("move", from, target)
            changes[from.id] = Change(move, on = false, session = from.sessionId)
            changes[target] = Change(move, on = true)
            return listOf(move)
        }
        if (!canGroup) return emptyList()
        // Without a move the last old room keeps its stream, so nothing is left to wait for.
        val freeing = playing.any { wishes[it] == false && (canMove || it != from.id) }
        return wishes.mapNotNull { (room, on) ->
            val change = changes[room]
            when {
                !ready(room) -> null
                // A screen that is leaving can only come back once it has left.
                change != null && (change.on == on || on || !change.accepted || change.operation.action == "move") -> null
                change == null && on == room in playing -> null
                on && room in waiting && freeing -> null
                // Something has to be playing for the others to join.
                !on && room in playing && !canLeave(room, from) -> null
                else -> operation(if (on) "add" else "remove", from, room).also { changes[room] = Change(it, on, sessions[room], undoes = change) }
            }
        }
    }

    /** An old room plays on until a new one does. Only when streams run out do all but one of the old ones stop first. */
    private fun canLeave(room: String, from: RemoteDevice): Boolean {
        if (playing.any { it != room && wishes[it] != false && changes[it]?.on != false }) return true
        return waiting.isNotEmpty() && playing.size > 1 && room != from.id
    }

    private fun ready(room: String) = busy[room]?.let { it.retryAt <= clock() } != false

    private fun operation(action: String, from: RemoteDevice, room: String) =
        RemoteOperation(newId(), action, from.id, from.sessionId, listOf(room))

    /** The playback can change its leader, its screens and its episode between two snapshots. */
    private fun follow(roster: RemoteSnapshot) {
        val before = source ?: return
        if (tuning != null && before.id in tuned) {
            source = roster.devices.find { it.id == before.id && it.sessionId != null } ?: before
            return
        }
        val expected = wishes.filterValues { it }.keys + changes.filterValues { it.on }.keys
        val candidates = roster.devices.filter {
            it.sessionId != null &&
                (it.id in playing || it.id == before.id || it.id in expected && it.playingId == before.playingId)
        }
        val group = candidates.groupBy { it.groupId ?: it.id }.values.maxWithOrNull(
            compareBy({ rooms -> rooms.any { it.playingId == before.playingId } }, { it.size }, { rooms -> rooms.any { it.id == before.id } }),
        )
        if (group == null) {
            playing = emptySet()
            return
        }
        val id = group.first().groupId
        val rooms = if (id == null) group else roster.devices.filter { it.groupId == id && it.sessionId != null }
        playing = rooms.mapTo(linkedSetOf()) { it.id }
        sessions = rooms.associate { it.id to it.sessionId.orEmpty() }
        source = rooms.find { it.leader } ?: rooms.first()
    }

    private companion object {
        const val STREAM_LIMIT = "stream_limit_reached"
        const val RETRY_MS = 500L
        const val MAX_RETRY_MS = 4_000L
        /** About half a minute, longer than a TV has to open its player. */
        const val MAX_TRIES = 10
    }
}
