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
 * A path is there when the advice and the path both read Direct. The advice
 * alone does not say it: Direct only advises Direct whether or not a path is
 * there, and the path can read `direct` while the advice is regular (a ticket
 * that no longer counts being renewed, or a new enrollment after the switch
 * from Direct only). The engine is looking while it runs with no path and
 * either its reason is one it can still change ([WAITABLE]) or it is on
 * Direct only. A fact the bundle found about the network (`udp_blocked`,
 * `udp_slow`, `direct_unavailable`) ends any wait, whatever the reason reads:
 * `not_enrolled` hides it from the reason until the bundle has enrolled.
 *
 * A search begins when the engine starts, when a path is lost while the
 * engine may still find it again, or when the network changes with the engine
 * running and no path ([networkChanged]); it runs for [boundMs] from then,
 * whichever connection path the device is on, and a change between the two
 * neither begins nor ends it. It ends with a path, or without one. Only one
 * end records that the network found nothing: the bound passed while the
 * engine ran and looked, with only its path missing (`path_unconfirmed`, or
 * Direct only with no path). Then starts do not wait until a path shows, the
 * network changes, the client changes ([reset]) or a capability read changes
 * whether Direct is offered ([rearm]). Every other end (the engine stopped,
 * it never got a ticket, the Local route came up, a reason or a fact ruled
 * Direct out, the network changed, the bound passed while the process could
 * not run) ends the search and the starts waiting on it at once, and the next
 * start waits on a search again. A start waits only for what is left of the
 * search it finds.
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
        /** A path is there: the advice and the path are Direct. */
        data object Path : Verdict

        /** The last search ran out with no path. */
        data object NoPath : Verdict

        /** Nothing to look for: [reason] is why Direct is out (a fact such as `udp_slow`, `local_route`, ...). */
        data class NotLooking(val reason: String) : Verdict

        /** The engine may still find a path (it is enrolling or confirming one). */
        data object Searching : Verdict
    }

    private var status: DirectStatus? = null
    private var localRoute = false
    private var began: Long? = null
    private var timer: Job? = null
    private var foundNothing = false
    /** Moves on every change a waiting start must look at again, a search's end among them. */
    private val changes = MutableStateFlow(0L)

    fun verdict(): Verdict {
        if (localRoute) return Verdict.NotLooking("local_route")
        val status = status
        if (status != null && hasPath(status)) return Verdict.Path
        status?.let(::finding)?.let { return Verdict.NotLooking(it) }
        if (foundNothing) return Verdict.NoPath
        if (status == null || searchable(status)) return Verdict.Searching
        return Verdict.NotLooking(status.adviceReason)
    }

    /** The client's latest status: a search begins when its engine starts or it loses its path, and ends with a path or a stopped engine. */
    fun observe(next: DirectStatus) {
        val before = status
        status = next
        when {
            hasPath(next) -> {
                if (began != null) log("direct search: path direct")
                end()
                rearm("path direct")
            }
            // An engine that stops could not look: the search ends with no finding, and starts
            // waiting on it end now. One a start woke that has not come up yet keeps that start's search.
            !running(next) -> if (running(before)) ended("engine stopped")
            !running(before) -> begin("engine start")
            // Only a path that was there can be lost: Direct only's advice with none is not one,
            // and a change of connection path alone begins nothing and ends nothing.
            before != null && hasPath(before) && searchable(next) && finding(next) == null -> begin("path lost")
        }
        val verdict = verdict()
        if (verdict is Verdict.NotLooking) ended(verdict.reason)
        changes.value++
    }

    fun localRoute(active: Boolean) {
        localRoute = active
        if (active) ended("local_route")
        changes.value++
    }

    /** Starts may wait again after a search that found nothing: a path showed, the network changed, or a capability read changed the offer. */
    fun rearm(why: String) {
        if (!foundNothing) return
        foundNothing = false
        log("direct wait: armed again ($why)")
        changes.value++
    }

    /**
     * The default network changed: a finding goes ([rearm]), and an engine
     * running with no path looks again on the new network, so its search
     * begins again there. A start waiting on the search it replaces ends now.
     */
    fun networkChanged() {
        rearm("network change")
        val status = status ?: return
        if (localRoute || !running(status) || hasPath(status)) return
        ended("network change")
        begin("network change")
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
     * [boundMs] after the search began, and no longer than the search lasts.
     * A start begins a search only when it has to wake the engine ([wake]); a
     * running engine with no search under way has nothing to wait for, and
     * the start is answered at once. Returns the verdict it ends on;
     * [Verdict.Searching] when the time ran out, the search ended without a
     * path, there was no search, or [stillCurrent] turned false.
     */
    suspend fun await(wake: () -> Unit, stillCurrent: () -> Boolean): Verdict {
        val first = verdict()
        if (first != Verdict.Searching) {
            log("direct wait: none (${nameOf(first)})")
            return first
        }
        val engine = status?.engine ?: "unknown"
        val start = began ?: if (running(status)) {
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
        val changed = withTimeoutOrNull(left) {
            changes.first { !stillCurrent() || verdict() != Verdict.Searching || began != start }
        }
        val verdict = verdict()
        val why = when {
            changed == null -> "time ran out"
            !stillCurrent() -> "client_changed"
            verdict != Verdict.Searching -> nameOf(verdict)
            else -> "search ended"
        }
        log("direct wait: ended after ${now() - waitStart} ms: $why")
        return if (changed != null && stillCurrent()) verdict else Verdict.Searching
    }

    private fun begin(why: String): Long {
        began?.let { return it }
        val at = now()
        began = at
        timer?.cancel()
        timer = scope.launch {
            delay(boundMs)
            if (began != at) return@launch
            val late = now() - at - boundMs
            val status = status
            when {
                // The timer fired well after the bound: the process was frozen for part of the search, and the engine with it.
                late > LATE_MS -> ended("bound passed $late ms late")
                running(status) && status != null && looking(status) && verdict() == Verdict.Searching ->
                    foundNothing("no path within $boundMs ms ($why)")
                else -> ended("bound passed, ${status?.adviceReason ?: "no_status"}, engine ${status?.engine ?: "unknown"}")
            }
        }
        log("direct search: began ($why)")
        return at
    }

    /** The search under way ran out with the engine looking and no path: starts do not wait until [rearm], and those waiting end now. */
    private fun foundNothing(how: String) {
        end()
        foundNothing = true
        log("direct search: $how; starts do not wait until a path, a network change, a client change or a changed offer")
        changes.value++
    }

    /** The search under way ended without a path and without a finding: starts waiting on it end now, and the next one may wait again. */
    private fun ended(why: String) {
        if (began == null) return
        log("direct search: ended ($why)")
        end()
        changes.value++
    }

    private fun end() {
        timer?.cancel()
        timer = null
        began = null
    }

    private fun running(s: DirectStatus?) = s?.engine == "starting" || s?.engine == "active"

    private fun hasPath(s: DirectStatus) = s.advice == "direct" && s.path == "direct"

    /** Direct only with no path: Direct is advised all the same. */
    private fun directOnlyNoPath(s: DirectStatus) = s.advice == "direct" && s.path != "direct"

    /** A reason the engine can still change, or Direct only with no path: it may find a path. */
    private fun searchable(s: DirectStatus) = s.adviceReason in WAITABLE || directOnlyNoPath(s)

    /** Only the path is missing: enrolled and confirming one, or on Direct only, where a missing ticket reads the same. */
    private fun looking(s: DirectStatus) = s.adviceReason == "path_unconfirmed" || directOnlyNoPath(s)

    /** A fact the bundle found about this network that rules Direct out, whatever the reason reads. */
    private fun finding(s: DirectStatus) = s.facts.firstOrNull { it in FINDINGS }

    private fun nameOf(verdict: Verdict): String = when (verdict) {
        Verdict.Path -> "direct"
        Verdict.NoPath -> "no_path_found"
        is Verdict.NotLooking -> verdict.reason
        Verdict.Searching -> "searching"
    }

    companion object {
        /** Advice reasons the search can still change. Any other reason, known or not, waits for nothing and holds nothing. */
        val WAITABLE = setOf("not_enrolled", "path_unconfirmed")

        /** The bundle's own findings about the network, listed in the status's facts while they hold. */
        private val FINDINGS = setOf("udp_blocked", "udp_slow", "direct_unavailable")

        /** How late the bound's timer may fire and still count: later, the process did not run for part of the search. */
        private const val LATE_MS = 1_000L
    }
}
