package org.siloserver.silo.common.sync

import android.content.Context
import android.os.Build
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
import org.siloserver.silo.common.pairing.CompanionAccountChoice
import org.siloserver.silo.common.pairing.CompanionPairingApproval
import org.siloserver.silo.common.pairing.CompanionSelectionMode
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.CompanionPairingServerSnapshot
import org.siloserver.silo.common.pairing.CompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.common.pairing.supportsTvPush
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

data class SyncAccount(val serverId: String, val accountId: String, val server: String, val name: String)
data class SyncDevice(val id: String, val name: String, val tv: Boolean, val app: Boolean = false,
    val memberships: List<String> = emptyList(), val inboxPending: Boolean = false, val sharedTv: Boolean = tv || inboxPending,
    val uncertainMemberships: List<String> = emptyList())
data class PhoneSyncState(
    val enabled: Boolean = false,
    val version: Long = 0,
    val recovery: String? = null,
    val recoveryPending: Boolean = false,
    val recoveryConfirmed: Boolean = false,
    val deletePending: Boolean = false,
    val unavailable: Boolean = false,
    val reviewAgain: Boolean = false,
    val logoutPending: Boolean = false,
    val signOuts: List<PendingSignOut> = emptyList(),
    val backupPending: Boolean = false,
    val hasProfiles: Boolean = false,
    val savedLogins: List<SavedSyncLogin> = emptyList(),
    val access: Map<SyncAccount, AccountAccess> = emptyMap(),
    val pending: Boolean = false,
    val unpublished: Boolean = false,
    val pendingTv: Boolean = false,
    val profileSharing: Map<SyncAccount, Boolean> = emptyMap(),
    val hasRecovery: Boolean = false,
    val hasPasskey: Boolean = false,
    val membership: Map<String, SyncMembershipStatus> = emptyMap(),
    val openerLost: Boolean = false,
    val canEnroll: Boolean = false,
    val unverified: List<SyncAccount> = emptyList(),
    val pendingProfiles: List<SyncAccount> = emptyList(),
    val admins: List<SyncAccount> = emptyList(),
    val invitations: List<TvInvitation> = emptyList(),
    val accounts: List<SyncAccount> = emptyList(),
    val devices: List<SyncDevice> = emptyList(),
    val currentDevice: String? = null,
    val pendingApps: List<String> = emptyList(),
    val pendingDevices: List<String> = emptyList(),
) {
    val deviceCount get() = devices.count { !it.app } + if (currentDevice == null) 0 else 1
    val needsAttention get() = pending || deletePending || recoveryPending || unavailable || unpublished ||
        backupPending || logoutPending || pendingTv || pendingApps.isNotEmpty() || signOuts.isNotEmpty() ||
        pendingProfiles.isNotEmpty() || pendingDevices.isNotEmpty()
}

