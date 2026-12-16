package org.siloserver.silo.common.direct

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.ErrorCode
import org.siloserver.direct.Intent
import org.siloserver.direct.SiloDirectException

/**
 * Owns at most one Silo Direct client: the one for the active server and its
 * durable signed-in account. It is the only code that calls the bundle, and it
 * changes no playback: it hands the client the capability document, the
 * connection path and the local route, reports intents, answers `enroll` and
 * `refresh_capability`, and withdraws and closes on sign-out (contract v1,
 * steps 2 to 5, 8 and 12).
 *
 * Every input runs on [scope], which must not run two coroutines at once.
 */
class SiloDirectCoordinator(
    private val scope: CoroutineScope,
    private val clients: DirectClientFactory,
    private val server: DirectServer,
    private val log: (String) -> Unit,
    private val withdrawTimeoutMs: Long = WITHDRAW_TIMEOUT_MS,
    private val maxRetryAfterSeconds: Long = MAX_RETRY_AFTER_SECONDS,
) {
    /** [scope]'s dispatcher, for suspending callers that must run confined to it. */
    private val confined = scope.coroutineContext.minusKey(Job)

    private val _state = MutableStateFlow(DirectState(hasClient = false, reason = "not_started", status = null))

    /** Whether a client exists, why not, and its latest status. */
    val state: StateFlow<DirectState> = _state.asStateFlow()

    /** Takes the actions of open plans; the playback side sets it. */
    @Volatile
    var planActionHandler: DirectPlanActionHandler? = null

    // Inputs
    private var account: DirectAccount? = null
    private var connectionPath = ConnectionPath.AUTOMATIC
    private var localRouteEntryId: String? = null
    /**
     * The server entry and account signing out: no client for them until the
     * sign-out is over and a newer [update] has come in, so the account as the
     * registry named it before its credentials went is never used again.
     */
    private var retiring: Pair<String, String?>? = null
    private var retired = false

    // The client and what belongs to it
    private val lifecycle = Mutex()
    private var client: DirectClient? = null
    private var clientKey: DirectClientKey? = null
    private var clientAccount: DirectAccount? = null
    private var localRouteActive = false
    private var observer: Job? = null
    private var capabilityJob: Job? = null
    private val actionJobs = mutableListOf<Job>()
    /** IDs of the actions in the latest status that have been started. */
    private val started = mutableSetOf<String>()
    private var latest: DirectStatus? = null
    /** A capability fetch or an enrollment waited for the account's own login. */
    private var waitingForLogin = false

    /** The active server and account, or null with none. A change of client identity closes the old client first. */
    fun update(account: DirectAccount?) {
        scope.launch {
            this@SiloDirectCoordinator.account = account
            if (retired) {
                retiring = null
                retired = false
            }
            reconcile()
        }
    }

    /** The app came to the foreground: the document is fetched again (Silo rule 1). */
    fun foreground(active: Boolean) {
        if (active) invalidateCapability()
    }

    /** The `playback.connection_path` setting. */
    fun connectionPath(path: ConnectionPath) {
        scope.launch {
            if (path == connectionPath) return@launch
            connectionPath = path
            client?.setConnectionPath(path)
        }
    }

    /** The server entry ID of the published local route, or null with none. */
    fun localRoute(entryId: String?) {
        scope.launch {
            localRouteEntryId = entryId
            applyLocalRoute()
        }
    }

    /** What the viewer may access changed, or the server said the capability changed: fetch it again. */
    fun invalidateCapability() {
        scope.launch {
            if (client != null) refreshCapability()
        }
    }

    fun noteIntent(intent: Intent) {
        scope.launch { client?.noteIntent(intent) }
    }

    /**
     * Signs [accountId] on [entryId] out in the contract's order: withdraws the
     * enrollment with the login session, closes the client, then runs
     * [discard], the credential discard. A withdrawal that fails or takes over
     * [withdrawTimeoutMs] does not stop it; cancellation does. No client is made
     * for that account until [discard] has returned and [update] has been
     * called again.
     */
    suspend fun <T> signingOut(entryId: String, accountId: String?, discard: suspend () -> T): T {
        try {
            withContext(confined) {
                lifecycle.withLock {
                    retiring = entryId to accountId
                    retired = false
                    val leaving = clientAccount
                    if (leaving != null && leaving.entryId == entryId && leaving.localAccountId == accountId) {
                        if (leaving.baseUrl.trim().startsWith("https://", ignoreCase = true)) withdraw(leaving)
                        closeClient("signing_out")
                    }
                }
            }
            return discard()
        } finally {
            withContext(NonCancellable + confined) { retired = true }
        }
    }

    private suspend fun withdraw(account: DirectAccount) {
        val answered = try {
            withTimeoutOrNull(withdrawTimeoutMs) { server.withdraw(account) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("withdraw failed: ${e::class.simpleName}")
            return
        }
        log(
            when (answered) {
                true -> "withdrew the enrollment"
                false -> "withdraw refused"
                null -> "withdraw timed out"
            },
        )
    }

    // Client lifecycle

    /** Makes the client match the latest inputs. Each input change runs one; they queue on [lifecycle]. */
    private suspend fun reconcile() {
        lifecycle.withLock {
            val account = account
            val (key, reason) = if (retiring.matches(account)) null to "signing_out" else clientKeyOf(account)
            val current = client
            if (current != null && key == clientKey) {
                val profileChanged = account?.profileId != clientAccount?.profileId
                clientAccount = account
                applyLocalRoute()
                if (profileChanged || waitingForLogin) refreshCapability()
                if (waitingForLogin) {
                    waitingForLogin = false
                    latest?.let { act(current, it) }
                }
                return
            }
            closeClient(reason.ifEmpty { "identity_changed" })
            if (key == null || account == null) return
            val created = try {
                clients.create(key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SiloDirectException) {
                log("client not created: ${e.code.wire}")
                publish(reason = "create_failed_${e.code.wire}")
                return
            } catch (e: Exception) {
                log("client not created: ${e::class.simpleName}")
                publish(reason = "create_failed")
                return
            }
            install(created, key, account)
        }
    }

    private fun Pair<String, String?>?.matches(account: DirectAccount?): Boolean =
        this != null && account != null && first == account.entryId && second == account.localAccountId

    private fun install(created: DirectClient, key: DirectClientKey, account: DirectAccount) {
        client = created
        clientKey = key
        clientAccount = account
        localRouteActive = false
        log("client created")
        publish(reason = null)
        created.setConnectionPath(connectionPath)
        applyLocalRoute(force = true)
        observer = scope.launch { created.statuses.collect { onStatus(created, it) } }
        refreshCapability()
    }

    private suspend fun closeClient(reason: String) {
        val closing = client
        observer?.cancel()
        capabilityJob?.cancel()
        actionJobs.forEach { it.cancel() }
        actionJobs.clear()
        observer = null
        capabilityJob = null
        client = null
        clientKey = null
        clientAccount = null
        started.clear()
        latest = null
        waitingForLogin = false
        if (closing != null) {
            closing.close()
            log("client closed ($reason)")
        }
        publish(reason = reason)
    }

    private fun applyLocalRoute(force: Boolean = false) {
        val current = client ?: return
        val active = localRouteEntryId != null && localRouteEntryId == clientAccount?.entryId
        if (!force && active == localRouteActive) return
        localRouteActive = active
        current.setLocalRoute(active)
    }

    // Capability

    /**
     * Fetches the document for a signed-in account with a profile and hands it
     * over as fetched. A failure leaves the client as it was: it advises
     * regular until a usable document arrives. Only a 503 with `Retry-After`
     * is tried once more.
     */
    private fun refreshCapability() {
        val target = client ?: return
        val account = clientAccount ?: return
        if (account.profileId.isNullOrBlank()) return
        capabilityJob?.cancel()
        capabilityJob = scope.launch {
            var retried = false
            while (true) {
                val answer = server.capability(account)
                if (target !== client) return@launch
                when (answer) {
                    is CapabilityAnswer.Document -> {
                        try {
                            target.setCapability(answer.body)
                            log("capability handed over")
                        } catch (e: SiloDirectException) {
                            log("capability not taken: ${e.code.wire}")
                        }
                        return@launch
                    }
                    is CapabilityAnswer.RetryAfter -> {
                        if (retried || answer.afterSeconds > maxRetryAfterSeconds) {
                            log("capability unavailable; not retrying")
                            return@launch
                        }
                        retried = true
                        delay(answer.afterSeconds * 1_000)
                    }
                    is CapabilityAnswer.Failed -> {
                        log("capability fetch failed: ${answer.reason}")
                        return@launch
                    }
                    CapabilityAnswer.NoLogin -> {
                        log("capability fetch waits for the account's login")
                        waitingForLogin = true
                        return@launch
                    }
                }
            }
        }
    }

    // Status and actions

    private fun onStatus(from: DirectClient, status: DirectStatus) {
        if (from !== client) return
        latest = status
        started.retainAll(status.actions.mapTo(mutableSetOf()) { it.id })
        publish(reason = null)
        act(from, status)
    }

    /** Starts each action of [status] that has not been started, once. */
    private fun act(target: DirectClient, status: DirectStatus) {
        for (action in status.actions) {
            if (!started.add(action.id)) continue
            when (action) {
                is DirectAction.Enroll -> {
                    log("enroll ${action.id} (${action.reason})")
                    actionJobs += scope.launch { enroll(target, action) }
                    actionJobs.removeAll { it.isCompleted }
                }
                is DirectAction.RefreshCapability -> {
                    log("refresh_capability ${action.id} (${action.operation} ${action.status})")
                    refreshCapability()
                }
                is DirectAction.PlanBound -> {
                    val handler = planActionHandler
                    val bundled = action.action
                    if (handler == null || bundled == null) {
                        log("${action.type} ${action.id} left: no plan is open")
                    } else {
                        handler.handle(bundled)
                    }
                }
                else -> log("skipped ${action.type} ${action.id}")
            }
        }
    }

    private suspend fun enroll(target: DirectClient, action: DirectAction.Enroll) {
        val account = clientAccount ?: return
        val answer = server.enroll(account, action.nodeKey, action.connectionPath)
        if (target !== client) return
        try {
            when (answer) {
                is EnrollAnswer.Ticket -> {
                    target.setTicket(action.enrollId, answer.ticket, answer.expiresAtUnixMs)
                    log("enrolled ${action.id}")
                }
                is EnrollAnswer.Problem -> {
                    log("enroll ${action.id} failed: ${answer.code.ifEmpty { "unreadable" }}")
                    target.enrollFailed(action.enrollId, answer.code)
                }
                EnrollAnswer.NoResponse -> {
                    log("enroll ${action.id} failed: no response")
                    target.enrollFailed(action.enrollId, "")
                }
                EnrollAnswer.NoLogin -> {
                    // Not answered: started again once the account's login is back.
                    log("enroll ${action.id} waits for the account's login")
                    started.remove(action.id)
                    waitingForLogin = true
                }
            }
        } catch (e: SiloDirectException) {
            // A newer enroll action replaced this one: it is answered on its own.
            log(if (e.code == ErrorCode.STALE) "enroll ${action.id} was replaced" else "enroll ${action.id} answer refused: ${e.code.wire}")
        }
    }

    private fun publish(reason: String?) {
        _state.value = DirectState(hasClient = client != null, reason = if (client != null) null else reason, status = latest)
    }

    companion object {
        /** The withdrawal on sign-out waits this long at most. */
        const val WITHDRAW_TIMEOUT_MS = 5_000L

        /** The server sends 5 or 30. A longer wait is not one worth holding a fetch for. */
        const val MAX_RETRY_AFTER_SECONDS = 60L
    }
}
