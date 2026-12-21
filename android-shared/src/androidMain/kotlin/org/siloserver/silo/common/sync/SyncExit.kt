package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SyncExitReview internal constructor(
    val account: SyncAccount,
    val needsPin: Boolean,
    val canAddPassword: Boolean,
    internal val identity: String,
    internal val version: Long,
)

class SyncReviewChanged internal constructor() : Exception()
class SyncExitPending internal constructor() : Exception()

internal fun JsonObject.passkeyCleanup(sameList: Boolean): JsonObject {
    val fields = setOf("passkey_retirements", "approval_servers")
    return only(if (sameList) fields + setOf("local_passkeys", "passkey_retirement_seen") else fields)
}

internal fun JsonObject.checkExitReady(keepKeys: Boolean) {
    val queued = rows("device_removals").isNotEmpty() ||
        rows("passkey_retirements").isNotEmpty() ||
        rows("edits").any { it.str("type") in setOf("leave", "disconnect") }
    if (queued && "unavailable" !in this) throw SyncExitPending()
    // A published disconnect may have no remaining edit. Its server job
    // still needs the original authority until revocation is confirmed.
    if (!keepKeys && book().value("removed").rows("apps").any { app ->
            app.rows("revocations").any { it.appPending() }
        }) throw SyncExitPending()
}

internal fun JsonObject.detached(keepKeys: Boolean = true, stop: Boolean = false): JsonObject {
    checkExitReady(keepKeys)
    val leaving = passkeyCleanup(sameList = true)
        .putField("departures", get("departures"))
        .with("invitations" to JsonArray(rows("invitations").map { it.set("withdraw", stamp()) }))
    val id = str("id")
    var list = book()
    // A missing record cannot accept an upload. Materialize the local requests
    // before leaving, retaining every server job and its existing authority.
    for (job in rows("device_removals")) {
        val device = list.member("devices", job.str("id")) ?: continue
        if (device.text("added_at") == job.text("join")) list = list.withoutDevice(device.str("id"), job.str("at"))
    }
    val own = JsonObject(list.publicDevice(id) - "token_hash" - "wrap_key")
    if (!keepKeys) {
        val fresh = random(16).b64()
        return leaving.set("vault_version", PHONE_VAULT_VERSION).set("id", fresh).with("doc" to initialList(fresh, own.str("name"), stamp()))
    }
    var doc = list.with("devices" to JsonArray(listOf(own)), "openers" to noItems, "apps" to noItems)
        .set("wrap_secret", random().b64()).bump()
    if (stop) {
        doc = doc.with("profiles" to emptyBody.set("version", 0).with("items" to noItems))
            .mapRows("servers", { it.str("server_id") }) { server ->
                server.mapRows("accounts", { it.str("account_id") }) { row ->
                    JsonObject(row - profileFields).with("changed" to JsonObject(row.value("changed") - profileFields))
                }
            }
    }
    return leaving.set("vault_version", PHONE_VAULT_VERSION).set("id", id).with("doc" to doc, "accounts" to value("accounts"))
}

internal fun JsonObject.members(): List<SyncAccount> = objects("servers").flatMap { server ->
    server.objects("accounts").map {
        SyncAccount(server.str("server_id"), it.str("account_id"), server.optional("name") ?: server.str("server_id"),
            it.optional("name") ?: it.str("account_id"))
    }
}

internal fun JsonObject.exitIdentity(account: SyncAccount, authorization: String): String {
    val server = requireNotNull(book().server(account.serverId))
    val member = requireNotNull(server.account(account.accountId))
    return listOf(str("record"), server.canonical(), member.str("account_id"), authorization)
        .joinToString("\u0000").encodeToByteArray().hash().b64()
}

internal suspend fun SyncRoute.checkExit(
    headers: Map<String, String>, pin: String?, password: String?,
): Pair<Boolean, Boolean> {
    val bearer = mapOf("Authorization" to headers.getValue("Authorization"))
    val api = "$base/api/v2"
    val main = request("$api/profiles", headers = bearer).body.objects("items").single { it["is_primary"] == JsonPrimitive(true) }
    val id = main.str("id").also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }
    var owner = bearer + ("X-Profile-Id" to id)
    if (main["has_pin"] == JsonPrimitive(true)) {
        val active = headers["X-Profile-Token"]?.takeIf { headers["X-Profile-Id"] == id }
        val token = active ?: run {
            if (pin.isNullOrEmpty()) return true to false
            require(pin.matches(Regex("[0-9]{4}")))
            val response = request("$api/profiles/$id/verify-pin", "POST", emptyBody.set("pin", pin), bearer).body
            require(response["valid"] == JsonPrimitive(true))
            response.str("profile_token")
        }
        owner = owner + ("X-Profile-Token" to token)
    }
    val capability = request("$api/account/password/capability", headers = owner).body
    val add = capability["add_password"] == JsonPrimitive(true)
    if (password != null) {
        require(add && password.isNotEmpty())
        request("$api/account/password/add", "POST", emptyBody.set("new_password", password), owner)
    }
    return false to (add && password == null)
}

suspend fun PhoneSync.reviewExit(account: SyncAccount, pin: String?, password: String?) = run { local ->
    val state = store.refresh(local)
    val (route, headers) = authenticatedRoute(account, key = true)
    val identity = state.exitIdentity(account, headers.getValue("Authorization"))
    val (needsPin, canAdd) = route.checkExit(headers, pin, password)
    SyncExitReview(account, needsPin, canAdd, identity, state.number("version"))
}

suspend fun PhoneSync.stop(confirmed: Set<SyncExitReview>, keepKeys: Boolean, reviewedVersion: Long) = run { local ->
    val state = store.refresh(local)
    if (state.number("version") != reviewedVersion || confirmed.any { it.version != reviewedVersion }) throw SyncReviewChanged()
    val members = state.book().members()
    require(confirmed.size == members.size && confirmed.map { it.account }.toSet() == members.toSet())
    for (review in confirmed) {
        require(!review.needsPin)
        val (route, headers) = authenticatedRoute(review.account, key = true)
        val auth = headers.getValue("Authorization")
        require(state.exitIdentity(review.account, auth) == review.identity)
        route.request("${route.base}/api/v2/profiles", headers = mapOf("Authorization" to auth))
    }
    store.delete(state, expectedVersion = reviewedVersion, keepKeys = keepKeys, stop = true)
    Unit
}
