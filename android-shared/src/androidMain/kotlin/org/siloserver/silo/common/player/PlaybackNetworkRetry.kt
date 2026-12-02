package org.siloserver.silo.common.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The waits before each retry after an outage or a lost response; the last
 * repeats. An outage never ends playback by itself, so callers keep retrying
 * until their work is cancelled.
 */
private val NETWORK_RETRY_BACKOFF_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

/**
 * Waits before retry [attempt] (from 0): for [network] to report a connected
 * network, at most the longest backoff (a provider that cannot tell stops
 * waiting at once), then for the attempt's backoff.
 */
suspend fun awaitNetworkRetry(network: Flow<PlaybackNetworkSnapshot>, attempt: Int) {
    withTimeoutOrNull(NETWORK_RETRY_BACKOFF_MS.last()) { network.firstOrNull { it.connected } }
    delay(NETWORK_RETRY_BACKOFF_MS[minOf(attempt, NETWORK_RETRY_BACKOFF_MS.lastIndex)])
}

/**
 * [awaitNetworkRetry], waking immediately if [interrupt] completes. Returns
 * true when [interrupt] ended the wait, false when the backoff finished.
 */
suspend fun awaitNetworkRetryOrInterrupt(
    network: Flow<PlaybackNetworkSnapshot>,
    attempt: Int,
    interrupt: CompletableDeferred<Unit>,
): Boolean {
    if (interrupt.isCompleted) return true
    var interrupted = false
    coroutineScope {
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitNetworkRetry(network, attempt)
        }
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            interrupt.await()
            interrupted = true
            waiter.cancel()
        }
        waiter.join()
        watcher.cancel()
    }
    return interrupted || interrupt.isCompleted
}
