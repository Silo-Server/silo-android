package org.siloserver.silo.common.sync

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.CompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

data class SyncAccount(val serverId: String, val accountId: String, val server: String, val name: String)
data class SyncDevice(val id: String, val name: String, val tv: Boolean, val app: Boolean = false,
    val memberships: List<String> = emptyList())
data class PhoneSyncState(
    val enabled: Boolean = false,
    val pending: Boolean = false,
    val hasRecovery: Boolean = false,
    val openerLost: Boolean = false,
    val canEnroll: Boolean = false,
    val unverified: List<SyncAccount> = emptyList(),
    val pendingProfiles: List<SyncAccount> = emptyList(),
    val admins: List<SyncAccount> = emptyList(),
    val invitations: List<TvInvitation> = emptyList(),
    val accounts: List<SyncAccount> = emptyList(),
    val devices: List<SyncDevice> = emptyList(),
    val pendingApps: List<String> = emptyList(),
)

/** A pairing link carries no intent. The person chooses its purpose before any connection. */
class SyncPanelRequest internal constructor(
    val enrollment: EnrollmentLogin? = null,
    val join: SyncJoin? = null,
    val page: String? = null,
    val pairing: String? = null,
) {
    companion object {
        internal fun fromLink(url: String, page: String): SyncPanelRequest = when {
            url.startsWith("https://siloserver.org/pair#") -> SyncPanelRequest(pairing = PairCode.parse(url).link)
            url.startsWith("$page/allow#v1.") -> {
                require(url.length <= 8192)
                SyncPanelRequest(page = url)
            }
            else -> SyncPanelRequest(join = SyncJoin.parse(url))
        }
    }
}

