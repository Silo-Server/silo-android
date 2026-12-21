package org.siloserver.silo.common.sync

import java.io.Closeable
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl

interface SyncPlatform {
    suspend fun integrityToken(requestHash: String): String?
    suspend fun backup(item: String)
    suspend fun transferredItem(): String?
    suspend fun clearBackup()
}

// A provider belongs to the foreground Activity only for the duration of a prompt.
interface SyncPasskeys {
    suspend fun create(request: String): String
    suspend fun get(request: String): String
}

class SyncPrfUnavailable : Exception()
class SyncPasskeyServiceMismatch : IllegalArgumentException()

internal const val PASSKEY_APPROVAL_WINDOW_MINUTES = 5L
private val profileIdPattern = Regex("[A-Za-z0-9_-]+")
private val approvalWipeTimer = Timer("silo-sync-passkey-wipe", true)

internal data class VerifiedAdminMembership(
    val serverId: String,
    val accountId: String,
    val serverAddedAt: String?,
    val accountAddedAt: String?,
    val personPublicKey: String,
    val personKeyId: String,
)

/** Capture eligible admin memberships strictly from the verified record opened by the passkey, before local import. */
internal fun captureVerifiedAdmins(doc: JsonObject): Map<String, VerifiedAdminMembership> {
    val result = mutableMapOf<String, VerifiedAdminMembership>()
    for (server in doc.objects("servers")) {
        val serverId = server.str("server_id")
        val serverAddedAt = server.optional("added_at")
        for (account in server.objects("accounts")) {
            if (account.optional("role") != "admin") continue
            val pub = account.optional("person_public_key") ?: continue
            val raw = runCatching { pub.raw(SIGNING_COMMITMENT_LENGTH) }.getOrNull() ?: continue
            val accountId = account.str("account_id")
            result["$serverId/$accountId"] = VerifiedAdminMembership(
                serverId = serverId,
                accountId = accountId,
                serverAddedAt = serverAddedAt,
                accountAddedAt = account.optional("added_at"),
                personPublicKey = pub,
                personKeyId = raw.kid(),
            )
        }
    }
    return result
}

/** The approval window ended. The PRF material is already wiped; a retry needs a fresh passkey verification. */
internal class PasskeyApprovalExpired : IllegalStateException("Passkey approval session expired")

/**
 * Approval material owned by its monotonic deadline. The bytes are wiped when the
 * deadline passes, even while a request that holds this object is suspended, and on
 * [close]. Wipes run on the shared daemon timer; no thread is created per secret.
 * The bytes are reachable only inside [withSecret], under the same lock as the wipe,
 * so no wipe can land while a caller derives keys from them.
 */
internal class DeadlineSecret(
    value: ByteArray,
    val deadlineNanos: Long,
    private val clock: () -> Long = System::nanoTime,
    scheduleTimer: Boolean = true,
) : Closeable {
    private val bytes = value.copyOf()
    private val lock = Any()
    private var wiped = false
    private var timerTask: TimerTask? = null

    init {
        val remainingNanos = deadlineNanos - clock()
        if (remainingNanos <= 0L) {
            close()
        } else if (scheduleTimer) {
            val task = object : TimerTask() {
                override fun run() = close()
            }
            timerTask = task
            runCatching { approvalWipeTimer.schedule(task, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)) }
        }
    }

    /**
     * Runs [block] on the live bytes, or throws [PasskeyApprovalExpired] once the window
     * has closed. [block] is not a suspend lambda: hold no lock across I/O, and never
     * keep the array after it returns.
     */
    fun <T> withSecret(block: (ByteArray) -> T): T = synchronized(lock) {
        if (wiped || clock() >= deadlineNanos) {
            wipeLocked()
            throw PasskeyApprovalExpired()
        }
        block(bytes)
    }

    fun <T> withSecretOrNull(block: (ByteArray) -> T): T? = try {
        withSecret(block)
    } catch (_: PasskeyApprovalExpired) {
        null
    }

    val isLive: Boolean get() = synchronized(lock) {
        if (wiped || clock() >= deadlineNanos) wipeLocked()
        !wiped
    }

    private fun wipeLocked() {
        if (wiped) return
        wiped = true
        timerTask?.cancel()
        timerTask = null
        bytes.fill(0)
    }

    override fun close() = synchronized(lock) { wipeLocked() }
}

