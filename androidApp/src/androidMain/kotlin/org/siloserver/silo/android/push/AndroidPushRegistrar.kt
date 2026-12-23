package org.siloserver.silo.android.push

import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.diagnostics.SiloLog
import org.siloserver.silo.common.diagnostics.SiloLogAttribute
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.notifications.*
import org.siloserver.silo.network.*
import org.siloserver.silo.network.api.DefaultPushRegistrationApi.Companion.INSTALLATION_KEY_MISMATCH
import org.siloserver.silo.repository.PushRegistrationRepository

class AndroidPushRegistrar internal constructor(
    private val tokenProvider: AndroidPushTokenProvider,
    private val repository: PushRegistrationRepository,
    private val deviceIdProvider: () -> String,
    private val authorities: DurableLoginAuthorityProvider,
    private val store: PushInstallationStore,
    private val newKey: () -> String = {
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
    },
    private val clock: () -> Long = System::currentTimeMillis,
    /** The deployment identity known for a saved server entry; null when it has none or did not answer. */
    private val deploymentIdentityOf: suspend (serverId: String) -> String? = { null },
) {
    /**
     * Guards this device's installation records: each read, and each update of one
     * server's record, as a single read-modify-write. Never held across a request,
     * so marking a leaving login or answering a push never waits on a slow server.
     */
    private val recordsLock = Mutex()
    /** One command at a time per saved server, so its intents reach it in order; servers never wait on each other. */
    private val serverLocks = ConcurrentHashMap<String, Mutex>()
    private fun serverLock(serverUrl: String) = serverLocks.getOrPut(serverUrl) { Mutex() }
    /**
     * One installation reset at a time, across servers: two saved addresses of one
     * server, both refused, must not each find the other not yet registered and
     * take the installation from it. Only ever taken under a server's lock.
     */
    private val resetLock = Mutex()
    /** The newest operation per saved server: a newer one supersedes an older one there, never another server's. */
    private val latestRequests = ConcurrentHashMap<String, Any>()
    private fun beginRequest(serverId: String): Any = Any().also { latestRequests[serverId] = it }
    private fun isLatest(owner: DurableLoginAuthority, attempt: Any) = latestRequests[owner.scope.serverId] === attempt
    /**
     * Per saved server, the logins a sign-out is removing: the one its record names,
     * and the one saved there now, which may not have registered yet. A refused
     * registration leaves nothing to remove, so this is all that keeps a recovery
     * from registering behind the sign-out, whatever starts it. Ends with
     * [restoreRegistration], or with the login itself; in memory, so a sign-out the
     * process did not survive holds nothing back.
     */
    private val departing = ConcurrentHashMap<String, Departure>()
    private class Departure(val loginIds: Set<String>, val attempt: Any)
    private fun isDeparting(owner: DurableLoginAuthority) = departing[owner.scope.serverId]?.loginIds.orEmpty().contains(owner.loginId)
    private fun markDeparting(serverId: String, loginId: String, attempt: Any) = departing.compute(serverId) { _, leaving ->
        Departure(leaving?.takeIf { it.attempt === attempt }?.loginIds.orEmpty() + loginId, attempt)
    }
    private suspend fun capture() = authorities.snapshotDurableLoginAuthority()?.takeIf {
        it.loginId.isNotBlank() && !it.scope.profileId.isNullOrBlank() && it.scope.credentialGenerationId == null
    }
    /** A saved-login owner ([unregisterDevice]) is current while that server's login is, active or not. */
    private suspend fun current(owner: DurableLoginAuthority): Boolean {
        val live = if (owner.scope.isGenerationPinned) {
            authorities.savedLoginAuthority(owner.scope.serverId, requireNotNull(owner.scope.profileId), owner.scope.profileToken)
        } else capture()
        return owner == live
    }

    /** Last records read or written under [recordsLock], so a push never waits on the store either. */
    @Volatile private var known: List<PushInstallation>? = null
    private suspend fun readLocked() = store.read().also { known = it }

    /** This device's installation records, one per server it has registered with. */
    internal suspend fun installations(): List<PushInstallation> = known ?: recordsLock.withLock { readLocked() }

    private fun List<PushInstallation>.recordOf(serverUrl: String, device: String): PushInstallation? =
        filter { it.serverUrl == serverUrl && it.deviceId == device }.also { check(it.size <= 1) }.singleOrNull()

    /** [serverUrl]'s record for [device], as stored now. */
    private suspend fun recordOf(serverUrl: String, device: String): PushInstallation? =
        recordsLock.withLock { readLocked() }.recordOf(serverUrl, device)

    /** Replaces [serverUrl]'s record for [device] with [change] of it, leaving every other server's as stored. */
    private suspend fun updateRecord(serverUrl: String, device: String, change: (PushInstallation?) -> PushInstallation?) =
        recordsLock.withLock {
            val records = readLocked()
            val stored = records.recordOf(serverUrl, device)
            val updated = change(stored)
            if (updated !== stored) {
                val next = records.filterNot { it === stored } + listOfNotNull(updated)
                store.write(next)
                known = next
            }
        }

    private fun failure(code: String) = ApiResult.Error(0, code, "Push registration requires its original installation and login authority.")

    suspend fun registerIfAvailable(): ApiResult<PushDeviceRegisterResponse>? {
        val owner = capture() ?: return null
        val attempt = beginRequest(owner.scope.serverId)
        val token = tokenProvider.token()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!current(owner)) return failure("push_authority_changed")
        return register(token, owner, attempt)
    }
    /**
     * Registers [token] with the active server for [owner], the active login the
     * caller captured (it must still be active when the registration applies),
     * or whoever is active now.
     */
    suspend fun registerToken(token: String, owner: DurableLoginAuthority? = null): ApiResult<PushDeviceRegisterResponse> {
        val active = owner ?: capture() ?: return failure("push_authority_changed")
        return register(token.trim(), active, beginRequest(active.scope.serverId))
    }
    /**
     * Registers a rotated FCM [token] with every saved server this device is
     * registered with: the active one for whoever is active there, then each
     * other one as the login and profile it was registered for. FCM allows this
     * little time, so it may stop short; [registerOtherServersIfBehind] finishes
     * the rest on the next foreground.
     */
    suspend fun registerRotatedToken(token: String) {
        val rotated = token.trim()
        // For whoever was active when the rotation began: should that change first,
        // the attempt stops, and the server is brought up to the new token below
        // like every other one that does not have it yet.
        capture()?.let { registerToken(rotated, it) }
        registerOtherServers(rotated, exceptServerId = null)
    }

    /**
     * Brings every saved server but the active one up to the current FCM token,
     * as the login and profile each was registered for: whatever a rotation ran
     * out of time for, or left uncertain, is finished here, as is a registration
     * still to be bound to its login session or refused for a lost installation key.
     */
    suspend fun registerOtherServersIfBehind() {
        val token = tokenProvider.token()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        registerOtherServers(token, exceptServerId = capture()?.scope?.serverId)
    }

    /** Each server's attempt is bounded on its own, so one that fails or stalls costs only itself. */
    private suspend fun registerOtherServers(token: String, exceptServerId: String?) {
        val device = deviceIdProvider()
        val time = clock()
        val behind = installations().filter {
            val registration = it.intent.registration
            it.deviceId == device && it.intent.serverId != exceptServerId && registration != null &&
                if (it.refusal != null) it.recoveryCheckDue(time) else {
                    registration.token != token || (!it.acknowledged && !it.rebindReplayRefused) || it.bindingCheckDue(time)
                }
        }
        for (installation in behind) {
            // Before asking: a server that cannot bind or reset yet, or never answers, gets
            // no request on each foreground, as it got none before either existed.
            if (installation.needsLoginSessionBinding || installation.refusal != null) markBindingChecked(installation, time)
            withTimeoutOrNull(PUSH_WORK_BUDGET_MS) { registerAsRegisteredOwner(installation, token) }
        }
    }

    private suspend fun markBindingChecked(installation: PushInstallation, time: Long) =
        updateRecord(installation.serverUrl, installation.deviceId) { record ->
            record?.takeIf { it.generation == installation.generation }?.copy(bindingCheckedAtMs = time) ?: record
        }

    private suspend fun registerAsRegisteredOwner(behind: PushInstallation, token: String): ApiResult<PushDeviceRegisterResponse?> {
        if (token.length !in 64..512) return failure("invalid_push_token")
        // Joins that server's newest operation rather than starting a newer one:
        // bringing a token up to date must never supersede a removal under way there.
        val attempt = latestRequests.getOrPut(behind.intent.serverId) { Any() }
        return serverLock(behind.serverUrl).withLock {
            // Renews only the registration found behind, never one a login on its way
            // out holds. Anything that replaced it since (another profile, a newer
            // token, a removal) leaves this stale.
            val record = recordOf(behind.serverUrl, behind.deviceId)
            if (record == null || record.generation != behind.generation || record.intent != behind.intent ||
                (record.ownerLeaving && record.refusal == null)) {
                return@withLock failure("push_registration_changed")
            }
            val owner = registeredOwnerOf(record) ?: return@withLock failure("push_authority_changed")
            applyOnServer(owner, checkNotNull(record.intent.registration).copy(token = token), attempt, mayReconcile = true)
        }
    }

    /** [installation]'s server's saved login acting as the profile it was registered for; null once that login is gone. */
    private suspend fun registeredOwnerOf(installation: PushInstallation): DurableLoginAuthority? =
        authorities.savedLoginAuthority(installation.intent.serverId, installation.intent.profileId, installation.intent.profileToken)
            ?.takeIf { it.loginId == installation.intent.loginId && it.scope.serverUrl == installation.serverUrl }

    private suspend fun register(token: String, owner: DurableLoginAuthority, attempt: Any): ApiResult<PushDeviceRegisterResponse> {
        if (token.length !in 64..512) return failure("invalid_push_token")
        val result = apply(owner, PushDeviceRegisterRequest("android", token, deviceIdProvider()), attempt)
        return result.map { checkNotNull(it) }
    }
    /**
     * Removes this device's registration on [serverId], active or not, before that
     * server's credentials are cleared. The record stays, as the server binds its
     * key to this device; a removal intent is no push target.
     *
     * The removal takes the record's next generation and is persisted as a
     * pending retirement before anything is sent. A retirement needs only the
     * installation key, so it needs no login and is sent first, for at most
     * [RETIREMENT_FIRST_ATTEMPT_MS]. A server without the retirement route (404 or
     * 405), or one that has not answered it, also gets the session removal, at the
     * same key and generation, as the login and profile it was registered for.
     * A retirement the server does not answer for good stays queued and
     * [retryPendingRetirements] sends it again after the login is gone.
     *
     * Bounded so an unreachable server cannot hold up the sign-out or removal
     * waiting on it, and never throws, so unreadable records cannot abort it
     * either.
     *
     * With [accountId] (signing out of one account), only that account's
     * installation is removed: another account on [serverId] that holds it
     * keeps it. Without it (removing the server), whoever holds it loses it.
     */
    suspend fun unregisterDevice(serverId: String, accountId: String? = null): PushRemoval {
        val attempt = beginRequest(serverId)
        val result = try {
            withTimeoutOrNull(UNREGISTER_BUDGET_MS) { removeAsRegisteredOwner(serverId, accountId, attempt) }
                ?: failure("push_unregister_timed_out")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure("push_persistence_unavailable")
        }
        return PushRemoval(serverId, attempt, result)
    }

    /**
     * Undoes [removal] after the sign-out or server removal that made it stopped,
     * leaving that server's login in place: drops its pending retirement and
     * registers again as the login and profile it was registered for, with the
     * current token, at a newer generation that a retirement already sent loses
     * to. Only that removal is undone, and only while it is still the newest
     * operation on that server,
     * so a later removal (another sign-out, the server's removal) stands; and
     * nothing happens once that login is gone, so a removal whose login really
     * was cleared stays removed. Bounded and never throws, like [unregisterDevice].
     */
    suspend fun restoreRegistration(removal: PushRemoval): ApiResult<PushDeviceRegisterResponse?> = try {
        withTimeoutOrNull(UNREGISTER_BUDGET_MS) { restoreAsRegisteredOwner(removal) } ?: failure("push_restore_timed_out")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        failure("push_persistence_unavailable")
    }

    private suspend fun restoreAsRegisteredOwner(removal: PushRemoval): ApiResult<PushDeviceRegisterResponse?> {
        val serverId = removal.serverId
        // Continues the removal's own operation instead of starting one, so anything
        // started on that server since supersedes this, here or under its lock.
        val attempt = removal.attempt
        departing.computeIfPresent(serverId) { _, leaving -> leaving.takeUnless { it.attempt === attempt } }
        if (latestRequests[serverId] !== attempt) return failure("push_request_superseded")
        val device = deviceIdProvider()
        val found = installations().firstOrNull { it.intent.serverId == serverId && it.deviceId == device && it.refusal == null }
            ?: return failure("push_not_registered")
        return serverLock(found.serverUrl).withLock {
            val record = recordOf(found.serverUrl, device)?.takeIf { it.intent.serverId == serverId && it.refusal == null }
                ?: return@withLock failure("push_not_registered")
            val owner = registeredOwnerOf(record) ?: return@withLock failure("push_authority_changed")
            // A removal started while this waited owns the retirement now.
            if (latestRequests[serverId] !== attempt) return@withLock failure("push_request_superseded")
            // The server stays saved and signed in, so its retirement must not go out.
            cancelRetirement(record, "restored")
            val token = tokenProvider.token()?.trim()?.takeIf { it.length in 64..512 }
                ?: return@withLock failure("invalid_push_token")
            // The registration it held, or the one register() sends, with the current token.
            val request = record.intent.registration?.copy(token = token) ?: PushDeviceRegisterRequest("android", token, device)
            applyOnServer(owner, request, attempt, mayReconcile = true)
        }
    }

    /**
     * Whether signing out of [accountId] removes [record]: that account holds it,
     * or no saved account is known to (a record from before accounts whose login
     * is gone). Every record goes when no account is named.
     */
    private suspend fun leavesWith(record: PushInstallation, accountId: String?): Boolean {
        if (accountId == null) return true
        val holder = record.intent.accountId ?: registeredOwnerOf(record)?.scope?.accountId ?: return true
        return holder == accountId
    }

    private suspend fun removeAsRegisteredOwner(serverId: String, accountId: String?, attempt: Any): ApiResult<Unit> {
        val device = deviceIdProvider()
        val found = installations().firstOrNull { it.intent.serverId == serverId && it.deviceId == device }
            // Another account on that server holds it: it keeps its pushes.
            ?.takeIf { leavesWith(it, accountId) }
        found?.let { markDeparting(serverId, it.intent.loginId, attempt) }
        // Before waiting on anything: should the removal not finish, whatever this
        // record then holds belongs to a login about to be cleared.
        if (found?.removable == true) markOwnerLeaving(found.serverUrl, device)
        // Only its login is used, so the profile does not matter. Not knowing it stops no removal.
        tolerateFailure {
            authorities.savedLoginAuthority(serverId, found?.intent?.profileId.orEmpty(), null)
                ?.takeIf { accountId == null || it.scope.accountId == null || it.scope.accountId == accountId }
                ?.let { markDeparting(serverId, it.loginId, attempt) }
        }
        if (found?.removable != true) return failure("push_not_registered")
        return serverLock(found.serverUrl).withLock {
            if (latestRequests[serverId] !== attempt) return@withLock failure("push_request_superseded")
            // A registration finishing first may have handed it to another account.
            val held = recordOf(found.serverUrl, device)
            if (held != null && !leavesWith(held, accountId)) return@withLock failure("push_not_registered")
            // Read again under the server's lock, as a registration finishing first
            // changes the record: the removal is allocated over whatever it left.
            val retiring = queueRetirement(found.serverUrl, device, serverId) ?: return@withLock failure("push_not_registered")
            // Capped, so a slow server still leaves the session removal time to run
            // before the credentials are cleared. One cut off here stays queued.
            val retired = withTimeoutOrNull(RETIREMENT_FIRST_ATTEMPT_MS) { sendRetirement(retiring) }
            if (retired == null) noteRetirementFailure(retiring.serverUrl)
            if (retired != null && retired.outcome in setOf(RetirementOutcome.RETIRED, RetirementOutcome.DROPPED)) {
                return@withLock retired.result
            }
            // A server without the retirement route, or one that did not answer it,
            // gets the session removal while the login still exists, at the same
            // generation, from the profile that registered: the server refuses one
            // from any other profile, for good. Unless that removal lands, the
            // retirement stays queued and is sent again after the login is gone.
            val unanswered = retired?.result ?: failure("push_retirement_unanswered")
            val owner = registeredOwnerOf(retiring) ?: return@withLock unanswered
            val removed = applyOnServer(owner, null, attempt, mayReconcile = false).map { Unit }
            if (removed is ApiResult.Success) recordRetirement("cancelled", "session_removed", retiring.generation)
            removed
        }
    }

    /**
     * Allocates the removal of [serverUrl]'s registration for [device] and queues
     * it as a retirement, in one write, before anything is sent. A removal not yet
     * confirmed keeps its generation, so it is replayed exactly; a registration,
     * confirmed or not, is superseded at the next generation, which the server
     * orders above it whether or not it ever arrived. Null when nothing is left to
     * remove.
     */
    private suspend fun queueRetirement(serverUrl: String, device: String, serverId: String): PushInstallation? {
        var queued: PushInstallation? = null
        updateRecord(serverUrl, device) { stored ->
            if (stored == null || stored.intent.serverId != serverId || !stored.removable) return@updateRecord stored
            val at = clock()
            val next = if (stored.intent.registration == null) {
                // The lifetime counts from the first queueing.
                stored.copy(ownerLeaving = true, retirement = PushRetirement(stored.generation, stored.retirement?.queuedAtMs ?: at))
            } else {
                check(stored.generation < Long.MAX_VALUE) { "push_generation_exhausted" }
                val generation = stored.generation + 1
                stored.copy(generation = generation, intent = stored.intent.copy(registration = null), acknowledged = false,
                    receipt = null, ownerLeaving = true, retirement = PushRetirement(generation, at))
            }
            queued = next
            next
        }
        if (queued != null) retirementFailures.remove(serverUrl)
        return queued
    }

    /**
     * Sends the retirements still queued for removed or signed-out servers whose
     * back-off has passed, a few at a time, and queues one for a removal that
     * never got that far once its login is gone. They need no login, so this runs
     * on app start and foreground, before anyone signs in, and when a push arrives:
     * [afterPush] skips the back-off, as a push from a retired server is the sign
     * it is still sending them. Never throws.
     */
    suspend fun retryPendingRetirements(afterPush: Boolean = false) {
        val pending = try {
            installations().filter { it.retirement != null || it.unqueuedRemoval }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        val at = clock()
        val due = pending.filter { record ->
            val failed = retirementFailures[record.serverUrl] ?: return@filter true
            at - failed.atMs >= if (afterPush) RETIREMENT_MIN_RETRY_MS else retirementBackOffMs(failed.count)
        }
        if (due.isEmpty()) return
        coroutineScope {
            for (record in due) launch {
                retirementPermits.withPermit {
                    // Out of time is a failure like any other, so the next push waits out the back-off.
                    withTimeoutOrNull(PUSH_WORK_BUDGET_MS) { retryRetirement(record) } ?: noteRetirementFailure(record.serverUrl)
                }
            }
        }
    }

    private suspend fun retryRetirement(found: PushInstallation) {
        val lock = serverLock(found.serverUrl)
        // Another command on that server is under way: it settles the record
        // (a registration supersedes the retirement), or the next pass retries.
        if (!lock.tryLock()) return
        try {
            val record = recordOf(found.serverUrl, found.deviceId) ?: return
            val retirement = record.retirement
            if (retirement == null) {
                // A removal that ran out of time before queueing its retirement, or one
                // an older version could not send: with the login gone, nothing else will.
                if (!record.unqueuedRemoval || registeredOwnerOf(record) != null) return
                queueRetirement(record.serverUrl, record.deviceId, record.intent.serverId)?.let { sendRetirement(it) }
                return
            }
            if (record.generation != retirement.generation || record.intent.registration != null) {
                cancelRetirement(record, "superseded")
                return
            }
            sendRetirement(record)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Unreadable records: nothing was settled, so the entry stays queued.
        } finally {
            lock.unlock()
        }
    }

    private enum class RetirementOutcome { RETIRED, DROPPED, UNSUPPORTED, KEPT }
    private class SentRetirement(val outcome: RetirementOutcome, val result: ApiResult<Unit>)
    private class RetirementFailure(val count: Int, val atMs: Long)
    /** Per server URL, in memory: failed retirements in a row and when the last one ran. A restart starts over. */
    private val retirementFailures = ConcurrentHashMap<String, RetirementFailure>()
    /** Shared by every pass, so a foreground and a push retrying at once still send only a few. */
    private val retirementPermits = Semaphore(RETIREMENT_CONCURRENCY)

    /**
     * Sends [record]'s queued retirement; the caller holds that server's lock.
     *
     * - 200 naming the generation: the server holds no registration for this
     *   device at or below it. The removal is confirmed and the entry dropped.
     * - 403 (another key), 409 (a newer generation: the server was registered
     *   again), or another refusal of the request itself: dropped, as the same
     *   request gets the same answer.
     * - 404 or 405: a server without the route. Kept, and dropped once queued
     *   [RETIREMENT_UNSUPPORTED_LIFETIME_MS] ago.
     * - No answer, 5xx, 429 and the rest: kept for a later attempt after a
     *   back-off, and dropped unsent once queued [RETIREMENT_LIFETIME_MS] ago.
     */
    private suspend fun sendRetirement(record: PushInstallation): SentRetirement {
        val retirement = checkNotNull(record.retirement)
        val age = clock() - retirement.queuedAtMs
        if (age >= RETIREMENT_LIFETIME_MS) {
            return settleRetirement(record, RetirementOutcome.DROPPED, "expired", failure("push_retirement_expired"))
        }
        val result = repository.retireDevice(record.serverUrl, record.deviceId, record.key, retirement.generation)
        val (outcome, reason) = when (result) {
            is ApiResult.Success -> RetirementOutcome.RETIRED to null
            is ApiResult.Error -> when {
                result.code in RETIREMENT_REFUSALS -> RetirementOutcome.DROPPED to "http_${result.code}"
                result.code in RETIREMENT_UNSUPPORTED && age >= RETIREMENT_UNSUPPORTED_LIFETIME_MS ->
                    RetirementOutcome.DROPPED to "unsupported_expired"
                result.code in RETIREMENT_UNSUPPORTED -> RetirementOutcome.UNSUPPORTED to "http_${result.code}"
                // A 200 that does not name this generation: sending it again changes nothing.
                result.code == 0 && result.error == "invalid_response" -> RetirementOutcome.DROPPED to "invalid_receipt"
                else -> RetirementOutcome.KEPT to (if (result.code == 0) result.error else "http_${result.code}")
            }
            is ApiResult.NetworkError -> RetirementOutcome.KEPT to "network"
        }
        return settleRetirement(record, outcome, reason, result)
    }

    private suspend fun settleRetirement(record: PushInstallation, outcome: RetirementOutcome, reason: String?,
        result: ApiResult<Unit>): SentRetirement {
        when (outcome) {
            RetirementOutcome.RETIRED, RetirementOutcome.DROPPED -> {
                retirementFailures.remove(record.serverUrl)
                updateRecord(record.serverUrl, record.deviceId) { stored ->
                    stored?.takeIf { it.generation == record.generation && it.key == record.key && it.retirement != null }?.let {
                        if (outcome == RetirementOutcome.RETIRED) {
                            it.copy(acknowledged = true, receipt = null, ownerLeaving = false, retirement = null)
                        } else {
                            // Settled for good: no later retry may take it for a removal never queued.
                            it.copy(ownerLeaving = false, retirement = null)
                        }
                    } ?: stored
                }
            }
            RetirementOutcome.UNSUPPORTED, RetirementOutcome.KEPT -> noteRetirementFailure(record.serverUrl)
        }
        recordRetirement(outcome.name.lowercase(), reason, record.generation)
        return SentRetirement(outcome, result)
    }

    private fun noteRetirementFailure(serverUrl: String) {
        retirementFailures.compute(serverUrl) { _, failed -> RetirementFailure((failed?.count ?: 0) + 1, clock()) }
    }

    /** Drops [record]'s queued retirement while the store still holds it at that generation. */
    private suspend fun cancelRetirement(record: PushInstallation, reason: String) {
        if (record.retirement == null) return
        retirementFailures.remove(record.serverUrl)
        updateRecord(record.serverUrl, record.deviceId) { stored ->
            stored?.takeIf { it.generation == record.generation && it.retirement != null }?.copy(retirement = null) ?: stored
        }
        recordRetirement("cancelled", reason, record.generation)
    }

    /** One breadcrumb per outcome, so a report can say why a removed server's pushes kept arriving. */
    private fun recordRetirement(outcome: String, reason: String?, generation: Long) =
        recordOutcome("PushRetire", "push retirement $outcome at generation $generation", outcome, reason)

    private fun recordOutcome(tag: String, message: String, outcome: String, reason: String?) {
        val attributes = buildMap<String, SiloLogAttribute> {
            put("outcome", SiloLogAttribute.Text(outcome))
            reason?.let { put("reason", SiloLogAttribute.Text(it)) }
        }
        SiloLog.breadcrumb(DiagnosticsLogCategory.LIFECYCLE, tag, message, attributes)
    }

    /**
     * A registration, or a removal not yet confirmed, which is then sent again
     * exactly as persisted: one cut off before it reached the server must not
     * be taken for done.
     */
    private val PushInstallation.removable: Boolean
        get() = refusal == null && (intent.registration != null || !acknowledged)

    /** A removal began here ([markOwnerLeaving]) but queued no retirement. */
    private val PushInstallation.unqueuedRemoval: Boolean
        get() = ownerLeaving && retirement == null && removable

    /**
     * Marks [serverUrl]'s record as belonging to a login on its way out, so the
     * next registration may supersede whatever it leaves uncertain: once that
     * login is cleared, nobody can replay it exactly.
     */
    private suspend fun markOwnerLeaving(serverUrl: String, device: String) =
        updateRecord(serverUrl, device) { record -> record?.takeUnless { it.ownerLeaving }?.copy(ownerLeaving = true) ?: record }

    /**
     * A record acknowledged for a login that is still current is nobody's leftover:
     * catching up a rotated token must reach that server again.
     */
    private suspend fun clearOwnerLeaving(serverUrl: String, device: String, generation: Long) =
        updateRecord(serverUrl, device) { record -> record?.takeIf { it.generation == generation }?.copy(ownerLeaving = false) ?: record }

    private suspend fun adoptIntent(serverUrl: String, device: String, generation: Long, intent: PushInstallationIntent) =
        updateRecord(serverUrl, device) { record -> record?.takeIf { it.generation == generation && it.acknowledged }?.copy(intent = intent) ?: record }

    private suspend fun apply(owner: DurableLoginAuthority, request: PushDeviceRegisterRequest?, attempt: Any): ApiResult<PushDeviceRegisterResponse?> =
        serverLock(owner.scope.serverUrl).withLock { applyOnServer(owner, request, attempt, mayReconcile = true) }

    /**
     * Whether another saved address of the same server holds this device's
     * installation: it reports the same deployment identity as [serverId], and its
     * registration stands under a login still saved. The server keeps one
     * installation per device, so resetting it here would take it from that
     * address, and two registrations for one server leave its pushes without text
     * ([PushTargetResolver]). The identity is only a server's own claim, which is
     * enough here: it can stop a reset, never send a key or start one.
     */
    private suspend fun heldByAnotherAddress(serverId: String, serverUrl: String, device: String): Boolean {
        val others = installations().filter {
            it.deviceId == device && it.serverUrl != serverUrl && it.refusal == null && it.intent.registration != null &&
                !it.ownerLeaving && registeredOwnerOf(it) != null
        }
        if (others.isEmpty()) return false
        // Bounded, as an identity not known yet is asked for: a saved server that never
        // answers must not use up the time this one has to recover.
        val (identified, unidentified) = others.partition { it.receipt?.serverId != null }
        return withTimeoutOrNull(IDENTITY_LOOKUP_MS) {
            val identity = deploymentIdentityOf(serverId) ?: return@withTimeoutOrNull false
            identified.any { it.receipt?.serverId == identity } ||
                unidentified.any { deploymentIdentityOf(it.intent.serverId) == identity }
        } ?: false
    }

    /**
     * Recovers from a lost installation key: [owner]'s account clears the
     * installation it holds for this device under that key, then [request]
     * registers once with [refused]'s key at the next generation, above everything
     * this record sent. That registration never resets again.
     *
     * [refused] already stands refused for the mismatch, so whatever stops this
     * (a sign-out, a lost answer, the process ending) leaves a record the next
     * registration picks up, whichever profile it is for. Once a reset may have
     * been sent it says so ([REFUSED_BEFORE_RESET]), as another address's record is
     * then no proof that the server still holds that one's installation. Only a
     * server that refuses the reset is left alone for a while.
     */
    private suspend fun resetAndRegister(owner: DurableLoginAuthority, request: PushDeviceRegisterRequest, attempt: Any,
        refused: PushInstallation, refusal: ApiResult.Error): ApiResult<PushDeviceRegisterResponse?> = resetLock.withLock {
        if (heldByAnotherAddress(owner.scope.serverId, refused.serverUrl, refused.deviceId)) {
            recordReset("skipped", "held_by_another_address")
            return@withLock refusal
        }
        if (!current(owner)) return@withLock failure("push_authority_changed")
        if (!isLatest(owner, attempt) || isDeparting(owner)) return@withLock failure("push_request_superseded")
        suspend fun settle(outcome: (PushInstallation) -> PushInstallation) = updateRecord(refused.serverUrl, refused.deviceId) { stored ->
            stored?.takeIf { it.generation == refused.generation && it.key == refused.key && it.refusal != null }?.let(outcome) ?: stored
        }
        settle { it.copy(refusal = REFUSED_BEFORE_RESET) }
        when (val reset = repository.resetInstallation(refused.deviceId, refused.key, owner.scope)) {
            is ApiResult.Success -> {
                recordReset(if (reset.data) "reset" else "nothing_to_reset", null)
                applyOnServer(owner, request, attempt, mayReconcile = false, afterReset = true)
            }
            is ApiResult.Error -> {
                val definite = reset.error == "invalid_response" || (reset.code in 400..499 && reset.code !in RESET_UNANSWERED)
                if (definite) settle { it.copy(refusal = INSTALLATION_KEY_MISMATCH, recoveryHeldAtMs = clock()) }
                recordReset(if (definite) "refused" else "unanswered", if (reset.code == 0) reset.error else "http_${reset.code}")
                reset
            }
            is ApiResult.NetworkError -> {
                recordReset("unanswered", "network")
                reset
            }
        }
    }

    /** One breadcrumb per outcome, so a report can say why a reinstalled phone did or did not get its pushes back. */
    private fun recordReset(outcome: String, reason: String?) =
        recordOutcome("PushReset", "push installation reset $outcome", outcome, reason)

    /**
     * Applies one intent to [owner]'s server; the caller holds that server's lock.
     * [afterReset] is the one registration that follows an installation reset.
     */
    private suspend fun applyOnServer(owner: DurableLoginAuthority, request: PushDeviceRegisterRequest?, attempt: Any,
        mayReconcile: Boolean, afterReset: Boolean = false): ApiResult<PushDeviceRegisterResponse?> {
        try {
            if (!current(owner)) return failure("push_authority_changed")
            if (!isLatest(owner, attempt)) return failure("push_request_superseded")
            val device = request?.deviceId ?: deviceIdProvider()
            if (device.isBlank() || device.length > 128) return failure("invalid_push_device")
            val capability = repository.capability(owner.scope)
            if (capability !is ApiResult.Success || !capability.data.registrationAvailable) return when (capability) {
                is ApiResult.Error -> capability
                is ApiResult.NetworkError -> capability
                else -> failure("push_registration_unavailable")
            }
            if (!current(owner)) return failure("push_authority_changed")
            val serverUrl = owner.scope.serverUrl
            val previous = recordOf(serverUrl, device)
            if (!current(owner)) return failure("push_authority_changed")
            if (!isLatest(owner, attempt)) return failure("push_request_superseded")
            val intent = PushInstallationIntent(owner.scope.serverId, owner.loginId, requireNotNull(owner.scope.profileId),
                owner.scope.profileToken, request, accountId = owner.scope.accountId)
            // An uncertain removal, or an uncertain registration whose login was leaving,
            // is superseded rather than replayed: the server takes a registration at a
            // higher generation whether the uncertain intent landed or never arrived, and
            // the login that sent it is usually gone, as sign-out removes first and then
            // clears it. So is one another login on that server sent: the installation is
            // being handed to this account (spec §7), and the one that sent it no longer
            // owns it. So is a rebinding: it repeats what the server already holds, so a
            // new intent loses nothing by going above it. So is a refused one, which the
            // server never applied. Any other uncertain registration is still replayed exactly.
            val handsOver = request != null && previous != null &&
                previous.intent.serverId == intent.serverId && previous.intent.loginId != intent.loginId
            val supersedesUncertainty = request != null && previous != null && !previous.acknowledged &&
                (previous.intent.registration == null || previous.ownerLeaving || handsOver || previous.rebindingUnconfirmed ||
                    previous.refusal != null)
            val reconciling = previous != null && !previous.acknowledged && previous.intent != intent && !supersedesUncertainty
            // The same registration again, at the newer generation that makes the server
            // record this login session: it ignores the session on a replay. Once per
            // record, and only from here, so ordering and durability are the usual ones.
            // A server that does not advertise binding yet is asked again later.
            // A record from before accounts has no account yet; the same login's
            // account takes it over without changing what the server holds.
            val bindsSession = capability.data.bindsLoginSession
            val sameRegistration = previous != null &&
                previous.intent.copy(accountId = previous.intent.accountId ?: intent.accountId) == intent
            val rebinding = bindsSession && previous != null && previous.needsLoginSessionBinding && sameRegistration
            previous?.let {
                check(it.generation > 0 && it.key.matches(Regex("[A-Za-z0-9_-]{43}")))
                if (it.acknowledged && it.intent.registration != null) {
                    val receipt = checkNotNull(it.receipt)
                    check(receipt.generation == it.generation.toString() && receipt.id.isNotBlank() &&
                        receipt.serverDeviceId.isNotBlank() && receipt.pushMode == it.intent.registration.pushMode)
                }
                // A refusal answered the login that sent it; the next account there
                // starts over at the next generation with the same key. So does the same
                // login where the server may lift the refusal, unless another saved address
                // of that server holds the installation. Neither does while it is leaving.
                if (it.refusal != null && !afterReset && (!handsOver || isDeparting(owner))) {
                    val recovers = request != null && capability.data.installationResetAvailable && it.recoveryDue(clock()) &&
                        !isDeparting(owner) &&
                        (it.refusal == REFUSED_BEFORE_RESET || !heldByAnotherAddress(owner.scope.serverId, serverUrl, device))
                    if (!recovers) return failure(it.refusal)
                }
                if (reconciling && (!mayReconcile || it.intent.serverId != intent.serverId || it.intent.loginId != intent.loginId ||
                        it.intent.profileId != intent.profileId || it.intent.profileToken != intent.profileToken)) {
                    return failure("push_previous_intent_uncertain")
                }
                // A rebinding whose replay was refused would get the same answer again,
                // so it stays as it is until a new intent supersedes it.
                if (it.rebindReplayRefused && !it.ownerLeaving && it.intent == intent) return ApiResult.Success(it.receipt)
                if (it.acknowledged && sameRegistration && !rebinding) {
                    // A record from before accounts takes the login's account here too,
                    // without a request: the server holds the same registration.
                    if (it.intent != intent) adoptIntent(serverUrl, device, it.generation, intent)
                    if (it.ownerLeaving) clearOwnerLeaving(serverUrl, device, it.generation)
                    return ApiResult.Success(it.receipt)
                }
            }
            val refusedBefore = previous?.refusal != null
            val entry = if (previous != null && !rebinding && !afterReset && (previous.intent == intent || reconciling)) {
                // Refused, so never applied: the same intent is sent again as itself. It is no
                // longer refused once sent, as a sign-out must remove it if its answer is lost.
                if (refusedBefore) previous.copy(refusal = null, recoveryHeldAtMs = 0, loginSessionBound = bindsSession)
                else previous
            } else {
                if (previous?.generation == Long.MAX_VALUE) return failure("push_generation_exhausted")
                val generation = (previous?.generation ?: 0) + 1
                if (rebinding) previous.copy(generation = generation, acknowledged = false, loginSessionBound = true, intent = intent)
                else PushInstallation(owner.scope.serverUrl, device, previous?.key ?: newKey(), generation, intent,
                    loginSessionBound = bindsSession, bindingCheckedAtMs = when {
                        !bindsSession -> clock()
                        // A recovery that is interrupted again still waits out its day.
                        refusedBefore -> previous.bindingCheckedAtMs
                        else -> 0
                    })
            }
            check(entry.key.matches(Regex("[A-Za-z0-9_-]{43}")))
            if (!current(owner)) return failure("push_authority_changed")
            // Allocation reaches durable storage before any mutation can leave the process.
            // A login marked leaving meanwhile stays marked on the intent it allocates next.
            if (entry !== previous) {
                updateRecord(serverUrl, device) { stored ->
                    entry.copy(ownerLeaving = stored?.ownerLeaving == true && stored.intent.loginId == entry.intent.loginId)
                }
                // The server, added or signed in to again, orders this generation above
                // the pending retirement, which the record no longer holds.
                if (previous?.retirement != null) recordRetirement("cancelled", "registered", previous.generation)
                // A sign-out that began while this record still stood refused found nothing
                // to remove, so nothing may be registered behind it. Never sent, it is refused still.
                if (refusedBefore && !isLatest(owner, attempt)) {
                    updateRecord(serverUrl, device) { stored -> previous.copy(ownerLeaving = stored?.ownerLeaving == true) }
                    return failure("push_request_superseded")
                }
            }
            currentCoroutineContext().ensureActive()
            if (!current(owner)) return failure("push_authority_changed")
            val persistedRequest = entry.intent.registration
            val result: ApiResult<PushDeviceRegisterResponse?> = if (persistedRequest == null) {
                repository.unregisterDevice(device, entry.key, entry.generation, owner.scope).map { null }
            } else if (refusedBefore && !afterReset) {
                // Another address resetting now looked before this record stood again, so
                // its reset must not land behind this registration.
                resetLock.withLock { repository.registerAndroidDevice(persistedRequest, entry.key, entry.generation, owner.scope) }
            } else repository.registerAndroidDevice(persistedRequest, entry.key, entry.generation, owner.scope)
            if (!current(owner)) return failure("push_authority_changed")
            suspend fun settle(outcome: (PushInstallation) -> PushInstallation) = updateRecord(serverUrl, device) { stored ->
                stored?.takeIf { it.generation == entry.generation && it.key == entry.key }?.let(outcome) ?: stored
            }
            var resets = false
            when (result) {
                is ApiResult.Success -> settle { it.copy(acknowledged = true, receipt = result.data, ownerLeaving = false, retirement = null) }
                is ApiResult.Error -> if (result.code in setOf(401, 403, 409, 422)) {
                    if (rebinding) {
                        // The server refused the rebinding before applying it and still
                        // delivers the registration it replaced, so the record goes back
                        // to that one: still read, still removed at sign-out. A 401 may
                        // only be a token that expired meanwhile, so that one is asked again.
                        settle { stored -> previous.copy(ownerLeaving = stored.ownerLeaving, rebindRefused = result.code != 401) }
                    } else if (entry === previous && previous?.rebindingUnconfirmed == true) {
                        // A replay of a rebinding an earlier send may have applied, so it can't
                        // go back to the generation before it. It stays pending with its
                        // receipt: still read, still removed above it at sign-out, and
                        // superseded by any new intent. A 401 may only be a token that expired
                        // meanwhile, so that one is asked again; any other refusal would come
                        // back the same, so it is not sent again.
                        if (result.code != 401) settle { it.copy(rebindRefused = true) }
                    } else {
                        // No generation rebase or replacement secret after a definite refusal.
                        // The one recovery is the owner's reset of an installation whose key was
                        // lost, once per attempt and never for a removal.
                        resets = result.code == 403 && result.error == INSTALLATION_KEY_MISMATCH &&
                            request != null && !afterReset && capability.data.installationResetAvailable
                        val reason = when {
                            result.code == 401 -> REFUSED_UNAUTHORIZED
                            // A server that predates the reset answers a lost key like any other
                            // 403, so the reason stays open until it can tell them apart.
                            result.code == 403 && result.error != INSTALLATION_KEY_MISMATCH &&
                                !capability.data.installationResetAvailable -> REFUSED_UNKNOWN
                            else -> result.error.ifBlank { "http_${result.code}" }
                        }
                        val heldAt = if (resets) 0 else clock()
                        settle { it.copy(refusal = reason, recoveryHeldAtMs = heldAt) }
                    }
                }
                is ApiResult.NetworkError -> Unit // Exact persisted intent is the only retry candidate.
            }
            if (!current(owner)) return failure("push_authority_changed")
            if (resets) return resetAndRegister(owner, checkNotNull(request), attempt, entry, result as ApiResult.Error)
            // At most one exact pending replay precedes the new desired intent. Never
            // substitute a new token, verb, login or generation into that replay.
            return if (reconciling && result is ApiResult.Success) {
                applyOnServer(owner, request, attempt, mayReconcile = false)
            } else result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return failure("push_persistence_unavailable")
        }
    }

    private companion object {
        const val UNREGISTER_BUDGET_MS = 8_000L
        /** The removal's first retirement attempt, leaving the session removal most of [UNREGISTER_BUDGET_MS]. */
        const val RETIREMENT_FIRST_ATTEMPT_MS = 2_000L
        const val DAY_MS = 24 * 60 * 60 * 1000L
        /** The contract's limit for a server without the retirement route. */
        const val RETIREMENT_UNSUPPORTED_LIFETIME_MS = 30 * DAY_MS
        /** A server that never answers is not tried forever. */
        const val RETIREMENT_LIFETIME_MS = 90 * DAY_MS
        const val RETIREMENT_CONCURRENCY = 3
        /** The first retry waits this long, doubling per failure up to [RETIREMENT_MAX_BACK_OFF_MS]. */
        const val RETIREMENT_INITIAL_BACK_OFF_MS = 30_000L
        const val RETIREMENT_MAX_BACK_OFF_MS = 6 * 60 * 60 * 1000L
        /** A push skips the back-off, but not this. */
        const val RETIREMENT_MIN_RETRY_MS = 30_000L
        val RETIREMENT_REFUSALS = setOf(400, 403, 409, 413, 415, 422)
        val RETIREMENT_UNSUPPORTED = setOf(404, 405)
        /** Reset answers that say nothing about the reset itself, so the next registration may ask again. */
        val RESET_UNANSWERED = setOf(408, 429)
        /** How long finding out whether another saved address holds the installation may take. */
        const val IDENTITY_LOOKUP_MS = 3_000L
        fun retirementBackOffMs(failures: Int): Long =
            (RETIREMENT_INITIAL_BACK_OFF_MS shl (failures - 1).coerceIn(0, 20)).coerceAtMost(RETIREMENT_MAX_BACK_OFF_MS)
    }
}

/** One removal [AndroidPushRegistrar.unregisterDevice] made, which [AndroidPushRegistrar.restoreRegistration] can undo. */
class PushRemoval internal constructor(
    val serverId: String,
    internal val attempt: Any,
    val result: ApiResult<Unit>,
)

/**
 * Runs a push registration step for a sign-out or server removal, which carries
 * on whatever the step throws. Cancellation still propagates and stops it.
 */
internal suspend fun tolerateFailure(step: suspend () -> Unit) {
    try {
        step()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}
