package org.siloserver.silo.common.sync

import android.content.Context
import android.os.Build
import org.siloserver.silo.common.pairing.PairingAdvertisement
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.io.IOException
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.siloserver.silo.common.pairing.PairingCommittedAccount
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.model.auth.LoginResponse
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

class TvSyncApproval internal constructor(val server: String, val account: String?) {
    internal val response = CompletableDeferred<Boolean>()
    fun answer(allow: Boolean) { response.complete(allow) }
}

/** A TV reads only its own inboxes. A pairing owns the local login marker it installed, never a server. */
class TvSync(
    context: Context,
    private val registry: ServerRegistry,
    private val tokens: TokenManager,
    private val auth: RegistryPairingAuthPort,
) {
    val services = SyncServices(context)
    private val vault = SyncVault(context, "tv")
    private val http = SyncHttp()
    private val name = Build.MODEL.orEmpty().ifBlank { "Android TV" }.take(128)
    private val inbox = TvInbox(http)
    private val lock = Mutex()
    private val approval = MutableStateFlow<TvSyncApproval?>(null)
    private val owner = MutableStateFlow<Any?>(null)
    internal fun claim(token: Any) = owner.compareAndSet(null, token)
    internal fun release(token: Any) { owner.compareAndSet(token, null) }

    internal suspend fun waitForOtherSender(token: Any) {
        owner.first { it != null && it !== token }
    }

    private val qr = MutableStateFlow<String?>(null)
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

    private suspend fun ask(url: String, account: String?): Boolean {
        val request = TvSyncApproval(url, account)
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

    suspend fun advertise(advertisement: PairingAdvertisement = PairingAdvertisement.Setup): List<PairingCommittedAccount> = withContext(Dispatchers.IO) {
        stale.value = false
        val signedIn = mutableListOf<PairingCommittedAccount>()
        try {
            while (signedIn.isEmpty()) {
                currentCoroutineContext().ensureActive()
                try {
                    owner.first { it == null }
                    val token = Any()
                    try {
                        coroutineScope {
                            val waiting = async {
                                receivePair(http, { qr.value = it }) { relay, first ->
                                    stale.value = false
                                    check(claim(token))
                                    lock.withLock {
                                        exchange(relay, first, signedIn, advertisement, UUID.randomUUID().toString())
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
                        release(token)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: PairExpired) {
                    stale.value = true
                } catch (e: Exception) {
                    e.pairDiagnostic()
                    qr.value = null
                    if (signedIn.isEmpty()) delay(5_000)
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
            exchange(channel, null, signedIn, advertisement, device, accepted, started)
        }
    }

    private suspend fun exchange(
        relay: SyncChannel, select: JsonObject?, signedIn: MutableList<PairingCommittedAccount>,
        advertisement: PairingAdvertisement, device: String,
        accepted: () -> Unit = {},
        started: (String, String, JsonObject) -> Unit = { _, _, _ -> },
    ) = coroutineScope {
        var slot = tvSlot(device)
        if (select != null) relay.send("hello", buildJsonObject {
            put("selectNonce", select.str("nonce"))
            put("intent", "tv")
            put("tvName", name)
            put("tvDeviceId", device)
            put("tvPlatform", "androidtv")
            put("state", advertisement.state.wire)
            advertisement.serverIdentity?.let { put("serverIdentity", it) }
            put("supportedVersions", JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))))
        })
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
                    if (advertisement.serverIdentity != null &&
                        (advertisement.serverIdentity != scope.str("serverId") || signedIn.isNotEmpty())) {
                        relay.send("serverResult", result.set("status", "failed").set("error", "identity_mismatch"))
                        continue
                    }
                    if (!ask(url, message.optional("accountName"))) {
                        relay.send("serverResult", result.set("status", "failed").set("error", "denied"))
                        continue
                    }
                    accepted()
                    try {
                        val verified = verifiedAddress(url, message, scope.str("serverId"))
                        val (saved, committed) = signIn(slot, scope, verified, message.optional("serverName"), relay, null, url) {
                            started(verified, message.optional("serverName") ?: url, it)
                        }
                        slot = saved
                        signedIn.add(committed)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        e.pairDiagnostic()
                        val failure = (e as? PairFailure)?.code ?: "auth_failed"
                        relay.send("serverResult", result.set("status", "failed").set("error", failure))
                        continue
                    }
                    relay.send("serverResult", result.set("status", "signedIn"))
                }
                "tvInbox" -> {
                    require(signedIn.isNotEmpty() && "inbox" !in slot)
                    val id = message.str("inboxId").also { it.raw(32) }
                    require(httpsAddress(message.str("storeURL")) == SyncDefaults.store)
                    message.str("inboxKey").raw(32)
                    message.str("readerToken").raw(32)
                    require(vault.read().rows("slots").none { it.value("inbox").optional("inboxId") == id })
                    slot = slot.with("inbox" to message).addSecrets()
                    save(slot)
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

    private suspend fun signIn(
        slot: JsonObject,
        scope: JsonObject,
        url: String,
        serverName: String?,
        relay: SyncChannel?,
        offer: JsonObject?,
        pushedUrl: String = url,
        started: (JsonObject) -> Unit = {},
    ): Pair<JsonObject, PairingCommittedAccount> {
        val serverId = scope.str("serverId")
        val accountId = scope.str("accountId")
        val fence = auth.captureExpectedIdentity()
        if (offer != null) require(SyncSignIn(http, name).identity(url) == serverId)
        val existing = registry.entries.value.filter { it.verifiedServerId == serverId || it.url.removeSuffix("/") == url }
        require(registry.accounts.value.none { account ->
            account.serverUserId == accountId && !account.needsSignIn && existing.any { account.serverId == it.id }
        })
        val headers = mapOf("X-Silo-Device-Id" to slot.str("id"), "X-Silo-Device-Platform" to "androidtv")
        val base = "$url/api/v2/auth/device"
        val capability = http.request("$base/capability", headers = headers).body
        require(capability.str("state") == "available" && capability["session_binding"]?.jsonPrimitive?.booleanOrNull == true)
        val secret = offer?.let { slot.rows("secrets").single { it.str("id") == offer.str("fingerprint") }.str("value").raw(32) } ?: random()
        val binding = secret.hash().b64()
        val start = if (offer == null) {
            http.request("$base/start", "POST", buildJsonObject {
                put("device_name", name)
                put("device_platform", "androidtv")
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
            while (true) {
                if (interval > 0) delay(interval.coerceAtMost(30) * 1000)
                val poll = http.request("$base/poll", "POST", emptyBody.set("device_code", deviceCode).set("binding_secret", secret.b64()), headers).body
                if (poll.str("status") == "pending") {
                    interval = poll.number("poll_after").coerceAtLeast(1)
                    continue
                }
                require(poll.str("status") == "approved")
                val login = wireJson.decodeFromJsonElement<LoginResponse>(poll.getValue("tokens"))
                require(login.user.id == accountId && login.expiresIn > 0)
                completed = true
                return withContext(NonCancellable) {
                    val saved = requireNotNull(auth.commitApprovedSession(url, serverName, login.accessToken, login.refreshToken,
                        login.expiresIn, fence, serverId, login.user))
                    val loginId = requireNotNull(tokens.savedLoginId(saved.serverId, saved.accountId))
                    val account = scope.set("localServer", saved.serverId).set("localAccount", saved.accountId).set("login", loginId)
                    var updated = slot.with("accounts" to JsonArray(slot.rows("accounts") + account))
                    if (offer != null) updated = updated.dropRow("secrets", binding).withoutOffer(offer)
                    save(updated)
                    updated to saved
                }
            }
        } finally {
            if (start != null && !completed) withContext(NonCancellable) {
                withTimeoutOrNull(3_000) {
                    runCatching { http.request("$base/cancel", "POST", emptyBody.set("device_code", deviceCode), headers) }
                }
            }
        }
    }

    private suspend fun applyRemovals(slot: JsonObject): JsonObject {
        val keep = slot.rows("accounts").filter { account ->
            if (slot.rows("withdrawn").none { it.sameJoin(account) }) return@filter true
            val server = account.str("localServer")
            val user = account.str("localAccount")
            val login = account.str("login")
            if (tokens.savedLoginId(server, user) != login) return@filter false
            !tokens.signOutSavedLogin(server, user, login)
        }
        return slot.with("accounts" to JsonArray(keep)).also(::save)
    }

    /** A pairing owns exactly the saved login it installed, even if a local account ID is reused. */
    internal suspend fun profileOwners(): Map<String, TvProfileOwner> = withContext(Dispatchers.IO) {
        // The inbox lock can span a viewer approval prompt. The launch picker must be
        // able to read the last complete snapshot while that prompt is waiting.
        val slots = synchronized(vault) { vault.read().rows("slots") }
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
        owners.groupBy { it.accountId }.filterValues { it.size == 1 }.mapValues { it.value.single() }
    }

    suspend fun foreground() = withContext(Dispatchers.IO) {
        lock.withLock {
            val slots = try { vault.read().rows("slots") } catch (_: Exception) { return@withLock }
            for (original in slots) {
                if ("inbox" !in original) continue
                try {
                    val local = applyRemovals(original)
                    val read = inbox.read(local, ::save)
                    val updated = applyRemovals(read)
                    inbox.ack(updated, ::save)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep this pairing's cursor and retry at the next foreground.
                }
            }
            // Process all inboxes' removals before presenting an offer from any of them.
            for (original in vault.read().rows("slots")) {
                var slot = original
                for (offer in original.rows("offers")) {
                    try {
                        val url = httpsAddress(offer.str("url"))
                        val accept = offer.validOffer(Instant.now()) && ask(url, offer.optional("accountName"))
                        if (accept && offer.validOffer(Instant.now())) {
                            slot = withTimeoutOrNull(45_000) {
                                signIn(slot, offer.checkedScope(), url, offer.optional("serverName"), null, offer).first
                            } ?: break
                        } else {
                            slot = slot.withoutOffer(offer).dropRow("secrets", offer.str("fingerprint")).also(::save)
                        }
                        inbox.ack(slot) { slot = it; save(it) }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }
    }
}