internal class PasskeyResult(
    val id: String,
    secret: ByteArray,
    val proof: JsonObject,
    val deadlineNanos: Long,
    private val clock: () -> Long = System::nanoTime,
    scheduleTimer: Boolean = true,
) {
    // A private copy. The caller keeps, and wipes, its own array.
    private val owned = DeadlineSecret(secret, deadlineNanos, clock, scheduleTimer)

    /** Runs [block] on the PRF output while the window is open; see [DeadlineSecret.withSecret]. */
    fun <T> withSecret(block: (ByteArray) -> T): T = owned.withSecret(block)

    val isLive: Boolean get() = owned.isLive

    /**
     * The approval session for this ceremony. Once the window has closed, the session
     * starts closed: the operation itself still completes, without approval material.
     */
    fun session(recordId: ByteArray, verifiedAdmins: Map<String, VerifiedAdminMembership>): PasskeyApprovalSession =
        owned.withSecretOrNull { prf ->
            PasskeyApprovalSession(recordId, id, prf, verifiedAdmins, clock, deadlineNanos)
        } ?: PasskeyApprovalSession.expired(recordId, id, clock)

    fun clear() = owned.close()
}

/**
 * In-memory passkey PRF session for admin device approval binding or restore approval.
 * Monotonic five-minute deadline starts at PRF receipt, wipes automatically on timer expiry
 * or close/cancellation, and validates membership against both the passkey-opened snapshot
 * and live state at every use. Never written to disk or logged.
 */
internal class PasskeyApprovalSession(
    recordId: ByteArray,
    val credentialId: String,
    prf: ByteArray,
    private val verifiedAdmins: Map<String, VerifiedAdminMembership>,
    private val clock: () -> Long = System::nanoTime,
    val deadlineNanos: Long = clock() + TimeUnit.MINUTES.toNanos(PASSKEY_APPROVAL_WINDOW_MINUTES),
    scheduleTimer: Boolean = true,
) : Closeable {
    private val record = recordId.copyOf().also { require(it.size == 16) }
    private val secret = prf.copyOf().also { require(it.size == 32) }
    private val lock = Any()
    private var closed = false
    private var timerTask: TimerTask? = null

    val recordIdB64: String = record.b64()

    init {
        val remainingNanos = deadlineNanos - clock()
        if (remainingNanos <= 0L) {
            close()
        } else if (scheduleTimer) {
            val delayMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            val task = object : TimerTask() {
                override fun run() {
                    close()
                }
            }
            timerTask = task
            runCatching { approvalWipeTimer.schedule(task, delayMs) }
        }
    }

    private fun checkActiveLocked() {
        if (closed || clock() >= deadlineNanos) {
            closeLocked()
            throw PasskeyApprovalExpired()
        }
    }

    fun isActive(): Boolean = synchronized(lock) {
        if (closed || clock() >= deadlineNanos) {
            closeLocked()
            return false
        }
        true
    }

    private fun validateMembership(
        liveState: JsonObject,
        serverId: String,
        accountId: String,
        personKeyId: String,
    ) {
        if (liveState.optional("record") != recordIdB64) {
            throw IllegalStateException("Passkey approval record mismatch")
        }
        val expected = verifiedAdmins["$serverId/$accountId"]
            ?: throw IllegalStateException("Account not verified as admin in passkey record")
        val doc = liveState.book()
        val openerPresent = doc.objects("openers").any {
            it.str("type") == "passkey" && it.str("id") == credentialId
        }
        if (!openerPresent) throw IllegalStateException("Passkey opener no longer present")
        val liveServer = doc.server(serverId) ?: throw IllegalStateException("Server missing from live list")
        val liveAccount = liveServer.account(accountId) ?: throw IllegalStateException("Account missing from live list")
        if (liveAccount.optional("role") != "admin" ||
            liveServer.optional("added_at") != expected.serverAddedAt ||
            liveAccount.optional("added_at") != expected.accountAddedAt ||
            liveAccount.optional("person_public_key") != expected.personPublicKey ||
            personKeyId != expected.personKeyId
        ) {
            throw IllegalStateException("Admin membership changed since passkey verification")
        }
    }

    fun canApprove(
        liveState: JsonObject,
        serverId: String,
        accountId: String,
        personKeyId: String,
    ): Boolean = synchronized(lock) {
        if (!isActive()) return false
        runCatching { validateMembership(liveState, serverId, accountId, personKeyId) }.isSuccess
    }

    /** True while at least one verified admin membership in this session is still waiting for sign-in/approval. */
    fun hasPendingTargets(liveState: JsonObject): Boolean = synchronized(lock) {
        if (!isActive()) return false
        if (liveState.optional("record") != recordIdB64) return false
        val pendingStatuses = setOf(AccountAccess.Waiting, AccountAccess.Offline, AccountAccess.Approval)
        verifiedAdmins.values.any { admin ->
            val account = SyncAccount(admin.serverId, admin.accountId, "", "")
            liveState.access(account) in pendingStatuses &&
                runCatching { validateMembership(liveState, admin.serverId, admin.accountId, admin.personKeyId) }.isSuccess
        }
    }

    fun bind(
        liveState: JsonObject,
        serverId: String,
        accountId: String,
        personKeyId: String,
    ): JsonObject = synchronized(lock) {
        checkActiveLocked()
        validateMembership(liveState, serverId, accountId, personKeyId)
        val binding = passkeyApprovalBinding(serverId, accountId, personKeyId, credentialId, secret, record)
        checkActiveLocked()
        validateMembership(liveState, serverId, accountId, personKeyId)
        binding
    }

    fun approve(
        liveState: JsonObject,
        purpose: String,
        serverId: String,
        accountId: String,
        personKeyId: String,
        deviceKey: String,
        challenge: String,
        replyKey: String,
    ): JsonObject = synchronized(lock) {
        checkActiveLocked()
        validateMembership(liveState, serverId, accountId, personKeyId)
        val approval = signPasskeyApproval(
            purpose = purpose,
            serverId = serverId,
            accountId = accountId,
            personKeyId = personKeyId,
            deviceKey = deviceKey,
            challenge = challenge,
            replyKey = replyKey,
            credentialId = credentialId,
            prf = secret,
            recordId = record,
        )
        checkActiveLocked()
        validateMembership(liveState, serverId, accountId, personKeyId)
        approval
    }

    /**
     * The optional `passkey_approval` proof, or null once the window has closed, so
     * the request goes on without it and the server answers `approval_required`.
     * A changed membership still throws.
     */
    fun approveIfActive(
        liveState: JsonObject,
        purpose: String,
        serverId: String,
        accountId: String,
        personKeyId: String,
        deviceKey: String,
        challenge: String,
        replyKey: String,
    ): JsonObject? = try {
        approve(liveState, purpose, serverId, accountId, personKeyId, deviceKey, challenge, replyKey)
    } catch (_: PasskeyApprovalExpired) {
        null
    }

    private fun closeLocked() {
        if (closed) return
        closed = true
        timerTask?.cancel()
        timerTask = null
        secret.fill(0)
        record.fill(0)
    }

    override fun close() = synchronized(lock) {
        closeLocked()
    }

    companion object {
        /**
         * The session of a ceremony whose window closed before the operation finished.
         * It holds no approval material and is closed from construction, so it never approves.
         */
        fun expired(recordId: ByteArray, credentialId: String, clock: () -> Long = System::nanoTime) =
            PasskeyApprovalSession(recordId, credentialId, ByteArray(32), emptyMap(), clock, clock() - 1, scheduleTimer = false)
                .also { check(!it.isActive()) }
    }
}

