package org.siloserver.silo.common.data.sync

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.network.AuthScopeSnapshot

/**
 * Sends the page of an ebook that still waits, now rather than when the next
 * [SyncWorker] runs, for a screen that is about to ask the server where the
 * ebook was left. Like that worker it needs a network.
 */
class WaitingEbookSender(
    private val db: SiloDatabase,
    private val snapshotProvider: suspend () -> AuthScopeSnapshot?,
    /** Drains the outbox once, alone. */
    private val drain: suspend () -> Unit,
    private val hasNetwork: () -> Boolean,
    /** Outlives the screen: a send that was started is never cut off. */
    private val scope: CoroutineScope,
    private val atMostMs: Long = SEND_AT_MOST_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun send(contentId: String) {
        if (!hasNetwork()) return
        val owner = snapshotProvider() ?: return
        val profileId = owner.profileId ?: return
        // A try that failed before may have put the next one off by hours.
        db.dirtyOperationDao().clearBackoffForTargetContent(owner.serverId, owner.accountId.orEmpty(), profileId, contentId, now())
        val sending = scope.launch {
            try {
                drain()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WaitingEbookSender", "drain failed; the page keeps waiting", e)
            }
        }
        withTimeoutOrNull(atMostMs) { sending.join() }
    }

    private companion object {
        /** As long as the app waits for a server to accept a connection. */
        const val SEND_AT_MOST_MS = 10_000L
    }
}
