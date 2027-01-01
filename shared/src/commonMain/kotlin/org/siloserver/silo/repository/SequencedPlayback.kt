package org.siloserver.silo.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.siloserver.silo.model.playback.AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE
import org.siloserver.silo.model.playback.BUFFERING_QUALITY_V1_FEATURE
import org.siloserver.silo.model.playback.DirectPlanSource
import org.siloserver.silo.model.playback.HEADER_AUTHENTICATED_MEDIA_V1_FEATURE
import org.siloserver.silo.model.playback.INTENT_V3_OPERATIONS
import org.siloserver.silo.model.playback.MEDIA_TRANSPORT_REGULAR
import org.siloserver.silo.model.playback.MediaTransportBinding
import org.siloserver.silo.model.playback.PLAYBACK_ORIGIN_TV
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStartRequestV3
import org.siloserver.silo.model.playback.PlaybackReplanRequestV3
import org.siloserver.silo.model.playback.PlaybackRouteEventV3
import org.siloserver.silo.model.playback.echoingStartMediaAuthentication
import org.siloserver.silo.model.playback.gatedForBufferingQuality
import org.siloserver.silo.model.playback.gatedForHeaderAuthenticatedMedia
import org.siloserver.silo.model.playback.gatedForHlsSubtitleRenditions
import org.siloserver.silo.model.playback.withMediaTransport
import org.siloserver.silo.network.*
import org.siloserver.silo.network.apiv2.*
import org.siloserver.silo.util.wallClockMillis
import kotlin.math.abs
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Atomic durable writes must complete before returning; failure prevents dispatch. No credentials. */
interface PlaybackJournalStore {
    suspend fun read(): List<PlaybackJournalEntry>
    suspend fun write(entries: List<PlaybackJournalEntry>)
}

@Serializable
data class PlaybackReplanIntent(
    val body: JsonObject,
    val response: JsonObject? = null,
    val rejectedCode: Int? = null,
    val rejectedMessage: String? = null,
)

/** Latest server-acknowledged replan decision recorded in memory for an active session. */
data class AcknowledgedReplanV3(
    val replanRequestId: String,
    val plan: PlaybackPlanV3?,
)

@Serializable
data class PlaybackJournalEntry(
    val serverId: String,
    val origin: String,
    val loginId: String,
    val accountId: String,
    val profileId: String,
    val installationId: String,
    val attemptId: String,
    val start: JsonObject,
    val sessionId: String? = null,
    val sequence: Long = 0,
    val progress: PlaybackProgressV2? = null,
    val stop: PlaybackStopV2? = null,
    val terminal: Boolean = false,
    val replans: List<PlaybackReplanIntent> = emptyList(),
    /** Route event bodies not yet accepted, one per `event_id`. */
    val routeEvents: List<JsonObject> = emptyList(),
    /**
     * When each of [routeEvents] was journaled, in epoch milliseconds by
     * `event_id`. An event without one, journaled by an older build, is never
     * replayed.
     */
    val routeEventTimes: Map<String, Long> = emptyMap(),
)

/** The session of a Live TV program that the server may still count. */
data class OpenProgram(
    val attemptId: String,
    /** Null while the start has no answer, and for good when it got none. */
    val sessionId: String?,
    /** Its stop is on the way, or didn't get through. */
    val stopAsked: Boolean,
)