class PhoneSync(
    context: Context,
    private val registry: ServerRegistry,
    internal val tokens: TokenManager,
    private val auth: RegistryPairingAuthPort,
    private val pairingServers: CompanionPairingServerStore,
    private val approver: CompanionDeviceLoginApprover,
    private val identities: org.siloserver.silo.network.IdentityTransitionBarrier,
    internal val consent: org.siloserver.silo.network.CleartextOriginConsent,
    platform: SyncPlatform? = null,

) {
    private val lock = Mutex()
    private val name = Build.MODEL.orEmpty().ifBlank { "Android" }
    val services = SyncServices(context)
    internal val vault = SyncVault(context, "phone")
    internal val http = SyncHttp()
    internal val store = SyncStore(vault, http, name, platform = platform)
    internal val profiles = SyncProfiles(http, store, consent, ::session)
    private val result = MutableStateFlow(PhoneSyncState())
    val state = result.asStateFlow()
    var lastSignIn: SyncAccount? = null
        private set
    // Keep the fragment in memory for this panel only, outside saved navigation state.
    private val panel = MutableStateFlow<SyncPanelRequest?>(null)
    val panelRequest = panel.asStateFlow()

    fun receiveLink(url: String) {
        panel.value = SyncPanelRequest.fromLink(url, services.page)
    }

    fun showPanel() { panel.value = SyncPanelRequest() }

    fun hidePanel() { panel.value = null }

    private fun load(): JsonObject {
        val saved = vault.read()
        if (saved.isNotEmpty()) return saved
        val id = random(16).b64()
        return emptyBody.set("id", id).with("doc" to initialList(id, name, stamp())).also(vault::write)
    }

    private fun show(local: JsonObject) {
        val doc = local.book()
        val accounts = doc.members()
        result.value = PhoneSyncState(
            enabled = "record" in local,
            openerLost = "opener_lost" in local,
            pending = "retire_openers" in local || local.rows("edits").isNotEmpty() || "creating" in local || SyncProfiles.pending(doc) ||
                doc.pendingCleanup() || local.rows("departures").isNotEmpty() ||
                local.rows("invitations").any { "sent" !in it || "withdraw" in it },
            invitations = local.invitations(),
            hasRecovery = doc.objects("openers").any { it.str("type") == "recovery" },
            canEnroll = registry.activeAccount.value?.serverUserId != null,
            unverified = accounts.filter { "unverified" in local.value("accounts").value("${it.serverId}/${it.accountId}") },
            pendingProfiles = (SyncProfiles.pendingProfiles(doc) + profiles.needsReview).distinct().filter { it in accounts },
            accounts = accounts,
            admins = accounts.filter { doc.server(it.serverId)?.account(it.accountId)?.optional("role") == "admin" },
            devices = doc.objects("devices").filter { it.str("id") != local.str("id") }.map {
                SyncDevice(it.str("id"), it.optional("name") ?: it.str("id"), "inbox" in it)
            } + doc.objects("apps").map { app ->
                val memberships = accounts.filter { account ->
                    account.serverId in app.stringList("servers") &&
                        ("account_id" !in app || account.accountId == app.str("account_id"))
                }
                SyncDevice(app.str("id"), app.optional("name") ?: app.str("id"), false, app = true,
                    memberships = memberships.map { "${it.name} · ${it.server}" })
            },
            pendingApps = doc.value("removed").rows("apps").flatMap { app ->
                app.rows("revocations").filter { job ->
                    "settled_at" !in job || (job.optional("reopened_at") ?: "") >= job.str("settled_at")
                }.map { job ->
                    val member = accounts.find { it.serverId == job.str("server_id") && it.accountId == job.str("account_id") }
                    listOf(app.str("id"), member?.name ?: job.str("account_id"), member?.server ?: job.str("server_id")).joinToString(" · ")
                }
            },
        )
    }

    internal suspend fun <T> run(block: suspend (JsonObject) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val local = load()
            try {
                block(local)
            } finally {
                show(load())
            }
        }
    }

    suspend fun acknowledgeLostOpener() = run { vault.write(JsonObject(it - "opener_lost")) }

    suspend fun reload() = run { show(it) }
    suspend fun refresh() = run {
        val current = finishRemovals(store.refresh(it))
        show(profiles.refresh(refreshConnections(current)))
    }

    private fun rememberPin(server: JsonObject, route: SyncRoute) {
        val old = route.presented ?: return
        val pin = server.str("tls_pin")
        fun encoded(value: String) = java.util.Base64.getEncoder().encodeToString(value.raw(32))
        (tokens as? org.siloserver.silo.network.EncryptedTokenManagerImpl)?.pinSavedServer(route.base, encoded(pin), encoded(old))
    }

    private suspend fun refreshConnections(local: JsonObject): JsonObject {
        var state = local
        for (server in local.book().objects("servers")) {
            val sid = server.str("server_id")
            val generation = identities.generation.value
            val session = server.objects("accounts").firstNotNullOfOrNull {
                session(SyncAccount(sid, it.str("account_id"), "", ""))
            } ?: continue
            try {
                val route = http.selectRoute(server, session.first, false, consent)
                route.pinSighting(server)?.let { state = state.queue(it).also(vault::write) }
                val bearer = session.second.getValue("Authorization").removePrefix("Bearer ")
                val edit = route.connections(server, bearer) ?: continue
                if (state.book().applyConnections(edit) != state.book()) {
                    state = state.queue(edit).also(vault::write)
                }
                rememberPin(requireNotNull(state.book().server(sid)), route)
                if (session.first != route.base && route.endpoint.startsWith("https://") && !tokens.hasTemporaryScope()) {
                    (registry as? org.siloserver.silo.network.AndroidServerRegistry)
                        ?.useVerifiedAddress(sid, session.first, route.base, generation)
                }
            } catch (e: SyncPinMismatch) {
                throw e
            } catch (_: java.io.IOException) {
                // A server may be offline while other memberships are reachable.
            }
        }
        return if (state === local) state else store.refresh(state)
    }
    suspend fun profileWake(serverId: String) = run { show(profiles.refresh(store.refresh(it), wakeServer = serverId)) }
    suspend fun review(account: SyncAccount) = run { profiles.review(store.refresh(it), account) }
    suspend fun apply(review: ProfileReview, choice: ProfileChoice) = run { profiles.apply(store.refresh(it), review, choice) }
    suspend fun separate(account: SyncAccount, pin: String?) = run { profiles.separate(store.refresh(it), account, pin) }
    suspend fun deletion(syncId: String) = run { profiles.deletion(store.refresh(it), syncId) }
    suspend fun delete(review: ProfileDeletion, account: SyncAccount, typedName: String, pin: String?) =
        run { profiles.delete(store.refresh(it), review, account, typedName, pin) }

    internal suspend fun authenticatedRoute(account: SyncAccount, key: Boolean): Pair<SyncRoute, Map<String, String>> {
        val (url, headers) = requireNotNull(session(account))
        val server = requireNotNull(vault.read().book().server(account.serverId))
        requireNotNull(server.account(account.accountId))
        return http.selectRoute(server, url, key, consent) to headers
    }

    internal suspend fun session(account: SyncAccount): Pair<String, Map<String, String>>? {
        if (tokens.hasTemporaryScope()) return null
        if ("unverified" in vault.read().value("accounts").value("${account.serverId}/${account.accountId}")) return null
        val generation = identities.generation.value
        val server = registry.entries.value.singleOrNull { it.verifiedServerId == account.serverId } ?: return null
        val saved = registry.accounts.value.singleOrNull {
            it.serverId == server.id && !it.needsSignIn && it.serverUserId == account.accountId
        } ?: return null
        val active = tokens.snapshotCurrentScope()
        val scope = active?.takeIf { it.serverId == server.id && it.accountId == saved.localAccountId }
            ?: org.siloserver.silo.network.AuthScopeSnapshot.profileless(server.id, server.url, generation, saved.localAccountId)
        val token = tokens.getAccessTokenForScope(scope) ?: return null
        if (identities.generation.value != generation) return null
        return serverAddress(server.url.removeSuffix("/")) to buildMap {
            put("Authorization", "Bearer $token")
            scope.profileId?.let { put("X-Profile-Id", it) }
            scope.profileToken?.let { put("X-Profile-Token", it) }
        }
    }

    suspend fun foreground() {
        try {
            refresh()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Keep the encrypted local copy and pending edits for the next foreground.
        }
    }

    suspend fun configure(storeUrl: String, relayUrl: String, pageUrl: String) = run {
        require(("record" !in it && "creating" !in it) ||
            (serviceOrigin(storeUrl) == services.store && serviceOrigin(pageUrl) == services.page))
        services.save(storeUrl, relayUrl, pageUrl)
    }

    suspend fun needsProfileSelection() = tokens.snapshotCurrentScope()?.profileId == null
    suspend fun enable() = run { show(store.create(it)) }
    suspend fun revokeRecovery() = run { show(store.recovery(it, null, null)) }
    suspend fun turnOff() = run {
        val state = store.refresh(it)
        require("record" in state)
        val detached = state.detached()
        store.clearBackup()
        vault.write(detached)
    }
    suspend fun invite(device: SyncDevice, account: SyncAccount) = run {
        show(inviteTv(store.refresh(it), device.id, account))
    }
    suspend fun remove(account: SyncAccount) = run { show(removeAccount(store.refresh(it), account)) }
    suspend fun remove(device: SyncDevice) = run {
        val local = store.refresh(it)
        show(if (device.app) removeApp(local, device.id) else removeDevice(local, device.id))
    }

    suspend fun prepareRecovery(protected: Boolean): String = run {
        SyncKit.create(it.str("store"), it.str("record"), protected = protected).item
    }

    suspend fun saveRecovery(code: String, password: String?) = run {
        show(store.recovery(it, SyncKit.parse(code), password))
    }

    suspend fun restore(code: String, password: String?, selected: Set<SyncAccount>? = null) = run {
        show(store.restore(it, SyncKit.parse(code), password, selected))
    }

    suspend fun delete() = run { show(store.delete(it)) }

    private suspend fun beforeJoin(local: JsonObject): JsonObject = try {
        store.refresh(local)
    } catch (failure: java.io.IOException) {
        if (failure is SyncProblem && failure.status < 500) throw failure
        // A reachable server can still be joined while its Sync store is offline.
        vault.read()
    }

    suspend fun join(join: SyncJoin, useProfiles: Boolean?, review: ReviewIdentity = { IdentityChoice.Cancel }) = run { local ->
        connect(beforeJoin(local), join.address, useProfiles, join = join, review = review)
    }

    private val renewal = Channel<EnrollmentLogin>(Channel.RENDEZVOUS)
    val enrollmentRenewals = renewal.receiveAsFlow()

    suspend fun enrollmentLogin(): EnrollmentLogin {
        require(!tokens.hasTemporaryScope())
        val server = requireNotNull(registry.activeEntry.value)
        val account = requireNotNull(registry.activeAccount.value)
        require(account.serverId == server.id && !account.needsSignIn)
        val user = requireNotNull(account.serverUserId)
        return EnrollmentLogin(server.id, account.localAccountId, user, server.verifiedServerId,
            requireNotNull(tokens.savedLoginId(server.id, account.localAccountId)), account.username ?: user, server.displayName)
    }

    suspend fun renewEnrollment(target: EnrollmentLogin) {
        require(target.matches(enrollmentLogin()))
        renewal.send(target)
        hidePanel()
    }

    suspend fun resumeEnrollment(target: EnrollmentLogin) {
        val current = try {
            enrollmentLogin()
        } catch (_: IllegalArgumentException) {
            return
        }
        if (target.matches(current, renewed = true)) panel.compareAndSet(null, SyncPanelRequest(enrollment = current))
    }

    suspend fun enroll(
        target: EnrollmentLogin, useProfiles: Boolean?, pinProfile: String?, pin: String?,
        review: ReviewIdentity = { IdentityChoice.Cancel },
    ) = run { local ->
        val state = beforeJoin(local)
        val scope = requireNotNull(tokens.snapshotCurrentScope())
        require(target.matches(enrollmentLogin()) && scope.serverId == target.server && scope.accountId == target.account)
        val token = requireNotNull(tokens.getAccessTokenForScope(scope))
        val headers = buildMap {
            put("Authorization", "Bearer $token")
            scope.profileId?.let { put("X-Profile-Id", it) }
            scope.profileToken?.let { put("X-Profile-Token", it) }
        }
        connect(state, scope.serverUrl.removeSuffix("/"), useProfiles, review = review,
            expectedServer = target.verifiedServer, expectedAccount = target.user, enrollment = { route ->
                val approved = route.enrollmentHeaders(headers, pinProfile, pin)
                require(scope.isSameIdentityAs(tokens.snapshotCurrentScope()) && target.matches(enrollmentLogin()))
                approved
            })
    }

    suspend fun signIn(account: SyncAccount) = run { state ->
        val local = store.refresh(state)
        val server = requireNotNull(local.book().server(account.serverId))
        requireNotNull(server.account(account.accountId))
        val preferred = registry.entries.value.singleOrNull { it.verifiedServerId == account.serverId }?.url?.removeSuffix("/")
        val existing = local.value("accounts").value("${account.serverId}/${account.accountId}")
        require("unverified" !in existing)
        val route = http.selectRoute(server, preferred, key = "alias" !in existing || "device_failed" in existing, consent)
        connect(local, route.base, null, expectedServer = account.serverId, expectedAccount = account.accountId, selected = route)
    }

    /** Reuse the device key only for the local login that enrolled it. The interceptor owns the fenced token write. */
    suspend fun recoverExpiredLogin(scope: org.siloserver.silo.network.AuthScopeSnapshot):
        org.siloserver.silo.model.auth.RefreshResponse? = withContext(Dispatchers.IO) {
        if (scope.credentialGenerationId != null || tokens.hasTemporaryScope()) return@withContext null
        val accountId = scope.accountId ?: return@withContext null
        val sid = registry.entries.value.singleOrNull { it.id == scope.serverId }?.verifiedServerId ?: return@withContext null
        val uid = registry.accounts.value.singleOrNull { it.serverId == scope.serverId && it.localAccountId == accountId }
            ?.serverUserId ?: return@withContext null
        // The registry can itself trigger a network refresh during an account transition.
        if (!lock.tryLock()) throw java.io.IOException()
        try {
            val initial = vault.read()
            val saved = initial.value("accounts").value("$sid/$uid")
            if ("unverified" in saved || "device_failed" in saved || saved.optional("server") != scope.serverId || saved.optional("account") != accountId ||
                saved.optional("login") == null || saved.optional("login") != tokens.savedLoginId(scope.serverId, accountId)
            ) return@withContext null
            val local = store.refresh(initial)
            val doc = local.book()
            val server = doc.server(sid) ?: return@withContext null
            server.account(uid) ?: return@withContext null
            val device = vault.signingKey(saved.str("alias"), false)
            if (doc.publicDevice(local.str("id")).rows("keys").none { it.accountKey() == "$sid/$uid" && it.str("kid") == device.kid })
                return@withContext null
            val route = http.selectRoute(server, scope.serverUrl.removeSuffix("/"), false, consent)
            route.pinSighting(server)?.let { vault.write(local.queue(it)) }
            val session = SyncSignIn(route, name).authenticate(route.base, sid, device, null,
                expectedAccount = uid, expectedPin = server.optional("tls_pin"))
            val login = session.login ?: return@withContext null
            if (saved.str("login") != tokens.savedLoginId(scope.serverId, accountId)) return@withContext null
            org.siloserver.silo.model.auth.RefreshResponse(login.accessToken, login.refreshToken, login.expiresIn)
        } catch (e: SyncProblem) {
            if (e.problem == "signature_invalid") failedKey(vault.read(), sid, uid, device = true)
            if (e.status >= 500 || e.status == 429) throw e
            null
        } finally {
            lock.unlock()
        }
    }

    private suspend fun failedKey(local: JsonObject, sid: String, uid: String, device: Boolean) {
        val current = try {
            store.refresh(local)
        } catch (_: java.io.IOException) {
            vault.read()
        }
        val row = current.book().server(sid)?.account(uid) ?: return
        if (row != local.book().server(sid)?.account(uid)) return
        val key = "$sid/$uid"
        if (device && "person_key" in row) {
            // An interactive introduction can still prove continuity with the person key.
            val accounts = current.value("accounts")
            val saved = accounts.value(key).with("device_failed" to JsonPrimitive(true))
            vault.write(current.with("accounts" to accounts.with(key to saved)))
        } else {
            profiles.forgetSession(sid, uid)
            vault.write(current.unverified(key))
        }
    }

    private suspend fun connect(
        local: JsonObject,
        address: String,
        useProfiles: Boolean?,
        join: SyncJoin? = null,
        enrollment: (suspend (SyncRoute) -> Map<String, String>)? = null,
        expectedServer: String? = null,
        expectedAccount: String? = null,
        selected: SyncRoute? = null,
        review: ReviewIdentity = { IdentityChoice.Cancel },
    ): Boolean {
        require("creating" !in local && !tokens.hasTemporaryScope())
        val fence = auth.captureExpectedIdentity()
        val known = expectedServer?.let { local.book().server(it) } ?: local.book().objects("servers").singleOrNull { server ->
            server.rows("addresses").any { it.str("url") == address }
        }
        var route = selected ?: http.route(address, known, true, true, consent)
        val serverId = route.serverId
        require(expectedServer == null || expectedServer == serverId)
        val server = local.book().server(serverId)
        if (known == null && server != null) route = http.route(address, server, true, true, consent)
        val prior = expectedAccount?.let { server?.account(it) }
        val existing = expectedAccount?.let { local.value("accounts").value("$serverId/$it") }
        if (route.presented != null && server?.optional("tls_pin") == null && enrollment != null) throw SyncPinMismatch()
        val client = SyncSignIn(route, name)
        val capability = if (enrollment != null) client.enrollmentCapability(address, serverId) else null
        val headers = enrollment?.invoke(route).orEmpty()
        val signIn = join == null && enrollment == null
        val savedAlias = existing?.optional("alias")?.takeIf { signIn && "device_failed" !in existing }
        val alias = savedAlias ?: random(16).b64()
        val device = vault.signingKey(alias, savedAlias == null)
        val person = when {
            signIn && savedAlias != null -> null
            signIn && prior?.optional("person_key") != null -> prior.str("person_key").raw(32)
            signIn -> error("A fresh sign-in is required")
            else -> SyncKey.scalar()
        }
        val signer = person?.let(SyncKey::fromScalar)
        val session = try {
            client.authenticate(address, serverId, device, signer, join?.code, headers, expectedAccount,
                server?.optional("tls_pin"), enrollmentCapability = capability)
        } catch (failure: SyncProblem) {
            if (signIn && expectedAccount != null && failure.problem == "signature_invalid") {
                failedKey(local, serverId, expectedAccount, device = savedAlias != null)
            }
            throw failure
        }
        val key = "$serverId/${session.accountId}"
        val old = server?.account(session.accountId)
        val saved = emptyBody.set("alias", alias)
        val login = session.login
        if (login == null) {
            vault.write(local.with("accounts" to local.value("accounts").with(key to saved)))
            return false
        }
        if (route.endpoint.startsWith("http://") && session.tlsPin != null && server?.optional("tls_pin") == null) {
            val first = (server ?: emptyBody.set("server_id", serverId)).set("tls_pin", session.tlsPin)
            route = http.route(address, first, true, true, consent)
        }
        val serverName = server?.optional("name") ?: registry.entries.value.firstOrNull { it.url.removeSuffix("/") == address }?.displayName
            ?: address.substringAfter("://").substringBefore("/")
        val replace = if (old != null && !signIn) {
            profiles.forgetSession(serverId, session.accountId)
            val blocked = local.unverified(key)
            vault.write(blocked)
            try {
                val decision = old.replaceIdentity(serverName, login.user.username, session.createdAt, review)
                val refreshed = store.refresh(blocked)
                require(refreshed.book() == local.book() && refreshed["version"] == local["version"])
                val known = old.optional("person_public_key")?.raw(65)?.kid()
                require(session.personKeyId == signer?.kid || (!decision && session.personKeyId == known))
                decision
            } catch (failure: Exception) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    try {
                        route.request("$address/api/v2/auth/logout", "POST", emptyBody,
                            mapOf("Authorization" to "Bearer ${login.accessToken}"))
                    } catch (_: java.io.IOException) { /* Discard this session locally even if the server is offline. */ }
                }
                throw failure
            }
        } else false
        val edit = buildJsonObject {
            put("type", "account")
            put("server_id", serverId)
            put("account_id", session.accountId)
            put("at", local.book().joinStamp(serverId, session.accountId, System.currentTimeMillis()))
            old?.optional("added_at")?.let { put("join", it) }
            if (old != null && !signIn) put("reviewed", old.fingerprint())
            if (replace) put("replace", true)
            put("server_name", serverName)
            put("address", address)
            put("name", login.user.username)
            put("role", login.user.role)
            session.tlsPin?.let { put("tls_pin", it) }
            if (!route.reached) put("reported", true)
            if (session.pinned || route.presented != null) put("pinned", true)
            put("device_kid", device.kid)
            if (useProfiles == false && old?.containsKey("uses_profiles") != true) put("uses_profiles", false)
            session.createdAt?.let { put("account_created_at", it) }
            if (signer != null && session.personKeyId == signer.kid) put("person_key", requireNotNull(person).b64())
        }
        var updated = local.queue(local.book().fenceJoin(edit))
        val current = requireNotNull(updated.book().server(serverId))
        try {
            val connections = route.connections(current, login.accessToken)
            if (connections != null) updated = updated.queue(connections)
        } catch (e: SyncPinMismatch) {
            throw e
        } catch (_: java.io.IOException) {
            // The authenticated session already succeeded. Discovery can retry on foreground.
        }
        // Save the enrolled device before crossing the app's account boundary.
        val pending = updated.with("accounts" to updated.value("accounts").with(key to saved))
        vault.write(pending)
        rememberPin(requireNotNull(pending.book().server(serverId)), route)
        val savedServerId = if (selected != null) registry.entries.value.singleOrNull {
            it.verifiedServerId == serverId && it.url.removeSuffix("/") != address &&
                server?.rows("addresses")?.any { row -> row.str("url") == it.url.removeSuffix("/") } == true
        }?.id else null
        val committed = requireNotNull(auth.commitSyncSession(address, serverName, login.accessToken, login.refreshToken,
            login.expiresIn, fence, serverId, login.user, savedServerId))
        lastSignIn = SyncAccount(serverId, session.accountId, serverName, login.user.username)
        val registered = requireNotNull(current.account(session.accountId))
        val row = saved.set("join", registered.str("added_at")).set("server", committed.serverId)
            .set("account", committed.accountId).let { owner ->
            tokens.savedLoginId(committed.serverId, committed.accountId)?.let { owner.set("login", it) } ?: owner
        }
        val next = pending.with("accounts" to pending.value("accounts").with(key to row))
        vault.write(next)
        try {
            store.refresh(next)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The sign-in succeeded. A retry must send the saved edit, never redeem the code a second time.
        }
        return true
    }

    private val transfer = SyncTransfer(vault, http, store, name)

    suspend fun prepareDevice(link: String) = transfer.prepare(link)

    suspend fun sendDevice(request: DevicePairRequest) = run { transfer.send(store.refresh(it), request) }

    suspend fun receiveDevice(selected: Set<SyncAccount>? = null, advertise: (String?) -> Unit) = run { show(transfer.receive(it, selected, advertise)) }

    private val sender = SyncTvSender(http, registry, approver)

    suspend fun prepareTv(link: String) = sender.start(link)

    suspend fun pairTv(request: TvPairingRequest, choices: List<CompanionPairingDestination>) {
        var failed = false
        try {
            pairTv(request, choices, { _, _ -> true }) { _, error -> if (error != null) failed = true }
            check(!failed)
        } catch (e: Exception) {
            e.pairDiagnostic()
            throw e
        } finally {
            request.disconnect()
        }
    }

    internal suspend fun pairTv(
        request: TvPairingRequest,
        choices: List<CompanionPairingDestination>,
        confirm: suspend (CompanionPairingDestination, JsonObject) -> Boolean,
        outcome: (CompanionPairingDestination, String?) -> Unit,
    ) = run {
        val local = store.refresh(it)
        var next = local
        sender.send(local, request, choices, { edit ->
            next = local.queue(edit).also(vault::write)
        }, confirm, outcome)
        show(store.refresh(next))
    }

    suspend fun tvAccounts(): List<CompanionPairingDestination> = pairingServers.snapshot().servers.flatMap { server ->
        server.approvableAccounts.map { CompanionPairingDestination(server, it) }
    }
}