/** A pairing link carries no intent. Only the authenticated hello identifies the requested action. */
class SyncPanelRequest internal constructor(
    val enrollment: EnrollmentLogin? = null,
    internal var coordinator: SyncEnrollmentCoordinator? = null,
    val join: SyncJoin? = null,
    val page: String? = null,
    val pairing: String? = null,
    val entry: SyncEntry = SyncEntry.Settings,
    val login: SavedSyncLogin? = null,
    val account: SyncAccount? = null,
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

class PhoneSync internal constructor(
    context: Context,
    private val registry: ServerRegistry,
    internal val tokens: TokenManager,
    private val auth: RegistryPairingAuthPort,
    private val pairingServers: CompanionPairingServerStore,
    private val approver: CompanionDeviceLoginApprover,
    private val identities: org.siloserver.silo.network.IdentityTransitionBarrier,
    internal val consent: org.siloserver.silo.network.CleartextOriginConsent,
    platform: SyncPlatform? = null,
    private val tablet: TvSync? = null,
    private val accountAuth: org.siloserver.silo.repository.AuthRepository? = null,
    internal val vault: RecordVault,
    internal val http: SyncTransport,
) {
    constructor(
        context: Context, registry: ServerRegistry, tokens: TokenManager, auth: RegistryPairingAuthPort,
        pairingServers: CompanionPairingServerStore, approver: CompanionDeviceLoginApprover,
        identities: org.siloserver.silo.network.IdentityTransitionBarrier,
        consent: org.siloserver.silo.network.CleartextOriginConsent, platform: SyncPlatform? = null,
        tablet: TvSync? = null, accountAuth: org.siloserver.silo.repository.AuthRepository? = null,
    ) : this(context, registry, tokens, auth, pairingServers, approver, identities, consent, platform, tablet,
        accountAuth, SyncVault(context, "phone"), SyncHttp())

    private val lock = Mutex()

    private class VaultOperation : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<VaultOperation>
        val after = mutableListOf<suspend () -> Unit>()
    }

    private class Renewal(val scope: AuthScopeSnapshot, val login: String, val owner: JsonObject) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Renewal>
    }

    private suspend fun <T> serialized(block: suspend () -> T): T {
        val owner = VaultOperation()
        return lock.withLock(owner) {
            withContext(owner) {
                val outcome = runCatching { block() }
                val failure = outcome.exceptionOrNull()
                // A nested key recovery must not replace the snapshot that
                // the enclosing Sync operation is still editing.
                if (owner.after.isNotEmpty() && isActive && failure !is CancellationException) {
                    try {
                        for (update in owner.after) {
                            coroutineContext.ensureActive()
                            update()
                        }
                        show(load())
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (problem: Throwable) {
                        coroutineContext.ensureActive()
                        if (failure == null) throw problem
                        failure.addSuppressed(problem)
                    }
                }
                outcome.getOrThrow()
            }
        }
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanup = Channel<Unit>(Channel.CONFLATED)
    private var shared = emptySet<String>()
    private val name = Build.MODEL.orEmpty().ifBlank { "Android" }
    val services = SyncServices(context)
    internal val store = SyncStore(vault, http, name, platform = platform, capture = ::captureDeparture, settlePasskeys = ::retirePasskeyApprovals)
    internal val profiles = SyncProfiles(http, store, consent, ::session)
    private val result = MutableStateFlow(PhoneSyncState())
    val state = result.asStateFlow()
    var lastSignIn: SyncAccount? = null
        private set
    // Keep the fragment in memory for this panel only, outside saved navigation state.
    private val panel = MutableStateFlow<SyncPanelRequest?>(null)
    val panelRequest = panel.asStateFlow()
    private val approvalLock = Any()
    private var activeApproval: PasskeyApprovalSession? = null

    internal fun clearPasskeyApproval() {
        val previous = synchronized(approvalLock) {
            activeApproval.also { activeApproval = null }
        }
        previous?.close()
    }

    internal fun installOrClosePasskeyApproval(session: PasskeyApprovalSession, liveState: JsonObject) {
        if (!session.hasPendingTargets(liveState)) {
            session.close()
            clearPasskeyApproval()
            return
        }
        val previous = synchronized(approvalLock) {
            activeApproval.also { activeApproval = session }
        }
        if (previous !== session) previous?.close()
    }

    internal fun currentPasskeyApproval(): PasskeyApprovalSession? = synchronized(approvalLock) {
        val session = activeApproval ?: return null
        if (!session.isActive()) {
            activeApproval = null
            return null
        }
        session
    }

    init {
        startCleanup()
    }

    // A named owner keeps the coroutine class distinct from D8's numbered lambdas.
    private fun startCleanup() {
        background.launch {
            for (signal in cleanup) {
                try {
                    serialized {
                        val state = load()
                        if (state.rows("edits").isEmpty()) finishRemovals(state) else drainDepartures(retirePasskeyApprovals(state))
                        show(load())
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // The journal is retried on the next foreground.
                }
            }
        }
    }

    fun receiveLink(url: String) {
        panel.value = SyncPanelRequest.fromLink(url, services.page)
    }

    fun showPanel(entry: SyncEntry = SyncEntry.Settings, login: SavedSyncLogin? = null, account: SyncAccount? = null) {
        panel.value = SyncPanelRequest(entry = entry, login = login, account = account)
    }

    fun offerEnrollment() {
        if (!state.value.enabled && state.value.canEnroll && state.value.savedLogins.isNotEmpty()) {
            panel.compareAndSet(null, SyncPanelRequest(entry = SyncEntry.Enroll))
        }
    }

    /** Retain the login reviewed on the offer through the enrollment and PIN checks. */
    fun showLoginOffer(review: SyncLoginReview, login: SavedSyncLogin, enabled: Boolean) {
        if (login.localId != review.target.account || state.value.enabled != enabled) return
        panel.compareAndSet(null, SyncPanelRequest(enrollment = review.target, login = login,
            entry = if (enabled) SyncEntry.Accounts else SyncEntry.Enroll))
    }

    fun hidePanel() {
        clearPasskeyApproval()
        panel.value = null
    }

    private val connectRequests = Channel<Unit>(Channel.CONFLATED)
    val connectServerRequests = connectRequests.receiveAsFlow()

    fun connectServer() {
        hidePanel()
        connectRequests.trySend(Unit)
    }

    private fun load(): JsonObject {
        val saved = vault.read()
        if (saved.isNotEmpty()) return saved.checkPhoneVaultState()
        val id = random(16).b64()
        return emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id)
            .with("doc" to initialList(id, name, stamp())).also(vault::write)
    }

    private fun show(local: JsonObject) {
        val doc = local.book()
        val accounts = doc.members()
        val rows = local.enrollmentRows(doc, registry.accounts.value, registry.entries.value, shared)
        val saved = rows.filter { it.eligible }.map { SavedSyncLogin(it.id, it.name, it.serverName) }
        val tvLogins = registry.accounts.value.mapNotNull { row ->
            val server = registry.entries.value.singleOrNull { it.id == row.serverId } ?: return@mapNotNull null
            val user = row.serverUserId ?: return@mapNotNull null
            SyncAccount(server.verifiedServerId ?: return@mapNotNull null, user, server.displayName,
                row.username?.takeIf { it.isNotBlank() } ?: user)
        }
        val unpublished = local.rows("edits").isNotEmpty() || "creating" in local || "retire_openers" in local
        val removing = local.rows("departures").isNotEmpty() || local.rows("device_removals").isNotEmpty() ||
            local.rows("passkey_retirements").isNotEmpty() || doc.pendingCleanup()
        val delivery = local.rows("invitations").any { "sent" !in it || "withdraw" in it }
        val outstanding = if (removing) doc.pagePending(local.rows("departures"), passkeyRetirements = local.rows("passkey_retirements")).map { it as JsonObject } else emptyList()
        fun labels(vararg kinds: String) = outstanding.filter { it.str("kind") in kinds }.mapNotNull {
            listOfNotNull(it.optional("account"), it.optional("server"), it.optional("name"))
                .joinToString(" · ").takeIf(String::isNotBlank)
        }
        result.value = PhoneSyncState(
            version = if ("record" in local) local.number("version") else 0,
            recovery = local.recoveryId(),
            recoveryPending = "pending_recovery" in local,
            recoveryConfirmed = "recovery_confirmed" in local,
            deletePending = "pending_delete" in local,
            unavailable = "unavailable" in local,
            reviewAgain = "review_again" in local,
            signOuts = local.pendingSignOuts(),
            logoutPending = removing,
            backupPending = "backup_pending" in local,
            access = accounts.mapNotNull { account ->
                val access = local.access(account) ?: return@mapNotNull null
                val savedId = local.value("accounts").value(account.key()).optional("account")
                if (access == AccountAccess.Connected && registry.accounts.value.none {
                    it.localAccountId == savedId && it.serverUserId == account.accountId && !it.needsSignIn
                }) return@mapNotNull null
                account to access
            }.toMap(),
            hasProfiles = doc.value("profiles").objects("items").isNotEmpty(),
            profileSharing = doc.profileSharing(accounts),
            unpublished = unpublished,
            pendingTv = delivery || outstanding.any { it.str("kind") == "notice" },
            savedLogins = saved,
            membership = rows.associate { it.id to it.status },
            enabled = "record" in local,
            openerLost = "opener_lost" in local,
            pending = removing || unpublished || delivery || SyncProfiles.pending(doc),
            invitations = local.invitations(),
            hasPasskey = doc.objects("openers").any { it.str("type") == "passkey" },
            hasRecovery = doc.objects("openers").any { it.str("type") == "recovery" },
            canEnroll = registry.activeAccount.value?.let { it.serverUserId != null && !it.needsSignIn && it.localAccountId !in shared } == true,
            unverified = accounts.filter { "unverified" in local.value("accounts").value("${it.serverId}/${it.accountId}") },
            pendingProfiles = (SyncProfiles.pendingProfiles(doc) + profiles.needsReview).distinct().filter { it in accounts },
            accounts = accounts,
            admins = accounts.filter { doc.server(it.serverId)?.account(it.accountId)?.optional("role") == "admin" },
            currentDevice = if ("record" in local) doc.member("devices", local.str("id"))?.optional("name") ?: name else null,
            devices = doc.objects("devices").filter { it.str("id") != local.str("id") }.map {
                val pending = local.tvRecoveryLabels(it)
                val access = local.tvAccess(it, doc, accounts, tvLogins)
                SyncDevice(it.str("id"), it.optional("name") ?: it.str("id"), "inbox" in it && pending.isEmpty(),
                    memberships = access.confirmed, uncertainMemberships = access.uncertain, inboxPending = pending.isNotEmpty(),
                    sharedTv = it.optional("kind") == "tv" || "inbox" in it || pending.isNotEmpty())
            } + doc.objects("apps").map { app ->
                val memberships = accounts.filter { account ->
                    account.serverId in app.stringList("servers") &&
                        ("account_id" !in app || account.accountId == app.str("account_id"))
                }
                SyncDevice(app.str("id"), app.optional("name") ?: app.str("id"), false, app = true,
                    memberships = memberships.map { "${it.name} · ${it.server}" })
            },
            pendingApps = labels("app"),
            pendingDevices = (labels("device", "inbox") + local.rows("device_removals").mapNotNull {
                doc.member("devices", it.str("id"))?.optional("name")
            }).distinct(),
        )
    }

    internal suspend fun <T> run(block: suspend (JsonObject) -> T): T = withContext(Dispatchers.IO) {
        serialized {
            shared = tablet?.profileOwners()?.keys.orEmpty()
            val local = load()
            try {
                block(local)
            } finally {
                val latest = load()
                show(latest)
                if (latest != local && (latest.book().pendingCleanup() || latest.rows("departures").isNotEmpty() ||
                        latest.rows("passkey_retirements").isNotEmpty())) {
                    cleanup.trySend(Unit)
                }
            }
        }
    }

    suspend fun acknowledgeLostOpener() = run { vault.write(JsonObject(it - "opener_lost")) }

    suspend fun reload() = run { show(it) }
    suspend fun refresh() = run {
        val current = try {
            finishRemovals(store.refresh(it))
        } catch (e: java.io.IOException) {
            drainDepartures(load())
            throw e
        }
        // Introducing a login commits a new active session. Never replace an
        // existing viewer during a foreground refresh or a playback resume.
        val connected = if (registry.activeAccount.value?.needsSignIn == false) current else introduceAccounts(current)
        show(profiles.refresh(refreshConnections(connected)))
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
                val route = http.selectRoute(server, session.first, false, consent, credentials = true)
                route.pinSighting(server)?.let { state = state.queue(it).also(vault::write) }
                val capability = try {
                    route.request(route.base + "/api/v2/auth/keys/capability").body
                } catch (e: SyncProblem) {
                    if (e.status != 404) throw e
                    null
                }
                require(capability == null || capability.str("server_id") == sid)
                val mode = if (capability?.supportsV2Keys() == true) "key" else "password"
                if (server.text("sign_in") != mode) {
                    state = state.queue(emptyBody.set("type", "sign_in").set("mode", mode).set("at", stamp())
                        .set("server_id", sid).set("join", server.text("added_at"))).also(vault::write)
                }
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
        return http.selectRoute(server, url, key, consent, credentials = true) to headers
    }

    internal suspend fun session(account: SyncAccount): Pair<String, Map<String, String>>? {
        if (tokens.hasTemporaryScope()) return null
        val generation = identities.generation.value
        val owner = vault.read().value("accounts").value(account.key())
        if ("unverified" in owner) return null
        val slot = owner.optional("account")
        val accounts = registry.accounts.value
        val server = verifiedEntry(registry.entries.value, accounts, account.serverId, account.accountId,
            null, slot) ?: return null
        val saved = accounts.singleOrNull {
            it.serverId == server.id && (slot == null || it.localAccountId == slot) &&
                !it.needsSignIn && it.serverUserId == account.accountId && it.localAccountId !in shared
        } ?: return null
        val login = tokens.savedLoginId(server.id, saved.localAccountId) ?: return null
        val scope = AuthScopeSnapshot.profileless(server.id, server.url, generation, saved.localAccountId)
        if (tokens.accessTokenExpiresWithin(scope, 60_000L)) {
            // Sync's raw requests bypass the app interceptor. This pinned account
            // read lets the normal refresh path rotate just this saved login.
            val result = withContext(Renewal(scope, login, owner)) { accountAuth?.getCurrentUser(scope) }
            currentCoroutineContext().ensureActive()
            val me = result as? ApiResult.Success ?: return null
            if (me.data.id != account.accountId || me.data.impersonation != null ||
                tokens.accessTokenExpiresWithin(scope, 0L)) return null
            if (vault.read().value("accounts").value(account.key()) != owner) return null
        }
        val token = tokens.getAccessTokenForScope(scope) ?: return null
        val active = tokens.snapshotCurrentScope()
        if (active?.credentialGenerationId != null || tokens.savedLoginId(server.id, saved.localAccountId) != login ||
            identities.generation.value != generation) return null
        if (registry.entries.value.none { it.id == server.id && it.url == server.url && it.verifiedServerId == account.serverId } ||
            registry.accounts.value.none { it.localAccountId == saved.localAccountId && it.serverId == server.id &&
                it.serverUserId == account.accountId && !it.needsSignIn }) return null
        val profile = active?.takeIf { it.serverId == server.id && it.accountId == saved.localAccountId }
        return server.url.savedSyncAddress() to buildMap {
            put("Authorization", "Bearer $token")
            profile?.profileId?.let { put("X-Profile-Id", it) }
            profile?.profileToken?.let { put("X-Profile-Token", it) }
        }
    }

    internal suspend fun captureDeparture(job: JsonObject): JsonObject? {
        if (tokens.hasTemporaryScope()) return null
        val saved = job.value("saved")
        val sid = saved.str("server")
        val uid = saved.str("account")
        if (tokens.savedLoginId(sid, uid) != saved.str("login")) return null
        val server = registry.entries.value.singleOrNull { it.id == sid && it.verifiedServerId == job.str("server_id") } ?: return null
        if (registry.accounts.value.none { it.serverId == sid && it.localAccountId == uid &&
                it.serverUserId == job.str("account_id") && uid !in shared }) return null
        val scope = org.siloserver.silo.network.AuthScopeSnapshot.profileless(sid, server.url, identities.generation.value, uid)
        val token = tokens.getAccessTokenForScope(scope) ?: return null
        val refresh = tokens.getRefreshTokenForScope(scope)
        if (tokens.savedLoginId(sid, uid) != saved.str("login")) return null
        val result = job.set("address", server.url.savedSyncAddress()).set("auth", "Bearer $token")
        val withRefresh = if (refresh == null) result else result.set("refresh", refresh)
        if ("credential" !in job) return withRefresh
        val active = tokens.snapshotCurrentScope()?.takeIf {
            it.credentialGenerationId == null && it.serverId == sid && it.accountId == uid
        } ?: return withRefresh
        var withProfile = withRefresh
        active.profileId?.let { withProfile = withProfile.set("profile_id", it) }
        active.profileToken?.let { withProfile = withProfile.set("profile_token", it) }
        return withProfile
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
    suspend fun revokeRecovery(expected: String?) = run { show(store.recovery(it, null, null, expected)) }
    suspend fun retryBackup() = run { show(store.retryBackup(it)) }
    suspend fun clearNotice() = run { vault.write(JsonObject(it - "review_again" - "recovery_confirmed")) }
    suspend fun turnOff() = run {
        clearPasskeyApproval()
        store.turnOff(it)
    }
    suspend fun invite(device: SyncDevice, account: SyncAccount) = run {
        show(inviteTv(store.refresh(it), device.id, account))
    }
    suspend fun remove(account: SyncAccount) = run { show(removeAccount(it, account)) }
    suspend fun remove(device: SyncDevice) = run {
        val local = it
        show(if (device.app) removeApp(local, device.id) else removeDevice(
            local.dropRow("tv_receipts", device.id).dropRow("pending_tv_inboxes", device.id), device.id,
        ))
    }

    private var reviewedKit: Pair<String, String?>? = null
    suspend fun prepareRecovery(protected: Boolean): String = run {
        val code = SyncKit.create(it.str("store"), it.str("record"), protected = protected).item
        reviewedKit = code.encodeToByteArray().hash().b64() to it.recoveryId()
        code
    }

    suspend fun saveRecovery(code: String, password: String?) = run {
        val review = requireNotNull(reviewedKit)
        require(review.first == code.encodeToByteArray().hash().b64())
        show(store.recovery(it, SyncKit.parse(code), password, review.second))
        reviewedKit = null
    }

    suspend fun restore(code: String, password: String?, selected: Set<SyncAccount>? = null) = run {
        clearPasskeyApproval()
        show(introduceAccounts(store.restore(it, SyncKit.parseRecovery(code), password, selected)))
    }

    suspend fun delete(expectedVersion: Long) = run {
        clearPasskeyApproval()
        show(store.delete(it, expectedVersion))
    }

    private suspend fun beforeJoin(local: JsonObject): JsonObject = try {
        store.refresh(local)
    } catch (failure: java.io.IOException) {
        if (failure is SyncProblem && failure.status < 500) throw failure
        // A reachable server can still be joined while its Sync store is offline.
        vault.read()
    }

    // Capture the authenticated identity under the same lock as redemption. A later
    // sign-in must never become the target of the invitation's profile review.
    suspend fun join(join: SyncJoin, review: ReviewIdentity = { IdentityChoice.Cancel }): SyncAccount? = run { local ->
        if (connect(beforeJoin(local), join.address, join = join, review = review)) {
            checkNotNull(lastSignIn)
        } else null
    }

    inner class EnrollmentRenewal internal constructor(
        val target: EnrollmentLogin,
        private val restore: suspend () -> Unit,
    ) {
        suspend fun cancel() = withContext(NonCancellable) { restore() }
        fun abandon() { background.launch { cancel() } }
    }

    private val renewal = Channel<EnrollmentRenewal>(Channel.RENDEZVOUS, onUndeliveredElement = { visit ->
        visit.abandon()
    })
    val enrollmentRenewals = renewal.receiveAsFlow()

    suspend fun enrollmentLogin(accountId: String? = registry.activeAccountId.value): EnrollmentLogin {
        require(!tokens.hasTemporaryScope())
        val account = registry.accounts.value.single { it.localAccountId == accountId }
        require(account.localAccountId !in tablet?.profileOwners()?.keys.orEmpty())
        val server = registry.entries.value.single { it.id == account.serverId }
        require(account.serverId == server.id && !account.needsSignIn)
        val user = requireNotNull(account.serverUserId)
        return EnrollmentLogin(server.id, account.localAccountId, user, server.verifiedServerId,
            requireNotNull(tokens.savedLoginId(server.id, account.localAccountId)), account.username ?: user, server.displayName,
            origin = server.url.savedSyncAddress())
    }

    suspend fun renewEnrollment(target: EnrollmentLogin, enableSync: Boolean = false, coordinator: SyncEnrollmentCoordinator? = null) {
        require(target.matches(enrollmentLogin(target.account)))
        openRenewal(target.forRenewal(enableSync, coordinator), target.account)
    }

    private suspend fun openRenewal(target: EnrollmentLogin, accountId: String?) {
        val restore = (registry as AndroidServerRegistry).selectForSignIn(target.server, accountId)
        val visit = EnrollmentRenewal(target) {
            restore()
            tokens.getCurrentAccountId() // Synchronize the encrypted cache before revealing the previous screen.
            target.resume?.let { session ->
                panel.compareAndSet(null, SyncPanelRequest(coordinator = session, entry = SyncEntry.Enroll))
            }
        }
        try {
            require(tokens.getCurrentAccountId() == accountId && !tokens.hasTemporaryScope())
            accountAuth?.refreshServerContractWithFallback(target.server)
            require(registry.activeServerId.value == target.server && registry.activeAccountId.value == accountId)
            if (target.restored == null) require(target.matches(enrollmentLogin()))
        } catch (failure: Throwable) {
            visit.cancel()
            throw failure
        }
        val request = panel.value
        renewal.send(visit)
        panel.compareAndSet(request, null)
    }

    suspend fun resumeEnrollment(target: EnrollmentLogin) {
        val current = try {
            enrollmentLogin()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        if (target.restored != null) {
            if (current.server == target.server && current.user == target.user &&
                (target.account.isEmpty() || current.account == target.account) && current.verifiedServer == target.verifiedServer) {
                run { saved ->
                    val member = target.restored
                    val server = saved.book().server(member.serverId) ?: return@run
                    val row = server.account(member.accountId) ?: return@run
                    if (row.joinAt() != target.restoredJoin) return@run
                    // A regular login supplies no person-key proof. Ask before linking it.
                    val request = if (server.text("sign_in") == "password") {
                        current.forRestoredAccount(member, row.joinAt())
                    } else current
                    panel.compareAndSet(null, SyncPanelRequest(enrollment = request))
                }
            }
            return
        }
        if (target.matches(current, renewed = true)) {
            try {
                target.resume?.resumed(target, current)
            } catch (_: SyncReviewChanged) {
                return
            }
            panel.compareAndSet(null, SyncPanelRequest(enrollment = current, coordinator = target.resume,
                entry = if (target.enableSync) SyncEntry.Enroll else SyncEntry.Accounts))
        }
    }

    suspend fun confirmRestoredLogin(target: EnrollmentLogin) = run { local ->
        val account = requireNotNull(target.restored)
        val state = beforeJoin(local)
        val server = requireNotNull(state.book().server(account.serverId))
        val row = requireNotNull(server.account(account.accountId))
        if (row.joinAt() != target.restoredJoin || server.text("sign_in") != "password") throw SyncReviewChanged()
        require(target.matches(enrollmentLogin()) && target.user == account.accountId && target.verifiedServer == account.serverId)
        val scope = requireNotNull(tokens.snapshotCurrentScope())
        require(scope.accountId == target.account && scope.serverId == target.server)
        val route = http.selectRoute(server, scope.serverUrl.savedSyncAddress(), true, consent, credentials = true)
        val bearer = mapOf("Authorization" to "Bearer ${requireNotNull(tokens.getAccessTokenForScope(scope))}")
        val me = route.request(route.base + "/api/v2/account/me", headers = bearer).body
        require(me.str("id") == account.accountId && (me["impersonation"] == null || me["impersonation"] == kotlinx.serialization.json.JsonNull) && target.matches(enrollmentLogin()))
        val owner = emptyBody.set("server", target.server).set("account", target.account)
            .set("join", row.joinAt()).set("login", requireNotNull(tokens.savedLoginId(target.server, target.account)))
        vault.write(state.with("accounts" to state.value("accounts").with(account.key() to owner))
            .accessStatus(account, AccountAccess.Connected))
    }

    suspend fun prepareEnrollment(request: SyncPanelRequest): SyncEnrollmentCoordinator = run { local ->
        request.coordinator?.let { return@run it }
        val doc = local.book()
        val list = EnrollmentList(local.str("id"), services.store, local.optional("record"))
        list.check(local, services.store)
        if (tokens.hasTemporaryScope()) throw SyncReviewChanged()
        val target = request.login?.localId ?: request.enrollment?.account
        val rows = local.enrollmentRows(doc, registry.accounts.value, registry.entries.value, shared)
            .filter { target == null || it.id == target }.orderedForEnrollment(registry.activeAccountId.value)
        val logins = mutableMapOf<String, EnrollmentLogin>()
        for (row in rows.filter { it.eligible }) {
            val login = enrollmentLogin(row.id)
            if (!row.matches(login) || request.enrollment?.matches(login) == false) throw SyncReviewChanged()
            logins[row.id] = login
        }
        if (target != null && (target !in logins || request.login?.let { saved ->
                rows.single().let { saved.name != it.name || saved.server != it.serverName }
            } == true)) throw SyncReviewChanged()
        if (request.login != null && (request.entry == SyncEntry.Accounts) != ("record" in local)) throw SyncReviewChanged()
        SyncEnrollmentCoordinator(rows, logins, "record" in local, doc.members().isNotEmpty(), EnrollmentActions(
            enroll = { login, profile, pin, conflict, review ->
                enrollMember(list, login, profile, pin, conflict, review)
            },
            enable = { activateEnrollment(list) },
            enabled = { list.record != null },
            profiles = { member, share, retry, pin -> enrollProfiles(member, share, retry, pin) },
            committed = { id -> list.lastCommitted?.takeIf { it.login.account == id } },
        )).also { request.coordinator = it }
    }

    private suspend fun activateEnrollment(list: EnrollmentList) = run { local ->
        list.check(local, services.store)
        if (local.book().members().isEmpty()) throw SyncReviewChanged()
        try {
            val reconciled = if ("creating" in local) store.refresh(local) else local
            if ("record" !in reconciled) store.create(reconciled)
        } finally {
            // Creation can commit before Android cancels an optional transfer backup.
            list.record = load().optional("record")
        }
    }

    suspend fun renewEnrollment(coordinator: SyncEnrollmentCoordinator, row: EnrollmentRow) {
        renewEnrollment(coordinator.renewal(row), !coordinator.initiallyEnabled, coordinator)
    }

    private suspend fun enrollMember(
        list: EnrollmentList, target: EnrollmentLogin, pinProfile: String?, pin: String?,
        conflict: EnrollmentConflict?, review: ReviewIdentity,
    ) = run { local ->
        list.check(local, services.store)
        val state = beforeJoin(local)
        list.check(state, services.store)
        val active = tokens.snapshotCurrentScope()
        requireCurrentLogin(target)
        val server = registry.entries.value.single { it.id == target.server }
        val scope = active?.takeIf { it.serverId == target.server && it.accountId == target.account }
            ?: AuthScopeSnapshot.profileless(server.id, server.url, identities.generation.value, target.account)
        if (scope.serverUrl != server.url) throw SyncReviewChanged()
        val attempt = EnrollmentAttempt(target, scope, pinProfile, pin, conflict)
        connect(state, server.url.savedSyncAddress(), review = review,
            expectedServer = target.verifiedServer, expectedAccount = target.user, enrollment = attempt)
        withContext(NonCancellable) {
            val latest = load()
            list.check(latest, services.store)
            val login = enrollmentLogin(target.account)
            if (!target.matches(login)) throw SyncReviewChanged()
            val doc = latest.book()
            val account = doc.members().singleOrNull { it.serverId == login.verifiedServer && it.accountId == login.user }
                ?: throw SyncReviewChanged()
            val join = requireNotNull(doc.server(account.serverId)?.account(account.accountId)).joinAt()
            EnrollmentMember(account, login, join, list).also {
                verifyMember(it)
                list.lastCommitted = it
            }
        }
    }

    suspend fun retryRestoration(account: SyncAccount) = run { state ->
        val local = beforeJoin(state)
        if (account !in local.book().members()) throw SyncReviewChanged()
        val retained = currentPasskeyApproval()
        val result = try {
            attemptAccount(local, account, retained)
        } catch (cancel: CancellationException) {
            if (retained != null) clearPasskeyApproval()
            throw cancel
        }
        val latest = if (result != AccountAccess.Connected) {
            load().accessStatus(account, result).also(vault::write)
        } else {
            load()
        }
        if (retained != null && !retained.hasPendingTargets(latest)) {
            clearPasskeyApproval()
        }
        result
    }

    suspend fun signIn(account: SyncAccount): Boolean {
        val result = retryRestoration(account)
        return when (result) {
            AccountAccess.Connected -> true
            AccountAccess.Approval -> false
            AccountAccess.ChangedKey -> throw SyncPinMismatch()
            else -> throw java.io.IOException()
        }
    }

    suspend fun signInOnServer(account: SyncAccount) = run { local ->
        val state = beforeJoin(local)
        val server = requireNotNull(state.book().server(account.serverId))
        val membership = requireNotNull(server.account(account.accountId))
        val route = http.selectRoute(server, null, key = true, consent)
        val known = verifiedEntry(registry.entries.value, registry.accounts.value, account.serverId, account.accountId, route.base)
        require(registry.entries.value.none { it.url == route.base && it.verifiedServerId != null && it.verifiedServerId != route.serverId })
        val id = known?.id ?: registry.addOrUpdate(route.base, account.server)
        if (known == null) registry.setVerifiedServerId(id, account.serverId)
        val saved = registry.accounts.value.singleOrNull { it.serverId == id && it.serverUserId == account.accountId }
        require(saved?.localAccountId !in shared && !tokens.hasTemporaryScope())
        openRenewal(EnrollmentLogin(id, saved?.localAccountId.orEmpty(), account.accountId, account.serverId,
            "", account.name, account.server, restored = account, restoredJoin = membership.joinAt()),
            saved?.takeUnless { it.needsSignIn }?.localAccountId)
    }

    private suspend fun readMatch(local: JsonObject): MatchPlan {
        local.requirePublishedList()
        // Even a 304 must come from the store during this review. Never fall back to the cache.
        val fresh = store.refresh(local)
        val generation = identities.generation.value
        if (tokens.hasTemporaryScope()) throw SyncReviewChanged()
        val accounts = registry.accounts.value
        val entries = registry.entries.value
        val active = registry.activeAccountId.value
        val owners = tablet?.profileOwners().orEmpty()
        val saved = accounts.sortedBy { it.localAccountId }.map { row ->
            val server = entries.singleOrNull { it.id == row.serverId } ?: throw SyncReviewChanged()
            val login = tokens.savedLoginId(row.serverId, row.localAccountId)
            val owner = owners[row.localAccountId]
            if (owner != null && owner.loginId != login) throw SyncReviewChanged()
            MatchLogin(row.serverId, row.localAccountId, server.verifiedServerId, row.serverUserId,
                row.username?.takeIf { it.isNotBlank() } ?: row.serverUserId.orEmpty(),
                server.url.savedSyncAddress(), login, row.needsSignIn,
                owner != null || (row.needsSignIn && tablet?.requiresPairing(row) == true))
        }
        if (identities.generation.value != generation || registry.accounts.value != accounts ||
            registry.entries.value != entries || registry.activeAccountId.value != active ||
            owners != tablet?.profileOwners().orEmpty() || tokens.hasTemporaryScope()) throw SyncReviewChanged()
        return fresh.deviceMatch(saved, active)
    }

    suspend fun readDeviceMatch() = run { SyncDeviceMatch(readMatch(it)) }

    suspend fun restoreForMatch(review: SyncDeviceMatch) = run { local ->
        val plan = review.plan
        plan.requireCurrent(readMatch(local))
        if (plan.add.isEmpty()) throw SyncReviewChanged()
        val staged = plan.add.entries.fold(load()) { state, (member, status) -> state.accessStatus(member, status) }
        vault.write(staged)
        val previous = lastSignIn
        val restored = introduceAccounts(staged, plan.add.keys)
        if (plan.active != null && registry.activeAccountId.value == plan.active) lastSignIn = previous
        // Introductions can publish device keys. Compare the accepted record again before allowing removal.
        store.refresh(restored)
        Unit
    }

    suspend fun removeForMatch(
        review: SyncDeviceMatch,
        switch: suspend (server: String, slot: String) -> Unit,
        signOut: ReviewedSignOut,
    ) = run {
        review.plan.removeExtras(
            read = { readMatch(load()) },
            switch = { server, slot ->
                try {
                    switch(server, slot)
                } finally {
                    if (registry.activeAccountId.value == slot) {
                        lastSignIn = review.plan.keep.entries.single { it.value.slot == slot }.key
                    }
                }
            },
            signOut = signOut,
        )
    }

    internal suspend fun introduceAccounts(
        initial: JsonObject,
        selected: Set<SyncAccount>? = null,
        passkeyApproval: PasskeyApprovalSession? = null,
        includeApproval: Boolean = false,
    ): JsonObject {
        val previous = registry.activeAccount.value?.takeUnless { it.needsSignIn }
        val connected = mutableListOf<org.siloserver.silo.model.server.AccountEntry>()
        val eligible = if (passkeyApproval != null && includeApproval) {
            setOf(AccountAccess.Waiting, AccountAccess.Offline, AccountAccess.Approval)
        } else {
            setOf(AccountAccess.Waiting, AccountAccess.Offline)
        }
        for (account in initial.book().members()) {
            if (selected != null && account !in selected) continue
            val local = load()
            if (local.access(account) !in eligible) continue
            val result = withTimeoutOrNull(20_000) { attemptAccount(local, account, passkeyApproval) }
                ?: load().access(account)?.takeIf { it == AccountAccess.Connected }
                ?: AccountAccess.Offline
            if (result == AccountAccess.Connected) {
                val owner = load().value("accounts").value(account.key())
                registry.activeAccount.value?.takeIf {
                    it.serverId == owner.optional("server") && it.localAccountId == owner.optional("account")
                }?.let(connected::add)
            } else {
                vault.write(load().accessStatus(account, result))
            }
            show(load())
        }
        val preferred = restoreSelection(previous, connected, registry.activeAccount.value, registry.accounts.value)
        if (preferred != null && !tokens.hasTemporaryScope() &&
            tokens.savedLoginId(preferred.serverId, preferred.localAccountId) != null) {
            accountAuth?.switchToAccount(preferred.serverId, preferred.localAccountId)
        }
        // Flush the journal once, after all selections settle. Always read the
        // latest vault under its lock, including edits made while we waited.
        if (connected.isNotEmpty() && selected == null) background.launch {
            try {
                this@PhoneSync.run { store.refresh(it) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The next foreground refresh retries the durable edits.
            }
        }
        return load()
    }

    internal suspend fun attemptAccount(local: JsonObject, account: SyncAccount, passkeyApproval: PasskeyApprovalSession? = null): AccountAccess {
        val server = requireNotNull(local.book().server(account.serverId))
        val row = requireNotNull(server.account(account.accountId))
        val entry = verifiedEntry(registry.entries.value, registry.accounts.value, account.serverId, account.accountId, null)
        val existing = local.value("accounts").value(account.key())
        val status = try {
            val sharedLogin = registry.accounts.value.any { it.localAccountId in shared && it.serverId == entry?.id &&
                it.serverUserId == account.accountId }
            val alias = local.signInAlias(account.key(), row.joinAt())
            if (sharedLogin || "unverified" in existing || alias == null && "person_key" !in row) AccountAccess.SignIn
            else {
                val introduce = alias == null
                val route = http.selectRoute(server, entry?.url?.savedSyncAddress(), key = introduce, consent)
                val capability = route.request(route.base + "/api/v2/auth/keys/capability").body
                require(capability.str("server_id") == account.serverId)
                val available = capability.supportsV2Keys()
                val mode = if (available) "key" else "password"
                val next = if (server.text("sign_in") == mode) local else local.queue(emptyBody.set("type", "sign_in")
                    .set("mode", mode).set("at", stamp()).set("server_id", account.serverId)
                    .set("join", server.text("added_at"))).also(vault::write)
                if (!available) AccountAccess.SignIn
                else if (connect(next, route.base, expectedServer = account.serverId,
                        expectedAccount = account.accountId, selected = route,
                        passkeyApproval = passkeyApproval)) AccountAccess.Connected
                else AccountAccess.Approval
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SyncPinMismatch) {
            AccountAccess.ChangedKey
        } catch (e: SyncProblem) {
            if (e.status == 429 || e.status >= 500) AccountAccess.Offline else AccountAccess.SignIn
        } catch (_: java.io.IOException) {
            AccountAccess.Offline
        } catch (_: Exception) {
            AccountAccess.SignIn
        }
        return status
    }

    /** Reuse the device key only for the local login that enrolled it. The interceptor owns the fenced token write. */
    suspend fun recoverExpiredLogin(scope: org.siloserver.silo.network.AuthScopeSnapshot):
        org.siloserver.silo.model.auth.RefreshResponse? = withContext(Dispatchers.IO) {
        if (scope.credentialGenerationId != null || tokens.hasTemporaryScope()) return@withContext null
        val accountId = scope.accountId ?: return@withContext null
        val sid = registry.entries.value.singleOrNull { it.id == scope.serverId }?.verifiedServerId ?: return@withContext null
        val uid = registry.accounts.value.singleOrNull { it.serverId == scope.serverId && it.localAccountId == accountId }
            ?.serverUserId ?: return@withContext null
        // Only our own pinned request may borrow this operation's vault lock.
        // Other callers can hold the interceptor's refresh mutex, so never wait here.
        val renewal = coroutineContext[Renewal]?.takeIf { it.scope === scope }
        val operation = coroutineContext[VaultOperation]?.takeIf { renewal != null && lock.holdsLock(it) }
        if (operation == null && !lock.tryLock()) throw java.io.IOException()
        try {
            val initial = vault.read()
            val saved = initial.value("accounts").value("$sid/$uid")
            if (renewal != null && (saved != renewal.owner || saved.optional("login") != renewal.login ||
                    identities.generation.value != scope.identityGeneration)) return@withContext null
            if ("unverified" in saved || "device_failed" in saved || saved.optional("server") != scope.serverId || saved.optional("account") != accountId ||
                "alias" !in saved || saved.optional("login") == null || saved.optional("login") != tokens.savedLoginId(scope.serverId, accountId)
            ) return@withContext null
            val local = if (operation == null) beforeJoin(initial) else initial
            if (local.value("accounts").value("$sid/$uid") != saved) return@withContext null
            if (local != initial && (local.book().pendingCleanup() || local.rows("departures").isNotEmpty())) cleanup.trySend(Unit)
            val doc = local.book()
            val server = doc.server(sid) ?: return@withContext null
            val member = server.account(uid) ?: return@withContext null
            if (saved.optional("join")?.let { it != member.joinAt() } == true) return@withContext null
            val device = vault.signingKey(saved.str("alias"), false)
            val session = try {
                if (doc.publicDevice(local.str("id")).rows("keys").none { it.accountKey() == "$sid/$uid" && it.str("kid") == device.kid })
                    return@withContext null
                val route = http.selectRoute(server, scope.serverUrl.savedSyncAddress(), false, consent)
                route.pinSighting(server)?.let { edit ->
                    if (operation == null) vault.write(local.queue(edit))
                    else operation.after += {
                        val latest = vault.read()
                        if (latest.book().server(sid) == server) vault.write(latest.queue(edit))
                    }
                }
                SyncSignIn(route, name).authenticate(route.base, sid, device, null,
                    expectedAccount = uid, expectedPin = server.optional("tls_pin"))
            } finally {
                device.destroy()
            }
            val login = session.login ?: return@withContext null
            currentCoroutineContext().ensureActive()
            if (saved.str("login") != tokens.savedLoginId(scope.serverId, accountId) || tokens.hasTemporaryScope() ||
                identities.generation.value != scope.identityGeneration ||
                registry.entries.value.none { it.id == scope.serverId && it.verifiedServerId == sid && it.url == scope.serverUrl } ||
                registry.accounts.value.none { it.serverId == scope.serverId && it.localAccountId == accountId &&
                    it.serverUserId == uid && !it.needsSignIn }) return@withContext null
            org.siloserver.silo.model.auth.RefreshResponse(login.accessToken, login.refreshToken, login.expiresIn)
        } catch (e: SyncProblem) {
            if (e.problem == "signature_invalid") {
                if (operation == null) failedKey(vault.read(), sid, uid, device = true)
                else operation.after += {
                    val latest = vault.read()
                    if (renewal != null && latest.value("accounts").value("$sid/$uid") == renewal.owner &&
                        identities.generation.value == scope.identityGeneration &&
                        tokens.savedLoginId(scope.serverId, accountId) == renewal.login) {
                        failedKey(latest, sid, uid, device = true)
                    }
                }
            }
            if (e.status >= 500 || e.status == 429) throw e
            null
        } finally {
            if (operation == null) lock.unlock()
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
            vault.write(current.with("accounts" to accounts.with(key to saved),
                "pending_aliases" to JsonObject(current.value("pending_aliases") - key)))
        } else {
            profiles.forgetSession(sid, uid)
            vault.write(current.unverified(key))
        }
    }

    private suspend fun savePasswordMembership(
        local: JsonObject, route: SyncRoute, attempt: EnrollmentAttempt, review: ReviewIdentity,
    ) {
        val target = attempt.target
        val token = tokens.getAccessTokenForScope(attempt.scope) ?: throw EnrollmentRefused(true)
        val me = route.request(route.base + "/api/v2/account/me", headers = mapOf("Authorization" to "Bearer $token")).body
        if (me.str("id") != target.user || me["impersonation"]?.let { it != kotlinx.serialization.json.JsonNull } == true) {
            throw SyncReviewChanged()
        }
        val key = route.serverId + "/" + target.user
        val doc = local.book()
        val server = doc.server(route.serverId)
        val old = server?.account(target.user)
        val user = me.optional("username") ?: target.name
        val created = me.optional("account_created_at")
        val replace = old != null && old.replaceIdentity(target.serverName, user, created, review)
        val edit = buildJsonObject {
            put("type", "account")
            put("password", true)
            put("server_id", route.serverId)
            put("account_id", target.user)
            put("server_name", target.serverName)
            put("name", user)
            put("address", route.base)
            put("at", doc.joinStamp(route.serverId, target.user, System.currentTimeMillis()))
            if (!route.reached) put("reported", true)
            server?.optional("tls_pin")?.let { put("tls_pin", it) }
            created?.let { put("account_created_at", it) }
            me.optional("role")?.let { put("role", it) }
            old?.let { put("join", it.joinAt()); put("reviewed", it.fingerprint()) }
            if (replace) put("replace", true)
        }
        val updated = local.queue(doc.fenceJoin(edit))
        val row = updated.book().server(route.serverId)?.account(target.user) ?: throw SyncReviewChanged()
        requireCurrentLogin(target)
        registry.setVerifiedServerId(target.server, route.serverId)
        val owner = emptyBody.set("join", row.joinAt()).set("login", target.login)
            .set("account", target.account).set("server", target.server)
        vault.write(updated.commitOwner(key, owner))
    }

    private suspend fun connect(
        initial: JsonObject,
        address: String,
        join: SyncJoin? = null,
        enrollment: EnrollmentAttempt? = null,
        expectedServer: String? = null,
        expectedAccount: String? = null,
        selected: SyncRoute? = null,
        review: ReviewIdentity = { IdentityChoice.Cancel },
        passkeyApproval: PasskeyApprovalSession? = null,
    ): Boolean {
        var local = initial
        require("creating" !in local && !tokens.hasTemporaryScope())
        val fence = auth.captureExpectedIdentity()
        val known = expectedServer?.let { local.book().server(it) } ?: local.book().objects("servers").singleOrNull { server ->
            server.rows("addresses").any { it.str("url") == address }
        }
        val reached = local.reachedForEnrollment(known, address, enrollment?.target?.login, join != null)
        var route = selected ?: http.route(address, known, reached, true, consent)
        val serverId = route.serverId
        require(registry.entries.value.none { entry -> entry.verifiedServerId != null && entry.verifiedServerId != serverId &&
            runCatching { entry.url.savedSyncAddress() }.getOrNull() == address })
        require(expectedServer == null || expectedServer == serverId)
        val server = local.book().server(serverId)
        if (known == null && server != null) {
            route = http.route(address, server, local.reachedForEnrollment(server, address, enrollment?.target?.login, join != null), true, consent)
        }
        val prior = expectedAccount?.let { server?.account(it) }
        if (enrollment != null && !route.permitsCredential(address, server?.optional("tls_pin"))) throw SyncPinMismatch()
        val client = SyncSignIn(route, name)
        val capability = if (enrollment != null) {
            try {
                client.enrollmentCapability(address, serverId)
            } catch (failure: EnrollmentRefused) {
                if (!failure.passwordOnly || enrollment.conflict != null) throw failure
                savePasswordMembership(local, route, enrollment, review)
                return true
            }
        } else null
        val headers = enrollment?.let { enrollmentHeaders(route, it) }.orEmpty()
        val signIn = join == null && enrollment == null
        val savedAlias = if (signIn && prior != null) local.signInAlias("$serverId/$expectedAccount", prior.joinAt()) else null
        val pendingAlias = signIn && prior != null && savedAlias != null && local.isPendingAlias("$serverId/$expectedAccount", prior.joinAt())
        val alias = savedAlias ?: random(16).b64()
        val person = when {
            enrollment != null -> enrollmentKey(route, headers, local, enrollment)
            signIn && savedAlias != null -> null
            signIn && prior?.optional("person_key") != null -> prior.str("person_key").raw(SIGNING_SEED_LENGTH)
            signIn -> error("A fresh sign-in is required")
            else -> SyncSigningKey.seed()
        }
        if (enrollment != null) {
            local = load()
            requireCurrentLogin(enrollment.target)
            if (enrollment.scope.identityGeneration != identities.generation.value) throw SyncReviewChanged()
        }
        val device = vault.signingKey(alias, savedAlias == null)
        val signer = person?.let(SyncSigningKey::fromSeed)
        val deviceKid = device.kid
        val signerKid = signer?.kid
        val personKeyId = signerKid ?: prior?.optional("person_public_key")?.raw(SIGNING_COMMITMENT_LENGTH)?.kid()
        val eligibleApproval = if (signIn && prior?.optional("role") == "admin" && (savedAlias == null || pendingAlias)) {
            passkeyApproval
        } else {
            null
        }
        val confirmedPersonKey: String?
        val session = try {
            val result = client.authenticate(
                address = address,
                serverId = serverId,
                device = device,
                person = signer,
                code = join?.code,
                headers = headers,
                expectedAccount = expectedAccount,
                expectedPin = server?.optional("tls_pin"),
                enrollmentCapability = capability,
                passkeyApproval = eligibleApproval,
                personKeyId = personKeyId,
                liveState = local,
                pendingKey = pendingAlias,
                onApprovalSuiteObserved = { sid, aid, pkid ->
                    local = load().rememberApprovalServer(sid, aid, pkid).also(vault::write)
                },
            )
            confirmedPersonKey = if (result.login != null && signerKid != null && result.personKeyId == signerKid) {
                requireNotNull(person).b64()
            } else null
            result
        } catch (failure: SyncProblem) {
            if (signIn && expectedAccount != null && failure.problem == "signature_invalid") {
                failedKey(local, serverId, expectedAccount, device = savedAlias != null)
            }
            throw failure
        } finally {
            person?.fill(0)
            device.destroy()
            signer?.destroy()
        }
        if (enrollment != null && session.personKeyId != signerKid) throw SyncReviewChanged()
        val key = "$serverId/${session.accountId}"
        val old = server?.account(session.accountId)
        val saved = emptyBody.set("alias", alias)
        val login = session.login
        if (login == null) {
            vault.write(local.stageAlias(key, alias, requireNotNull(old).joinAt()))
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
                val known = old.optional("person_public_key")?.raw(SIGNING_COMMITMENT_LENGTH)?.kid()
                require(session.personKeyId == signerKid || (!decision && session.personKeyId == known))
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
            old?.let { put("join", it.joinAt()) }
            if (old != null && !signIn) put("reviewed", old.fingerprint())
            if (replace) put("replace", true)
            put("server_name", serverName)
            put("address", address)
            put("name", login.user.username)
            put("role", login.user.role)
            session.tlsPin?.let { put("tls_pin", it) }
            if (!route.reached) put("reported", true)
            if (session.pinned || route.presented != null) put("pinned", true)
            put("device_kid", deviceKid)
            if (enrollment != null) {
                val pending = local.value("enrollment_keys").value(key)
                if (pending.optional("login") == enrollment.target.login && pending.optional("join") == old?.joinAt() &&
                    pending.optional("scalar") == confirmedPersonKey) {
                    pending.optional("held")?.let { put("retired", it) }
                }
            }
            session.createdAt?.let { put("account_created_at", it) }
            confirmedPersonKey?.let { put("person_key", it) }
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
        // Keep the existing owner and its list key together until the fenced auth commit succeeds.
        val registered = requireNotNull(current.account(session.accountId))
        if (enrollment != null) {
            // Enrolling an existing login must not activate that account, dismiss the
            // viewer's profile or invalidate the remaining rows in a batch.
            val target = enrollment.target
            val scope = enrollment.scope
            requireCurrentLogin(target)
            if (scope.identityGeneration != identities.generation.value) throw SyncReviewChanged()
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                tokens.saveTokensForScope(scope, login.accessToken, login.refreshToken, login.expiresIn)
                if (tokens.getRefreshTokenForScope(scope) != login.refreshToken) throw SyncReviewChanged()
                requireCurrentLogin(target)
                registry.setVerifiedServerId(target.server, serverId)
                val owner = saved.set("join", registered.joinAt()).set("server", target.server)
                    .set("account", target.account).set("login", target.login)
                val committed = updated.commitOwner(key, owner)
                vault.write(committed.with("enrollment_keys" to JsonObject(committed.value("enrollment_keys") - key)))
                rememberPin(current, route)
            }
            return true
        }
        // A reviewed change of person must stay quarantined if the auth fence rejects the new login.
        val pending = when {
            old == null -> updated
            replace -> vault.read()
            else -> local
        }
        vault.write(pending.stageAlias(key, alias, registered.joinAt()))
        rememberPin(current, route)
        val destination = verifiedEntry(registry.entries.value, registry.accounts.value, serverId, session.accountId, address)
        val savedServerId = destination?.takeIf { it.url.removeSuffix("/") != address }?.id
        currentCoroutineContext().ensureActive()
        val next = withContext(NonCancellable) {
            val committed = requireNotNull(auth.commitSyncSession(address, serverName, login.accessToken, login.refreshToken,
                login.expiresIn, fence, serverId, login.user, savedServerId))
            val signedIn = SyncAccount(serverId, session.accountId, serverName, login.user.username)
            val row = saved.set("join", registered.joinAt()).set("server", committed.serverId)
                .set("account", committed.accountId)
                .set("login", requireNotNull(tokens.savedLoginId(committed.serverId, committed.accountId)))
            val owned = updated.commitOwner(key, row)
            val result = if (signIn) owned.accessStatus(signedIn, AccountAccess.Connected) else owned
            vault.write(result)
            lastSignIn = signedIn
            result
        }
        if (signIn) return true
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

    suspend fun preparePairing(link: String, expected: PairPurpose? = null): PairRequest {
        val relay = SyncRelay(http, PairCode.parse(link), receiver = false)
        try {
            val hello = relay.select(expected?.wire)
            return when (hello.str("intent")) {
                "tv" -> {
                    require(hello.str("state") in setOf("setup", "login"))
                    require(hello.str("tvDeviceId").length <= 128)
                    if ("serverIdentity" in hello) hello.str("serverIdentity")
                    require(hello.str("tvName").take(128).isNotBlank())
                    TvPairingRequest(relay, hello)
                }
                "device" -> transfer.selectedDevice(relay)
                "page" -> PagePairRequest(relay)
                else -> throw WrongPairPurpose()
            }
        } catch (e: Exception) {
            relay.endSelection()
            throw e
        }
    }

    suspend fun sendDevice(request: DevicePairRequest) = run { transfer.send(store.refresh(it), request) }

    suspend fun receiveDevice(selected: Set<SyncAccount>? = null, advertise: (String?) -> Unit) = run {
        clearPasskeyApproval()
        show(introduceAccounts(transfer.receive(it, selected, advertise)))
    }

    private val sender = SyncTvSender(http, registry, approver)

    suspend fun pairTv(
        request: TvPairingRequest,
        choices: List<CompanionPairingDestination>,
        compare: suspend (CompanionPairingApproval) -> Boolean,
    ): Map<String, TvOutcome> {
        val results = linkedMapOf<String, TvOutcome>()
        try {
            pairTv(request, choices, { choice, started ->
                compare(request.approval(choice, started, results.size, choices.size))
            }) { choice, outcome -> results[choice.key] = outcome }
        } catch (e: Exception) {
            e.pairDiagnostic()
            currentCoroutineContext().ensureActive()
            if (results.isEmpty()) throw e
        } finally {
            request.endPairing()
        }
        // A successful server login can still require a fresh pairing code.
        request.awaitingInbox.keys.forEach { results[it] = TvOutcome.InboxPending }
        return results
    }

    internal suspend fun pairTv(
        request: TvPairingRequest,
        choices: List<CompanionPairingDestination>,
        confirm: suspend (CompanionPairingDestination, JsonObject) -> Boolean,
        outcome: (CompanionPairingDestination, TvOutcome) -> Unit,
    ) = run {
        require(choices.none { it.account.id in shared } && !tokens.hasTemporaryScope())
        val local = store.refresh(it)
        var next = local
        val logins = choices.associate { choice ->
            choice.key to requireNotNull(tokens.savedLoginId(choice.server.id, requireNotNull(choice.account.id)))
        }
        sender.send(local, request, choices, { edit ->
            next = local.queueTvCheckpoint(edit, request).also(vault::write)
        }, { choice, started ->
            val id = requireNotNull(choice.account.id)
            confirm(choice, started) && !tokens.hasTemporaryScope() &&
                id !in tablet?.profileOwners()?.keys.orEmpty() &&
                tokens.savedLoginId(choice.server.id, id) == logins.getValue(choice.key)
        }, outcome)
        show(store.refresh(next))
    }

    internal suspend fun personalServers(snapshot: CompanionPairingServerSnapshot): CompanionPairingServerSnapshot {
        if (tokens.hasTemporaryScope()) return snapshot.copy(servers = emptyList())
        val excluded = tablet?.profileOwners()?.keys.orEmpty()
        if (excluded.isEmpty()) return snapshot
        return snapshot.copy(servers = snapshot.servers.mapNotNull { server ->
            if (server.accounts.isEmpty()) server else {
                val accounts = server.accounts.filterNot { it.id in excluded }
                if (accounts.isEmpty()) null else server.copy(accounts = accounts)
            }
        })
    }

    internal suspend fun resolveTvServer(server: org.siloserver.silo.common.pairing.CompanionPairingServer) =
        server.resolveTvAccounts(registry, tokens, identities) { scope ->
            (accountAuth?.getCurrentUser(scope) as? ApiResult.Success)?.data
        }

    suspend fun tvAccounts(): List<CompanionPairingDestination> =
        personalServers(pairingServers.snapshot()).servers.map { resolveTvServer(it) }.flatMap { server ->
            server.approvableAccounts.map { CompanionPairingDestination(server, it) }.filter { it.supportsTvPush() }
        }

    suspend fun tvChoice(request: TvPairingRequest): CompanionAccountChoice {
        val expected = request.hello.optional("serverIdentity")
        val login = request.hello.str("state") == "login"
        val servers = tvAccounts().groupBy { it.server }.mapNotNull { (server, destinations) ->
            if (expected != null) {
                val entry = registry.entries.value.singleOrNull { it.id == server.id && it.url == server.url }
                    ?: return@mapNotNull null
                val identity = entry.verifiedServerId ?: try {
                    SyncSignIn(http, "").identity(server.url.removeSuffix("/"))
                } catch (_: java.io.IOException) { null }
                if (identity != expected) return@mapNotNull null
            }
            server.copy(accounts = destinations.map { it.account })
        }
        return CompanionAccountChoice(request.name, servers,
            if (login || expected != null) CompanionSelectionMode.One else CompanionSelectionMode.Several)
    }
}