internal class PasskeyRequest(
    options: JsonObject,
    private val clock: () -> Long = System::nanoTime,
) {
    val challenge = options.str("challenge").also { require(it.raw().size >= 16) }
    private val rp = options.str("rp_id").also {
        if (it != SyncDefaults.page.toHttpUrl().host) throw SyncPasskeyServiceMismatch()
    }
    private val extensions = emptyBody.with("prf" to emptyBody.with("eval" to
        emptyBody.set("first", "silo-sync-v1.prf".encodeToByteArray().b64())))

    private fun JsonObject.credentialId(): String {
        require(str("type") == "public-key")
        val id = str("id")
        require(id == str("rawId") && id.raw().size in 1..1023)
        return id
    }

    private fun JsonObject.prf() = value("clientExtensionResults").value("prf")
    private fun JsonObject.secret() = prf().value("results").optional("first")?.raw(32) ?: throw SyncPrfUnavailable()

    private suspend fun assertion(provider: SyncPasskeys, only: String? = null): JsonObject {
        val request = buildJsonObject {
            put("challenge", if (only == null) challenge else random().b64())
            put("rpId", rp)
            put("userVerification", "required")
            put("extensions", extensions)
            if (only != null) put("allowCredentials", JsonArray(listOf(emptyBody.set("type", "public-key").set("id", only))))
        }
        val answer = provider.get(request.toString()).encodeToByteArray().json()
        if (only != null) require(answer.credentialId() == only)
        return answer
    }

    suspend fun register(provider: SyncPasskeys, record: String, name: String): PasskeyResult {
        val recordBytes = record.raw(16)
        val request = buildJsonObject {
            put("challenge", challenge)
            put("rp", emptyBody.set("name", "Silo").set("id", rp))
            put("user", emptyBody.set("id", record).set("name", name).set("displayName", name))
            put("pubKeyCredParams", JsonArray(listOf(emptyBody.set("type", "public-key").set("alg", -7))))
            put("authenticatorSelection", buildJsonObject {
                put("residentKey", "required")
                put("requireResidentKey", true)
                put("userVerification", "required")
            })
            put("extensions", extensions)
        }
        val answer = provider.create(request.toString()).encodeToByteArray().json()
        val id = answer.credentialId()
        val prf = answer.prf()
        if (prf["enabled"] != JsonPrimitive(true)) throw SyncPrfUnavailable()
        val secret = if ("results" in prf) answer.secret() else {
            val assertion = assertion(provider, id)
            require(assertion.value("response").str("userHandle") == record)
            assertion.secret()
        }
        return try {
            // Monotonic five-minute approval window starts at PRF receipt, before any network write.
            val deadlineNanos = clock() + TimeUnit.MINUTES.toNanos(PASSKEY_APPROVAL_WINDOW_MINUTES)
            val response = answer.value("response")
            val pqKey = SyncSigningKey.passkeyCommitment(secret, recordBytes)
            // Never send WebAuthn clientExtensionResults: they hold the PRF output.
            val proof = emptyBody.set("challenge", challenge)
                .set("client_data_json", response.str("clientDataJSON"))
                .set("attestation_object", response.str("attestationObject"))
                .set("pq_key", pqKey)
            PasskeyResult(id, secret, proof, deadlineNanos, clock)
        } finally {
            secret.fill(0)
        }
    }

    suspend fun open(provider: SyncPasskeys, tokenHash: String): PasskeyResult {
        tokenHash.raw(32)
        val answer = assertion(provider)
        val id = answer.credentialId()
        val response = answer.value("response")
        val record = response.str("userHandle").also { it.raw(16) }
        val secret = answer.secret()
        return try {
            // Monotonic five-minute approval window starts at PRF receipt, before store open/writes.
            val deadlineNanos = clock() + TimeUnit.MINUTES.toNanos(PASSKEY_APPROVAL_WINDOW_MINUTES)
            val pqSig = SyncSigningKey.signPasskeyOpen(secret, challenge, record, id, tokenHash)
            // Construct the wire proof from the allowlist. Extension results contain the box key material.
            val proof = buildJsonObject {
                put("type", "passkey")
                put("credential_id", id)
                put("client_data_json", response.str("clientDataJSON"))
                put("authenticator_data", response.str("authenticatorData"))
                put("signature", response.str("signature"))
                put("user_handle", record)
                put("pq_sig", pqSig)
            }
            PasskeyResult(id, secret, proof, deadlineNanos, clock)
        } finally {
            secret.fill(0)
        }
    }
}

