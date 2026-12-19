package org.siloserver.silo.common.sync

import android.content.Context
import android.os.Build
import org.siloserver.silo.common.pairing.PairingAdvertisement
import org.siloserver.silo.common.pairing.TvDeviceName
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.siloserver.silo.common.pairing.PairingCommittedAccount
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.model.auth.LoginResponse
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.pairing.PairingReceiverState

class TvSyncApproval internal constructor(
    val server: String,
    val account: String?,
    val store: String? = null,
    val replacing: Boolean = false,
    val invitation: Boolean = false,
) {
    internal val response = CompletableDeferred<Boolean?>()
    fun dismiss() { response.complete(null) }
    fun answer(allow: Boolean) { response.complete(allow) }
}

enum class TvInvitationResult { Success, Ended, Failed }

/** A stable, opaque key keeps a review bound to the same inbox entry across refreshes. */
class TvInboxItem internal constructor(
    internal val slot: String,
    internal val entry: JsonObject,
    val invitation: Boolean,
    val label: String,
) {
    val serverName = if (invitation) entry.optional("serverName") else null
    val key = "$slot:$invitation:${entry.fingerprint()}".encodeToByteArray().kid()
}

/** A TV reads only its own inboxes. A pairing owns the local login marker it installed, never a server. */
class TvSync internal constructor(
    context: Context,
    private val registry: ServerRegistry,
    private val tokens: TokenManager,
    private val auth: RegistryPairingAuthPort,
    private val vault: RecordVault,
    private val clock: () -> Instant = Instant::now,
    private val deviceName: (() -> String)? = null,
    private val devicePlatform: String = "android",
    private val http: SyncTransport = SyncHttp(),
) {
    constructor(
        context: Context, registry: ServerRegistry, tokens: TokenManager, auth: RegistryPairingAuthPort,
        deviceName: (() -> String)? = null,
        devicePlatform: String = "android",
    ) : this(context, registry, tokens, auth, SyncVault(context, "tv"),
        deviceName = deviceName, devicePlatform = devicePlatform)

    val services = SyncServices(context)
    private val name get() = deviceName?.invoke() ?: TvDeviceName.fitted(Build.MODEL.orEmpty(), 120).ifBlank { TvDeviceName.FALLBACK }
    private val inbox = TvInbox(http, clock)
    private val lock = Mutex()
    private val approval = MutableStateFlow<TvSyncApproval?>(null)
    private val invitation = MutableStateFlow<TvSyncApproval?>(null)
    val offerPrompt = invitation.asStateFlow()
    private val removed = MutableStateFlow<String?>(null)
    val removal = removed.asStateFlow()
    private val items = MutableStateFlow<List<TvInboxItem>>(emptyList())
    val accountInbox = items.asStateFlow()
    private val livePairing = MutableStateFlow(false)
    val hasLivePairing = livePairing.asStateFlow()
    private val refreshFailed = MutableStateFlow(false)
    val inboxFailed = refreshFailed.asStateFlow()

    // A withdrawal or accepted invitation can change the active login while
    // another screen is open. Keep its generation across Activity recreation.
    private val pendingSession = MutableStateFlow<Long?>(null)
    val inboxSessionChange = pendingSession.asStateFlow()

    suspend fun consumeInboxSessionChange(generation: Long): Boolean {
        val active = tokens.snapshotCurrentScope()
        return pendingSession.compareAndSet(generation, null) && active?.identityGeneration == generation &&
            active.credentialGenerationId == null
    }

    private val inboxGeneration = MutableStateFlow(0)

    /** Wake the existing foreground reader, including when a check was requested during its last read. */
    fun requestInboxRefresh() { inboxGeneration.update { it + 1 } }

    private val owner = MutableStateFlow<Any?>(null)
    internal fun claim(token: Any) = owner.compareAndSet(null, token)
    internal fun release(token: Any) { owner.compareAndSet(token, null) }

    internal suspend fun waitForOtherSender(token: Any) {
        owner.first { it != null && it !== token }
    }

    private val qr = MutableStateFlow<String?>(null)
    private val unavailable = MutableStateFlow(false)
    val codeUnavailable = unavailable.asStateFlow()
    private val connected = MutableStateFlow(false)
    val qrConnected = connected.asStateFlow()
    private val comparison = MutableStateFlow<String?>(null)
    val comparisonCode = comparison.asStateFlow()
    private val changed = MutableStateFlow(0)
    private val stale = MutableStateFlow(false)
    val revision = changed.asStateFlow()
    val expired = stale.asStateFlow()
    fun configure(store: String, relay: String) {
        services.save(store, relay)
        changed.value++
    }

    val prompt = approval.asStateFlow()
    val code = qr.asStateFlow()

    private suspend fun ask(url: String, account: String?, store: String? = null, replacing: Boolean = false): Boolean {
        val request = TvSyncApproval(url, account, store, replacing)
        approval.value = request
        return try {
            withTimeoutOrNull(90_000) { request.response.await() } == true
        } finally {
            approval.compareAndSet(request, null)
        }
    }

    private fun save(slot: JsonObject) = synchronized(vault) {
        vault.write(vault.read().replaceRow("slots", slot))
    }

    suspend fun advertise(
        advertisement: PairingAdvertisement = PairingAdvertisement.Setup,
        renewal: AccountEntry? = null,
    ): List<PairingCommittedAccount> = withContext(Dispatchers.IO) {
        stale.value = false
        unavailable.value = false
        val signedIn = mutableListOf<PairingCommittedAccount>()
        try {
            while (signedIn.isEmpty()) {
                currentCoroutineContext().ensureActive()
                try {
                    owner.first { it == null }
                    // A saved account's Sign in again accepts only its own membership.
                    // A separate setup visit can still add other accounts.
                    val renewing = renewal?.let { expired ->
                        pairedRows(expired).single().also { check(isCurrentRenewal(it)) }
                    }
                    val target = if (renewing == null) advertisement else
                        PairingAdvertisement(PairingReceiverState.Login, serverIdentity = renewing.str("serverId"))
                    val token = Any()
                    try {
                        coroutineScope {
                            val waiting = async {
                                receivePair(http, { link ->
                                    if (link != null) unavailable.value = false
                                    qr.value = link
                                }) { relay, first ->
                                    stale.value = false
                                    check(claim(token))
                                    connected.value = true
                                    // The direct route is already selected. Send hello
                                    // before waiting on any foreground inbox request.
                                    val device = UUID.randomUUID().toString()
                                    sendHello(relay, first, target, device)
                                    lock.withLock {
                                        exchange(relay, signedIn, target, device, renewing = renewing, started = { _, _, start ->
                                            comparison.value = start.str("user_code")
                                        }, finished = { comparison.value = null })
                                    }
                                }
                            }
                            val found = async { waitForOtherSender(token) }
                            select<Unit> {
                                found.onAwait { waiting.cancel() }
                                waiting.onAwait { found.cancel() }
                            }
                        }
                    } finally {
                        if (owner.value === token) connected.value = false
                        release(token)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: PairExpired) {
                    stale.value = true
                } catch (e: Exception) {
                    e.pairDiagnostic()
                    qr.value = null
                    if (signedIn.isEmpty()) {
                        unavailable.value = true
                        val retry = (e as? SyncProblem)?.takeIf { it.status == 429 }?.retrySeconds
                        delay((retry ?: 5L).coerceIn(1, 86_400) * 1_000)
                    }
                }
            }
            signedIn
        } finally {
            qr.value = null
        }
    }

    internal suspend fun discovered(
        channel: SyncLanFound,
        device: String,
        advertisement: PairingAdvertisement,
        signedIn: MutableList<PairingCommittedAccount>,
        accepted: () -> Unit,
        started: (String, String, JsonObject) -> Unit,
    ) = withContext(Dispatchers.IO) {
        channel.receive() // select
        lock.withLock {
            exchange(channel, signedIn, advertisement, device, accepted, started)
        }
    }

    private suspend fun sendHello(relay: SyncChannel, first: JsonObject, advertisement: PairingAdvertisement, device: String) {
        relay.send("hello", buildJsonObject {
            put("selectNonce", first.str("nonce"))
            put("intent", "tv")
            put("tvName", name)
            put("tvDeviceId", device)
            put("tvPlatform", devicePlatform)
            put("state", advertisement.state.wire)
            advertisement.serverIdentity?.let { put("serverIdentity", it) }
            put("supportedVersions", JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))))
        })
    }

    private suspend fun exchange(
        relay: SyncChannel, signedIn: MutableList<PairingCommittedAccount>,
        advertisement: PairingAdvertisement, device: String,
        accepted: () -> Unit = {},
        started: (String, String, JsonObject) -> Unit = { _, _, _ -> },
        finished: () -> Unit = {},
        renewing: JsonObject? = null,
    ) = coroutineScope {
        var slot = tvSlot(device)
        var approvedStore: String? = null
        var pending: Deferred<JsonObject>? = null
        while (true) {
            val message = pending?.await() ?: relay.receive()
            pending = null
            when (message.str("type")) {
                "pushServer" -> {
                    check("inbox" !in slot)
                    // A disconnect or cancel must stop a pending TV prompt and withdraw an open device code.
                    pending = async { relay.receive() }
                    val url = httpsAddress(message.str("serverURL"))
                    val scope = message.set("serverId", message.str("serverIdentity")).checkedScope()
                    val result = emptyBody.set("serverURL", message.str("serverURL"))
                    val wrongServer = advertisement.serverIdentity != null &&
                        (advertisement.serverIdentity != scope.str("serverId") || signedIn.isNotEmpty())
                    val wrongMembership = renewing != null && (!renewing.sameJoin(scope) || !isCurrentRenewal(renewing))
                    if (wrongServer || wrongMembership) {
                        relay.send("serverResult", result.set("status", "failed").set("error", "identity_mismatch"))
                        continue
                    }
                    val proposed = message.optional("storeURL")?.let(::serviceOrigin) ?: approvedStore ?: services.store
                    require(approvedStore == null || approvedStore == proposed)
                    val previous = pairedLogin(scope)
                    if (!ask(url, message.optional("accountName") ?: scope.str("accountId"),
                            proposed.takeIf { it != services.store }, previous != null)) {
                        relay.send("serverResult", result.set("status", "failed").set("error", "denied"))
                        continue
                    }
                    approvedStore = proposed
                    accepted()
                    try {
                        val verified = verifiedAddress(url, message, scope.str("serverId"))
                        val (saved, committed) = signIn(slot, scope, verified, message.optional("serverName"),
                            relay, null, url, previous, renewing) {
                            started(verified, message.optional("serverName") ?: url, it)
                        }
                        slot = saved
                        signedIn.add(committed)
                        requestInboxRefresh()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        e.pairDiagnostic()
                        val failure = (e as? PairFailure)?.code ?: "auth_failed"
                        relay.send("serverResult", result.set("status", "failed").set("error", failure))
                        continue
                    } finally {
                        finished()
                    }
                    relay.send("serverResult", result.set("status", "signedIn"))
                }
                "tvInbox" -> {
                    require(signedIn.isNotEmpty() && "inbox" !in slot)
                    val id = message.str("inboxId").also { it.raw(32) }
                    require(serviceOrigin(message.str("storeURL")) == approvedStore)
                    message.str("inboxKey").raw(32)
                    message.str("readerToken").raw(32)
                    require(vault.read().rows("slots").none { it.value("inbox").optional("inboxId") == id })
                    slot = slot.with("inbox" to message.set("storeURL", requireNotNull(approvedStore))).addSecrets()
                    save(slot.set("publish", 1))
                    requestInboxRefresh()
                    relay.send("tvFingerprints", emptyBody.with("fingerprints" to slot.fingerprints()))
                }
                "done" -> {
                    relay.send("done")
                    return@coroutineScope
                }
                else -> error("Unexpected TV message")
            }
        }
    }

    private class PairFailure(val code: String) : IOException()

    private suspend fun verifiedAddress(primary: String, push: JsonObject, server: String): String {
        val alternatives = push.rows("endpoints").take(8).mapNotNull { row ->
            runCatching { httpsAddress(row.str("url")) }.getOrNull()
        }
        for (url in (listOf(primary) + alternatives).distinct()) {
            if (url != primary && !ask(url, push.optional("accountName"))) throw PairFailure("denied")
            val identity = try {
                SyncSignIn(http, name).identity(url)
            } catch (_: IOException) {
                continue
            }
            if (identity != server) throw PairFailure("identity_mismatch")
            return url
        }
        throw PairFailure("unreachable")
    }

    private suspend fun pairedLogin(scope: JsonObject): JsonObject? {
        val matches = vault.read().rows("slots").flatMap { slot ->
            slot.rows("accounts").filter { it.str("serverId") == scope.str("serverId") &&
                it.str("accountId") == scope.str("accountId") && slot.rows("withdrawn").none { gone -> gone.sameJoin(it) } }
        }
        return matches.singleOrNull { tokens.savedLoginId(it.str("localServer"), it.str("localAccount")) == it.str("login") }
    }

    private class EndedOffer : IOException()

    // A poll consumes its device code. Keep a refused installation in
    // the encrypted vault until a fresh viewer decision or withdrawal.
    private suspend fun resumeApproval(
        received: JsonObject, scope: JsonObject, url: String, headers: Map<String, String>,
    ): LoginResponse {
        require(received.sameJoin(scope) && received.str("url") == url)
        val prior = wireJson.decodeFromJsonElement<LoginResponse>(received.getValue("tokens"))
        val remaining = received.number("expires") - clock().epochSecond
        if (remaining > 0) return prior.copy(expiresIn = minOf(remaining, prior.expiresIn))
        val rotated = try {
            http.request("$url/api/v2/auth/refresh", "POST", emptyBody.set("refresh_token", prior.refreshToken), headers).body
        } catch (problem: SyncProblem) {
            if (problem.status == 401) throw EndedOffer()
            throw problem
        }
        return prior.copy(accessToken = rotated.str("access_token"), refreshToken = rotated.str("refresh_token"),
            expiresIn = rotated.number("expires_in"))
    }

    private suspend fun signIn(
        slot: JsonObject,
        scope: JsonObject,
        url: String,
        serverName: String?,
        relay: SyncChannel?,
        offer: JsonObject?,
        pushedUrl: String = url,
        replacing: JsonObject? = null,
        renewing: JsonObject? = null,
        viewerGeneration: Long? = null,
        started: (JsonObject) -> Unit = {},
    ): Pair<JsonObject, PairingCommittedAccount> {
        val serverId = scope.str("serverId")
        val accountId = scope.str("accountId")
        val identity = auth.captureExpectedIdentity()
        val viewer = if (viewerGeneration == null) null else {
            check(identity?.generation == viewerGeneration)
            registry.activeAccount.value?.takeUnless { it.needsSignIn }
        }
        val fence = if (renewing == null) identity else {
            require(replacing == null && isCurrentRenewal(renewing))
            requireNotNull(identity)
            identity.copy(installationAllowed = { identity.installationAllowed() && isCurrentRenewal(renewing) })
        }
        if (offer != null) require(SyncSignIn(http, name).identity(url) == serverId)
        val existing = registry.entries.value.filter { it.verifiedServerId == serverId || it.url.removeSuffix("/") == url }
        if (offer != null) {
            require(existing.none { it.verifiedServerId != null && it.verifiedServerId != serverId })
        }
        val live = registry.accounts.value.filter { account ->
            account.serverUserId == accountId && !account.needsSignIn && existing.any { account.serverId == it.id }
        }
        if (live.isNotEmpty()) {
            val previous = requireNotNull(replacing)
            require(live.single().localAccountId == previous.str("localAccount") && pairedLogin(scope) == previous)
        }
        val priorLogout = replacing?.let { logoutJob(it) }
        val headers = mapOf("X-Silo-Device-Id" to slot.str("id"), "X-Silo-Device-Platform" to devicePlatform)
        val base = "$url/api/v2/auth/device"
        val capability = http.request("$base/capability", headers = headers).body
        require(capability.str("state") == "available" && capability["session_binding"]?.jsonPrimitive?.booleanOrNull == true)
        val secret = offer?.let { requireNotNull(slot.offerSecret(it.str("fingerprint"))).str("value").raw(32) } ?: random()
        val binding = secret.hash().b64()
        val start = if (offer == null) {
            http.request("$base/start", "POST", buildJsonObject {
                put("device_name", name)
                put("device_platform", devicePlatform)
                put("binding", binding)
            }, headers).body
        } else null
        val deviceCode = start?.str("device_code") ?: requireNotNull(offer).str("deviceCode")
        var completed = false
        try {
            if (start != null) {
                started(start)
                requireNotNull(relay).send("deviceStarted", buildJsonObject {
                    put("serverURL", pushedUrl)
                    put("userCode", start.str("user_code"))
                    put("matchCode", start.str("match_code"))
                    put("binding", binding)
                })
            }
            var interval = start?.number("interval") ?: 0L
            var rateLimits = 0
            val received = offer?.let { slot.member("received", binding) }
            while (true) {
                if (interval > 0) delay(interval.coerceAtMost(60) * 1000)
                val caller = currentCoroutineContext()
                caller.ensureActive()
                // SyncHttp bounds each call to 45 seconds. Protect a single
                // consuming poll (or rotation) through the vault write.
                // A cancelled viewer must still consent again to install it.
                val collected = withContext(if (offer == null) caller else NonCancellable) {
                    val login = if (received != null) resumeApproval(received, scope, url, headers) else {
                        val poll = try {
                            http.request("$base/poll", "POST",
                                emptyBody.set("device_code", deviceCode).set("binding_secret", secret.b64()), headers).body
                        } catch (problem: SyncProblem) {
                            if (offer != null && problem.status in setOf(404, 410)) throw EndedOffer()
                            if (problem.isRateLimited && !problem.isLimitReached && rateLimits < 5) {
                                val wait = maxOf(interval.coerceAtLeast(1L), problem.retrySeconds ?: 5L)
                                if (wait <= 60L) {
                                    rateLimits++
                                    interval = wait
                                    return@withContext null
                                }
                            }
                            throw problem
                        }
                        rateLimits = 0
                        if (poll.str("status") == "pending") {
                            interval = poll.number("poll_after").coerceAtLeast(1).coerceAtMost(30)
                            return@withContext null
                        }
                        if (offer != null && poll.str("status") in setOf("consumed", "denied", "expired", "canceled")) {
                            throw EndedOffer()
                        }
                        require(poll.str("status") == "approved")
                        require("temporary" !in poll || poll["temporary"] == JsonPrimitive(false))
                        wireJson.decodeFromJsonElement<LoginResponse>(poll.getValue("tokens"))
                    }
                    require(login.user.id == accountId && login.expiresIn > 0)
                    completed = true
                    val pending = scope.set("url", url).set("name", login.user.username.ifBlank { accountId })
                        .set("binding", binding)
                        .let { if (renewing == null) it else it.set("renewed", renewing.str("login")) }
                    val journal = if (offer == null) slot else slot.replaceRow("received",
                        scope.set("id", binding).set("url", url).set("expires", clock().epochSecond + login.expiresIn)
                            .with("tokens" to wireJson.encodeToJsonElement(login)))
                    val staged = journal.with("installing" to if (priorLogout == null) pending else pending.with("previous" to priorLogout))
                    save(staged)
                    login to staged
                }
                if (offer != null) caller.ensureActive()
                val (login, staged) = collected ?: continue
                return withContext(NonCancellable) {
                    var installation = staged
                    val saved = requireNotNull(auth.commitSyncSession(url, serverName, login.accessToken, login.refreshToken,
                        login.expiresIn, fence, serverId, login.user, (renewing ?: replacing)?.str("localServer"),
                        preserveActiveAccountId = viewer?.localAccountId) { localServer, loginId ->
                        installation = staged.with("installing" to staged.value("installing")
                            .set("localServer", localServer).set("login", loginId))
                        save(installation)
                    })
                    try {
                        val updated = reconcileLogin(installation)
                        check(updated.ownedLogin(scope) != null)
                        updated to saved
                    } finally {
                        if (offer != null && fence != null && viewer == null) pendingSession.value = fence.generation + 1
                    }
                }
            }
        } finally {
            if (start != null && !completed) withContext(NonCancellable) {
                withTimeoutOrNull(3_000) {
                    try {
                        http.request("$base/cancel", "POST", emptyBody.set("device_code", deviceCode), headers)
                    } catch (_: IOException) {
                        // Best effort. Cancellation still ends the bounded cleanup.
                    }
                }
            }
        }
    }

    private fun scope(server: String, account: String): AuthScopeSnapshot {
        val entry = registry.entries.value.single { it.id == server }
        return AuthScopeSnapshot(server, null, entry.url, null, accountId = account)
    }

    // A process may stop after the registry commit and before the ownership write.
    internal suspend fun reconcileLogin(slot: JsonObject): JsonObject {
        if ("installing" !in slot) return slot
        val pending = slot.value("installing")
        var next = JsonObject(slot - "installing")
        var replaced: String? = null
        for (user in registry.accounts.value.filter { it.serverUserId == pending.str("accountId") && !it.needsSignIn }) {
            val server = user.serverId
            val account = user.localAccountId
            val login = tokens.savedLoginId(server, account) ?: continue
            val receipt = pending.optional("login")
            if (receipt != null) {
                if (pending.str("localServer") != server || receipt != login) continue
            } else {
                // An older journal has only its original token fingerprint.
                // A new journal without a receipt did not reach credential commit.
                val original = pending.optional("accessHash") ?: continue
                val access = tokens.getAccessTokenForScope(scope(server, account)) ?: continue
                if (access.encodeToByteArray().hash().b64() != original) continue
            }
            check(tokens.savedLoginId(server, account) == login)
            val owned = JsonObject(pending - "accessHash" - "previous" - "renewed").set("localServer", server)
                .set("localAccount", account).set("login", login)
            next = next.with("accounts" to JsonArray(next.rows("accounts").filterNot { it.sameJoin(owned) } + owned))
            replaced = pending.value("previous").optional("id") ?: pending.optional("renewed")
            if ("previous" in pending) next = next.replaceRow("logouts", pending.value("previous"))
            next.rows("offers").firstOrNull { it.str("fingerprint") == pending.str("binding") }?.let {
                next = next.dropRow("received", pending.str("binding")).retireOffer(it)
            }
            break
        }
        // Publish the new owner and retire the old claim together. After expiry
        // there is no credential left to log out, but the old claim still exists.
        synchronized(vault) {
            var doc = vault.read().replaceRow("slots", next)
            if (replaced != null) {
                for (prior in doc.rows("slots")) {
                    if (prior.rows("accounts").any { it.str("login") == replaced }) {
                        doc = doc.replaceRow("slots", prior.dropRowByLogin(replaced))
                    }
                }
            }
            vault.write(doc)
        }
        return next
    }

    private suspend fun logoutJob(row: JsonObject): JsonObject {
        val server = row.str("localServer")
        val account = row.str("localAccount")
        val snapshot = scope(server, account)
        val access = requireNotNull(tokens.getAccessTokenForScope(snapshot))
        val refresh = requireNotNull(tokens.getRefreshTokenForScope(snapshot))
        check(tokens.savedLoginId(server, account) == row.str("login"))
        return emptyBody.set("id", row.str("login")).set("serverId", row.str("serverId"))
            .set("url", httpsAddress(snapshot.serverUrl.removeSuffix("/"))).set("access", access).set("refresh", refresh)
    }

    internal suspend fun applyRemovals(original: JsonObject): JsonObject {
        var slot = original
        for (account in original.rows("accounts")) {
            if (original.rows("withdrawn").none { it.sameJoin(account) }) continue
            val server = account.str("localServer")
            val user = account.str("localAccount")
            val login = account.str("login")
            // Expiry clears credentials. Keep the original marker for the pairing check.
            if (registry.accounts.value.any { it.serverId == server && it.localAccountId == user &&
                    it.serverUserId == account.str("accountId") && it.needsSignIn }) continue
            if (tokens.savedLoginId(server, user) == login) {
                if (slot.member("logouts", login) == null) {
                    val job = logoutJob(account)
                    val label = (account.optional("name") ?: account.str("accountId")) + "\n" + job.str("url")
                    slot = slot.replaceRow("logouts", job).replaceRow("notices", emptyBody.set("id", login).set("label", label))
                    save(slot)
                }
                val active = tokens.snapshotCurrentScope()
                check(tokens.signOutSavedLogin(server, user, login))
                if (active?.serverId == server && active.accountId == user && registry.activeAccountId.value == null) {
                    pendingSession.value = active.identityGeneration + 1
                }
            }
            slot = slot.dropRowByLogin(login).also(::save)
        }
        return slot
    }

    private fun JsonObject.dropRowByLogin(login: String) =
        with("accounts" to JsonArray(rows("accounts").filterNot { it.str("login") == login }))

    private suspend fun drainLogouts(original: JsonObject): JsonObject {
        var slot = original
        for (job in original.rows("logouts")) {
            try {
                val url = job.str("url")
                require(SyncSignIn(http, name).identity(url) == job.str("serverId"))
                finishTvLogout(http, job) { rotated ->
                    slot = slot.replaceRow("logouts", rotated).also(::save)
                }
                slot = slot.dropRow("logouts", job.str("id")).also(::save)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Each job has its own session and survives reader closure.
            }
        }
        return slot
    }

    private fun pairedRows(expired: AccountEntry): List<JsonObject> {
        val verified = registry.entries.value.singleOrNull { it.id == expired.serverId }?.verifiedServerId
        return synchronized(vault) {
            vault.read().rows("slots").flatMap { slot ->
                slot.rows("accounts").filter { row ->
                    row.str("localServer") == expired.serverId && row.str("localAccount") == expired.localAccountId &&
                        row.str("accountId") == expired.serverUserId && (verified == null || row.str("serverId") == verified)
                }
            }
        }
    }

    private fun isCurrentRenewal(row: JsonObject): Boolean {
        val active = registry.activeAccount.value ?: return false
        return active.needsSignIn && active.serverId == row.str("localServer") &&
            active.localAccountId == row.str("localAccount") && active.serverUserId == row.str("accountId")
    }

    // Expiry clears the token marker. The saved account still belongs to its
    // pairing, including while a withdrawal waits. Only signIn can bind a new session.
    suspend fun requiresPairing(expired: AccountEntry): Boolean = withContext(Dispatchers.IO) {
        if (!expired.needsSignIn) return@withContext false
        try {
            pairedRows(expired).isNotEmpty()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An unreadable vault cannot establish that ordinary sign-in is safe.
            true
        }
    }

    /** A separate manual login can reuse a saved account. Remove stale claims,
     * never transfer their binding to the new login. */
    suspend fun manualSignIn(active: AccountEntry, accessToken: String): Boolean = withContext(Dispatchers.IO) {
        val server = active.serverId
        val id = active.localAccountId
        if (active.needsSignIn || active.serverUserId == null) return@withContext true
        lock.withLock {
            val verified = registry.entries.value.singleOrNull { it.id == server }?.verifiedServerId ?: return@withLock true
            for (slot in vault.read().rows("slots")) {
                val matches = slot.rows("accounts").filter {
                    it.str("localServer") == server && it.str("localAccount") == id &&
                        it.str("accountId") == active.serverUserId && it.str("serverId") == verified
                }
                if (matches.isEmpty()) continue
                val login = tokens.savedLoginId(server, id) ?: return@withLock false
                if (tokens.getAccessTokenForScope(scope(server, id)) != accessToken) return@withLock false
                val stale = matches.filter { it.str("login") != login }
                if (stale.isNotEmpty()) save(slot.with("accounts" to JsonArray(slot.rows("accounts") - stale.toSet())))
            }
            true
        }
    }

    /** A pairing owns exactly the saved login it installed, even if a local account ID is reused. */
    internal suspend fun profileOwners(): Map<String, TvProfileOwner> = withContext(Dispatchers.IO) {
        // The inbox lock can span a viewer approval prompt. The launch picker must be
        // able to read the last complete snapshot while that prompt is waiting.
        val slots = synchronized(vault) { vault.read().rows("slots") }
        val owners = liveOwners(slots)
        owners.groupBy { it.accountId }.filterValues { it.size == 1 }.mapValues { it.value.single() }
    }

    private suspend fun liveOwners(slots: List<JsonObject>): List<TvProfileOwner> {
        val owners = mutableListOf<TvProfileOwner>()
        for (slot in slots) for (row in slot.rows("accounts")) {
            if (slot.rows("withdrawn").any { it.sameJoin(row) }) continue
            val server = row.str("localServer")
            val id = row.str("localAccount")
            if (registry.entries.value.none { it.id == server && it.verifiedServerId == row.str("serverId") }) continue
            if (registry.accounts.value.none { it.serverId == server && it.localAccountId == id &&
                    it.serverUserId == row.str("accountId") && !it.needsSignIn }) continue
            val login = tokens.savedLoginId(server, id) ?: continue
            if (login == row.str("login")) owners.add(TvProfileOwner(slot.str("id"), server, id, login))
        }
        return owners
    }

    private suspend fun refreshSlot(original: JsonObject): JsonObject {
        val local = applyRemovals(reconcileLogin(original))
        return inbox.refresh(drainLogouts(local), ::save, ::applyRemovals)
    }

    private data class Choice(val slot: String, val offer: JsonObject)

    private suspend fun decide(
        choice: Choice,
        accept: Boolean,
        viewerGeneration: Long? = null,
    ): TvInvitationResult = lock.withLock {
        val original = vault.read().member("slots", choice.slot) ?: return@withLock TvInvitationResult.Ended
        if (!choice.offer.validOffer(clock())) return@withLock TvInvitationResult.Ended
        val current = try {
            refreshSlot(original)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            // A withdrawal may already be durable when its acknowledgement fails.
            val latest = vault.read().member("slots", choice.slot)
            if (latest == null || choice.offer !in latest.rows("offers")) return@withLock TvInvitationResult.Ended
            throw failure
        }
        val offer = current.rows("offers").singleOrNull { it == choice.offer } ?: return@withLock TvInvitationResult.Ended
        if ("inbox" !in current || !offer.validOffer(clock()) ||
            current.rows("withdrawn").any { it.sameJoin(offer) }) return@withLock TvInvitationResult.Ended
        val endpoint = offer.savedInvitationEndpoint()
        var result = TvInvitationResult.Success
        val updated = if (!accept || endpoint == null) {
            current.retireOffer(offer, declined = true).also(::save)
        } else {
            try {
                withTimeoutOrNull(45_000) {
                    signIn(current, offer.checkedScope(), endpoint, offer.optional("serverName"),
                        null, offer, viewerGeneration = viewerGeneration).first
                } ?: return@withLock TvInvitationResult.Failed
            } catch (_: EndedOffer) {
                result = TvInvitationResult.Ended
                current.retireOffer(offer).also(::save)
            }
        }
        try {
            inbox.ack(updated, ::save)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            // A failed note can be retried by the reader. An ended device
            // code cannot be retried, even if its note has not arrived.
            if (result != TvInvitationResult.Ended) throw failure
        }
        result
    }

    fun dismissRemoval() { removed.value = null }

    private suspend fun saveDismissal(slotId: String, message: JsonObject): Boolean {
        val id = message.str("id")
        repeat(3) { attempt ->
            try {
                lock.withLock {
                    val slot = vault.read().member("slots", slotId) ?: return true
                    if (slot.member("notices", id) == message) save(slot.dropRow("notices", id))
                }
                return true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Release the reader lock between attempts. A later check can
                // present the notice again if storage remains unavailable.
                if (attempt < 2) delay(500L shl attempt)
            }
        }
        return false
    }

    /** Android TV presents inbox entries only when Accounts is open. The shared
     * tablet continues to use its own foreground prompts. */
    suspend fun foregroundTv(onReady: suspend () -> Unit = {}) = withContext(Dispatchers.IO) {
        try {
            readForeground(onReady, quiet = true)
        } finally {
            items.value = emptyList()
            livePairing.value = false
            refreshFailed.value = false
        }
    }

    suspend fun respondToInvitation(item: TvInboxItem, accept: Boolean): TvInvitationResult = withContext(Dispatchers.IO) {
        try {
            if (!item.invitation) return@withContext TvInvitationResult.Failed
            if (items.value.none { it.key == item.key }) return@withContext TvInvitationResult.Ended
            val generation = if (accept) requireNotNull(auth.captureExpectedIdentity()).generation else null
            decide(Choice(item.slot, item.entry), accept, viewerGeneration = generation)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            TvInvitationResult.Failed
        } finally {
            requestInboxRefresh()
        }
    }

    suspend fun respond(item: TvInboxItem, accept: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (items.value.none { it.key == item.key }) return@withContext false
        if (item.invitation) return@withContext respondToInvitation(item, accept) != TvInvitationResult.Failed
        try {
            saveDismissal(item.slot, item.entry)
        } finally {
            requestInboxRefresh()
        }
    }

    /** Lifecycle cancellation and an unanswered timer both leave the offer in the vault. */
    suspend fun foreground(onReady: suspend () -> Unit = {}) = withContext(Dispatchers.IO) { readForeground(onReady) }

    internal suspend fun readForeground(onReady: suspend () -> Unit = {}, quiet: Boolean = false) {
        var ready = false
        val deferred = mutableSetOf<Choice>()
        val deferredNotices = mutableMapOf<Pair<String, String>, Int>()
        var expiryWake: Int? = null
        while (true) {
            val generation = inboxGeneration.value
            val choices = mutableListOf<Choice>()
            var notice: Pair<String, JsonObject>? = null
            var retry = false
            var failed = false
            var retryAfterMs: Long? = null
            var nextExpiry: Instant? = null
            try {
                lock.withLock {
                    val slots = vault.read().rows("slots")
                    val recovering = slots.any { "installing" in it }
                    for (entry in slots) {
                        try {
                            // Recovering a newer installation can retire a claim in another slot.
                            val original = if (recovering) {
                                vault.read().member("slots", entry.str("id")) ?: continue
                            } else entry
                            val deadline = original.nextRetirement()
                            if (expiryWake == generation && (deadline == null || deadline > clock())) {
                                if (deadline != null) nextExpiry = minOf(nextExpiry ?: deadline, deadline)
                                continue
                            }
                            val current = refreshSlot(original)
                            current.nextRetirement()?.let { nextExpiry = minOf(nextExpiry ?: it, it) }
                            if (current.rows("logouts").isNotEmpty()) retry = true
                            for (offer in current.rows("offers")) choices.add(Choice(current.str("id"), offer))
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (problem: SyncProblem) {
                            failed = true
                            if (problem.isRateLimited) {
                                val waitMs = (problem.retrySeconds ?: 60L).coerceIn(1L, 3_600L) * 1000L
                                retryAfterMs = maxOf(retryAfterMs ?: 0L, waitMs)
                            }
                        } catch (_: Exception) {
                            failed = true
                        }
                    }
                    if (quiet) {
                        // Include previously fetched offers while offline. decide() refreshes
                        // the slot and checks the exact offer again before changing access.
                        val refreshed = vault.read().rows("slots")
                        livePairing.value = liveOwners(refreshed.filter { "inbox" in it }).isNotEmpty()
                        items.value = refreshed.flatMap { slot ->
                            val id = slot.str("id")
                            val offers = slot.rows("offers").mapNotNull { offer ->
                                val endpoint = offer.savedInvitationEndpoint() ?: return@mapNotNull null
                                if (!offer.validOffer(clock())) return@mapNotNull null
                                val account = offer.optional("accountName") ?: offer.str("accountId")
                                TvInboxItem(id, offer, true, "$account\n$endpoint")
                            }
                            offers + slot.rows("notices").map { TvInboxItem(id, it, false, it.str("label")) }
                        }
                    } else notice = vault.read().rows("slots").firstNotNullOfOrNull { slot ->
                        slot.rows("notices").firstOrNull { deferredNotices[slot.str("id") to it.str("id")] != generation }
                            ?.let { slot.str("id") to it }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
                if (quiet) livePairing.value = false
            }
            if (quiet) refreshFailed.value = failed
            expiryWake = null
            if (!ready) {
                ready = true
                onReady()
            }
            val pending = notice
            if (pending != null) {
                val (slotId, message) = pending
                removed.value = message.str("label")
                try {
                    val dismissed = withTimeoutOrNull(60_000) { removed.first { it == null }; true } == true
                    if (!dismissed || !saveDismissal(slotId, message)) {
                        // Yield to invitations until the next explicit check.
                        // A timeout alone must not restart an idle reader.
                        deferredNotices[slotId to message.str("id")] = inboxGeneration.value
                    }
                } finally {
                    removed.value = null
                }
                continue
            }
            val choice = if (quiet) null else choices.firstOrNull { it !in deferred }
            if (choice == null) {
                // Empty inboxes sleep until pairing, a settings visit or the next foreground.
                val expiry = nextExpiry?.let { Duration.between(clock(), it).toMillis().coerceAtLeast(1) }
                if (retry || failed || choices.isNotEmpty()) {
                    val waitMs = maxOf(60_000L, retryAfterMs ?: 0L)
                    withTimeoutOrNull(minOf(waitMs, expiry ?: Long.MAX_VALUE)) { inboxGeneration.first { it != generation } }
                } else if (expiry != null) {
                    val event = withTimeoutOrNull(expiry) { inboxGeneration.first { it != generation } }
                    if (event == null) expiryWake = generation
                } else {
                    inboxGeneration.first { it != generation }
                }
                deferred.clear()
                continue
            }
            val response = invitation.awaitOffer(choice.offer)
            if (response == OfferDecision.Dismissed || response == OfferDecision.Timeout) {
                deferred.add(choice)
                if (response == OfferDecision.Timeout && choices.all { it in deferred }) deferred.clear()
                continue
            }
            try {
                decide(choice, response == OfferDecision.Accept)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A temporary failure on one offer must not block the next viewer's invitation.
            }
            deferred.add(choice)
        }
    }
}

internal enum class OfferDecision { Accept, Decline, Dismissed, Timeout }

internal suspend fun MutableStateFlow<TvSyncApproval?>.awaitOffer(offer: JsonObject): OfferDecision {
    val endpoint = offer.savedInvitationEndpoint() ?: return OfferDecision.Decline
    val request = TvSyncApproval(endpoint, offer.optional("accountName") ?: offer.str("accountId"), invitation = true)
    value = request
    return try {
        withTimeoutOrNull(60_000) {
            when (request.response.await()) {
                true -> OfferDecision.Accept
                false -> OfferDecision.Decline
                null -> OfferDecision.Dismissed
            }
        } ?: OfferDecision.Timeout
    } finally {
        compareAndSet(request, null)
    }
}
