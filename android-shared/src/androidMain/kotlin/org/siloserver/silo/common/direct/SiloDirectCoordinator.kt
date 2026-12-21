package org.siloserver.silo.common.direct

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaTransport
import org.siloserver.direct.PlanRoute
import org.siloserver.direct.Reading
import org.siloserver.direct.SiloDirectException
import org.siloserver.silo.common.BuildConfig
import org.siloserver.silo.model.playback.MediaTransportBinding
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.MediaTransportAdvice
import org.siloserver.silo.repository.SignOutTarget

/**
 * Owns at most one Silo Direct client: the one for the active server and its
 * durable signed-in account, made only once that server's capability document
 * says the account can use Direct. It is the only code that calls the bundle:
 * it hands the client the capability document, the connection path and the
 * local route, reports intents, answers `enroll` and `refresh_capability`, and
 * withdraws and closes on sign-out (contract v1, steps 2 to 5, 8 and 12). For
 * playback it advises the transport and opens, re-authorizes and closes plans
 * (steps 6 and 7), each tied to the client that answered: a [DirectBinding]
 * and the [DirectPlanHandle]s made from it act only while that client is the
 * one served.
 *
 * Its state is confined to [scope], which must run one coroutine at a time.
 * Coroutines still interleave at every suspension, so two rules hold: the
 * account served and its client change only under [lifecycle], and every job
 * that suspends captures [generation] and does nothing once it has moved.
 * Each change of account, each failure that ends one, and each "stop acting"
 * moves it.
 */
