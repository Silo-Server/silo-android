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
 * `not_enrolled` hides it from the reason until the bundle has enrolled. It
 * does not end the search: only a reason that rules Direct out does.
 *
 * A search begins when the engine starts, when a path is lost while the
 * engine may still find it again, or when the network changes with the engine
 * running and no path ([networkChanged]); it runs for [boundMs] from then,
 * whichever connection path the device is on. A change between the two with
 * no path neither begins nor ends it; leaving Direct only with its path up
 * reads as a path lost until the bundle has enrolled again.
 *
 * A search ends with a path, or without one. Only one end records that the
 * network found nothing: the bound passed while the engine ran and looked,
 * with only its path missing. That is `path_unconfirmed` on Automatic, and on
 * Direct only no path while the client holds a ticket ([enrolled]): Direct
 * only's status reads the same without one. Then starts do not wait until a
 * path shows, the network changes, the client changes ([reset]), a capability
 * read changes whether Direct is offered ([rearm]), or [FINDING_MS] have
 * passed since the last search that ran out that way. Every other end (the
 * engine stopped, it never got a ticket, the Local route came up, a reason
 * ruled Direct out, the bound passed while the process could not run) ends
 * the search and the starts waiting on it at once, and the next start waits
 * on a search again. A start waits only for what is left of the search it
 * finds, and not at all on one during which the bundle reported a fact.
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
    /** Whether the client holds a ticket: on Direct only the status does not tell a missing ticket from a missing path. */
    private val enrolled: () -> Boolean,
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
    /**
     * The facts the bundle listed when a network change began the search under
     * way, until it reports without them: the old network's, which the bundle
     * may go on reporting until it has noticed the change itself. They still
     * end the waits ([verdict]); they neither end that search nor mark it.
     */
    private var oldFacts = emptySet<String>()
    private var localRoute = false
    private var began: Long? = null
    private var timer: Job? = null
    /** Counts the searches that ended with none taking their place: a start waiting on one ends with it. */
    private var endings = 0L
    /** The search under way met a fact of the bundle's: no start waits on it, the fact gone again or not. */
    private var metFact = false
    /** When a search last ran out with no path ([now]); null with no such finding. */
    private var foundNothingAt: Long? = null
    /** Only a completed no-path search can renew its wait on an engine that never parked. */
    private var renewWhenEligible = false
    /** Moves on every change a waiting start must look at again, a search's end among them. */
    private val changes = MutableStateFlow(0L)

    fun verdict(): Verdict {
        if (localRoute) return Verdict.NotLooking("local_route")
        val status = status
        if (status != null && hasPath(status)) return Verdict.Path
        status?.let(::finding)?.let { return Verdict.NotLooking(it) }
        if (findingHolds()) return Verdict.NoPath
        if (status == null || searchable(status)) return Verdict.Searching
        return Verdict.NotLooking(status.adviceReason)
    }

    /** The client's latest status: a search begins when its engine starts or it loses its path, and ends with a path or a stopped engine. */
    fun observe(next: DirectStatus) {
        val before = status
        status = next
        // The bundle has noticed a network change once it reports without what the old network left.
        oldFacts = oldFacts intersect next.facts.toSet()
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
            // The client's statuses keep only the newest: an engine seen active and then starting
            // was stopped in between, and looks from the start again.
            before?.engine == "active" && next.engine == "starting" -> {
                ended("engine stopped")
                begin("engine start")
            }
            // Only a path that was there can be lost: Direct only's advice with none is not one,
            // and a change of connection path alone begins nothing and ends nothing.
            before != null && hasPath(before) && searchable(next) -> begin("path lost")
        }
        // A reason that rules Direct out ends the search. A fact alone does not: it ends the waits
        // ([verdict], and [await] once the fact is gone), and the search runs on to its finding
        // where the engine is still looking.
        when {
            localRoute -> ended("local_route")
            !hasPath(next) && !searchable(next) && next.adviceReason !in oldFacts -> ended(next.adviceReason)
        }
        if (began != null && next.facts.any { it in FINDINGS && it !in oldFacts }) metFact = true
        changes.value++
    }

    fun localRoute(active: Boolean) {
        localRoute = active
        if (active) ended("local_route")
        changes.value++
    }

    /** Starts may wait again after a search that found nothing: a path showed, the network changed, or a capability read changed the offer. */
    fun rearm(why: String) {
        if (foundNothingAt == null) return
        foundNothingAt = null
        log("direct wait: armed again ($why)")
        changes.value++
    }

    /**
     * The default network changed: a finding goes ([rearm]), and an engine
     * running with no path looks again on the new network, so its search
     * begins again there. A start waiting on the search it replaces waits on,
     * no longer than it would have ([await]). The bundle may notice the change
     * later than this does, so the facts it lists now are taken for the old
     * network's ([oldFacts]).
     */
    fun networkChanged() {
        rearm("network change")
        val status = status ?: return
        if (localRoute || !running(status) || hasPath(status)) return
        // The new search takes the old one's place: a start waiting on the old one waits on.
        if (began != null) log("direct search: ended (network change)")
        stop()
        oldFacts = status.facts.filterTo(mutableSetOf()) { it in FINDINGS }
        begin("network change")
        changes.value++
    }

    /** The client is gone: everything known about its engine goes with it. */
    fun reset() {
        end()
        status = null
        localRoute = false
        foundNothingAt = null
        changes.value++
    }

    /**
     * Waits for a [Verdict] other than [Verdict.Searching], at most until
     * [boundMs] after the search began, and no longer than a search lasts: a
     * search that a network change begins again keeps the start waiting until
     * that same time, one that ends with none under way ends the wait, and so
     * does a fact the search meets, gone again or not by the time the start looks.
     * A start wakes a parked engine ([wake]). A running engine can also
     * get a new bound once its no-path finding expires or is cleared, if
     * Direct is still offered and only path confirmation is missing.
     * Returns the verdict it ends on;
     * [Verdict.Searching] when the time ran out, the search ended without a
     * path, there was no search, or [stillCurrent] turned false.
     */
    suspend fun await(wake: () -> Unit, stillCurrent: () -> Boolean, offered: Boolean = true): Verdict {
        val first = verdict()
        if (first != Verdict.Searching) {
            log("direct wait: none (${nameOf(first)})")
            return first
        }
        val engine = status?.engine ?: "unknown"
        val start = began ?: when {
            !running(status) -> {
                wake()
                begin("start")
            }
            offered && renewWhenEligible && status?.adviceReason == "path_unconfirmed" ->
                begin("renewed confirmation", renewal = true)
            else -> {
                log("direct wait: none (engine running, no search)")
                return Verdict.Searching
            }
        }
        if (metFact) {
            log("direct wait: none (the search met a fact)")
            return Verdict.Searching
        }
        val left = start + boundMs - now()
        if (left <= 0) {
            log("direct wait: none (search over)")
            return Verdict.Searching
        }
        log("direct wait: waiting up to $left of $boundMs ms (${status?.adviceReason ?: "no_status"}, engine $engine)")
        val waitStart = now()
        val waitingOn = endings
        val changed = withTimeoutOrNull(left) {
            changes.first { !stillCurrent() || verdict() != Verdict.Searching || endings != waitingOn || metFact }
        }
        val verdict = verdict()
        val why = when {
            changed == null -> "time ran out"
            !stillCurrent() -> "client_changed"
            verdict != Verdict.Searching -> nameOf(verdict)
            endings != waitingOn -> "search ended"
            else -> "the search met a fact"
        }
        log("direct wait: ended after ${now() - waitStart} ms: $why")
        return if (changed != null && stillCurrent()) verdict else Verdict.Searching
    }

    /**
     * Whether a path is there, or comes in what is left of the search's time,
     * for a caller that is no start: it wakes no engine and begins no search.
     * An engine that is not running yet gets the whole [boundMs]; one that had
     * its time, or whose search met a fact, gets none. Ends as [await] does.
     */
    suspend fun awaitPath(stillCurrent: () -> Boolean): Boolean {
        if (verdict() == Verdict.Searching && !metFact) {
            val left = began?.let { it + boundMs - now() } ?: if (running(status)) 0 else boundMs
            val waitingOn = endings
            withTimeoutOrNull(left) {
                changes.first { !stillCurrent() || verdict() != Verdict.Searching || endings != waitingOn || metFact }
            }
        }
        return stillCurrent() && verdict() == Verdict.Path
    }

    private fun begin(why: String, renewal: Boolean = false): Long {
        began?.let { return it }
        renewWhenEligible = false
        val at = now()
        began = at
        metFact = false
        timer?.cancel()
        timer = scope.launch {
            delay(boundMs)
            if (began != at) return@launch
            val late = now() - at - boundMs
            val status = status
            when {
                // A frozen engine provided no fresh evidence. A later start can retry the renewal.
                late > LATE_MS -> ended("bound passed $late ms late", renew = renewal)
                // Each search that runs out is fresh evidence: a finding that holds is stamped again.
                status != null && running(status) && looking(status) ->
                    foundNothing("no path within $boundMs ms ($why)")
                else -> ended("bound passed, ${status?.adviceReason ?: "no_status"}, engine ${status?.engine ?: "unknown"}")
            }
        }
        log("direct search: began ($why)")
        return at
    }

    /** The search under way ran out with the engine looking and no path: starts do not wait until [rearm] or for [FINDING_MS], and those waiting end now. */
    private fun foundNothing(how: String) {
        end(renew = true)
        foundNothingAt = now()
        log("direct search: $how; starts do not wait for ${FINDING_MS / 60_000} minutes, or until a path, a network change, a client change or a changed offer")
        changes.value++
    }

    /** A search found nothing on this network, not longer ago than [FINDING_MS]. */
    private fun findingHolds() = foundNothingAt?.let { now() - it < FINDING_MS } == true

    /** The search under way ended without a path and without a finding: starts waiting on it end now, and the next one may wait again. */
    private fun ended(why: String, renew: Boolean = false) {
        if (began == null) return
        log("direct search: ended ($why)")
        end(renew)
        changes.value++
    }

    /** The search under way is over, and none takes its place. */
    private fun end(renew: Boolean = false) {
        stop()
        renewWhenEligible = renew
        endings++
    }

    private fun stop() {
        timer?.cancel()
        timer = null
        began = null
        oldFacts = emptySet()
    }

    private fun running(s: DirectStatus?) = s?.engine == "starting" || s?.engine == "active"

    private fun hasPath(s: DirectStatus) = s.advice == "direct" && s.path == "direct"

    /** Direct only with no path: Direct is advised all the same. */
    private fun directOnlyNoPath(s: DirectStatus) = s.advice == "direct" && s.path != "direct"

    /** A reason the engine can still change, or Direct only with no path: it may find a path. */
    private fun searchable(s: DirectStatus) = s.adviceReason in WAITABLE || directOnlyNoPath(s)

    /** Only the path is missing: enrolled and confirming one, on Automatic by its reason, on Direct only by the ticket the client holds. */
    private fun looking(s: DirectStatus) = s.adviceReason == "path_unconfirmed" || (directOnlyNoPath(s) && enrolled())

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

        /** How long a search that found nothing keeps starts from waiting: as long as the longest of the bundle's own facts (`udp_slow`). */
        const val FINDING_MS = 600_000L

        /** How late the bound's timer may fire and still count: later, the process did not run for part of the search. */
        private const val LATE_MS = 1_000L
    }
}
