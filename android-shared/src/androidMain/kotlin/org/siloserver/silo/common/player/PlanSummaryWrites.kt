package org.siloserver.silo.common.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long a playback start or a connection read waits for the `plan_summary` writes in flight. */
const val PLAN_SUMMARY_WAIT_MS = 1_000L

/**
 * The `plan_summary` writes this process has started. They run one at a
 * time, in the order they were made, so a summary saved as the app left the
 * foreground never lands after the real one that replaces it.
 *
 * An ending plan's summary carries the headroom the server reads before it
 * answers the next start or connection read. So each
 * `POST /api/v2/playback/start` and each `GET /api/v2/playback/connection`
 * first waits for the writes in flight ([awaitWrites]), for at most
 * [PLAN_SUMMARY_WAIT_MS] in all, and goes ahead when that runs out or a
 * write fails. Nothing else waits on them. One per process.
 */
class PlanSummaryWrites {
    private val lock = Any()

    /** The last write queued; each waits for the one before. Guarded by [lock]. */
    private var last: Job? = null

    /** Runs [write] on [scope] once every write queued before it has finished. */
    fun queue(scope: CoroutineScope, write: suspend () -> Unit) {
        synchronized(lock) {
            val previous = last
            last = scope.launch {
                previous?.join()
                write()
            }
        }
    }

    /** Waits for every write queued so far, for at most [timeoutMs]. */
    suspend fun awaitWrites(timeoutMs: Long = PLAN_SUMMARY_WAIT_MS) {
        val pending = synchronized(lock) { last } ?: return
        withTimeoutOrNull(timeoutMs) { pending.join() }
    }
}