class SiloDirectCoordinator(
    private val scope: CoroutineScope,
    private val clients: DirectClientFactory,
    private val server: DirectServer,
    private val log: (String) -> Unit,
    /** Where plan action handlers run: off [scope]'s one thread in the app, so a slow handler holds nothing here up. */
    private val handlers: CoroutineContext = EmptyCoroutineContext,
    private val withdrawTimeoutMs: Long = WITHDRAW_TIMEOUT_MS,
    private val maxRetryAfterSeconds: Long = MAX_RETRY_AFTER_SECONDS,
    /** How long [mediaTransport] waits on a Direct-only device for a client still being decided. */
    private val decisionWaitMs: Long = DECISION_WAIT_MS,
    /** How long a Direct-only start with no usable client waits for its account's Local route ([withoutClient]). */
    private val localRouteWaitMs: Long = LOCAL_ROUTE_WAIT_MS,
    /**
     * Whether [mediaTransport] first waits (within [decisionWaitMs]) for the
     * stored connection path of the account the start is made as: the
     * starter's coordinator does, so a start at process start or right after
     * an account switch does not take another account's value, or the
     * default, for it.
     */
    private val awaitsConnectionPath: Boolean = false,
    /** How long one search for a path may hold starts ([DirectPathSearch]). */
    directSearchMs: Long = DIRECT_SEARCH_MS,
    /**
     * Monotonic milliseconds. The app passes a clock that keeps counting while
     * the device sleeps, so a bound that passed asleep reads as late and
     * records no finding; tests pass the scheduler's clock.
     */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Keeps the direct path up while the app is open ([followPresence]). */
    private val presence: DirectPathPresence = RepeatedIntentPresence(scope),
    /**
     * Whether the regular path measured much faster than the direct one for
     * this saved account ([DirectAccount.localAccountId]) on the network in
     * use ([DirectRouteComparison.prefersRegular]).
     */
    private val regularIsMuchFaster: (localAccountId: String) -> Boolean = { false },
) {
    /** [scope]'s dispatcher, for suspending callers that must run confined to it. */
    private val confined = scope.coroutineContext.minusKey(Job)

    private val _state = MutableStateFlow(DirectState(hasClient = false, reason = "not_started", status = null))

    /** Whether a client exists, why not, and its latest status. */
    val state: StateFlow<DirectState> = _state.asStateFlow()

    /**
     * Takes the actions of open plans; the playback side sets it. A handler
     * set later is offered the plan actions still pending, each once.
     */
    @Volatile
    var planActionHandler: DirectPlanActionHandler? = null
        set(value) {
            field = value
            if (value != null) scope.launch { offerPending() }
        }

    // Inputs
    /** The latest account; a start with no client follows it while it waits ([withoutClient]). */
    private val accounts = MutableStateFlow<DirectAccount?>(null)
    private var account: DirectAccount?
        get() = accounts.value
        set(value) { accounts.value = value }
    /**
     * The active account's setting. It arrives apart from the account, so a
     * client made in the moment between an account switch and its setting
     * starts on the previous account's value; the setting that follows
     * corrects it, and the bundle enrolls again with it.
     */
    @Volatile
    private var connectionPath = ConnectionPath.AUTOMATIC

    /**
     * The saved account ([DirectAccount.localAccountId]) whose stored value
     * [connectionPath] holds, with that value, wrapped so "none read yet"
     * differs from "read for no account". The two are published together, so
     * a reader on another thread never pairs one account with another's value
     * ([followsRuleFive]). Only a coordinator that `awaitsConnectionPath` reads it.
     */
    private val pathOwner = MutableStateFlow<PathOwner?>(null)

    private data class PathOwner(val localAccountId: String?, val path: ConnectionPath)

    /** Whether this device's connection path is `direct_only`, as last set. Read from any thread. */
    val isDirectOnly: Boolean get() = connectionPath == ConnectionPath.DIRECT_ONLY
    /** The server entry ID of the published Local route; a start with no client waits on it ([withoutClient]). */
    private val localRouteEntryId = MutableStateFlow<String?>(null)
    /**
     * The server entry and account signing out: no client for them until the
     * sign-out is over. An update for a new login can arrive while the old
     * one is leaving, so [signingOut] rechecks the durable login on exit.
     */
    private var retiring: Pair<String, String?>? = null
    private var retired = false

    // Remembered for the rest of the process
    /** Why Direct is off in this process: the bundle's native library did not load. */
    private var disabled: String? = null
    /** The client identity whose creation failed, and why; not tried again until the identity changes. */
    private var failedKey: DirectClientKey? = null
    private var failedReason = ""

    // Remembered until the next foreground
    /**
     * Saved addresses that answered without the capability or identity
     * operation since the last foreground. A proxy answers the same 404 while
     * its server restarts, and a server can be updated under a running app.
     */
    private val unsupported = mutableSetOf<String>()
    /** Saved addresses asked for their `server_id` since the last foreground. */
    private val identityAsked = mutableSetOf<String>()

    // The account served and its client
    private val lifecycle = Mutex()
    // Written only on [scope]; volatile so [isServed] can be read off it without a suspension.
    @Volatile
    private var generation = 0L

    /** The generation as of the last stop: it only grows, so each stop is a new value ([awaitGone]). */
    private val stopped = MutableStateFlow(0L)
    /** The account that may get a client; its document decides. */
    private var target: DirectAccount? = null
    @Volatile
    private var targetKey: DirectClientKey? = null
    @Volatile
    private var client: DirectClient? = null
    /** Statuses and settings can arrive during the first handover, but the client cannot advise playback yet. */
    private var firstCapabilityPending = false
    private val playbackClient: DirectClient? get() = if (firstCapabilityPending) null else client
    private var localRouteActive = false
    private var observer: Job? = null
    private var capabilityJob: Job? = null
    /** Waits to fetch the document again for a host that was not ready ([awaitHost]). */
    private var hostJob: Job? = null
    /** The running enrollments, by action ID. */
    private val actionJobs = mutableMapOf<String, Job>()
    /** IDs of the actions in the latest status that have been started or handed to a handler. */
    private val started = mutableSetOf<String>()
    private var latest: DirectStatus? = null
    /** A capability fetch or an enrollment waited for the account's own login. */
    private var waitingForLogin = false
    /** The last capability fetch brought no document; a network that comes up fetches again. */
    private var capabilityFailed = false
    /** The served client's search for a path, which an Automatic start waits on ([awaitDirect]). */
    private val search = DirectPathSearch(scope, directSearchMs, now, log, enrolled = { enrolled })
    /**
     * The served client took a ticket, and since then the bundle has not asked
     * for another, the connection path has not changed (the bundle stops
     * counting the ticket) and the client is the same. Off for as long as an
     * enrollment is under way, a renewal ahead of time included: off wrongly
     * only costs a finding that is not recorded ([DirectPathSearch]).
     */
    private var enrolled = false

    private var inForeground = false
    /** The plans open on the served client, each a play of its account's own login: they hold [presence] in the background. */
    private val openPlans = mutableSetOf<DirectPlanHandle>()
    /** The account the last [reconcile] ran for: until it is the latest, that account is not decided ([undecided]). */
    private val reconciled = MutableStateFlow<DirectAccount?>(null)
    /** Why [presence] is released, or null while it is held: logged on change only. */
    private var released: String? = "not_started"

    /** The client identity whose last capability document allowed Direct ([DirectState.offered]). */
    private var allowedFor: DirectClientKey? = null
    /** The last refused enrollment's problem code, and the client identity it was refused for. */
    private var enrollRefusal: Pair<DirectClientKey, String>? = null

    /** The active server and account, or null with none. A change of client identity closes the old client first. */
    fun update(account: DirectAccount?) {
        scope.launch {
            this@SiloDirectCoordinator.account = account
            if (retired) {
                retiring = null
                retired = false
            }
            reconcile()
            // The login in use may have changed with it (a borrowed identity begins or ends).
            followPresence()
        }
    }

    /** The app came to the foreground: the document is fetched again (Silo rule 1) and a missing `server_id` asked for. */
    fun foreground() {
        scope.launch {
            identityAsked.clear()
            unsupported.clear()
            inForeground = true
            followPresence()
            reconcile(refetch = true)
        }
    }

    /**
     * The app left the foreground. While a plan is open the path is still
     * held ([followPresence]); with none, the bundle parks the engine once
     * the last intents lapse.
     */
    fun background() {
        scope.launch {
            inForeground = false
            followPresence()
        }
    }

    /**
     * Holds [presence] while the app is in the foreground or a plan is open
     * ([openPlans]), and Direct is usable for the account: a client, its
     * account's own login, no Local route, no battery saver, a status that
     * does not rule Direct out, and no enrollment the server refused for this
     * client ([refused]). Releases it otherwise. Runs on every change of those.
     */
    private suspend fun followPresence() {
        // The one suspension first: every other condition is read after it, with
        // none between the reading and the hold, so a change meanwhile is not lost.
        var checked: DirectAccount?
        var ownLogin: Boolean
        do {
            checked = target
            ownLogin = ownLoginOf(checked)
        } while (checked !== target)
        val current = client
        val status = latest
        val why = when {
            current == null -> "no_client"
            !inForeground && openPlans.isEmpty() -> "background"
            localRouteActive -> "local_route"
            status?.lowPower == true -> "low_power"
            // Any reason but the two a search can still change rules Direct out, a reason this build
            // does not know included (contract v1: an unknown reason reads as Direct unavailable).
            status != null && status.advice != "direct" && status.adviceReason !in DirectPathSearch.WAITABLE ->
                status.adviceReason.ifEmpty { "unknown" }
            // The bundle forgets a refusal at every capability handover and would enroll again; a
            // detail page or a play still reports its intent, and that is the retry.
            refused() -> "enroll_refused"
            !ownLogin -> "not_own_login"
            else -> null
        }
        if (why == null && current != null) {
            presence.hold(current)
            if (released != null) log("direct presence: held")
        } else {
            presence.release()
            if (released != why) log("direct presence: released ($why)")
        }
        released = why
    }

    /** Whether the server refused an enrollment of the served client with a code the bundle holds Direct off for. */
    private fun refused(): Boolean = enrollRefusal?.let { (key, code) -> key == targetKey && code in REFUSING } == true

    /** The connection path on this device, as the settings store holds it for the saved account [localAccountId] (null: none). */
    fun connectionPath(path: ConnectionPath, localAccountId: String?) {
        scope.launch {
            val changed = path != connectionPath
            if (changed) {
                connectionPath = path
                enrolled = false
            }
            // Before the state the session manager's check follows (`directOnly`): when that state
            // says the setting changed, both values a reader on another thread reads (isDirectOnly,
            // and this pair, which followsRuleFive reads) already hold it. Nothing here suspends, so
            // a start waiting on this coroutine's thread reads all of it at once.
            pathOwner.value = PathOwner(localAccountId, path)
            if (changed) {
                client?.let { guarded("connection path") { it.setConnectionPath(path) } }
                _state.value = _state.value.copy(directOnly = isDirectOnly)
            }
        }
    }

    /** A failed read invalidates only that account's saved path, until its next successful read. */
    internal fun invalidateConnectionPath(localAccountId: String?) {
        scope.launch {
            if (pathOwner.value?.localAccountId == localAccountId) pathOwner.value = null
        }
    }

    /** The server entry ID of the published local route, or null with none. */
    fun localRoute(entryId: String?) {
        scope.launch {
            localRouteEntryId.value = entryId
            applyLocalRoute()
        }
    }

    /** What the viewer may access changed, or the server said the capability changed: fetch it again. */
    fun invalidateCapability() {
        scope.launch { lifecycle.withLock { fetchCapability() } }
    }

    /** The default network came up or changed. Fetches the document again only when the last fetch brought none. */
    fun networkAvailable() {
        scope.launch {
            search.networkChanged()
            if (!capabilityFailed) return@launch
            lifecycle.withLock { if (capabilityFailed) fetchCapability() }
        }
    }

    /** Sent only to a client, and only while its account's own login is the one in use. */
    fun noteIntent(intent: Intent) {
        scope.launch {
            val current = client ?: return@launch
            if (!ownLoginOf(target)) return@launch
            if (current === client) guarded("intent") { current.noteIntent(intent) }
        }
    }

    // Playback (contract v1 steps 6 and 7)

    /**
     * The `media_transport` for a start or user-intent replan that [scope]
     * sends. With a client and [scope] its account's own durable login, the
     * client's answer. The check and the call run with no suspension between
     * them on the confined scope, so the client checked is the client asked,
     * and the answer's binding names it.
     *
     * Without a usable client (none, or one whose call failed), a Direct-only
     * device never plays as before Silo Direct (Silo rule 5): for the latest
     * account's own login the answer is [MediaTransportAdvice.LocalOnly] on
     * that account's active Local route, else [MediaTransportAdvice.Stop].
     * While its client is still being decided it first waits for that, at
     * most [decisionWaitMs], then, off the Local route, for the route, at
     * most [localRouteWaitMs]. Everything else is not eligible, and the
     * request goes out as it did before Silo Direct.
     *
     * On an Automatic device the account's own login first waits for Direct
     * ([awaitDirect]) unless [waitForDirect] is false: a retry or a replan,
     * which must not be held up. Where the regular path measured much faster
     * it waits for no path and gets regular, the client not asked; a
     * [recovery] is not a new choice of path, and asks the client.
     */
    suspend fun mediaTransport(
        scope: AuthScopeSnapshot,
        waitForDirect: Boolean = true,
        recovery: Boolean = false,
    ): MediaTransportAdvice {
        if (!waitForDirect) return answer(scope, "no wait", decided = false, recovery = recovery)
        val asking = now()
        awaitDirect(scope)
        return answer(scope, null, decided = true, since = asking)
    }

    /**
     * The first half of a start's [mediaTransport], which a caller holding a
     * lock runs before it takes it: the waits for the start's account and
     * its client to be decided ([awaitDecision]) and, on an Automatic device,
     * for Direct ([awaitDirectPath]). No advice is asked; [adviseAfterWait]
     * asks it, at once.
     */
    suspend fun awaitDirect(scope: AuthScopeSnapshot): Unit = withContext(confined) {
        log("direct transport: asked (start)")
        awaitDecision(scope)
        if (pathHeldFor(scope) && !isDirectOnly) awaitDirectPath(scope)
    }

    /**
     * The second half of a start's [mediaTransport], after [awaitDirect]: it
     * waits for nothing, so what [awaitDirect] waited for is not waited for twice.
     */
    suspend fun adviseAfterWait(scope: AuthScopeSnapshot): MediaTransportAdvice = answer(scope, null, decided = true)

    /**
     * Asks for the advice, without waiting for Direct, and logs it; [asked]
     * names the ask when [awaitDirect] did not. [decided]: [awaitDecision]
     * already ran for this start.
     */
    private suspend fun answer(
        scope: AuthScopeSnapshot,
        asked: String?,
        decided: Boolean,
        since: Long? = null,
        recovery: Boolean = false,
    ): MediaTransportAdvice = withContext(confined) {
        val asking = since ?: now()
        if (asked != null) log("direct transport: asked ($asked)")
        if (!decided) awaitDecision(scope)
        val (answer, reason) = adviceFor(scope, recovery)
        val why = if (answer is MediaTransportAdvice.Send && reason.isNotEmpty()) " ($reason)" else ""
        log("direct transport: ${answer.label()} after ${now() - asking} ms$why")
        answer
    }

    /** The advice and the bundle's reason for it (empty with none), each start its own. */
    private suspend fun adviceFor(scope: AuthScopeSnapshot, recovery: Boolean): Pair<MediaTransportAdvice, String> {
        if (!pathHeldFor(scope)) return unknownPath() to ""
        val asked = playbackClient
        askClient(scope, recovery)?.let { return it }
        // The wait for the route also ends when a client is made meanwhile (a fetch that
        // outlasted the decision wait): that client answers after all.
        val answer = withoutClient(scope) { playbackClient != null && playbackClient !== asked }
        if (answer == MediaTransportAdvice.Stop && playbackClient !== asked && pathHeldFor(scope)) {
            askClient(scope, recovery)?.let { return it }
        }
        return answer to ""
    }

    private fun MediaTransportAdvice.label(): String = when (this) {
        is MediaTransportAdvice.Send -> transport
        MediaTransportAdvice.NotEligible -> "not eligible"
        MediaTransportAdvice.LocalOnly -> "local only"
        MediaTransportAdvice.Stop -> "stop"
    }

    /**
     * An Automatic start of [scope], the latest account's own login, tries
     * Direct first. Before the first capability read has ended it waits for
     * that read, at most [decisionWaitMs]; then, with a client, it waits on
     * that client's search for a path ([DirectPathSearch.await]). The client
     * is asked after, as before: it says regular when no path came. Nothing
     * is waited for where the start takes the regular path anyway.
     */
    private suspend fun awaitDirectPath(scope: AuthScopeSnapshot) {
        if (account?.let { isAccountLogin(scope, it) } != true) return
        if (takesRegular(scope)) return log("direct wait: none ($REGULAR_FASTER)")
        if (undecided(scope)) {
            log("direct wait: waiting for the capability read")
            withTimeoutOrNull(decisionWaitMs) {
                combine(accounts, reconciled, _state) { _, _, _ -> isDirectOnly || !undecided(scope) }.first { it }
            }
        }
        val current = playbackClient ?: return log("direct wait: none (no_client)")
        if (isDirectOnly || target?.let { isAccountLogin(scope, it) } != true) return
        // The server refused this client. The bundle forgot that at the last capability handover and
        // reads `not_enrolled`, but the answer is known: the play's own intent is the retry, unwaited.
        if (refused()) return log("direct wait: none (enroll_refused)")
        // The start is a committed use: an engine that is not running is asked to start for it.
        search.await(
            offered = allowedFor == targetKey,
            wake = { guarded("intent") { current.noteIntent(Intent.PLAY) } },
            stillCurrent = { client === current },
        )
    }

    /** Whether [scope], its account's own login on an Automatic device, takes the regular path because it measured much faster. */
    private fun takesRegular(scope: AuthScopeSnapshot): Boolean =
        !isDirectOnly && scope.accountId?.let(regularIsMuchFaster) == true

    /**
     * Whether [scope]'s account, the latest, is not decided yet: its change
     * has not been taken in ([reconciled]), or its first capability read has
     * not ended. What was published for the account before it is never read
     * as its own.
     */
    private fun undecided(scope: AuthScopeSnapshot): Boolean {
        val latest = account ?: return false
        if (!isAccountLogin(scope, latest)) return false
        return reconciled.value != latest || (playbackClient == null && _state.value.reason in UNDECIDED)
    }

    /**
     * The served client's answer for [scope], its account's own login: null
     * with no client for it, or when the client's call failed. The check and
     * the call run with no suspension between them. Regular without asking
     * where the scope [takesRegular], unless this is a [recovery].
     */
    private suspend fun askClient(scope: AuthScopeSnapshot, recovery: Boolean): Pair<MediaTransportAdvice, String>? {
        val current = playbackClient ?: return null
        val served = target ?: return null
        if (!isAccountLogin(scope, served)) return null
        val binding = DirectBinding(current, generation, ::isServed)
        if (!recovery && takesRegular(scope)) {
            return MediaTransportAdvice.Send(MediaTransport.REGULAR.wire, binding) to REGULAR_FASTER
        }
        val advice = try {
            current.mediaTransport()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("media transport not taken: ${nameOf(e)}")
            return null
        }
        if (!pathHeldFor(scope)) return unknownPath() to ""
        val sent = if (advice.stop) MediaTransportAdvice.Stop else MediaTransportAdvice.Send(advice.mediaTransport.wire, binding)
        return sent to advice.reason.orEmpty()
    }

    /**
     * [mediaTransport] for a start whose server cannot serve Silo Direct to
     * it (no header-authenticated media): the client is not asked, and a
     * Direct-only device gets the answer it gets with no client. [decided]:
     * the start already waited for [scope]'s decision before its journal lock
     * ([awaitDirect], [awaitRuleFive]), so it is not waited for again; only
     * [withoutClient]'s wait for the Local route remains.
     */
    suspend fun mediaTransportWithoutDirect(scope: AuthScopeSnapshot, decided: Boolean = false): MediaTransportAdvice =
        withContext(confined) {
            if (!decided) awaitDecision(scope)
            if (pathHeldFor(scope)) withoutClient(scope) else unknownPath()
        }

    /**
     * Whether a start [scope] sends follows Silo rule 5 now: its account's
     * stored path is Direct only, or is not held ([pathHeldFor]), which a
     * start that still finds it so is not sent ([unknownPath]). Reads the
     * inputs as they stand, from any thread: it waits for nothing and asks
     * the client nothing. The account and its value are read in one read, so
     * half way through an account switch the new account's value is never
     * taken for the old account's start.
     */
    fun followsRuleFive(scope: AuthScopeSnapshot): Boolean {
        if (!awaitsOwnPath(scope)) return isDirectOnly
        // One read: the account and its value as published together.
        val held = pathOwner.value?.takeIf { it.localAccountId == scope.accountId } ?: return true
        return held.path == ConnectionPath.DIRECT_ONLY
    }

    /**
     * [awaitDirect] for a Watch Party start: while it [followsRuleFive], the
     * waits for its account's stored path and client ([awaitDecision]), as
     * any start's; never the Automatic wait for Direct ([awaitDirectPath]).
     * An Automatic device whose path is held waits for nothing, and does not
     * queue on this coordinator's thread. Answers whether the wait was made.
     */
    suspend fun awaitRuleFive(scope: AuthScopeSnapshot): Boolean {
        if (!followsRuleFive(scope)) return false
        withContext(confined) {
            log("direct wait: stored path and client (Watch Party start)")
            awaitDecision(scope)
        }
        return true
    }

    /** The answer while the start's account has no stored path held ([pathHeldFor]): not sent, and said in the log. */
    private fun unknownPath(): MediaTransportAdvice {
        log("start held: no stored connection path for its account")
        return MediaTransportAdvice.Stop
    }

    /**
     * [mediaTransport]'s answer with no usable client. A [MediaTransportAdvice.Stop]
     * waits first, at most [localRouteWaitMs], for an answer that is not: the
     * route is down for half a second at each network change, and comes up a
     * moment after launch. Any change of path, account or route ends the wait
     * early, and so does [orUntil]; the answer is read again from the inputs then.
     */
    private suspend fun withoutClient(scope: AuthScopeSnapshot, orUntil: () -> Boolean = { false }): MediaTransportAdvice {
        if (withoutClientNow(scope) == MediaTransportAdvice.Stop) {
            withTimeoutOrNull(localRouteWaitMs) {
                combine(localRouteEntryId, accounts, pathOwner, _state) { _, _, _, _ ->
                    !pathHeldFor(scope) || orUntil() || withoutClientNow(scope) != MediaTransportAdvice.Stop
                }.first { it }
            }
        }
        return withoutClientNow(scope)
    }

    private fun withoutClientNow(scope: AuthScopeSnapshot): MediaTransportAdvice {
        if (!pathHeldFor(scope)) return MediaTransportAdvice.Stop
        val latest = account
        if (!isDirectOnly || latest == null || !isAccountLogin(scope, latest)) return MediaTransportAdvice.NotEligible
        return if (localRouteEntryId.value == latest.entryId) MediaTransportAdvice.LocalOnly
        else MediaTransportAdvice.Stop
    }

    /**
     * Waits, at most [decisionWaitMs], until the stored connection path of
     * [scope]'s account has come with that account ([pathHeldFor], [account])
     * and, on a Direct-only device, until its client has been decided: made,
     * or refused for a reason other than [UNDECIDED]. A Direct-only start
     * whose account's last capability fetch failed first fetches it once more
     * ([fetchAgainForStart]) and waits for that too. An Automatic device
     * whose path is held never waits.
     */
    private suspend fun awaitDecision(scope: AuthScopeSnapshot) {
        fun undecided(state: DirectState) = state.directOnly && !state.hasClient && state.reason in UNDECIDED
        fun accountArrived() = !awaitsOwnPath(scope) || account?.let { isAccountLogin(scope, it) } == true
        fun ready() = pathHeldFor(scope) && accountArrived() && !undecided(_state.value)
        if (ready() && !fetchFailedFor(scope)) return
        withTimeoutOrNull(decisionWaitMs) {
            val decided = combine(pathOwner, accounts, _state) { _, _, _ -> ready() }
            decided.first { it }
            if (fetchAgainForStart(scope)) decided.first { it }
        }
    }

    /** Whether [scope] is a Direct-only start of the account served, with no client because its last capability fetch failed. */
    private fun fetchFailedFor(scope: AuthScopeSnapshot): Boolean {
        val served = target ?: return false
        return isDirectOnly && client == null && capabilityFailed && isAccountLogin(scope, served)
    }

    /**
     * Fetches the capability once more for [scope] ([fetchFailedFor]): a
     * device that stays in the foreground on one network gets no other new
     * fetch. A start that finds one in flight shares it. True while one runs.
     */
    private suspend fun fetchAgainForStart(scope: AuthScopeSnapshot): Boolean = lifecycle.withLock {
        if (!fetchFailedFor(scope)) return@withLock false
        // A fetch in flight (a foreground return's) publishes nothing until it ends: the start waits for it all the same.
        publish("checking_capability")
        if (capabilityJob?.isActive != true) {
            log("capability fetched again for a Direct-only start")
            fetchCapability()
        }
        true
    }

    /** Whether [scope] is a durable login whose own stored path a start waits for. */
    private fun awaitsOwnPath(scope: AuthScopeSnapshot) =
        awaitsConnectionPath && scope.credentialGenerationId == null && scope.accountId != null

    /**
     * Whether the path held is [scope]'s saved account's own. When it is not,
     * that account's setting is unknown, and an unknown setting may be
     * Direct only: the start is not sent.
     */
    private fun pathHeldFor(scope: AuthScopeSnapshot): Boolean =
        !awaitsOwnPath(scope) || pathOwner.value?.localAccountId == scope.accountId

    /**
     * Opens [plan], the server's `playback_plan` JSON, on the client
     * [binding] names, with [bearer] as its media authorization. Throws
     * [SiloDirectException] with [ErrorCode.CLOSED] when that client is not
     * the one served, before the call or once it returns, and whatever the
     * bundle throws.
     *
     * Contract v1 step 7 item 8: the bundle's `openPlan` runs off the calling
     * thread by itself, so it is called directly, never inside a dispatch of
     * this coordinator's own. A route that went live is always returned to
     * the caller or closed here: when the client changed while it opened, or
     * the caller was cancelled as it returned, it is closed and the call
     * throws, [org.siloserver.silo.common.player.LiveRouteCancellation] for
     * the cancellation: the plan had gone live, so the bundle closed the
     * route it replaced. A cancellation before that is the bundle's own and
     * leaves the playing route open. Nothing here suspends between the route's return and this
     * function's, so a caller that registers the handle without suspending
     * first has it registered or closed, never neither.
     */
    suspend fun openPlan(binding: MediaTransportBinding, plan: String, bearer: String): DirectPlanHandle {
        val bound = withContext(confined) { (binding as? DirectBinding)?.takeIf(::isServed) }
            ?: throw SiloDirectException(ErrorCode.CLOSED)
        val handle = DirectPlanHandle(bound.client.openPlan(plan, bearer), bound)
        if (!isServed(bound)) {
            // The client closed or was replaced while the plan opened: its routes are gone already.
            closePlan(handle)
            throw SiloDirectException(ErrorCode.CLOSED)
        }
        if (!currentCoroutineContext().isActive) {
            closePlan(handle)
            throw org.siloserver.silo.common.player.LiveRouteCancellation()
        }
        // Launched before the caller can close it: the close queues behind it.
        scope.launch { planOpened(handle) }
        return handle
    }

    /**
     * A plan of the served client went live: it holds [presence] while it is
     * open. A regular one ended the bundle's hold for the last `play`, so a
     * hold under way reports again at once.
     */
    private suspend fun planOpened(handle: DirectPlanHandle) {
        if (!isServed(handle.binding)) return
        openPlans += handle
        if (handle.route.executor == PlanRoute.Executor.APP && released == null) presence.renew()
        followPresence()
    }

    /** Closes [handle]'s route, once its client is still the one served; a closed client closed it already. */
    fun closePlan(handle: DirectPlanHandle) {
        scope.launch {
            if (isServed(handle.binding)) guarded("close plan") { handle.binding.client.closePlan(handle.route) }
            if (openPlans.remove(handle)) followPresence()
        }
    }

    /** Gives [handle]'s route a new [bearer]. False when its client is gone or the bundle refused. */
    suspend fun updateAuthorization(handle: DirectPlanHandle, bearer: String): Boolean = withContext(confined) {
        if (!isServed(handle.binding)) return@withContext false
        var updated = false
        guarded("authorization") {
            handle.binding.client.updateAuthorization(handle.route, bearer)
            updated = true
        }
        updated
    }

    /**
     * Dismisses the `replan` or `stop_direct_only` action the client raised
     * for [planId], read from its status now: the app recovers that plan
     * itself. Does nothing once [binding]'s client is gone.
     */
    suspend fun dismissPlanActions(binding: MediaTransportBinding, planId: String) = withContext(confined) {
        val bound = (binding as? DirectBinding)?.takeIf(::isServed) ?: return@withContext
        guarded("dismiss") {
            bound.client.status().actions
                .filter { (it is DirectPlanAction.Replan && it.planId == planId) ||
                    (it is DirectPlanAction.StopDirectOnly && it.planId == planId) }
                .forEach { action ->
                    started += action.id
                    guarded("dismiss ${action.type}") { bound.client.dismissAction(action.id) }
                }
        }
    }

    // Answers to plan actions (contract v1 step 8), each on the client that raised its action.

    /** Retires [actionId], or only its [planId] entry, on [from]'s client. False once that client is gone or the bundle refused. */
    suspend fun dismissAction(from: DirectBinding, actionId: String, planId: String? = null): Boolean =
        answer(from, "dismiss") { it.dismissAction(actionId, planId) }

    /** Says the regular sample [sampleId] could not be taken. False once [from]'s client is gone or the bundle refused. */
    suspend fun sampleFailed(from: DirectBinding, sampleId: String): Boolean =
        answer(from, "sample failed") { it.sampleFailed(sampleId) }

    /** Records [reading] on [from]'s client. False once that client is gone or the bundle refused. */
    suspend fun recordReading(from: DirectBinding, reading: Reading): Boolean =
        answer(from, "reading") { it.recordReading(reading) }

    // Speed tests (contract v1 step 10)

    /**
     * Whether a **Test speed** made as [scope] runs a Direct leg: a client
     * serves [scope], its account's own login, and the Local route is not
     * active. Asks the bundle nothing.
     */
    suspend fun runsDirectSpeedLeg(scope: AuthScopeSnapshot): Boolean = withContext(confined) { speedClient(scope) != null }

    /**
     * Whether an automatic test made as [scope] can measure a direct path:
     * one is up or, when it [waits], comes up in what is left of the engine's
     * search ([DirectPathSearch.awaitPath]). Asks the bundle nothing and wakes
     * no engine.
     */
    suspend fun hasDirectPathToMeasure(scope: AuthScopeSnapshot, waits: Boolean): Boolean = withContext(confined) {
        val current = speedClient(scope) ?: return@withContext false
        if (allowedFor != targetKey || refused()) return@withContext false
        if (waits) search.awaitPath(stillCurrent = { client === current })
        else search.verdict() == DirectPathSearch.Verdict.Path
    }

    /**
     * Opens the Direct speed probe of [sizeBytes] for a **Test speed** made as
     * [scope], with [bearer] as its media authorization. A cold engine can
     * answer `not_ready` just before its path comes up: then it waits, at most
     * [PROBE_PATH_WAIT_MS], for the status to show a direct path and asks once
     * more. No path by then, or a second `not_ready`, is
     * [DirectProbeOpening.Unavailable]. Any other failure, or a client replaced
     * meanwhile, is [DirectProbeOpening.Failed]: it says nothing of the path.
     */
    suspend fun openSpeedProbe(scope: AuthScopeSnapshot, sizeBytes: Long, bearer: String): DirectProbeOpening {
        // The client and its key in one read: what the leg finds is filed under the client that opened it.
        val (bound, key) = withContext(confined) {
            val key = targetKey?.storageKey ?: return@withContext null
            speedClient(scope)?.let { DirectBinding(it, generation, ::isServed) to key }
        } ?: return DirectProbeOpening.NoLeg
        var retried = false
        while (true) {
            try {
                val probe = bound.client.openProbe(sizeBytes, bearer)
                return if (isServed(bound)) DirectProbeOpening.Opened(probe, bound, key) else DirectProbeOpening.Failed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("speed probe not opened: ${nameOf(e)}")
                if ((e as? SiloDirectException)?.code != ErrorCode.NOT_READY) return DirectProbeOpening.Failed
                // A client replaced meanwhile answers for no one's path.
                if (retried) return if (isServed(bound)) noPath(bound, key) else DirectProbeOpening.Failed
            }
            retried = true
            val pathUp = withTimeoutOrNull(PROBE_PATH_WAIT_MS) {
                _state.first { !isServed(bound) || it.status?.path == DIRECT_PATH }
            }
            if (!isServed(bound)) return DirectProbeOpening.Failed
            if (pathUp == null) return noPath(bound, key)
        }
    }

    /** No direct path for [bound]'s client, with the start of the direct reading it holds now, which no longer stands. */
    private fun noPath(bound: DirectBinding, key: String): DirectProbeOpening.Unavailable =
        try {
            DirectProbeOpening.Unavailable(key, bound.client.speedComparison().direct?.startedUnixMs)
        } catch (e: Throwable) {
            log("speed comparison not read: ${nameOf(e)}")
            DirectProbeOpening.Unavailable(key, heldUnread = true)
        }

    /**
     * Records a finished speed test made as [scope] on the client that serves
     * that identity, when one does. Only `recordReading`: it starts no engine.
     */
    suspend fun recordSpeedReading(scope: AuthScopeSnapshot, reading: Reading): Boolean = withContext(confined) {
        val current = client ?: return@withContext false
        val served = target ?: return@withContext false
        if (!isAccountLogin(scope, served)) return@withContext false
        var recorded = false
        guarded("reading") {
            current.recordReading(reading)
            recorded = true
        }
        recorded
    }

    /**
     * The storage key of the served client, which is its account's on this
     * server: the readings the client holds belong to it. Null with no client.
     * Safe from any thread.
     */
    fun speedClientKey(): String? = targetKey?.storageKey?.takeIf { client != null }

    /** The served client's readings side by side, or null with no client or when the bundle refused. Safe from any thread. */
    fun speedComparison(): DirectSpeedComparison? {
        val current = client ?: return null
        return try {
            current.speedComparison()
        } catch (e: Throwable) {
            log("speed comparison not read: ${nameOf(e)}")
            null
        }
    }

    /** The client a Direct speed leg of [scope] uses, or null: none serves it, or the Local route is active. */
    private fun speedClient(scope: AuthScopeSnapshot): DirectClient? {
        val current = client ?: return null
        val served = target ?: return null
        return current.takeIf { isAccountLogin(scope, served) && !localRouteActive }
    }

    /**
     * Returns once [binding]'s client is no longer the one served: closed, or
     * replaced by another. It waits on [stopped] and not on [state], whose
     * value after a stop and a new client can equal the one before, which a
     * state flow does not deliver.
     */
    suspend fun awaitGone(binding: DirectBinding) {
        stopped.first { !isServed(binding) }
    }

    /** One answer to an action, made only while [from]'s client is the one served, so it never reaches a newer client. */
    private suspend fun answer(from: DirectBinding, what: String, call: (DirectClient) -> Unit): Boolean = withContext(confined) {
        if (!isServed(from)) return@withContext false
        var answered = false
        guarded(what) {
            call(from.client)
            answered = true
        }
        answered
    }

    /**
     * Safe off [scope] (an action's answer, or OkHttp's threads through a
     * gateway route's `isLive`): both fields are volatile, and [stopActing]
     * moves [generation] on before it clears [client], while [create] sets a
     * new client without touching it. A binding whose client was served
     * when [client] was read and whose generation still matches when
     * [generation] is read was served at that read, and a new client is
     * never the one a binding names.
     */
    private fun isServed(binding: DirectBinding): Boolean = binding.client === client && binding.generation == generation

    /**
     * Signs [accountId] on [entryId] out in the contract's order: stops acting
     * for the account, withdraws the enrollment with the login session, closes
     * the client, then runs [discard], the credential discard. A withdrawal
     * that fails or takes over [withdrawTimeoutMs] does not stop it, and
     * neither does a close that fails. Cancellation does, but the client it
     * stopped is closed all the same. If [discard] throws or returns false,
     * resume Direct only for an account that still holds its own login. After
     * a successful discard only a different login can resume the account.
     */
    suspend fun signingOut(
        entryId: String,
        accountId: String?,
        signOutTarget: SignOutTarget? = null,
        discard: suspend () -> Boolean,
    ): Boolean {
        val signOut = entryId to accountId
        var discarded = false
        try {
            withContext(confined) {
                lifecycle.withLock {
                    retiring = signOut
                    retired = false
                    val leaving = target
                    // Withdraw the active client's enrollment while its login is available.
                    // The server also withdraws on session end. Offline, closing stops renewals
                    // and the enrollment and ticket expire ten minutes after the last renewal
                    // (direct-connections-api.md). Retrying a device DELETE later could
                    // withdraw a new login's enrollment.
                    if (leaving != null && leaving.entryId == entryId && leaving.localAccountId == accountId) {
                        val closing = stopActing("signing_out")
                        if (closing != null) {
                            try {
                                withdraw(leaving, signOutTarget)
                            } finally {
                                // Nothing else holds the stopped client: a
                                // sign-out cancelled here must still close it.
                                closeQuietly(closing, "signing_out")
                            }
                        }
                    }
                }
            }
            discarded = discard()
            return discarded
        } finally {
            withContext(NonCancellable + confined) {
                if (retiring !== signOut) return@withContext
                retired = true
                val active = account
                if (!signOut.matches(active)) return@withContext
                // A new login can publish an identical account while the old login's discard
                // is still returning. A stale registry publication alone cannot reopen it.
                val excluded = if (discarded) {
                    signOutTarget ?: return@withContext
                } else null
                if (!ownLoginOf(active, excluded)) return@withContext
                // An update or another sign-out during the login check takes precedence.
                if (retiring !== signOut || account !== active) return@withContext
                retiring = null
                retired = false
                reconcile()
            }
        }
    }

    private suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?) {
        val answered = try {
            withTimeoutOrNull(withdrawTimeoutMs) { server.withdraw(account, signOutTarget) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("withdraw failed: ${e::class.simpleName}")
            return
        }
        log(
            when (answered) {
                WithdrawAnswer.DONE -> "withdrew the enrollment"
                WithdrawAnswer.REFUSED -> "withdraw refused"
                WithdrawAnswer.NOT_SENT -> "withdraw not sent: the account's login is not in use"
                null -> "withdraw timed out"
            },
        )
    }

    /** Closes a client that has been stopped. Never cancelled and never throws: what follows a close must still happen. */
    private suspend fun closeQuietly(closing: DirectClient, reason: String) = withContext(NonCancellable) {
        try {
            closing.close()
            log("client closed ($reason)")
        } catch (e: Throwable) {
            log("client close failed ($reason): ${e::class.simpleName}")
        }
    }

    /** One call into the bundle: a failure costs that call, never the coordinator. */
    private inline fun guarded(what: String, call: () -> Unit) {
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("$what not taken: ${nameOf(e)}")
        }
    }

    /** What a log may say of a failure: the bundle's code or the class, never a message, which can carry an address. */
    private fun nameOf(failure: Throwable): String? = (failure as? SiloDirectException)?.code?.wire ?: failure::class.simpleName

    // Client lifecycle

    /** Makes the account served match the latest inputs. Each input change runs one; they queue on [lifecycle]. */
    private suspend fun reconcile(refetch: Boolean = false) {
        lifecycle.withLock {
            val account = account
            try {
                reconcileLocked(account, refetch)
            } finally {
                reconciled.value = account
            }
        }
    }

    private suspend fun reconcileLocked(account: DirectAccount?, refetch: Boolean) {
        val (key, reason) = decide(account)
        if (key != null && key == targetKey) {
            val profileChanged = account?.profileId != target?.profileId
            target = account
            applyLocalRoute()
            // A fetch already under way is as fresh as a foreground return needs.
            if (profileChanged || waitingForLogin || (refetch && capabilityJob?.isActive != true)) {
                val resume = waitingForLogin
                waitingForLogin = false
                fetchCapability()
                if (resume) client?.let { current -> latest?.let { act(current, it) } }
            }
            return
        }
        // Another account (or none): the last refusal was not its own.
        if (key != enrollRefusal?.first) enrollRefusal = null
        val stopReason = reason.ifEmpty { "checking_capability" }
        stopActing(stopReason)?.let { closeQuietly(it, stopReason) }
        if (key == null || account == null) {
            if (reason == "missing_server_id" && account != null) askIdentity(account)
            return
        }
        target = account
        targetKey = key
        publish("checking_capability")
        fetchCapability()
    }

    /** The client [account] should have, or why none: an empty reason means one may be made. */
    private fun decide(account: DirectAccount?): Pair<DirectClientKey?, String> {
        val (key, missing) = clientKeyOf(account)
        // A failed creation is tried again only for another identity.
        if (key != null && key != failedKey) failedKey = null
        val reason = disabled
            ?: "signing_out".takeIf { retiring.matches(account) }
            ?: missing.takeIf { it in UNSERVED }
            ?: "server_unsupported".takeIf { account?.baseUrl in unsupported }
            ?: missing.ifEmpty { null }
            ?: failedReason.takeIf { key == failedKey }
            ?: return key to ""
        return null to reason
    }

    private fun Pair<String, String?>?.matches(account: DirectAccount?): Boolean =
        this != null && account != null && first == account.entryId && second == account.localAccountId

    /**
     * Stops everything done for the account served: no status is read, no
     * action answered and no document fetched or handed over after this
     * returns. Returns the client, still open, for the caller to close.
     */
    private fun stopActing(reason: String): DirectClient? {
        generation++
        stopped.value = generation
        observer?.cancel()
        capabilityJob?.cancel()
        hostJob?.cancel()
        actionJobs.values.forEach { it.cancel() }
        actionJobs.clear()
        observer = null
        capabilityJob = null
        hostJob = null
        val stopped = client
        client = null
        firstCapabilityPending = false
        target = null
        targetKey = null
        started.clear()
        latest = null
        openPlans.clear()
        search.reset()
        presence.release()
        released = "no_client"
        waitingForLogin = false
        capabilityFailed = false
        localRouteActive = false
        enrolled = false
        if (BuildConfig.DEBUG) unreachableHandedOver = false
        publish(reason)
        return stopped
    }

    /** Asks [account]'s server for its `server_id` once per foreground; one without the operation is remembered until the next. */
    private fun askIdentity(account: DirectAccount) {
        if (!identityAsked.add(account.baseUrl)) return
        scope.launch {
            val answer = try {
                server.identify(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("identity request failed: ${e::class.simpleName}")
                IdentityAnswer.UNKNOWN
            }
            if (answer == IdentityAnswer.UNSUPPORTED) {
                log("server has no identity operation; Direct is off for it")
                unsupported += account.baseUrl
                reconcile()
            }
        }
    }

    /** Makes the client once its document allows it, under [lifecycle]. */
    private suspend fun create(account: DirectAccount, document: String) {
        val key = targetKey ?: return
        val created = try {
            withContext(NonCancellable) { clients.create(key) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            // The native library is missing for this ABI or would not load: no
            // client can be made in this process, and playback stays regular.
            log("client not created: ${e::class.simpleName}")
            disabled = "unsupported_abi"
            stopActing("unsupported_abi")
            return
        } catch (e: Throwable) {
            failedReason = if (e is SiloDirectException) "create_failed_${e.code.wire}" else "create_failed"
            log("client not created: ${nameOf(e)}")
            failedKey = key
            stopActing(failedReason)
            return
        }
        firstCapabilityPending = true
        client = created
        localRouteActive = false
        log("client created")
        publish(reason = null)
        guarded("connection path") { created.setConnectionPath(connectionPath) }
        applyLocalRoute(force = true)
        val made = generation
        observer = scope.launch {
            created.statuses.collect { if (made == generation) onStatus(created, it) }
        }
        try {
            handOver(created, document)
        } finally {
            // Cancellation ends this handover too. A refresh reuses the client without running create again.
            firstCapabilityPending = false
            publish(reason = null)
        }
        followPresence()
    }

    private fun applyLocalRoute(force: Boolean = false) {
        val current = client ?: return
        val entryId = localRouteEntryId.value
        val active = entryId != null && entryId == target?.entryId
        if (!force && active == localRouteActive) return
        localRouteActive = active
        search.localRoute(active)
        guarded("local route") { current.setLocalRoute(active) }
        scope.launch { followPresence() }
    }

    private suspend fun ownLoginOf(account: DirectAccount?, excluded: SignOutTarget? = null): Boolean = account != null && try {
        if (excluded == null) server.isOwnLogin(account) else server.hasReplacementLogin(account, excluded)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        false
    }

    // Capability

    /**
     * Fetches the document for the account served, under [lifecycle]. With no
     * client yet it decides whether one is made; with one it is handed over as
     * fetched, whatever it says. A failure leaves things as they were: a client
     * advises regular until a usable document arrives. A 503 with
     * `Retry-After` is tried once more, and a document whose host is not ready
     * is fetched again later ([awaitHost]); [hostReads] counts those.
     */
    private fun fetchCapability(hostReads: Int = 0) {
        val account = target ?: return
        if (account.profileId.isNullOrBlank()) {
            if (client == null) publish("no_profile")
            return
        }
        val fetching = generation
        hostJob?.cancel()
        capabilityJob?.cancel()
        capabilityJob = scope.launch {
            var retried = false
            while (true) {
                val answer = try {
                    server.capability(account)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    CapabilityAnswer.Failed(e::class.simpleName ?: "error")
                }
                if (fetching != generation) return@launch
                capabilityFailed = answer is CapabilityAnswer.Failed
                when (answer) {
                    is CapabilityAnswer.Document -> {
                        lifecycle.withLock {
                            if (fetching != generation) return@launch
                            val current = client
                            val refusal = capabilityRefusal(answer.body)
                            val wasOffered = allowedFor == targetKey
                            allowedFor = targetKey.takeIf { refusal == null }
                            if (current != null) {
                                handOver(current, answer.body)
                                // Only a read that changed whether Direct is offered: one arrives on every
                                // return to the foreground, and a network without Direct must not pay again.
                                if (wasOffered != (refusal == null)) search.rearm("capability offer changed")
                                publish(reason = null)
                            } else {
                                if (refusal == null) create(account, answer.body) else publish(refusal)
                            }
                        }
                        if (hostReads < MAX_HOST_READS && directHostNotReady(answer.body)) awaitHost(fetching, hostReads + 1)
                        return@launch
                    }
                    is CapabilityAnswer.RetryAfter -> {
                        if (retried || answer.afterSeconds > maxRetryAfterSeconds) {
                            log("capability unavailable; not retrying")
                            capabilityFailed = true
                            if (client == null) publish("capability_failed")
                            return@launch
                        }
                        retried = true
                        delay(answer.afterSeconds * 1_000)
                    }
                    CapabilityAnswer.Unsupported -> {
                        log("server has no Direct capability")
                        if (client == null) {
                            unsupported += account.baseUrl
                            lifecycle.withLock { if (fetching == generation) stopActing("server_unsupported") }
                        }
                        return@launch
                    }
                    is CapabilityAnswer.Failed -> {
                        log("capability fetch failed: ${answer.reason}")
                        if (client == null) publish("capability_failed")
                        return@launch
                    }
                    CapabilityAnswer.NoLogin -> {
                        log("capability fetch waits for the account's login")
                        waitingForLogin = true
                        if (client == null) publish("waiting_for_login")
                        return@launch
                    }
                }
            }
        }
    }

    /**
     * A server that restarted offers Direct, but its host takes no connections
     * until the engine lease is free, about 100 seconds. The document fetched
     * meanwhile, for the client of [fetched], is fetched again.
     */
    private fun awaitHost(fetched: Long, hostReads: Int) {
        hostJob = scope.launch {
            delay(HOST_READ_DELAY_MS)
            lifecycle.withLock { if (fetched == generation) fetchCapability(hostReads) }
        }
    }

    private suspend fun handOver(to: DirectClient, document: String) = guarded("capability") {
        var handed = document
        if (BuildConfig.DEBUG && unreachable) handed = unreachableCapability(document)
        to.setCapability(handed)
        if (BuildConfig.DEBUG) {
            unreachableHandedOver = handed !== document
            if (unreachableHandedOver) log("debug: capability handed over with an API host key no host has")
        }
        log("capability handed over")
    }

    /**
     * Debug builds only: whether each capability handover replaces the API
     * host's node key with one no host has ([unreachableCapability]), so the
     * direct path never comes up while enrollment and the engine stay real.
     * Held in memory alone: a new process starts with it off.
     */
    @Volatile
    var unreachable = false
        private set

    /**
     * Debug builds only: whether the document the client holds is one with the
     * key replaced. It differs from [unreachable] until a fetch has brought a
     * document after the switch changed (a fetch that fails, an account with
     * none), and for a document that offered nothing to replace.
     */
    @Volatile
    var unreachableHandedOver = false
        private set

    /** Debug builds only: sets [unreachable] and fetches the document again, so the client is handed the changed one. */
    fun debugUnreachable(on: Boolean) {
        if (!BuildConfig.DEBUG) return
        scope.launch {
            if (unreachable == on) return@launch
            unreachable = on
            // What the search found belongs to the other state of the switch.
            search.rearm("debug switch")
            lifecycle.withLock { fetchCapability() }
        }
    }

    // Status and actions

    private fun onStatus(from: DirectClient, status: DirectStatus) {
        if (from !== client) return
        val before = latest
        latest = status
        search.observe(status)
        if (before?.lowPower != status.lowPower || before?.adviceReason != status.adviceReason) scope.launch { followPresence() }
        val listed = status.actions.mapTo(mutableSetOf()) { it.id }
        started.retainAll(listed)
        // An enrollment whose action left the status was answered or replaced: its work stops.
        actionJobs.entries.removeAll { (id, job) ->
            (id !in listed).also { gone -> if (gone) job.cancel() } || job.isCompleted
        }
        publish(reason = null)
        act(from, status)
    }

    /** Offers a newly set plan action handler the plan actions still pending. */
    private fun offerPending() {
        val current = client ?: return
        latest?.let { act(current, it) }
    }

    /** Starts each action of [status] not yet started, once. A plan action waits until a handler takes it. */
    private fun act(from: DirectClient, status: DirectStatus) {
        val acting = generation
        for (action in status.actions) {
            if (action.id in started) continue
            when (action) {
                is DirectAction.Enroll -> {
                    started += action.id
                    // The bundle asks because its ticket does not count, or soon will not. Cleared in the
                    // step that reads the status, before the search's bound can read it once more.
                    enrolled = false
                    log("enroll ${action.id} (${action.reason})")
                    actionJobs[action.id] = scope.launch { enroll(from, action, acting) }
                }
                is DirectAction.RefreshCapability -> {
                    started += action.id
                    log("refresh_capability ${action.id} (${action.operation} ${action.status})")
                    scope.launch { lifecycle.withLock { if (acting == generation) fetchCapability() } }
                }
                is DirectPlanAction -> {
                    val handler = planActionHandler ?: continue
                    started += action.id
                    // The handler's own work from here on. A `replan` leaves the
                    // status as soon as its successor plan is opened, with the
                    // handler still swapping the player: nothing here cancels it.
                    val origin = DirectBinding(from, acting, ::isServed)
                    scope.launch(handlers) { deliver(handler, action, origin) }
                }
                else -> {
                    started += action.id
                    log("skipped ${action.type} ${action.id}")
                }
            }
        }
    }

    /** One delivery: a handler that fails ends only its own, and has taken the action all the same. */
    private suspend fun deliver(handler: DirectPlanActionHandler, action: DirectPlanAction, from: DirectBinding) {
        try {
            handler.handle(action, from)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("${action.type} ${action.id} handler failed: ${e::class.simpleName}")
        }
    }

    /**
     * Enrolls for [action] and answers it: a ticket with `setTicket`, any
     * failure with `enrollFailed`, so the bundle can raise the next one. Only
     * a missing login of the account's own leaves it unanswered, to be started
     * again once that login is back.
     */
    private suspend fun enroll(from: DirectClient, action: DirectAction.Enroll, acting: Long) {
        fun current() = acting == generation && from === client
        val answer = try {
            val account = target ?: error("no account")
            server.enroll(account, action.nodeKey, action.connectionPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("enroll ${action.id} failed: ${e::class.simpleName}")
            EnrollAnswer.NoResponse
        }
        if (!current()) return
        try {
            when (answer) {
                is EnrollAnswer.Ticket -> {
                    from.setTicket(action.enrollId, answer.ticket, answer.expiresAtUnixMs)
                    enrolled = true
                    log("enrolled ${action.id}")
                    if (enrollRefusal != null) {
                        enrollRefusal = null
                        publish(reason = null)
                    }
                }
                is EnrollAnswer.Problem -> {
                    log("enroll ${action.id} failed: ${answer.code.ifEmpty { "unreadable" }}")
                    // Kept before the answer, which may throw: the server refused whatever the bundle says.
                    val refusedFor = targetKey
                    if (answer.code.isNotEmpty() && refusedFor != null) {
                        enrollRefusal = refusedFor to answer.code
                        publish(reason = null)
                    }
                    from.enrollFailed(action.enrollId, answer.code)
                }
                EnrollAnswer.NoResponse -> {
                    log("enroll ${action.id} failed: no response")
                    from.enrollFailed(action.enrollId, "")
                }
                EnrollAnswer.NoLogin -> {
                    log("enroll ${action.id} waits for the account's login")
                    started.remove(action.id)
                    waitingForLogin = true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is SiloDirectException && e.code == ErrorCode.STALE) {
                // A newer enroll action replaced this one: it is answered on its own.
                log("enroll ${action.id} was replaced")
            } else {
                log("enroll ${action.id} answer refused: ${nameOf(e)}")
                // The ticket was unusable. No server problem code applies, so let the bundle back off and retry.
                if (answer is EnrollAnswer.Ticket) {
                    guarded("enroll ${action.id} failure") { from.enrollFailed(action.enrollId, "") }
                }
            }
        }
        // A refusal releases the hold and a ticket brings it back ([refused]).
        if (answer is EnrollAnswer.Ticket || answer is EnrollAnswer.Problem) followPresence()
    }

    private fun publish(reason: String?) {
        val hasClient = playbackClient != null
        // The latest account's identity: an offer and a refusal hold for it alone.
        // The offer follows its last document alone: it outlasts a stop for the same
        // account (a failed creation), and ends with a refusal handed to an open client.
        val accountKey = clientKeyOf(account).first
        _state.value = DirectState(
            hasClient = hasClient,
            reason = when {
                firstCapabilityPending -> "checking_capability"
                hasClient -> null
                else -> reason
            },
            status = latest,
            offered = accountKey != null && accountKey == allowedFor,
            enrollRefusal = enrollRefusal?.takeIf { it.first == accountKey }?.second,
            directOnly = isDirectOnly,
        )
    }

    companion object {
        /** The withdrawal on sign-out waits this long at most. */
        const val WITHDRAW_TIMEOUT_MS = 5_000L

        /** The server sends 5 or 30. A longer wait is not one worth holding a fetch for. */
        const val MAX_RETRY_AFTER_SECONDS = 60L

        /** A document whose host was not ready is fetched again this often, at most [MAX_HOST_READS] times. */
        const val HOST_READ_DELAY_MS = 30_000L
        const val MAX_HOST_READS = 4

        /** A start waits this long at most for its client to be decided by the first capability read. */
        const val DECISION_WAIT_MS = 5_000L

        /** A Direct-only start with no usable client waits this long at most for its account's Local route. */
        const val LOCAL_ROUTE_WAIT_MS = 5_000L

        /** After a first `not_ready`, a speed probe waits this long at most for a direct path before asking again. */
        const val PROBE_PATH_WAIT_MS = 3_000L

        /** The log's reason for a regular start the client was not asked about. */
        private const val REGULAR_FASTER = "regular_much_faster"

        /** `Status.path` while the bundle can reach the server directly. */
        private const val DIRECT_PATH = "direct"

        /**
         * How long one search for a path may hold Automatic starts, counted
         * from when the engine began to look (it started, or lost its path).
         * Being measured; nothing else derives from it.
         */
        const val DIRECT_SEARCH_MS = 8_000L

        /**
         * Enrollment problem codes the bundle answers with a refusal that holds
         * Direct off until the next capability handover (silo-direct
         * `EnrollFailed`). Any other code is deferred and asked again by the
         * bundle after its back-off.
         */
        private val REFUSING = setOf("direct_device_limit", "capability_disabled", "permission_denied", "session_expired")

        /** Reasons published while a client may still be made for the account. */
        private val UNDECIDED = setOf("not_started", "checking_capability")

        /** Reasons that come before any server question. */
        private val UNSERVED = setOf("no_server", "signed_out", "not_https")
    }
}
