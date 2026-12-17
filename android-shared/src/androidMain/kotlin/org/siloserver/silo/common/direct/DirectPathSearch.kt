package org.siloserver.silo.common.direct

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The engine's search for a direct path, followed from the client's status,
 * and the one wait an Automatic start makes on it.
 *
 * A search begins when the engine starts or loses a path it had, and runs
 * for [boundMs]. It ends with a path, or with none when the bound passes;
 * then starts do not wait until a path shows, the network changes, the
 * client changes ([reset]) or a capability read changes whether Direct is
 * offered ([rearm]). A start waits only for what is left of the search
 * it finds.
 *
 * The bundle's Automatic advice answers at once from what it knows now; a
 * bundle whose advice waited the same way would replace [await], and its
 * callers would not change. Confined to the coordinator's scope.
 */
internal class DirectPathSearch(
    private val scope: CoroutineScope,
    private val boundMs: Long,
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    /** What a start would find now. */
    sealed interface Verdict {
        /** The advice is Direct. */
        data object Path : Verdict

        /** The last search ran out with no path. */
        data object NoPath : Verdict

        /** Nothing to look for: [reason] is why Direct is out (`udp_slow`, `local_route`, ...). */
        data class NotLooking(val reason: String) : Verdict

        /** The engine may still find a path (it is enrolling or confirming one). */
        data object Searching : Verdict
    }

    private var status: DirectStatus? = null
    private var localRoute = false
    private var began: Long? = null
    private var timer: Job? = null
    private var foundNothing = false
    /** Moves on every change a waiting start must look at again. */
    private val changes = MutableStateFlow(0L)

    fun verdict(): Verdict {
        if (localRoute) return Verdict.NotLooking("local_route")
        if (foundNothing) return Verdict.NoPath
        val status = status ?: return Verdict.Searching
        if (status.advice == "direct") return Verdict.Path
        return if (status.adviceReason in WAITABLE) Verdict.Searching else Verdict.NotLooking(status.adviceReason)
    }

    /** The client's latest status: a search begins when its engine starts or loses its path, and ends with a path or a parked engine. */
    fun observe(next: DirectStatus) {
        val before = status
        status = next
        fun running(s: DirectStatus?) = s?.engine == "starting" || s?.engine == "active"
        when {
            next.path == "direct" -> {
                if (began != null) log("direct search: path direct")
                end()
                rearm("path direct")
            }
            // An engine that stops while it looks found nothing: starts waiting on it end now. One a
            // start woke that has not come up yet keeps that start's search.
            !running(next) -> if (running(before) && began != null) foundNothing("engine stopped")
            !running(before) -> begin("engine start")
            before?.path == "direct" -> begin("path lost")
        }
        val verdict = verdict()
        if (began != null && verdict is Verdict.NotLooking) {
            log("direct search: ended (${verdict.reason})")
            end()
        }
        changes.value++
    }

    fun localRoute(active: Boolean) {
        localRoute = active
        changes.value++
    }

    /** Starts may wait again after a search that found nothing: a path showed, the network changed, or a capability read changed the offer. */
    fun rearm(why: String) {
        if (!foundNothing) return
        foundNothing = false
        log("direct wait: armed again ($why)")
        changes.value++
    }

    /** The client is gone: everything known about its engine goes with it. */
    fun reset() {
        end()
        status = null
        localRoute = false
        foundNothing = false
        changes.value++
    }

    /**
     * Waits for a [Verdict] other than [Verdict.Searching], at most until
     * [boundMs] after the search began. A start begins a search only when it
     * has to wake the engine ([wake]); a running engine with no search under
     * way has nothing to wait for, and the start is answered at once.
     * Returns the verdict it ends on; [Verdict.Searching] when the time ran
     * out, there was no search, or [stillCurrent] turned false.
     */
    suspend fun await(wake: () -> Unit, stillCurrent: () -> Boolean): Verdict {
        val first = verdict()
        if (first != Verdict.Searching) {
            log("direct wait: none (${nameOf(first)})")
            return first
        }
        val engine = status?.engine ?: "unknown"
        val start = began ?: if (engine == "starting" || engine == "active") {
            log("direct wait: none (engine running, no search)")
            return Verdict.Searching
        } else {
            wake()
            begin("start")
        }
        val left = start + boundMs - now()
        if (left <= 0) {
            log("direct wait: none (search over)")
            return Verdict.Searching
        }
        log("direct wait: waiting up to $left of $boundMs ms (${status?.adviceReason ?: "no_status"}, engine $engine)")
        val waitStart = now()
        val ended = withTimeoutOrNull(left) {
            changes.first { !stillCurrent() || verdict() != Verdict.Searching }
            verdict()
        }
        val why = if (!stillCurrent()) "client_changed" else ended?.let(::nameOf) ?: "time ran out"
        log("direct wait: ended after ${now() - waitStart} ms: $why")
        return ended ?: Verdict.Searching
    }

    private fun begin(why: String): Long {
        began?.let { return it }
        val at = now()
        began = at
        timer?.cancel()
        timer = scope.launch {
            delay(boundMs)
            if (began != at) return@launch
            if (verdict() != Verdict.Searching) return@launch end()
            foundNothing("no path within $boundMs ms ($why)")
        }
        log("direct search: began ($why)")
        return at
    }

    /** The search under way ended with no path: starts do not wait until [rearm], and those waiting end now. */
    private fun foundNothing(how: String) {
        end()
        foundNothing = true
        log("direct search: $how; starts do not wait until a path, a network change, a client change or a changed offer")
        changes.value++
    }

    private fun end() {
        timer?.cancel()
        timer = null
        began = null
    }

    private fun nameOf(verdict: Verdict): String = when (verdict) {
        Verdict.Path -> "direct"
        Verdict.NoPath -> "no_path_found"
        is Verdict.NotLooking -> verdict.reason
        Verdict.Searching -> "searching"
    }

    private companion object {
        /** Advice reasons the search can still change. Any other reason, known or not, waits for nothing. */
        val WAITABLE = setOf("not_enrolled", "path_unconfirmed")
    }
}