// Adding a list opener does not authorize it to approve admin devices.
// A caller must explicitly choose the memberships before the ceremony.
suspend fun PhoneSync.addPasskey(
    provider: SyncPasskeys,
    name: String,
    approveFor: Set<SyncAccount> = emptySet(),
) = run { local ->
    clearPasskeyApproval()
    val admins = captureVerifiedAdmins(local.book())
    val chosen = approveFor.map { account ->
        requireNotNull(admins[account.key()])
    }.toSet()
    store.addPasskey(local, provider, name).use { approval ->
        if (chosen.isNotEmpty()) bindPasskeyApprovals(vault.read(), approval, chosen)
    }
}

suspend fun PhoneSync.openPasskey(provider: SyncPasskeys, selected: Set<SyncAccount>? = null) = run { local ->
    clearPasskeyApproval()
    val session = if ("record" in local && selected == null) {
        val fresh = store.refresh(local)
        store.verifyExistingPasskey(fresh, provider)
    } else {
        store.restorePasskey(local, provider, selected)
    }
    try {
        // selected only controls which local accounts to import. Restore every remote membership.
        val after = introduceAccounts(vault.read(), passkeyApproval = session, includeApproval = true)
        installOrClosePasskeyApproval(session, after)
    } catch (error: Throwable) {
        session.close()
        clearPasskeyApproval()
        throw error
    }
    Unit
}

/** Re-verify an existing passkey on a waiting device to approve pending admin device sign-ins. */
suspend fun PhoneSync.approveWithPasskey(provider: SyncPasskeys, account: SyncAccount? = null) = run { local ->
    clearPasskeyApproval()
    val fresh = store.refresh(local)
    val session = store.verifyExistingPasskey(fresh, provider)
    try {
        val after = if (account != null) {
            val state = vault.read()
            if (account !in state.book().members()) throw SyncReviewChanged()
            val result = attemptAccount(state, account, session)
            if (result != AccountAccess.Connected) vault.write(vault.read().accessStatus(account, result))
            vault.read()
        } else {
            introduceAccounts(vault.read(), passkeyApproval = session, includeApproval = true)
        }
        installOrClosePasskeyApproval(session, after)
    } catch (error: Throwable) {
        session.close()
        clearPasskeyApproval()
        throw error
    }
}

