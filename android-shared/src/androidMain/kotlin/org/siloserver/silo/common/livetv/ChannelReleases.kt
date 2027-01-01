package org.siloserver.silo.common.livetv

import android.os.SystemClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import org.siloserver.silo.common.remote.RemoteChannelReleases
import org.siloserver.silo.repository.OpenProgram

/**
 * Which viewing of a channel the server may still count a stream for. It outlives screens, activities and the
 * connection to the other devices, so a stop whose answer is missing is neither forgotten nor taken for another's.
 * Called on Main.
 */
class ChannelReleases(
    private val live: LiveStreamCleanup,
    private val programs: StateFlow<List<OpenProgram>>,
    private val stopAgain: suspend (attemptId: String) -> Unit,
    /** Waits for the stops of the library's player, also of one that closed and has yet to ask for its own. */
    private val awaitStops: suspend () -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : RemoteChannelReleases {
    /** The viewing each program belongs to. */
    private val owners = mutableMapOf<String, String>()

    /** Since when nobody has reported on a program. The server ends its session by itself after a while. */
    private val leftAt = mutableMapOf<String, Long>()

    /** The scheduled channel that opened last. Every program that starts is its own until the next one opens. */
    private var scheduled: String? = null

    /** Emits when a stream begins or ends. */
    internal val changes: Flow<Unit> = combine(live.changes, programs) { _, _ -> }

    private fun attribute() {
        val listed = programs.value
        val ids = listed.mapTo(hashSetOf()) { it.attemptId }
        owners.keys.retainAll(ids)
        leftAt.keys.retainAll(ids)
        for (program in listed) {
            scheduled?.let { owners.getOrPut(program.attemptId) { it } }
            if (program.stopAsked) leftAt.getOrPut(program.attemptId, now)
        }
    }

    /** The programs the server may still count. A stop that can't be sent any more, as after a change of profile, is not waited for. */
    private fun open(): List<OpenProgram> {
        attribute()
        return programs.value.filter { program ->
            val since = leftAt[program.attemptId]
            since == null || now() - since < LiveStreamCleanup.SESSION_EXPIRES_MS
        }
    }

    /** A scheduled channel opens under [viewing]. */
    internal fun opensScheduled(viewing: String) {
        attribute()
        scheduled = viewing
    }

    /** The channel on the screen goes on under another viewing. */
    internal fun renamed(from: String, to: String) {
        live.renamed(from, to)
        attribute()
        val inUse = programs.value.filter { !it.stopAsked && owners[it.attemptId] == from }
        for (program in inUse) owners[program.attemptId] = to
        if (scheduled == from) scheduled = to
    }

    private fun programsOf(viewing: String): List<OpenProgram> = open().filter { owners[it.attemptId] == viewing }

    /** A stream of [viewing] plays, or is about to. */
    internal fun isInUse(viewing: String): Boolean = live.isInUse(viewing) || programsOf(viewing).any { !it.stopAsked }

    override fun isOpen(viewing: String): Boolean = live.isOpen(viewing) || programsOf(viewing).isNotEmpty()

    override suspend fun released(viewing: String): Boolean {
        live.release(viewing)
        if (programsOf(viewing).isNotEmpty()) {
            awaitStops()
            for (program in programsOf(viewing)) {
                // A start that was given up has no session to stop, and may have made one.
                if (!program.stopAsked && program.sessionId != null) continue
                leftAt.getOrPut(program.attemptId, now)
                if (program.stopAsked) stopAgain(program.attemptId)
            }
        }
        return !isOpen(viewing)
    }

    /** Waits for every stop under way. True when the server has confirmed them all. */
    suspend fun settled(): Boolean {
        awaitStops()
        for (program in open()) if (program.stopAsked) stopAgain(program.attemptId)
        return live.settled() && open().none { it.stopAsked }
    }
}
