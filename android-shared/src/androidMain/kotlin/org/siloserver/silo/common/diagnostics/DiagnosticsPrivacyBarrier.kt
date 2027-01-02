package org.siloserver.silo.common.diagnostics

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Orders diagnostics transport against user-visible privacy revocations.
 *
 * A request is [admit]ted inside [withTransport], after the checks that allow
 * it, and then runs outside it. A revocation (Turn Off, Delete, or a
 * destination or identity change) stops every admitted request and waits until
 * it has ended before it commits its policy and erasure work. A later request
 * has to pass the new policy, so nothing is sent once the revocation returns.
 */
class DiagnosticsPrivacyBarrier {
    private val mutex = Mutex()
    private val requests: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /**
     * Runs local checks or commits. A revocation waits for [block], and an
     * identity change waits for the revocation, so never make a request in it.
     */
    suspend fun <T> withTransport(block: suspend () -> T): T = mutex.withLock { block() }

    /** Registers [request] for a revocation to stop. Call it inside [withTransport]. */
    fun admit(request: Job) {
        requests += request
        request.invokeOnCompletion { requests -= request }
    }

    /**
     * Pass [stopsRequests] false for a change that leaves the current identity
     * alone, such as removing another server: every request belongs to the
     * current one, and a self-hosted upload stopped midway is never sent again.
     */
    suspend fun <T> withRevocation(stopsRequests: Boolean = true, block: suspend () -> T): T = mutex.withLock {
        if (stopsRequests) {
            // Not toList(), which can fail when a request ends while it is copied.
            for (request in requests) request.cancelAndJoin()
        }
        block()
    }
}