/** One shared coordinator covers local, cast, candidate and orphan cleanup callers. */
class SequencedPlayback(
    private val api: PlaybackV2Api,
    private val tokens: TokenManager,
    private val authorities: DurableLoginAuthorityProvider,
    private val store: PlaybackJournalStore,
    /** One-line request summaries for device logs. No URLs, tokens or identifiers. */
    private val log: (String) -> Unit = {},
    /** Epoch milliseconds, for the age of journaled route events. */
    private val wallClockMs: () -> Long = ::wallClockMillis,
    /** Ages the cached startup metadata; a wall-clock step never stretches it. */
    private val monotonicTime: TimeSource = TimeSource.Monotonic,
    /** Silo Direct's transport advice (contract v1 step 6); [PlaybackMediaTransport.None] without it. */
    private val mediaTransport: PlaybackMediaTransport = PlaybackMediaTransport.None,
    private val newId: () -> String,
) {
    private companion object {
        /** Settled attempts retained as tombstones. Bounds the journal's size. */
        const val SETTLED_TOMBSTONE_LIMIT = 8

        /** A 503 `Retry-After` longer than this is not waited out under the playback lock; the server sends 5. */
        const val MAX_DEPENDENCY_RETRY_AFTER_SECONDS = 10L

        /** Pending route events one attempt may hold. */
        const val ROUTE_EVENT_LIMIT = 128

        /** How long after it was journaled [replayRouteEvents] still sends a route event: 24 hours. */
        const val ROUTE_EVENT_REPLAY_MS = 24L * 60 * 60 * 1000

        /** Login marker for attempts admitted under a temporary remote-playback identity. */
        const val TEMPORARY_LOGIN_PREFIX = "temporary:"

        /** Freshness window for cached playback capabilities and account identity per scope. */
        val STARTUP_METADATA_CACHE_TTL = 10.minutes
    }

    private data class CachedCapability(
        val scope: AuthScopeSnapshot,
        val fetchedAt: TimeMark,
        val value: PlaybackCapabilitiesV2,
    )

    private data class CachedAccount(
        val scope: AuthScopeSnapshot,
        val loginId: String,
        val fetchedAt: TimeMark,
        val accountId: String,
    )

    private var cachedCapability: CachedCapability? = null
    private var cachedAccount: CachedAccount? = null
    // Bumped under [mutex] whenever a start reads capabilities fresh, fills the
    // account cache, or drops the caches, so a warmup whose fetches began before
    // cannot publish older answers over them.
    private var cacheGeneration = 0L

    /**
     * Admitted under a phone's temporary remote-playback identity. Those
     * credentials die with the process, so a restart could never replay the
     * attempt: it stays in memory, out of the durable journal and recovery.
     */
    private val PlaybackJournalEntry.isTemporary: Boolean get() = loginId.startsWith(TEMPORARY_LOGIN_PREFIX)

    private val mutex = Mutex()
    private var entries: List<PlaybackJournalEntry>? = null
    private val adopted = mutableSetOf<String>()
    // An evicted attempt ID may be reused. Its next decision must never make old subtitle headers current.
    private var nextAuxiliaryGeneration = 0L
    // Read without the mutex by ProxyAuxiliaryRequestHeaders.isCurrent on a
    // Media3 loader thread; written only under the mutex as whole replacements.
    @kotlin.concurrent.Volatile private var auxiliaryGenerations: Map<String, Long> = emptyMap()
    @kotlin.concurrent.Volatile private var liveAttempts: Set<String> = emptySet()
    private val auxiliaryHeaders = mutableMapOf<String, ProxyAuxiliaryRequestHeaders>()
    private val scopes = mutableMapOf<String, AuthScopeSnapshot>()
    @kotlin.concurrent.Volatile private var sessions: Set<String> = emptySet()
    @kotlin.concurrent.Volatile private var sessionsWithPendingReplan: Set<String> = emptySet()
    @kotlin.concurrent.Volatile private var latestAcknowledgedReplans: Map<String, AcknowledgedReplanV3> = emptyMap()

    /** Attempts this process started, and those of them whose answer is still out or never came. */
    private val started = mutableSetOf<String>()
    private val unansweredStarts = mutableSetOf<String>()
    private val programs = MutableStateFlow<List<OpenProgram>>(emptyList())

    /** The Live TV programs this process started whose end the server has not confirmed. */
    val openPrograms: StateFlow<List<OpenProgram>> = programs.asStateFlow()
    fun owns(sessionId: String): Boolean = sessionId in sessions
    fun hasPendingReplan(sessionId: String): Boolean = sessionId in sessionsWithPendingReplan
    fun latestAcknowledgedReplan(sessionId: String): AcknowledgedReplanV3? = latestAcknowledgedReplans[sessionId]

    // Read without the mutex by [serverFeatures]; written only under the mutex as whole replacements.
    @kotlin.concurrent.Volatile private var attemptFeatures: Map<String, Set<String>> = emptyMap()

    /**
     * An attempt that asked Silo Direct keeps the client used for its latest
     * journaled start or replan. An automatic replan without a context uses
     * [started], the start's `media_transport`. Only the bearer of [scope]
     * authorizes its routes. Kept in memory and written under the mutex.
     */
    private data class AttemptTransport(
        val binding: MediaTransportBinding,
        val started: String,
        val scope: AuthScopeSnapshot,
        /** The start was sent while the device was Automatic ([DirectPlanSource.sentAutomatic]). */
        val automatic: Boolean = false,
    )

    private val transports = mutableMapOf<String, AttemptTransport>()

    /**
     * Attempts a Direct-only device sent with no answer from Silo Direct, by
     * attempt ID, with the identity that sent each: advised
     * [MediaTransportAdvice.LocalOnly] (no client, on its active Local route),
     * or answered not eligible while the device followed rule 5 at both reads
     * of the setting. Every plan of one plays only on a URL that route covers.
     * Written only under the mutex.
     */
    private val localOnly = mutableMapOf<String, AuthScopeSnapshot>()

    /**
     * Attempts sent as a regular start with no answer from Silo Direct while
     * the device was Automatic at either read of the setting (among them a
     * Watch Party start that did not ask, or whose advice was dropped because
     * the device was Automatic once it answered), by attempt ID, with the
     * identity that sent each: rule 5 judges their plans once the device is
     * Direct only ([PlaybackPlanV3.unansweredScope]). Written only under the mutex.
     */
    private val unanswered = mutableMapOf<String, AuthScopeSnapshot>()

    /**
     * Everything the server advertised for [attemptId]: the `/api/v2` capability
     * `features` fetched for its start, plus the `server_features` of every
     * decision it returned since. A feature named by either source counts.
     * Empty for an attempt this process did not start.
     */
    fun serverFeatures(attemptId: String): Set<String> = attemptFeatures[attemptId].orEmpty()

    private fun recordFeatures(attemptId: String, features: Collection<String>) {
        val known = attemptFeatures[attemptId] ?: return
        if (!known.containsAll(features)) attemptFeatures = attemptFeatures + (attemptId to known + features)
    }

    private suspend fun load(): List<PlaybackJournalEntry> {
        if (entries == null) { entries = store.read(); publish() }
        return requireNotNull(entries)
    }
    private fun PlaybackJournalEntry.hasPendingReplan(): Boolean =
        replans.any { it.response == null && it.rejectedCode == null }

    // A currently adopted in-process player is still owned by this process and
    // must not be stopped by a concurrent deferred start's recovery pass even
    // while it has an unresolved replan intent.
    private fun PlaybackJournalEntry.needsRecovery(): Boolean = !terminal &&
        (stop != null || attemptId !in adopted)

    private fun publish() {
        val current = entries.orEmpty()
        val liveEntries = current.filter { !it.terminal && it.stop == null }
        liveAttempts = liveEntries.map { it.attemptId }.toSet()
        sessions = current.mapNotNull { it.sessionId }.toSet()
        val liveSessionIds = liveEntries.mapNotNull { it.sessionId }.toSet()
        sessionsWithPendingReplan = liveEntries
            .filter { it.hasPendingReplan() }
            .mapNotNull { it.sessionId }
            .toSet()
        if (latestAcknowledgedReplans.keys.any { it !in liveSessionIds }) {
            latestAcknowledgedReplans = latestAcknowledgedReplans.filterKeys { it in liveSessionIds }
        }
        programs.value = current.filter {
            !it.terminal && it.attemptId in started && (it.sessionId != null || it.attemptId in unansweredStarts) &&
                (it.start["origin"] as? JsonPrimitive)?.contentOrNull == PLAYBACK_ORIGIN_TV
        }.map { OpenProgram(it.attemptId, it.sessionId, stopAsked = it.stop != null) }
    }
    private suspend fun save(entry: PlaybackJournalEntry) {
        val next = load().filterNot { it.attemptId == entry.attemptId } + entry
        val (temporary, durable) = next.partition { it.isTemporary }
        // Compacted apart, so titles a phone launched never crowd durable tombstones out.
        val kept = if (entry.isTemporary) durable else compactSettled(durable)
        val retained = if (temporary.isEmpty()) kept else {
            // Only the identity that admitted a temporary attempt can settle it. Check before the
            // durable write so cancellation here can never leave the cache behind a committed file.
            val liveTemporary = tokens.snapshotCurrentScope()?.credentialGenerationId?.let { TEMPORARY_LOGIN_PREFIX + it }
            kept + compactSettled(temporary.filter { it.loginId == liveTemporary })
        }
        if (!entry.isTemporary) writeDurable(kept)
        entries = retained
        // Release in-memory authority only after the corresponding journal update succeeds.
        if (retained.size < next.size) {
            val retainedIds = retained.mapTo(mutableSetOf()) { it.attemptId }
            next.forEach { if (it.attemptId !in retainedIds) forget(it.attemptId) }
        }
        if (entry.terminal || entry.stop != null) auxiliaryHeaders.remove(entry.attemptId)
        publish()
    }

    // The Android store switches dispatchers. Let the result of its atomic write reach the
    // caller even on cancellation, then publish it under the same lock before suspending again.
    private suspend fun writeDurable(durable: List<PlaybackJournalEntry>) =
        withContext(NonCancellable) { store.write(durable) }

    private fun forget(attemptId: String) {
        scopes.remove(attemptId)
        adopted.remove(attemptId)
        auxiliaryHeaders.remove(attemptId)
        auxiliaryGenerations = auxiliaryGenerations - attemptId
        attemptFeatures = attemptFeatures - attemptId
        transports.remove(attemptId)
        localOnly.remove(attemptId)
        unanswered.remove(attemptId)
        started.remove(attemptId)
        unansweredStarts.remove(attemptId)
    }

    /**
     * A settled attempt keeps a tombstone, not its history.
     *
     * The whole journal is serialized on every write, and progress writes land
     * every ten seconds for as long as something is playing. Carrying each
     * finished playback's replan decisions and route telemetry forward would
     * make every one of those writes larger than the last, with no end: the
     * retained replan responses alone hold full subtitle inventories.
     *
     * The tombstone still fences attempt-id reuse and still answers [owns] for
     * its session, which the player consults immediately after a stop. Only the
     * most recent [SETTLED_TOMBSTONE_LIMIT] are kept — a replayed attempt
     * arrives while it is still the current one, not hundreds of playbacks
     * later. Nothing that still needs recovery is settled, so nothing here can
     * drop an attempt the server may still know about.
     *
     * Route events the server has not accepted stay on the tombstone, and a
     * tombstone past the limit survives while one of them is young enough for
     * [replayRouteEvents]: settling an attempt must not lose the plan summary
     * its process saved before it died. Accepted events leave the journal, so
     * few remain.
     */
    private fun compactSettled(next: List<PlaybackJournalEntry>): List<PlaybackJournalEntry> {
        if (next.count { it.terminal } <= SETTLED_TOMBSTONE_LIMIT && next.none { it.terminal && it.hasHistory() }) return next
        val now = wallClockMs()
        var settled = 0
        // Newest first: save() appends, so a later entry settled later.
        return next.asReversed().mapNotNull { entry ->
            if (!entry.terminal) return@mapNotNull entry
            settled += 1
            if (settled > SETTLED_TOMBSTONE_LIMIT && entry.routeEvents.none { entry.isReplayable(it, now) }) null
            else entry.copy(progress = null, stop = null, replans = emptyList())
        }.reversed()
    }

    private fun PlaybackJournalEntry.hasHistory(): Boolean =
        progress != null || stop != null || replans.isNotEmpty()

    private val JsonObject.eventId: String? get() = (this["event_id"] as? JsonPrimitive)?.contentOrNull

    /**
     * This route event without `diagnostics.throughput_kbps`. The server files
     * a playback sample under the connection of the request that delivers it,
     * so a summary sent at a later launch would credit that network with
     * another's rate.
     */
    private fun JsonObject.withoutThroughput(): JsonObject {
        val diagnostics = this["diagnostics"] as? JsonObject ?: return this
        val drop = listOf("throughput_kbps", "headroom_kbps", "clean_played_ms").filter { it in diagnostics }
        if (drop.isEmpty()) return this
        return JsonObject(this + ("diagnostics" to JsonObject(diagnostics - drop.toSet())))
    }

    /**
     * Whether [body], one of this entry's route events, is young enough for
     * [replayRouteEvents]. A clock set back counts like one set forward, so a
     * clock change never stretches the window.
     */
    private fun PlaybackJournalEntry.isReplayable(body: JsonObject, now: Long): Boolean {
        val journaledAt = routeEventTimes[body.eventId] ?: return false
        return abs(now - journaledAt) < ROUTE_EVENT_REPLAY_MS
    }

    private fun PlaybackJournalEntry.keepingRouteEvents(keep: (JsonObject) -> Boolean): PlaybackJournalEntry {
        val kept = routeEvents.filter(keep)
        val ids = kept.mapNotNull { it.eventId }.toSet()
        return copy(routeEvents = kept, routeEventTimes = routeEventTimes.filterKeys { it in ids })
    }

    private fun PlaybackJournalEntry.withoutRouteEvents(ids: Set<String>): PlaybackJournalEntry =
        keepingRouteEvents { it.eventId !in ids }

    /** [body], journaled at [at], in place of any route event with its `event_id`. */
    private fun PlaybackJournalEntry.withRouteEvent(body: JsonObject, at: Long): PlaybackJournalEntry {
        val id = requireNotNull(body.eventId)
        val others = withoutRouteEvents(setOf(id))
        return others.copy(routeEvents = others.routeEvents + body, routeEventTimes = others.routeEventTimes + (id to at))
    }

    /**
     * Applies [change] to every durable entry where it stands. [save] moves the
     * entry it writes to the end, which [compactSettled] reads as the newest
     * settled; a replay touching old tombstones must not reorder them.
     */
    private suspend fun rewrite(change: (PlaybackJournalEntry) -> PlaybackJournalEntry) {
        val current = load()
        val next = current.map { if (it.isTemporary) it else change(it) }
        if (next == current) return
        writeDurable(next.filterNot { it.isTemporary })
        entries = next
        publish()
    }
    private fun failure(code: String, message: String) = ApiResult.Error(0, code, message)
    private fun authorityChanged() = failure("identity_changed", "Playback authority changed.")
    private suspend fun scope(entry: PlaybackJournalEntry): AuthScopeSnapshot? {
        val captured = scopes[entry.attemptId] ?: return null // Restart requires explicit recovery.
        if (entry.isTemporary) {
            // Only the temporary identity that admitted the attempt may act for it.
            return tokens.snapshotCurrentScope()?.takeIf {
                captured.isSameIdentityAs(it) && it.credentialGenerationId == captured.credentialGenerationId &&
                    it.serverId == entry.serverId && it.serverUrl == entry.origin && it.profileId == entry.profileId
            }
        }
        return authorities.snapshotDurableLoginAuthority()?.scopeFor(entry, captured)
    }

    /**
     * This durable login's scope while it is still [entry]'s login, server,
     * origin and profile, under [captured]'s identity. Leaves [scopes] alone,
     * which [settleDurable] fences on.
     */
    private fun DurableLoginAuthority.scopeFor(entry: PlaybackJournalEntry, captured: AuthScopeSnapshot): AuthScopeSnapshot? =
        scope.takeIf {
            loginId == entry.loginId && it.serverId == entry.serverId &&
                it.serverUrl == entry.origin && it.profileId == entry.profileId &&
                captured.isSameIdentityAs(it) && it.credentialGenerationId == null
        }

    private class IdentityChanged : RuntimeException()

    /**
     * Runs [block] with a `guard` that re-checks the metadata owner (and, once an
     * entry exists, its captured scope) after every suspension the block reports.
     * A change anywhere settles the call as `identity_changed`.
     */
    private suspend inline fun <T> withStableIdentity(
        entry: PlaybackJournalEntry?, expectedOwner: AuthScopeSnapshot?, profileId: String,
        block: (guard: suspend () -> Unit) -> ApiResult<T>,
    ): ApiResult<T> {
        val guard: suspend () -> Unit = {
            if (!tokens.acceptsMetadataOwner(expectedOwner, profileId) || (entry != null && scope(entry) == null)) throw IdentityChanged()
        }
        return try { guard(); block(guard) }
        catch (_: IdentityChanged) { failure("identity_changed", "The metadata viewer changed before playback admission.") }
    }

    /**
     * Best-effort cold-start warmup of playback admission metadata for the
     * currently active authenticated scope. Keeps the first Play tap off
     * `/api/v2/playback/capabilities` and `/api/v2/account/me`.
     *
     * The metadata is fetched outside [mutex], so a Play tap during a slow
     * warmup never waits on it; only publishing the answers takes the lock.
     * Stale sessions are left to [start], which settles them before admission.
     */
    suspend fun warmStartupMetadata() {
        val current = tokens.snapshotCurrentScope() ?: return
        val live = authorities.snapshotDurableLoginAuthority()
        val loginId = when {
            current.credentialGenerationId != null -> TEMPORARY_LOGIN_PREFIX + current.credentialGenerationId
            live != null && current.isSameIdentityAs(live.scope) && live.scope.credentialGenerationId == null -> live.loginId
            else -> null
        } ?: return
        val (generation, needCap, needAccount) = mutex.withLock {
            Triple(cacheGeneration, freshCapability(current) == null, freshAccountId(current, loginId) == null)
        }
        if (!needCap && !needAccount) return
        val (capResult, accResult) = coroutineScope {
            val capDeferred = if (needCap) async { api.capabilities(current) } else null
            val accDeferred = if (needAccount) async { api.account(current) } else null
            capDeferred?.await() to accDeferred?.await()
        }
        mutex.withLock {
            if (!current.isSameIdentityAs(tokens.snapshotCurrentScope())) return
            // A start ran meanwhile and refreshed or dropped these answers.
            if (cacheGeneration != generation) return
            (capResult as? ApiResult.Success)?.data
                ?.takeIf { data ->
                    SEQUENCED_PROGRESS_FEATURE in data.features &&
                        data.allowed &&
                        data.state == PlaybackCapabilityStateV2.AVAILABLE &&
                        !data.installationId.isNullOrBlank() &&
                        3 in data.protocolVersions
                }
                ?.let { cachedCapability = CachedCapability(current, monotonicTime.markNow(), it) }
            (accResult as? ApiResult.Success)?.data?.id
                ?.let { cachedAccount = CachedAccount(current, loginId, monotonicTime.markNow(), it) }
        }
    }

    private fun isFresh(fetchedAt: TimeMark): Boolean = fetchedAt.elapsedNow() < STARTUP_METADATA_CACHE_TTL

    private fun freshCapability(current: AuthScopeSnapshot): PlaybackCapabilitiesV2? =
        cachedCapability?.takeIf { current.isSameIdentityAs(it.scope) && isFresh(it.fetchedAt) }?.value

    private fun freshAccountId(current: AuthScopeSnapshot, loginId: String): String? =
        cachedAccount?.takeIf {
            current.isSameIdentityAs(it.scope) && it.loginId == loginId && isFresh(it.fetchedAt)
        }?.accountId

    /**
     * Admission requires v2; unavailable capabilities never select a legacy transport.
     * [allowsLocalRoute]: see [PlaybackV2Api.start]. An attempt that asks
     * Silo Direct may take the route whatever it says: its plans are marked,
     * so its stream may too.
     */
    suspend fun start(request: PlaybackStartRequestV3, expectedMetadataOwner: AuthScopeSnapshot? = null,
        allowsLocalRoute: Boolean = false,
        /**
         * Send `media_transport: regular` whatever Silo Direct advises: the
         * retry of a start whose Direct plan the bundle could not run.
         */
        regularTransport: Boolean = false): ApiResult<PlaybackDecisionResponseV3> {
        // Contract v1 step 6: the waits for the stored path, the client and (on an Automatic device)
        // for Silo Direct to find a path run here, before the journal's lock, so another session's
        // stop, progress or replan never waits behind them. A Watch Party start waits here only as
        // rule 5 asks. Under the lock the setting is read again as it stands, and the advice for the
        // identity waited for here does not wait for its decision again, on either branch.
        //
        // One wait is still made under the lock, by a Watch Party start as by an ordinary one: a
        // Direct-only start with no usable client whose account's Local route is not up waits for
        // that route, at most SiloDirectCoordinator.LOCAL_ROUTE_WAIT_MS (5 s), before its stop; the
        // route drops for half a second at each network change. A start whose identity is no longer
        // the one waited for here (AuthScopeSnapshot.isSameIdentityAs: a refreshed token is the
        // same identity), and a forced regular retry, were waited for by nobody: they wait for
        // their own decision there (at most SiloDirectCoordinator.DECISION_WAIT_MS).
        //
        // A party start on an Automatic device whose path is held waits for nothing here; when the
        // device is Direct only by the lock, its decision is waited for there, as nobody waited for it.
        val asking = if (regularTransport) null else tokens.snapshotCurrentScope()?.takeIf { mayAskDirect(request, it) }
        val awaited = asking?.takeIf {
            if (request.inWatchParty) mediaTransport.awaitRuleFive(it) else { mediaTransport.awaitDirect(it); true }
        }
        return mutex.withLock { startLocked(request, expectedMetadataOwner, allowsLocalRoute, regularTransport, awaited) }
    }

    /**
     * [awaited]: the identity whose decision [PlaybackMediaTransport.awaitDirect] (or, for a Watch
     * Party start, [PlaybackMediaTransport.awaitRuleFive]) already waited for, or null with none.
     */
    private suspend fun startLocked(request: PlaybackStartRequestV3, expectedMetadataOwner: AuthScopeSnapshot?,
        allowsLocalRoute: Boolean, regularTransport: Boolean, awaited: AuthScopeSnapshot?): ApiResult<PlaybackDecisionResponseV3> =
        withStableIdentity(null, expectedMetadataOwner, request.profileId) { guard ->
            val current = tokens.snapshotCurrentScope()
                ?: return@withStableIdentity failure("identity_unavailable", "Playback needs an authenticated profile.")
            // Probe availability and resolve account identity; reuse recently cached
            // playable capabilities and account ID for the same scope.
            val freshCap = freshCapability(current)
            val capability = freshCap ?: run {
                // Any fresh read supersedes a warmup fetched earlier, including one this start
                // refuses on: the warmup must not publish an older `allowed` answer afterwards.
                cacheGeneration++
                when (val result = api.capabilities(current)) {
                    is ApiResult.Success -> result.data
                    is ApiResult.Error -> if (result.code == 404) null else return@withStableIdentity result
                    is ApiResult.NetworkError -> return@withStableIdentity result
                }
            }
            if (!current.isSameIdentityAs(tokens.snapshotCurrentScope())) throw IdentityChanged()
            val live = authorities.snapshotDurableLoginAuthority()
            guard()
            if (capability == null) return@withStableIdentity failure("server_update_required", "Update the server to use v2 playback.")
            if (SEQUENCED_PROGRESS_FEATURE !in capability.features) return@withStableIdentity failure("playback_unavailable", "V2 playback is unavailable on this server.")
            if (!capability.allowed || capability.state != PlaybackCapabilityStateV2.AVAILABLE || capability.installationId.isNullOrBlank() ||
                3 !in capability.protocolVersions)
                return@withStableIdentity failure("playback_unavailable", "Sequenced playback is unavailable for this profile.")
            if (freshCap == null) cachedCapability = CachedCapability(current, monotonicTime.markNow(), capability)
            val loginId = when {
                current.profileId != request.profileId -> null
                // A phone launched this title on the TV under its own profile.
                current.credentialGenerationId != null -> TEMPORARY_LOGIN_PREFIX + current.credentialGenerationId
                live != null && current.isSameIdentityAs(live.scope) && live.scope.credentialGenerationId == null -> live.loginId
                else -> null
            } ?: return@withStableIdentity failure("identity_unavailable", "Sequenced playback needs a saved login and matching profile.")
            val accountId = freshAccountId(current, loginId) ?: when (val result = api.account(current)) {
                is ApiResult.Success -> {
                    cachedAccount = CachedAccount(current, loginId, monotonicTime.markNow(), result.data.id)
                    cacheGeneration++
                    result.data.id
                }
                is ApiResult.Error -> return@withStableIdentity result
                is ApiResult.NetworkError -> return@withStableIdentity result
            }
            guard()
            if (!current.isSameIdentityAs(tokens.snapshotCurrentScope())) throw IdentityChanged()
            // Stop what earlier attempts left open, but never make this one wait on them: the
            // server expires a session nobody stops, so a stop that fails now is retried next time.
            try {
                if (current.credentialGenerationId != null) settleTemporary(current, loginId)
                else live?.let { settleDurable(it, accountId, capability.installationId) }
            } catch (e: CancellationException) { throw e } catch (e: IdentityChanged) { throw e } catch (_: Exception) {}
            guard()
            if (load().any { it.attemptId == request.playbackAttemptId })
                return@withStableIdentity failure("attempt_exists", "This playback attempt is already recorded.")
            guard()
            // The server rejects fields it does not know, so the journaled body is the gated one.
            val features = capability.features.toSet()
            fun PlaybackStartRequestV3.negotiated() = gatedForBufferingQuality(features).gatedForHlsSubtitleRenditions(features)
                .gatedForHeaderAuthenticatedMedia(features)
            val negotiated = request.negotiated()
            // Contract v1 step 6: Silo Direct chooses the transport here, as the body is encoded.
            val mayAsk = mayAskDirect(request, current)
            // As it stands before the advice: whether a party start asks, and (with the read after it) the mark.
            val ruleFiveBefore = mayAsk && mediaTransport.followsRuleFive(current)
            val asks = mayAsk && (!request.inWatchParty || ruleFiveBefore)
            // The identity waited for before the lock, by the start's own rule (a token refreshed
            // meanwhile is the same identity): its decision is not waited for again.
            val decided = !regularTransport && current.isSameIdentityAs(awaited)
            val supportsDirect = HEADER_AUTHENTICATED_MEDIA_V1_FEATURE in negotiated.clientFeatures
            val answer = when {
                !asks -> MediaTransportAdvice.NotEligible
                // A Direct-only device still follows rule 5 on a server without header authentication.
                !supportsDirect -> mediaTransport.adviseWithoutDirect(current, decided)
                decided -> mediaTransport.advise(current)
                // A forced regular retry or a changed identity only takes a path already up.
                else -> mediaTransport.adviseWithoutWait(current)
            }
            // Automatic with its path held before the advice or once it has answered (it may have
            // waited; a change of the setting can land on either side of it): an Automatic device's
            // regular start with no answer from Silo Direct gets the unanswered mark, and an attempt
            // that asked records that it was sent under Automatic. Either read is enough, because a
            // mark is never wrong: on an Automatic device it changes nothing, and on a device that
            // is Direct only once the plan is adopted it is what lets rule 5 judge the plan (refused
            // off the Local route, kept on it), which the setting then asks for anyway. A missing
            // mark is what is wrong: the plan would play on over the regular path, never judged.
            val ruleFiveAfter = mayAsk && mediaTransport.followsRuleFive(current)
            val automatic = mayAsk && !(ruleFiveBefore && ruleFiveAfter)
            // A party that switched to Automatic while advice was pending ignores even a refusal.
            val advice = if (request.inWatchParty && !ruleFiveAfter) MediaTransportAdvice.NotEligible else answer
            if (advice == MediaTransportAdvice.Stop) return@withStableIdentity directUnavailable()
            val localOnlyStart = advice == MediaTransportAdvice.LocalOnly
            val send = (advice as? MediaTransportAdvice.Send)?.takeIf { supportsDirect }
            val binding = send?.binding
            // Apply the transport before the gates can strip a stored probe's source.
            val gated = if (send == null) negotiated else
                request.withMediaTransport(if (regularTransport) MEDIA_TRANSPORT_REGULAR else send.transport).negotiated()
            guard()
            val entry = PlaybackJournalEntry(current.serverId, current.serverUrl, loginId, accountId,
                request.profileId, capability.installationId, request.playbackAttemptId, gated.v2Body(capability.installationId))
            save(entry)
            // Unless save() just pruned it: its temporary identity ended in between.
            if (load().any { it.attemptId == entry.attemptId }) {
                scopes[entry.attemptId] = current
                attemptFeatures = attemptFeatures + (entry.attemptId to features)
                val transport = gated.mediaTransport
                if (binding != null && transport != null) {
                    transports[entry.attemptId] = AttemptTransport(binding, transport, current, automatic)
                }
                // Every regular start that may ask and goes out with no answer from Silo Direct is
                // judged by rule 5. Local-only when the advice said so or the device followed rule 5
                // at both reads (answered not eligible: no account yet, or not this start's): every
                // plan plays only on a URL the Local route covers. Unanswered when it was Automatic at
                // either read: judged once the device is Direct only, as a change of the setting.
                if (mayAsk && binding == null) {
                    if (localOnlyStart || !automatic) localOnly[entry.attemptId] = current
                    else unanswered[entry.attemptId] = current
                }
            }
            log("start_request quality_preference=${gated.qualityPreference} learned_limit=${gated.learnedLimit} " +
                "bandwidth_cap_kbps=${gated.bandwidthCapKbps} " +
                "bandwidth_estimate_kbps=${gated.bandwidthEstimateKbps} " +
                "bandwidth_estimate_source=${gated.bandwidthEstimateSource} " +
                "client_features_has_bq=${BUFFERING_QUALITY_V1_FEATURE in gated.clientFeatures} " +
                "header_authenticated_media=${HEADER_AUTHENTICATED_MEDIA_V1_FEATURE in gated.clientFeatures} " +
                "authorized_media_origins=${AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE in gated.clientFeatures} " +
                "media_transport=${gated.mediaTransport}")
            // A saved attempt is uncertainty, even if its owner changes before send.
            guard()
            // A Watch Party start's request takes the Local route only when its attempt asked Silo
            // Direct and kept the answer, or carries the Local-only mark: then its stream may too.
            val asked = entry.attemptId in transports || entry.attemptId in localOnly
            sendStart(entry, current, expectedMetadataOwner, allowsLocalRoute || asked)
        }

    private suspend fun sendStart(entry: PlaybackJournalEntry, captured: AuthScopeSnapshot,
        expectedMetadataOwner: AuthScopeSnapshot?, allowsLocalRoute: Boolean): ApiResult<PlaybackDecisionResponseV3> =
        withStableIdentity(entry, expectedMetadataOwner, entry.profileId) { guard ->
            var sentHeaders: Map<String, String> = emptyMap()
            started += entry.attemptId
            unansweredStarts += entry.attemptId
            publish()
            val sent = afterDependencyWait({ guard(); true }) { retryAfter ->
                api.start(captured, entry.start, allowsLocalRoute, captureHeaders = { sentHeaders = it }, captureRetryAfter = retryAfter)
            }
            fun allocatedNothing() {
                unansweredStarts -= entry.attemptId
                publish()
            }
            when (val result = sent) {
                is ApiResult.Success -> {
                    // Persist the session before decoding a renderer plan, so invalid plans can still be stopped.
                    val session = result.data["session_id"]?.jsonPrimitive?.contentOrNull
                    if (session.isNullOrBlank()) {
                        allocatedNothing()
                        // A terminal decision without a session allocated nothing on the server. Settle the
                        // attempt so it never fences later starts, and hand the server's own reason to the
                        // caller instead of a generic decode failure.
                        val outcome = result.data["outcome"]?.jsonPrimitive?.contentOrNull
                        if (outcome == "adaptation_unavailable" && result.data["terminal"] is JsonObject) {
                            save(entry.copy(terminal = true))
                            publish()
                            return@withStableIdentity try { ApiResult.Success(decodePlaybackDecisionV2(result.data)) }
                                catch (e: IdentityChanged) { throw e } catch (e: Exception) { ApiResult.NetworkError(e) }
                        }
                        return@withStableIdentity failure("invalid_decision", "Playback returned no recoverable session.")
                    }
                    // Listed without a break: as a start that is out until the session is saved.
                    save(entry.copy(sessionId = session))
                    unansweredStarts -= entry.attemptId
                    try {
                        // The sequenced-progress contract is negotiated on /playback/capabilities;
                        // the decision's server_features lists only protocol-v3 plan features.
                        val decision = decodePlaybackDecisionV2(result.data).withNegotiatedMediaOrigins(entry)
                        recordFeatures(entry.attemptId, decision.serverFeatures)
                        guard()
                        val ready = withAuxiliaryAuthority(decision, entry, captured, sentHeaders)
                            .withDirectSource(entry.attemptId, result.data, sent = entry.start)
                        adopted += entry.attemptId
                        publish()
                        ApiResult.Success(ready)
                    } catch (e: CancellationException) { throw e }
                    catch (e: IdentityChanged) { throw e } catch (e: Exception) { ApiResult.NetworkError(e) }
                }
                // Preserve uncertain starts, including validation responses until pre-admission is proven.
                is ApiResult.Error -> {
                    allocatedNothing()
                    // Any refusal may mean the server changed under the cached answers (a rollback
                    // drops a feature the body was gated on), so the next start asks again.
                    cachedCapability = null
                    cachedAccount = null
                    cacheGeneration++
                    result
                }
                is ApiResult.NetworkError -> result
            }
        }

    /**
     * Sends [send] and, when the server answers `503` with a `Retry-After` of
     * at most [MAX_DEPENDENCY_RETRY_AFTER_SECONDS], waits that long and
     * sends the same body once more. A 503 alone cannot tell us if a prior
     * request committed. [mayResend] rechecks identity before the second send.
     *
     * Left as it is on purpose: the wait (10 seconds at most) holds this
     * journal's lock and, for a start, the session manager's start lock,
     * as the network calls beside it already do. A `Retry-After` given as
     * an HTTP date is not retried (see [PlaybackV2Api]).
     */
    private suspend fun afterDependencyWait(
        mayResend: suspend () -> Boolean,
        send: suspend (captureRetryAfter: (Long?) -> Unit) -> ApiResult<JsonObject>,
    ): ApiResult<JsonObject> {
        var retryAfter: Long? = null
        val first = send { retryAfter = it }
        val wait = retryAfter
        if (first !is ApiResult.Error || first.code != 503 || wait == null || wait > MAX_DEPENDENCY_RETRY_AFTER_SECONDS) return first
        log("playback_request answered 503 retry_after=$wait; sending it once more")
        delay(wait * 1_000)
        if (!mayResend()) return first
        return send { }
    }

    /** The `client_features` this attempt's start sent, which the server holds for its whole life. */
    private val PlaybackJournalEntry.startClientFeatures: List<String>
        get() = (start["client_features"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    /**
     * This decision as [entry]'s player must read it: its stream is marked
     * when the start negotiated [AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE] on top
     * of [HEADER_AUTHENTICATED_MEDIA_V1_FEATURE], which it requires. Only then
     * may the player send the account's `Authorization` header to a proxy
     * origin the plan names.
     */
    private fun PlaybackDecisionResponseV3.withNegotiatedMediaOrigins(entry: PlaybackJournalEntry): PlaybackDecisionResponseV3 {
        val plan = playbackPlan ?: return this
        val negotiated = entry.startClientFeatures.let {
            HEADER_AUTHENTICATED_MEDIA_V1_FEATURE in it && AUTHORIZED_MEDIA_ORIGINS_V1_FEATURE in it
        }
        // Pin the identity that admitted this attempt before a loader can see the stream.
        // Replayed decisions keep the same owner. The player needs no PIN proof on the plan.
        val owner = if (negotiated) scopes[entry.attemptId]?.copy(profileToken = null) else null
        if (owner == null) return this
        return copy(playbackPlan = plan.copy(stream = plan.stream.copy(
            authorizedMediaOrigins = true, authorizedMediaOwner = owner,
        )))
    }

    /**
     * [decision] with the request headers captured for the plan's proxy
     * subtitle references, if it has any.
     */
    private fun withAuxiliaryAuthority(
        decision: PlaybackDecisionResponseV3, entry: PlaybackJournalEntry,
        captured: AuthScopeSnapshot, sentHeaders: Map<String, String>,
    ): PlaybackDecisionResponseV3 {
        val generation = ++nextAuxiliaryGeneration
        auxiliaryGenerations = auxiliaryGenerations + (entry.attemptId to generation)
        auxiliaryHeaders.remove(entry.attemptId)
        val plan = decision.playbackPlan ?: return decision
        val references = (plan.subtitle.inventory.mapNotNull { it.url } + listOfNotNull(plan.subtitle.artifact?.url))
            .filter(::isProxyAuxiliaryUrl).toSet()
        if (references.isEmpty()) return decision
        val headers = capturedProxyAuxiliaryHeaders(sentHeaders)
        require(headers["X-Profile-Id"] == entry.profileId)
        val sessionId = requireNotNull(decision.sessionId)
        require(plan.sessionId == sessionId)
        val ephemeral = ProxyAuxiliaryRequestHeaders(plan.stream.url, sessionId, references, headers) {
            // Lock-free: a playback request in flight under the mutex must not stall subtitle loads.
            val current = if (entry.isTemporary) {
                tokens.snapshotCurrentScope()
            } else {
                authorities.snapshotDurableLoginAuthority()?.takeIf { it.loginId == entry.loginId }?.scope
            }
            current == captured && auxiliaryGenerations[entry.attemptId] == generation && entry.attemptId in liveAttempts
        }
        auxiliaryHeaders[entry.attemptId] = ephemeral
        return decision.copy(playbackPlan = plan.copy(stream = plan.stream.copy(auxiliaryRequestHeaders = ephemeral)))
    }

    /**
     * Whether [request], sent by [scope], may ask Silo Direct for a
     * transport: a header-authenticated start (so not Cast or an audiobook)
     * that does not run under a borrowed identity. A Watch Party start, with
     * or without a preparation, asks only while it follows Silo rule 5
     * ([PlaybackMediaTransport.followsRuleFive]) before the advice, and keeps
     * the answer only while it still does after; on an Automatic device it
     * goes out as it did before Silo Direct. The advice itself checks that a
     * client exists for [scope]'s account. An attempt that did not ask, or
     * whose answer was dropped, never sends `media_transport`, on its start or
     * on any replan. Every start this allows that goes out with no answer
     * carries a mark rule 5 reads ([PlaybackPlanV3.localOnlyScope] or
     * [PlaybackPlanV3.unansweredScope]).
     */
    private fun mayAskDirect(request: PlaybackStartRequestV3, scope: AuthScopeSnapshot): Boolean =
        HEADER_AUTHENTICATED_MEDIA_V1_FEATURE in request.clientFeatures && scope.credentialGenerationId == null

    private val PlaybackStartRequestV3.inWatchParty: Boolean get() = watchParty || watchPartyPreparation != null

    // The code names the cause for a later screen to render; the message is
    // one the apps already show, translated, for an unavailable playback.
    private fun directUnavailable() = failure(DIRECT_UNAVAILABLE_ERROR, PLAYBACK_UNAVAILABLE_MESSAGE)

    /**
     * This decision with its plan's server JSON from [body] attached, for an
     * attempt whose start asked Silo Direct, with the client used for this
     * request, the attempt's own identity and the `media_transport` that [sent],
     * the request body that produced it, carried. The plan the player is on,
     * not this one, decides what later replans send: see [replan]. A plan of
     * a Local-only attempt (a Direct-only device's with no answer from Silo Direct) carries its
     * identity instead ([PlaybackPlanV3.localOnlyScope]), and one an Automatic device sent with no
     * answer from Silo Direct its own ([PlaybackPlanV3.unansweredScope]).
     */
    private fun PlaybackDecisionResponseV3.withDirectSource(attemptId: String, body: JsonObject, sent: JsonObject): PlaybackDecisionResponseV3 {
        val plan = playbackPlan ?: return this
        localOnly[attemptId]?.let { return copy(playbackPlan = plan.copy(localOnlyScope = it)) }
        unanswered[attemptId]?.let { return copy(playbackPlan = plan.copy(unansweredScope = it)) }
        val known = transports[attemptId] ?: return this
        val json = body["playback_plan"] as? JsonObject ?: return this
        val sentTransport = (sent["media_transport"] as? JsonPrimitive)?.contentOrNull
        return copy(playbackPlan = plan.copy(directSource = DirectPlanSource(json.toString(), known.binding, known.scope, sentTransport, known.automatic)))
    }

    /** Socket authority comes only from the admitted session, never from a fresh capability probe. */
    suspend fun controlOwner(sessionId: String): Pair<AuthScopeSnapshot, String>? = mutex.withLock {
        val entry = load().find { it.sessionId == sessionId && !it.terminal && it.stop == null && it.attemptId in adopted } ?: return@withLock null
        val captured = scope(entry) ?: return@withLock null
        captured to entry.installationId
    }

    /**
     * Sends [request] for [sessionId]. [context] says whether the user asked
     * for it and which `media_transport` the plan the player is on carries;
     * see the transport rule below. Without one, its operation decides
     * whether the user asked, and an app-started one sends the start's.
     */
    suspend fun replan(
        sessionId: String,
        request: PlaybackReplanRequestV3,
        context: ReplanTransportContext? = null,
    ): ApiResult<PlaybackDecisionResponseV3> = mutex.withLock {
        var entry = load().find { it.sessionId == sessionId }
            ?: return@withLock failure("playback_unavailable", "This session has no v2 playback authority. Start playback again.")
        val captured = scope(entry) ?: return@withLock authorityChanged()
        if (entry.terminal || entry.stop != null) return@withLock failure("playback_stopping", "Playback is stopping.")
        if (request.playbackAttemptId != entry.attemptId) return@withLock failure("identity_changed", "The playback attempt changed.")
        // Every replan passes here, so this is where the server-feature wire gates hold.
        val features = serverFeatures(entry.attemptId)
        val previous = entry.replans.find { it.body["replan_request_id"] == JsonPrimitive(request.replanRequestId) }
        val known = transports[entry.attemptId]
        var replacement: AttemptTransport? = null
        // The `media_transport` this replan sends (contract v1 step 6): none for an attempt whose
        // start did not ask Silo Direct (an Automatic device's Watch Party start among them), the first send's for a
        // request sent again, the action's for a replan that answers a `replan` action, a fresh answer for a user-intent replan (track, quality or output
        // change the user made) and for any replan whose client is gone, and otherwise, for a
        // replan the app starts itself, the transport of the plan the player is on.
        val userIntent = context?.userIntent ?: (request.operation in INTENT_V3_OPERATIONS)
        val transport = when {
            known == null -> null
            previous != null -> (previous.body["media_transport"] as? JsonPrimitive)?.contentOrNull
            // A Silo Direct `replan` action names the transport its recovery sends.
            context?.actionTransport != null -> context.actionTransport
            !userIntent && known.binding.isLive ->
                if (context == null) known.started else context.renderedTransport ?: MEDIA_TRANSPORT_REGULAR
            else -> {
                // No replan waits for Direct: it takes Direct when the path is up and never holds a playing stream.
                val chosen = when (val advice = mediaTransport.adviseWithoutWait(captured, recovery = !userIntent)) {
                    // No client for this identity: this attempt still names its transport, and regular needs none.
                    MediaTransportAdvice.NotEligible, MediaTransportAdvice.LocalOnly -> MEDIA_TRANSPORT_REGULAR
                    MediaTransportAdvice.Stop -> return@withLock directUnavailable()
                    is MediaTransportAdvice.Send -> {
                        replacement = known.copy(binding = advice.binding)
                        advice.transport
                    }
                }
                if (scope(entry) == null) return@withLock authorityChanged()
                chosen
            }
        }
        // Strip a Direct replan's probe reading before the buffering-quality gate can drop its source.
        val gated = (if (transport != null) request.withMediaTransport(transport) else request)
            .gatedForBufferingQuality(features).gatedForHlsSubtitleRenditions(features)
            // Not gated on the server's features: the attempt keeps what its start negotiated.
            .echoingStartMediaAuthentication(entry.startClientFeatures)
        val body = gated.v2Body(entry.installationId)
        if (previous != null) {
            if (previous.body != body) return@withLock failure("replan_conflict", "A replan identity cannot be reused with a different request.")
            previous.response?.let {
                if (previous !== entry.replans.last()) return@withLock failure("stale_replan", "A newer replan superseded this decision.")
                val decision = decodePlaybackDecisionV2(it).withNegotiatedMediaOrigins(entry)
                val plan = decision.playbackPlan
                val hasProxyAuxiliary = plan?.subtitle?.let { subtitle ->
                    (subtitle.inventory.mapNotNull { row -> row.url } + listOfNotNull(subtitle.artifact?.url)).any(::isProxyAuxiliaryUrl)
                } == true
                if (hasProxyAuxiliary && plan != null) {
                    val headers = auxiliaryHeaders[entry.attemptId]
                        ?: return@withLock failure("playback_unavailable", "The retained plan has no live auxiliary request authority.")
                    return@withLock ApiResult.Success(
                        decision.copy(playbackPlan = plan.copy(stream = plan.stream.copy(auxiliaryRequestHeaders = headers)))
                            .withDirectSource(entry.attemptId, it, sent = previous.body),
                    )
                }
                return@withLock ApiResult.Success(decision.withDirectSource(entry.attemptId, it, sent = previous.body))
            }
            previous.rejectedCode?.takeUnless { it == 503 }?.let {
                return@withLock ApiResult.Error(it, "replan_rejected", previous.rejectedMessage ?: "Replan is unavailable.")
            }
            // Both a lost answer and a confirmed dependency refusal can retry their exact body.
            if (previous !== entry.replans.last()) return@withLock failure("stale_replan", "A newer replan superseded this decision.")
        } else if (entry.replans.any { it.response == null && it.rejectedCode == null }) {
            return@withLock failure("replan_pending", "The previous replan outcome is uncertain. Stop this session before starting again.")
        }
        // Settled history fences old request IDs; it is not a lifetime reanchor budget.
        val pending = previous?.takeIf { it.rejectedCode == null }
        val intent = pending ?: PlaybackReplanIntent(previous?.body ?: body).also {
            // A retry of a refused ID becomes pending again before it goes back on the wire.
            val history = if (previous == null) entry.replans else entry.replans.dropLast(1)
            entry = entry.copy(replans = history + it)
            save(entry) // A crash or lost response leaves this exact intent pending; never rebase it.
            // Only the last intent can be replayed. Its binding changes only when a newer intent
            // is durably recorded, never on a refusal or a failed journal write.
            replacement?.let { chosen -> transports[entry.attemptId] = chosen }
        }
        if (scope(entry) == null) return@withLock authorityChanged()
        dispatchReplan(entry, sessionId, intent, captured, priorOutcomeUnknown = pending != null)
    }

    /**
     * Re-dispatches the exact journaled body of an unresolved replan for
     * [sessionId], or returns null when no replan is pending. Unlike [replan],
     * this never rebuilds the request body, so settings or owed-clear changes
     * cannot trigger `replan_conflict`.
     */
    suspend fun settlePendingReplan(sessionId: String): ApiResult<PlaybackDecisionResponseV3>? = mutex.withLock {
        val entry = load().find { it.sessionId == sessionId } ?: return@withLock null
        val captured = scope(entry) ?: return@withLock authorityChanged()
        if (entry.terminal || entry.stop != null) return@withLock failure("playback_stopping", "Playback is stopping.")
        val intent = entry.replans.lastOrNull()?.takeIf { it.response == null && it.rejectedCode == null }
            ?: return@withLock null
        dispatchReplan(entry, sessionId, intent, captured, priorOutcomeUnknown = true)
    }

    private suspend fun dispatchReplan(
        entry: PlaybackJournalEntry,
        sessionId: String,
        intent: PlaybackReplanIntent,
        captured: AuthScopeSnapshot,
        priorOutcomeUnknown: Boolean,
    ): ApiResult<PlaybackDecisionResponseV3> {
        var sentHeaders: Map<String, String> = emptyMap()
        // The server's direct-connections API releases a new replan's lease on an enrollment
        // outage. Its replay gate can give the same 503 for a decision already committed.
        // Only a request whose every send was explicitly refused can leave the pending set.
        var onlyDependencyRefusals = !priorOutcomeUnknown
        val sent = afterDependencyWait({ scope(entry) != null }) { retryAfter ->
            var hinted = false
            val response = api.replan(captured, sessionId, intent.body, captureHeaders = { sentHeaders = it },
                captureRetryAfter = { hinted = it != null; retryAfter(it) })
            onlyDependencyRefusals = onlyDependencyRefusals && hinted && response is ApiResult.Error &&
                response.code == 503 && response.error == "dependency_unavailable"
            response
        }
        return when (val result = sent) {
            is ApiResult.Success -> {
                val decision = decodePlaybackDecisionV2(result.data).withNegotiatedMediaOrigins(entry)
                // A terminal decision names no session; only one that names another is foreign.
                if (listOfNotNull(decision.sessionId, decision.playbackPlan?.sessionId).any { it != sessionId })
                    return failure("invalid_decision", "The replacement plan belongs to another session.")
                val replanRequestId = intent.body["replan_request_id"]?.jsonPrimitive?.contentOrNull
                withContext(NonCancellable) {
                    save(entry.copy(replans = entry.replans.dropLast(1) + intent.copy(response = result.data)))
                    recordFeatures(entry.attemptId, decision.serverFeatures)
                    if (replanRequestId != null) {
                        latestAcknowledgedReplans = latestAcknowledgedReplans +
                            (sessionId to AcknowledgedReplanV3(replanRequestId, decision.playbackPlan))
                    }
                }
                if (scope(entry) == null) return authorityChanged()
                ApiResult.Success(withAuxiliaryAuthority(decision, entry, captured, sentHeaders).withDirectSource(entry.attemptId, result.data, sent = intent.body))
            }
            is ApiResult.Error -> {
                // Unsupported operations and confirmed enrollment refusals committed no decision.
                if (result.code == 501 || onlyDependencyRefusals) save(entry.copy(replans = entry.replans.dropLast(1) +
                    intent.copy(rejectedCode = result.code, rejectedMessage = result.message)))
                result
            }
            is ApiResult.NetworkError -> result
        }
    }

    /**
     * Journals [request] and sends it. [eventId] names an event that may
     * already be journaled, a plan summary [saveRouteEvent] wrote: this one
     * replaces it. Without [eventId] the event gets a new id.
     *
     * The mutex is held to journal the event and to drop it once sent, never
     * across the request, so a playback start never waits on telemetry.
     */
    suspend fun routeEvent(request: PlaybackRouteEventV3, eventId: String? = null): ApiResult<Unit> {
        val (saved, body, captured) = mutex.withLock {
            val journaled = when (val result = journalRouteEvent(request, eventId)) {
                is ApiResult.Success -> result.data
                is ApiResult.Error -> return result
                is ApiResult.NetworkError -> return result
            }
            if (scope(journaled.first) == null) return authorityChanged()
            journaled
        }
        val result = api.routeEvent(captured, body)
        // A 429 is dropped as the contract says. A network failure keeps the
        // event: [replayRouteEvents] sends it at the next launch, under the same login only.
        if (result is ApiResult.Success || (result is ApiResult.Error && result.code == 429)) {
            mutex.withLock {
                // Only this body: one journaled under its id since replaces it.
                val entry = load().find { it.attemptId == saved.attemptId }
                if (entry != null && body in entry.routeEvents) save(entry.keepingRouteEvents { it != body })
            }
        }
        return result
    }

    /**
     * Journals [request] under [eventId] without sending it, in place of any
     * event already journaled under that id. It is the playing plan's
     * `plan_summary` so far, written as the app leaves the foreground. If this
     * process ends the plan, [routeEvent] sends the real summary under the same
     * id, replacing this one; if the process dies first, [replayRouteEvents]
     * sends this one at the next launch.
     */
    suspend fun saveRouteEvent(request: PlaybackRouteEventV3, eventId: String): ApiResult<Unit> = mutex.withLock {
        // A temporary identity's attempts never reach the disk, so nothing could replay this.
        if (load().any { it.attemptId == request.playbackAttemptId && it.isTemporary })
            return@withLock failure("playback_unavailable", "Remote playback keeps no telemetry for later.")
        journalRouteEvent(request, eventId).map { }
    }

    /**
     * Journals [request] under [eventId], or a new id, in place of any event
     * already journaled under that id. Answers the saved entry, the body, and
     * the scope to send it under, or why nothing was journaled.
     */
    private suspend fun journalRouteEvent(request: PlaybackRouteEventV3, eventId: String?):
        ApiResult<Triple<PlaybackJournalEntry, JsonObject, AuthScopeSnapshot>> {
        val entry = load().find { it.attemptId == request.playbackAttemptId }
            ?: return failure("playback_unavailable", "Route telemetry has no v2 playback authority.")
        if (request.sessionId != null && request.sessionId != entry.sessionId)
            return failure("identity_changed", "The route event belongs to another session.")
        val captured = scope(entry) ?: return authorityChanged()
        val others = if (eventId == null) entry else entry.withoutRouteEvents(setOf(eventId))
        if (others.routeEvents.size >= ROUTE_EVENT_LIMIT) return failure("telemetry_pending", "Pending route telemetry is full.")
        val body = request.v2Body(entry.installationId, eventId ?: newId())
        val saved = entry.withRouteEvent(body, wallClockMs())
        save(saved)
        return ApiResult.Success(Triple(saved, body, captured))
    }

    /**
     * Sends the route events earlier processes left in the journal: plan
     * summaries [saveRouteEvent] wrote, and events whose send failed on the
     * network. Call it at launch, once the saved login is restored. Attempts
     * this process started are left alone; their events are still its own to
     * send or replace.
     *
     * An attempt's events go only to the live durable login it was recorded
     * under, matched as [scope] and [settleDurable] match: login, server,
     * address, profile, account and installation. Attempts of another login,
     * server or profile wait for it. Those under another address, account or
     * installation of this login's server can never be sent, so their events
     * are dropped.
     *
     * Only events journaled in the last [ROUTE_EVENT_REPLAY_MS] are sent;
     * older ones are dropped. A sent event leaves the journal, as does one the
     * server refuses for good: any 4xx but 401 and 408. A network failure or
     * any other error keeps the event and ends the pass.
     *
     * The mutex is held to read and update the journal, never across a
     * request, so the pass never holds up a playback start.
     */
    suspend fun replayRouteEvents() {
        val live = authorities.snapshotDurableLoginAuthority()?.takeIf { it.scope.credentialGenerationId == null } ?: return
        val pending = mutex.withLock {
            val now = wallClockMs()
            rewrite { entry -> if (entry.attemptId in adopted) entry else entry.keepingRouteEvents { entry.isReplayable(it, now) } }
            load().filter {
                it.routeEvents.isNotEmpty() && !it.isTemporary && it.attemptId !in adopted &&
                    it.loginId == live.loginId && it.serverId == live.scope.serverId && it.profileId == live.scope.profileId &&
                    // Existing process attempts remain fenced after any identity transition.
                    scopes[it.attemptId]?.isSameIdentityAs(live.scope) != false
            }
        }
        if (pending.isEmpty()) return
        var sent = 0
        var dropped = 0
        suspend fun drop(attemptId: String, bodies: List<JsonObject>) = mutex.withLock {
            val ids = bodies.mapNotNull { it.eventId }.toSet()
            rewrite { if (it.attemptId == attemptId) it.withoutRouteEvents(ids) else it }
        }
        run pass@{
            val installationId = api.capabilities(live.scope).getOrNull()?.installationId?.takeIf { it.isNotBlank() } ?: return@pass
            val accountId = api.account(live.scope).getOrNull()?.id ?: return@pass
            for (entry in pending) {
                if (entry.origin != live.scope.serverUrl || entry.accountId != accountId || entry.installationId != installationId) {
                    drop(entry.attemptId, entry.routeEvents)
                    dropped += entry.routeEvents.size
                    continue
                }
                for (body in entry.routeEvents) {
                    // Checked before each send: the viewer can sign out or switch profiles meanwhile.
                    val captured = authorities.snapshotDurableLoginAuthority()?.scopeFor(entry, live.scope) ?: return@pass
                    when (val result = api.routeEvent(captured, body.withoutThroughput())) {
                        is ApiResult.Success -> { drop(entry.attemptId, listOf(body)); sent += 1 }
                        is ApiResult.Error -> if (result.isFinalRefusal()) { drop(entry.attemptId, listOf(body)); dropped += 1 } else return@pass
                        is ApiResult.NetworkError -> return@pass
                    }
                }
            }
        }
        log("route_event_replay pending=${pending.sumOf { it.routeEvents.size }} sent=$sent dropped=$dropped")
    }

    /** A refusal the server would repeat. A 401 can pass after a sign-in, and a 408 or 5xx on another try. */
    private fun ApiResult.Error.isFinalRefusal(): Boolean = code in 400..499 && code != 401 && code != 408

    suspend fun progress(sessionId: String, position: Double, paused: Boolean): ApiResult<Unit>? = mutex.withLock {
        var entry = load().find { it.sessionId == sessionId } ?: return@withLock null
        val captured = scope(entry) ?: return@withLock authorityChanged()
        if (entry.terminal || entry.stop != null) return@withLock failure("playback_stopping", "Playback is stopping.")
        if (!position.isFinite() || position < 0) return@withLock failure("invalid_position", "Invalid playback position.")
        // A lost reply is retried verbatim before allocating the next logical sample.
        if (entry.progress != null) {
            val retry = sendProgress(entry, captured)
            if (retry !is ApiResult.Success) return@withLock retry
            // Gone when the retry's save() pruned it: its temporary identity ended in flight.
            entry = load().find { it.attemptId == entry.attemptId } ?: return@withLock authorityChanged()
        }
        if (entry.sequence == Long.MAX_VALUE) return@withLock failure("sequence_exhausted", "Playback sample sequence exhausted.")
        val sample = PlaybackProgressV2(entry.installationId, entry.sequence + 1, position, paused)
        entry = entry.copy(sequence = sample.sequence, progress = sample)
        save(entry)
        sendProgress(entry, captured)
    }
    private suspend fun sendProgress(entry: PlaybackJournalEntry, captured: AuthScopeSnapshot): ApiResult<Unit> {
        if (scope(entry) == null) return authorityChanged()
        return when (val result = api.progress(captured, requireNotNull(entry.sessionId), requireNotNull(entry.progress))) {
            is ApiResult.Success -> {
                val accepted = result.data.accepted
                val sent = entry.progress
                if (result.data.outcome !in PlaybackMutationOutcomeV2.PROGRESS || accepted == null ||
                    accepted.sequence < sent.sequence ||
                    (accepted.sequence == sent.sequence && (accepted.position != sent.position || accepted.isPaused != sent.isPaused)))
                    return failure("invalid_progress_receipt", "Playback returned an inconsistent progress receipt.")
                save(entry.copy(progress = null, sequence = maxOf(entry.sequence, accepted.sequence)))
                ApiResult.Success(Unit)
            }
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }
    /**
     * Durably persists the stop record for [sessionId] (including an optional
     * final [finalPosition] / [finalIsPaused] sample at `sequence + 1`) without
     * performing network I/O. Idempotent once a stop is already journaled.
     */
    suspend fun journalStop(
        sessionId: String,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit>? = mutex.withLock {
        val entry = load().find { it.sessionId == sessionId } ?: return@withLock null
        ensureStopJournaledLocked(entry, finalPosition, finalIsPaused)
        ApiResult.Success(Unit)
    }

    suspend fun stop(
        sessionId: String,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit>? = mutex.withLock {
        val entry = load().find { it.sessionId == sessionId } ?: return@withLock null
        stopEntry(entry, finalPosition = finalPosition, finalIsPaused = finalIsPaused)
    }

    /** Sends the stop of [attemptId] once more, if it didn't get through. */
    suspend fun stopAgain(attemptId: String) {
        mutex.withLock {
            val entry = load().find { it.attemptId == attemptId && it.sessionId != null && it.stop != null } ?: return
            stopEntry(entry, attempts = 1)
        }
    }

    /**
     * Settles [sessionId] without a stop, once the server has answered that it
     * no longer has it. Its attempt can outlive the session, and the server
     * expires that without touching a newer saved position. A stop, now or
     * before a later start, would put this session's old position over it.
     */
    suspend fun dropLost(sessionId: String): ApiResult<Unit>? = mutex.withLock {
        val entry = load().find { it.sessionId == sessionId } ?: return@withLock null
        if (!entry.terminal) save(entry.copy(terminal = true, progress = null))
        ApiResult.Success(Unit)
    }

    private suspend fun ensureStopJournaledLocked(
        original: PlaybackJournalEntry,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): PlaybackJournalEntry {
        if (original.terminal || original.stop != null) return original
        val validFinal = finalPosition != null &&
            finalPosition.isFinite() &&
            finalPosition >= 0.0 &&
            finalIsPaused != null
        val entry = if (validFinal) {
            val pending = original.progress
            when {
                pending != null && pending.position == finalPosition && pending.isPaused == finalIsPaused ->
                    original.copy(
                        stop = PlaybackStopV2(
                            original.installationId,
                            newId(),
                            pending.sequence,
                            pending.position,
                            pending.isPaused,
                        ),
                    )
                original.sequence < Long.MAX_VALUE -> {
                    val nextSequence = original.sequence + 1
                    original.copy(
                        sequence = nextSequence,
                        stop = PlaybackStopV2(
                            original.installationId,
                            newId(),
                            nextSequence,
                            finalPosition,
                            finalIsPaused,
                        ),
                    )
                }
                else -> original.copy(
                    stop = PlaybackStopV2(
                        original.installationId,
                        newId(),
                        pending?.sequence,
                        pending?.position,
                        pending?.isPaused,
                    ),
                )
            }
        } else {
            val sample = original.progress
            original.copy(
                stop = PlaybackStopV2(
                    original.installationId,
                    newId(),
                    sample?.sequence,
                    sample?.position,
                    sample?.isPaused,
                ),
            )
        }
        save(entry)
        return entry
    }

    private suspend fun stopEntry(
        original: PlaybackJournalEntry,
        attempts: Int = 3,
        finalPosition: Double? = null,
        finalIsPaused: Boolean? = null,
    ): ApiResult<Unit> {
        if (original.terminal) return ApiResult.Success(Unit)
        val entry = ensureStopJournaledLocked(original, finalPosition, finalIsPaused)
        fun stopPending() = failure("identity_changed", "Playback authority changed; stop remains pending.")
        val captured = scope(entry) ?: return stopPending()
        repeat(attempts) { attempt ->
            if (scope(entry) == null) return stopPending()
            when (val result = api.stop(captured, requireNotNull(entry.sessionId), requireNotNull(entry.stop))) {
                is ApiResult.Success -> {
                    save(entry.copy(terminal = true, progress = null))
                    return ApiResult.Success(Unit)
                }
                // 404: the server has already expired and forgotten the session, so there is nothing left to stop.
                is ApiResult.Error -> if (result.code == 404) {
                    save(entry.copy(terminal = true, progress = null))
                    return ApiResult.Success(Unit)
                } else if (result.code != 503) return result
                is ApiResult.NetworkError -> Unit
            }
            if (attempt < attempts - 1) delay(250L * (attempt + 1))
        }
        return failure("stop_pending", "Playback stop is pending. It is retried before the next playback starts.")
    }

    /**
     * Stops what this viewer's earlier attempts left open: a stop that never got through, a
     * replan whose outcome was lost, or a session from before a restart. Attempts recorded
     * under another address, account or installation of this server can never be acted on
     * again, so they are dropped; the server expires their sessions.
     *
     * This runs on every start, so it is bounded: each stop gets one attempt, and the first
     * that fails ends this pass. The rest wait for the next start rather than delay this one.
     */
    private suspend fun settleDurable(live: DurableLoginAuthority, accountId: String, installationId: String) {
        for (entry in load().filter { it.needsRecovery() && it.loginId == live.loginId &&
            it.serverId == live.scope.serverId && it.profileId == live.scope.profileId }) {
            if (entry.origin != live.scope.serverUrl || entry.accountId != accountId || entry.installationId != installationId) {
                save(entry.copy(terminal = true, progress = null))
                continue
            }
            // Existing process attempts remain fenced after any identity transition.
            val oldScope = scopes[entry.attemptId]
            if (oldScope != null && !oldScope.isSameIdentityAs(live.scope)) continue
            scopes[entry.attemptId] = live.scope
            if (!settle(entry)) return
        }
    }

    /** [settleDurable] for a temporary remote-playback identity: only the attempts it admitted itself. */
    private suspend fun settleTemporary(current: AuthScopeSnapshot, loginId: String) {
        for (entry in load().filter { it.needsRecovery() && it.loginId == loginId &&
            it.serverId == current.serverId && it.profileId == current.profileId }) {
            if (scope(entry) != null && !settle(entry)) return
        }
    }

    /**
     * Stops [entry]'s session. A start whose reply was lost has no session id to stop, and
     * replaying it would open a session the server may never have created, so it is dropped
     * and left for the server to expire. A stop that fails stays journaled for next time.
     * Returns whether [entry] is settled.
     */
    private suspend fun settle(entry: PlaybackJournalEntry): Boolean {
        if (entry.sessionId == null) {
            save(entry.copy(terminal = true, progress = null))
            return true
        }
        return stopEntry(entry, attempts = 1) is ApiResult.Success
    }
}

/** Wire identities remain strings. Only the existing renderer boundary accepts representable numeric IDs. */
internal fun decodePlaybackDecisionV2(body: JsonObject): PlaybackDecisionResponseV3 {
    fun rendererId(value: JsonElement): JsonPrimitive {
        val primitive = value.jsonPrimitive
        require(primitive.isString) { "Playback v2 file identity must be a string" }
        val id = primitive.content.toIntOrNull()
        require(id != null && id > 0 && id.toString() == primitive.content) { "Unsupported renderer file identity" }
        return JsonPrimitive(id)
    }
    val plan = body["playback_plan"]?.jsonObject ?: return SiloJson.decodeFromJsonElement(body)
    fun validateUrl(element: JsonElement?) {
        val url = (element as? JsonPrimitive)?.contentOrNull ?: return
        if (url.isEmpty()) return
        require(!url.startsWith("/api/v1/") && !url.contains("/api/v1/")) { "V2 decision contains a legacy delivery URL" }
        require(url.startsWith("/api/v2/") || url.startsWith("https://") || url.startsWith("http://")) {
            "V2 decision omitted the delivery URL mount"
        }
    }
    plan["stream"]?.jsonObject?.get("url")?.let(::validateUrl)
    fun validateSubtitleUrl(element: JsonElement?) {
        validateUrl(element)
        val raw = (element as? JsonPrimitive)?.contentOrNull ?: return
        if (isProxyAuxiliaryUrl(raw)) {
            val stream = requireNotNull(plan["stream"] as? JsonObject)
            val session = requireNotNull((body["session_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull)
            require(plan["session_id"] == JsonPrimitive(session)) { "Auxiliary plan and response sessions differ" }
            validateProxySubtitleUrl(raw, stream.getValue("url").jsonPrimitive.content, session)
        }
    }
    plan["subtitle"]?.jsonObject?.let { subtitle ->
        subtitle["artifact"]?.takeIf { it is JsonObject }?.jsonObject?.get("url")?.let(::validateSubtitleUrl)
        (subtitle["inventory"] as? JsonArray)?.forEach { row -> validateSubtitleUrl(row.jsonObject["url"]) }
    }
    val fields = plan.toMutableMap()
    for (key in listOf("requested_media_file_id", "effective_media_file_id")) fields[key]?.let { fields[key] = rendererId(it) }
    fields["source"]?.jsonObject?.let { source ->
        fields["source"] = JsonObject(source.toMutableMap().apply { this["media_file_id"]?.let { this["media_file_id"] = rendererId(it) } })
    }
    return SiloJson.decodeFromJsonElement<PlaybackDecisionResponseV3>(JsonObject(body + ("playback_plan" to JsonObject(fields))))
        .also { require(it.playbackPlan != null) { "Invalid playback v2 plan" } }
}

/**
 * This plan as Silo Direct serves it: [routePlanJson] is the plan the bundle
 * returned when it opened [PlaybackPlanV3.directSource], with its media URLs
 * moved to the loopback gateway. Decoded as the server's plan is, keeping the
 * fields that are not on the wire. A gateway plan never names a proxy, so the
 * proxy subtitle headers stay behind. Throws when the JSON is not a plan.
 */
fun PlaybackPlanV3.withRoutePlan(routePlanJson: String): PlaybackPlanV3 {
    val body = buildMap {
        put("playback_plan", SiloJson.parseToJsonElement(routePlanJson).jsonObject)
        sessionId?.let { put("session_id", JsonPrimitive(it)) }
    }
    val routed = requireNotNull(decodePlaybackDecisionV2(JsonObject(body)).playbackPlan)
    return routed.copy(
        activeQualityReported = activeQualityReported,
        directSource = directSource,
        stream = routed.stream.copy(
            authorizedMediaOrigins = stream.authorizedMediaOrigins,
            authorizedMediaOwner = stream.authorizedMediaOwner,
        ),
    )
}