private suspend fun PhoneSync.bindPasskeyApprovals(
    local: JsonObject,
    approval: PasskeyApprovalSession,
    chosen: Set<VerifiedAdminMembership>,
) {
    if ("record" !in local || local.str("record") != approval.recordIdB64) return
    val doc = local.book()
    val current = captureVerifiedAdmins(doc)
    for (server in doc.objects("servers")) {
        val serverId = server.str("server_id")
        if (server.optional("sign_in") != "key") continue
        for (row in server.objects("accounts")) {
            if (!approval.isActive()) return
            if (row.optional("role") != "admin") continue
            val personPublicKey = row.optional("person_public_key") ?: continue
            val personKeyId = personPublicKey.raw(SIGNING_COMMITMENT_LENGTH).kid()
            val accountId = row.str("account_id")
            if (current["$serverId/$accountId"] !in chosen) continue
            val currentState = vault.read()
            if (!approval.canApprove(currentState, serverId, accountId, personKeyId)) continue
            val account = SyncAccount(serverId, accountId, server.optional("name") ?: serverId, row.optional("name") ?: accountId)
            try {
                val (route, baseHeaders) = authenticatedRoute(account, key = true)
                if (!route.permitsCredential(route.base, server.optional("tls_pin"))) continue
                val cap = route.request("${route.base}/api/v2/auth/keys/capability").body
                if (cap.optional("server_id") != serverId || !cap.supportsV2Keys() ||
                    !cap.supportsPasskeyApproval() || cap["enroll"] != JsonPrimitive(true)
                ) continue
                vault.write(vault.read().rememberApprovalServer(serverId, accountId, personKeyId))
                val headers = mainProfileHeaders(route, baseHeaders) ?: continue
                val live = vault.read()
                val body = approval.bind(live, serverId, accountId, personKeyId)
                val response = route.request("${route.base}/api/v2/auth/keys/passkey-approval", "PUT", body, headers)
                require(response.status == 204)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Binding is per-server; keep the committed passkey opener and continue with other admin servers.
            }
        }
    }
}

/**
 * Build verified main-profile headers for key-management routes (such as PUT /auth/keys/passkey-approval).
 * Supports PIN-protected main profiles when the caller supplies a matching verified X-Profile-Id and
 * X-Profile-Token, never forwards a non-main profile's token, and confirms manage/approve via
 * GET /api/v2/auth/keys/session.
 */
internal suspend fun mainProfileHeaders(route: SyncRoute, headers: Map<String, String>): Map<String, String>? {
    val auth = headers["Authorization"]?.takeIf(String::isNotBlank) ?: return null
    val bearer = mapOf("Authorization" to auth)
    val profiles = route.request("${route.base}/api/v2/profiles", headers = bearer).body.objects("items")
    val main = profiles.singleOrNull { it["is_primary"] == JsonPrimitive(true) } ?: return null
    val mainId = main.str("id").also { require(profileIdPattern.matches(it)) }
    val hasPin = when (main["has_pin"]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> return null
    }
    val candidate = if (!hasPin) {
        bearer + ("X-Profile-Id" to mainId)
    } else {
        if (headers["X-Profile-Id"] != mainId) return null
        val token = headers["X-Profile-Token"]?.takeIf(String::isNotBlank) ?: return null
        bearer + ("X-Profile-Id" to mainId) + ("X-Profile-Token" to token)
    }
    val session = try {
        route.request("${route.base}/api/v2/auth/keys/session", headers = candidate).body
    } catch (problem: SyncProblem) {
        if (problem.status == 403 && problem.problem in setOf("profile_verification_required", "main_profile_required", "permission_denied")) {
            return null
        }
        throw problem
    }
    if (session["manage"] != JsonPrimitive(true) || session["approve"] != JsonPrimitive(true)) return null
    return candidate
}

suspend fun PhoneSync.hasTransferredKey() = store.transferredKey() != null

suspend fun PhoneSync.openTransferredKey(selected: Set<SyncAccount>? = null) = run {
    clearPasskeyApproval()
    introduceAccounts(store.restore(it, requireNotNull(store.transferredKey()), null, selected))
    Unit
}
