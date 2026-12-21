package org.siloserver.silo.common.sync

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.network.AuthScopeSnapshot

internal class EnrollmentList(val device: String, val store: String, var record: String?) {
    var lastCommitted: EnrollmentMember? = null

    fun check(local: JsonObject, selectedStore: String) {
        if (device != local.str("id") || store != selectedStore || record != local.optional("record") ||
            "pending_delete" in local || "pending_recovery" in local || "unavailable" in local) throw SyncReviewChanged()
    }
}

internal class EnrollmentAttempt(
    val target: EnrollmentLogin, val scope: AuthScopeSnapshot,
    val pinProfile: String?, val pin: String?, val conflict: EnrollmentConflict?,
)

class EnrollmentConflict internal constructor(
    internal val target: EnrollmentLogin, internal val key: String, internal val join: String?, internal val held: String,
) : Exception() {
    internal fun matches(login: EnrollmentLogin, scope: String, currentJoin: String?, kid: String) =
        target.matches(login) && scope == key && join == currentJoin && held == kid
}

internal suspend fun PhoneSync.requireCurrentLogin(target: EnrollmentLogin) {
    val current = try {
        enrollmentLogin(target.account)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        throw SyncReviewChanged()
    }
    if (!target.matches(current)) throw SyncReviewChanged()
}

internal suspend fun PhoneSync.verifyMember(member: EnrollmentMember) {
    val local = vault.read()
    member.list.check(local, services.store)
    val account = member.account
    val owner = local.value("accounts").value(account.key())
    val server = local.book().server(account.serverId) ?: throw SyncReviewChanged()
    val login = member.login
    if (server.account(account.accountId)?.joinAt() != member.join || owner.optional("join") != member.join ||
        "unverified" in owner || owner.optional("server") != login.server || owner.optional("account") != login.account ||
        owner.optional("login") != login.login || server.rows("addresses").none { it.str("url") == login.origin }) {
        throw SyncReviewChanged()
    }
    requireCurrentLogin(login)
}

suspend fun PhoneSync.enrollProfiles(
    member: EnrollmentMember, share: Boolean, retry: Boolean = false, pin: String? = null,
) = run { local ->
    val latest = store.refresh(local)
    profiles.enroll(latest, member.account, share, retry, pin) { verifyMember(member) }
}

suspend fun PhoneSync.enrollmentReview(member: EnrollmentMember) = run { local ->
    profiles.enrollmentReview(store.refresh(local), member.account) { verifyMember(member) }
}

suspend fun PhoneSync.applyEnrollment(member: EnrollmentMember, review: ProfileReview, choice: ProfileChoice) = run { local ->
    if (member.account != review.account) throw SyncReviewChanged()
    profiles.applyEnrollment(store.refresh(local), review, choice) { verifyMember(member) }
}

internal suspend fun PhoneSync.enrollmentHeaders(route: SyncRoute, attempt: EnrollmentAttempt): Map<String, String> {
    val scope = attempt.scope
    val token = tokens.getAccessTokenForScope(scope) ?: throw EnrollmentRefused(true)
    val headers = buildMap {
        put("Authorization", "Bearer $token")
        scope.profileId?.let { put("X-Profile-Id", it) }
        scope.profileToken?.let { put("X-Profile-Token", it) }
    }
    val approved = route.enrollmentHeaders(headers, attempt.pinProfile, attempt.pin)
    requireCurrentLogin(attempt.target)
    return approved
}

internal suspend fun PhoneSync.enrollmentKey(
    route: SyncRoute, headers: Map<String, String>, local: JsonObject, attempt: EnrollmentAttempt,
): ByteArray {
    val target = attempt.target
    val key = route.serverId + "/" + target.user
    val prior = local.book().server(route.serverId)?.account(target.user)
    val join = prior?.joinAt()
    val staged = local.value("enrollment_keys").value(key).takeIf {
        it.optional("login") == target.login && it.optional("join") == join
    }
    val base = route.base + "/api/v2/auth/keys"
    suspend fun read(): String? {
        val listed = route.request(base, headers = headers).body
        val held = listed["person_key"]?.takeUnless { it == JsonNull } ?: return null
        return (held as JsonObject).str("kid").also { it.raw(16) }
    }
    val held = read()
    val known = prior?.optional("person_key")?.takeUnless { "unverified" in local.value("accounts").value(key) }
    val scalar = staged?.str("scalar")?.raw(SIGNING_SEED_LENGTH) ?: known?.raw(SIGNING_SEED_LENGTH) ?: SyncSigningKey.seed()
    val scalarKid = SyncSigningKey.fromSeed(scalar).let { try { it.kid } finally { it.destroy() } }
    if (held == null || held == scalarKid) {
        if (attempt.conflict != null && (held == null || staged == null)) throw SyncReviewChanged()
        if (held == null && staged == null && known == null) {
            // A lost enrollment response may still have installed this key.
            val pending = emptyBody.set("login", target.login).set("scalar", scalar.b64())
                .let { if (join == null) it else it.set("join", join) }
            vault.write(local.with("enrollment_keys" to local.value("enrollment_keys").with(key to pending)))
        }
        return scalar
    }
    if (attempt.conflict?.matches(target, key, join, held) != true) throw EnrollmentConflict(target, key, join, held)
    val refreshed = store.refresh(local)
    if (refreshed.book() != local.book() || refreshed.optional("record") != local.optional("record")) throw SyncReviewChanged()
    requireCurrentLogin(target)
    val replacement = SyncSigningKey.seed()
    val proposed = SyncSigningKey.fromSeed(replacement)
    return try {
        val pending = emptyBody.set("login", target.login).set("scalar", replacement.b64()).set("held", held)
            .let { if (join != null) it.set("join", join) else it }
        // A lost PUT response must leave us able to prove the newly installed key.
        vault.write(refreshed.with("enrollment_keys" to refreshed.value("enrollment_keys").with(key to pending)))
        if (read() != held) throw SyncReviewChanged()
        requireCurrentLogin(target)
        val response = route.request("$base/person", "PUT", emptyBody.set("person_key", proposed.publicKey.b64()), headers)
        if (response.body.str("person_key_id") != proposed.kid) throw SyncReviewChanged()
        replacement
    } finally {
        proposed.destroy()
    }
}
