package org.siloserver.silo.common.sync

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl

private suspend fun <T> attempt(block: suspend () -> T): T? = try {
    block()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: Exception) {
    null
}

/** Retry a transient failure while the action is still on screen. The durable mark is only written on success. */
internal suspend fun finishSessionWork(end: suspend () -> Unit): Boolean {
    repeat(3) { attempt ->
        try {
            end()
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (problem: SyncProblem) {
            if (problem.isLimitReached) return false
            if (problem.status !in listOf(408, 429, 500, 502, 503, 504) || attempt == 2) return false
            val seconds = problem.retrySeconds ?: if (problem.status == 429) 5L else 1L
            if (seconds !in 0..5) return false
            delay(1000L * seconds)
        } catch (_: SyncPinMismatch) {
            return false
        } catch (_: IOException) {
            if (attempt == 2) return false
            delay(500L shl attempt)
        } catch (_: Exception) {
            return false
        }
    }
    return false
}

internal fun JsonObject.isTvRecord(): Boolean =
    text("kind") == "tv" || text("display_kind") == "tv" || "inbox" in this ||
        stringList("tv_device_ids").isNotEmpty() || rows("tv_bindings").isNotEmpty()

internal fun JsonObject.tvMarks(sid: String): List<String> =
    stringList("tv_device_ids").map { "$sid/$it" }.ifEmpty { listOf(sid) }

internal fun JsonObject.pendingTvServers(doc: JsonObject): List<String> {
    if (!isTvRecord()) return emptyList()
    val marks = effectiveMarks()
    return stringList("servers").filter { sid ->
        doc.server(sid) != null && tvMarks(sid).any { it !in marks }
    }
}

internal fun JsonObject.pendingCleanup(): Boolean {
    val removed = value("removed")
    if (removed.rows("accounts").any { it.owesSignOut() || it.rows("tv_notices").any { job -> "settled_at" !in job } }) return true
    if (removed.rows("apps").any { it.rows("revocations").any { job -> job.appPending() } }) return true
    if (rows("devices").any { device -> device.rows("past_keys").any {
        it.appPending() && server(it.str("server_id"))?.account(it.str("account_id")) != null
    } }) return true
    val people = rows("servers").flatMap { it.rows("accounts") }.flatMap { it.personIds() }.toSet()
    return removed.rows("devices").any { device ->
        val marks = device.effectiveMarks()
        device.pendingTvServers(this).isNotEmpty() ||
            device.stringList("reader_token_hashes").any { it !in marks } ||
            device.rows("keys").any { it.str("kid") !in marks && server(it.str("server_id"))?.account(it.str("account_id")) != null } ||
            device.stringList("person_key_ids").any { it in people && it !in marks } ||
            device.rows("tv_bindings").any { ref -> "${ref.str("server_id")}/binding/${ref.str("binding")}" !in marks }
    }
}

internal suspend fun PhoneSync.finishRemovals(state: JsonObject): JsonObject {
    val base = state.book()
    val checked = inspectRetiredKeys(base)
    val removed = checked.value("removed")
    var doc = settlePastKeys(checked)
    var pending = removed

    for (old in removed.rows("accounts")) {
        val notices = old.rows("tv_notices")
        if (notices.none { "settled_at" !in it } || "record" !in state) continue
        val result = notices.map { row ->
            if ("settled_at" in row) return@map row
            val tv = doc.member("devices", row.str("tv_id"))
            val inbox = tv?.value("inbox")
            if (tv == null || inbox?.optional("id") != row.str("inbox_id")) return@map row.set("settled_at", stamp())
            val message = buildJsonObject {
                put("type", "removeServer")
                put("serverId", row.str("server_id"))
                put("accountId", row.str("account_id"))
                put("joinId", row.str("join_id"))
                put("issuedAt", row.str("issued_at"))
            }
            val (number, position) = attempt { deliverWithPosition(state, inbox, message, "until_ack") } ?: return@map row
            doc = doc.replaceRow("devices", tv.with("inbox" to inbox.set("last_entry", number)))
            row.set("settled_at", stamp()).set("delivered_position", position)
        }
        pending = pending.replaceRow("accounts", old.with("tv_notices" to JsonArray(result)))
    }
    for (app in removed.rows("apps")) {
        val actions = app.rows("revocations")
        if (actions.isEmpty()) continue
        val result = actions.map { row ->
            if (!row.appPending()) return@map row
            attempt {
                require(row.str("id") == app.str("id"))
                val target = SyncAccount(row.str("server_id"), row.str("account_id"), "", "")
                val (route, headers) = authenticatedRoute(target, key = true)
                route.settleAppJob(row, headers)
            } ?: row
        }
        pending = pending.replaceRow("apps", app.with("revocations" to JsonArray(result)))
    }
    for (device in removed.rows("devices")) {
        var settled = settleDeviceKeys(doc, device)
        for (hash in device.stringList("reader_token_hashes")) {
            if (hash in settled || "record" !in state) continue
            val result = attempt {
                http.request(state.recordPath() + "/inboxes", "DELETE",
                    emptyBody.set("reader_token_hash", hash), state.deviceHeaders())
            }
            if (result?.status == 204) settled = settled.set(hash, stamp())
        }
        settled = device.settleTvSessions(doc, settled) { account ->
            if (doc.server(account.serverId)?.account(account.accountId) != null) authenticatedRoute(account, key = false)
            else savedCleanupSession(account, key = false)
        }
        if (settled.isNotEmpty()) pending = pending.replaceRow("devices", device.with("settled" to settled))
    }
    doc = doc.with("removed" to pending)
    val next = if (doc != base) store.commitList(state, doc, revoking = true) else state
    return drainDepartures(reconcileInvitations(retirePasskeyApprovals(next)))
}

/** Record that a server/account/personKey advertised passkey approval on an authenticated key-level route. */
internal fun JsonObject.rememberApprovalServer(serverId: String, accountId: String, personKeyId: String): JsonObject {
    val scopeKey = "$serverId/$accountId/$personKeyId"
    val existing = stringList("approval_servers")
    if (scopeKey in existing) return this
    return with("approval_servers" to (existing + scopeKey).asStrings())
}

private fun passkeyRetirementTask(
    state: JsonObject,
    server: JsonObject,
    account: JsonObject,
    credential: String,
): JsonObject? {
    if (account.optional("role") == "user") return null
    val personPublicKey = account.optional("person_public_key") ?: return null
    val rawKey = runCatching { personPublicKey.raw(SIGNING_COMMITMENT_LENGTH) }.getOrNull() ?: return null
    val personKeyId = rawKey.kid()
    val serverId = server.str("server_id")
    val accountId = account.str("account_id")
    val tag = runCatching { passkeyApprovalTag(serverId, accountId, personKeyId, credential) }.getOrNull() ?: return null
    val serverJoin = server.optional("added_at").orEmpty()
    val join = account.joinAt()
    val scopeId = buildJsonObject {
        put("server_id", serverId)
        put("account_id", accountId)
        put("server_join", serverJoin)
        put("join", join)
        put("person_public_key", personPublicKey)
        put("credential", credential)
    }.fingerprint()
    val key = "$serverId/$accountId"
    val owner = state.value("accounts").value(key).takeIf {
        "server" in it && "account" in it && "login" in it &&
            (it.optional("join")?.ifEmpty { EARLIEST } ?: join) == join
    }
    val departure = state.rows("departures").firstOrNull {
        it.str("server_id") == serverId && it.str("account_id") == accountId && it.departureJoin() == join
    }
    return buildJsonObject {
        put("id", scopeId)
        put("server_id", serverId)
        put("account_id", accountId)
        put("server_join", serverJoin)
        put("join", join)
        put("person_public_key", personPublicKey)
        put("person_key_id", personKeyId)
        put("credential", credential)
        put("tag", tag)
        put("server", server.only(setOf("server_id", "name", "addresses", "tls_pin", "added_at")))
        val saved = departure?.value("saved")?.takeIf { "server" in it && "account" in it && "login" in it } ?: owner
        if (saved != null) put("saved", saved.only(setOf("server", "account", "login")))
        departure?.optional("address")?.let { put("address", it) }
        departure?.optional("auth")?.let { put("auth", it) }
        departure?.optional("refresh")?.let { put("refresh", it) }
    }
}

/** Queue pending passkey approval retirements for explicit credential IDs (e.g. before record deletion). */
internal fun JsonObject.queueRetirementsForPasskeys(credentials: List<String>, doc: JsonObject = book()): JsonObject {
    if (credentials.isEmpty()) return this
    var next = this
    for (credential in credentials.distinct()) {
        for (server in doc.objects("servers")) {
            for (account in server.objects("accounts")) {
                val task = passkeyRetirementTask(next, server, account, credential) ?: continue
                if (next.member("passkey_retirements", task.str("id")) == null) {
                    next = next.replaceRow("passkey_retirements", task)
                }
            }
        }
    }
    return next
}

/**
 * Queue pending passkey approval retirements whenever passkey tombstones appear in the encrypted list
 * (from local edits, remote merges, skipped openers, or lost replies recovered on fetch).
 * Scopes each task to the original membership and person key, including accounts departing in the same read.
 */
internal fun JsonObject.queuePasskeyRetirements(previousDoc: JsonObject, currentDoc: JsonObject = book()): JsonObject {
    val priorSeen = stringList("passkey_retirement_seen").toSet() +
        previousDoc.value("removed").rows("openers").map { it.str("id") }
    val newlyRemoved = currentDoc.value("removed").rows("openers")
        .map { it.str("id") }
        .filter { it.startsWith("passkey/") && it !in priorSeen }
    if (newlyRemoved.isEmpty()) return this
    var next = this
    for (openerKey in newlyRemoved) {
        val credential = openerKey.removePrefix("passkey/")
        next = next.queueRetirementsForPasskeys(listOf(credential), currentDoc)
        // An import or remote merge can remove both the passkey opener and an admin account in the same read.
        for (server in previousDoc.objects("servers")) {
            val serverId = server.str("server_id")
            val serverJoin = server.optional("added_at").orEmpty()
            for (account in server.objects("accounts")) {
                val accountId = account.str("account_id")
                val join = account.joinAt()
                // A demotion can arrive with the removal. Keep the earlier
                // admin's obligation even when the join and key are unchanged.
                val stillEligible = currentDoc.server(serverId)?.let { liveServer ->
                    liveServer.optional("added_at").orEmpty() == serverJoin &&
                        liveServer.account(accountId)?.let { liveAccount ->
                            liveAccount.joinAt() == join && liveAccount.optional("role") != "user" &&
                                liveAccount.optional("person_public_key") == account.optional("person_public_key")
                        } == true
                } == true
                if (!stillEligible) {
                    val task = passkeyRetirementTask(next, server, account, credential) ?: continue
                    if (next.member("passkey_retirements", task.str("id")) == null) {
                        next = next.replaceRow("passkey_retirements", task)
                    }
                }
            }
        }
    }
    val seen = (stringList("passkey_retirement_seen") + newlyRemoved).distinct().asStrings()
    return next.with("passkey_retirement_seen" to seen)
}

private val retirementCredentials = setOf("address", "auth", "refresh", "profile_id", "profile_token")

private fun JsonObject.hasProfileProof() = text("profile_id").isNotBlank() && text("profile_token").isNotBlank()

/** Retain credentials on pending passkey retirements before a membership departs or is detached locally. */
internal suspend fun JsonObject.withPasskeyRetirementAuthority(
    capture: suspend (JsonObject) -> JsonObject?,
    forceAll: Boolean = false,
): JsonObject {
    val jobs = rows("passkey_retirements")
    if (jobs.isEmpty()) return this
    val doc = book()
    var next = this
    for (job in jobs) {
        if ("saved" !in job || ("auth" in job && job.hasProfileProof())) continue
        if (!forceAll) {
            val serverId = job.str("server_id")
            val accountId = job.str("account_id")
            val live = doc.server(serverId)?.let { s ->
                s.optional("added_at").orEmpty() == job.text("server_join") &&
                    s.account(accountId)?.joinAt() == job.text("join")
            } == true
            val departing = rows("departures").any {
                it.str("server_id") == serverId && it.str("account_id") == accountId && it.departureJoin() == job.text("join")
            }
            if (live && !departing) continue
        }
        // A departure may already have supplied a bearer without the profile
        // proof. Ask for one complete snapshot of that same saved login.
        val scope = JsonObject(job - retirementCredentials)
        val captured = capture(scope) ?: continue
        require(JsonObject(captured - retirementCredentials) == scope && "address" in captured && "auth" in captured)
        if ("auth" in job && (!captured.hasProfileProof() || captured["address"] != job["address"])) continue
        next = next.replaceRow("passkey_retirements", captured)
    }
    return next
}

/**
 * Attempt to settle a single pending passkey approval retirement task against a verified server route.
 * Requires either HTTP 204 or an independently confirmed replacement of the person key via
 * GET /api/v2/auth/keys. Never treats a generic 409 as success.
 */
internal suspend fun settlePasskeyRetirementTask(
    state: JsonObject,
    original: JsonObject,
    route: SyncRoute,
    withRefresh: suspend (suspend (Map<String, String>) -> JsonObject) -> JsonObject,
    withRefreshStatus: suspend (suspend (Map<String, String>) -> Int) -> Int,
    onApprovalObserved: (String, String, String) -> Unit = { _, _, _ -> },
    onMainProfileUnavailable: () -> Unit = {},
): Boolean {
    val doc = state.book()
    val serverId = original.str("server_id")
    val accountId = original.str("account_id")
    val personKeyId = original.str("person_key_id")
    val originalPub = original.str("person_public_key")
    val credential = original.str("credential")
    val tag = original.str("tag")

    val liveServer = doc.server(serverId)?.takeIf { it.optional("added_at").orEmpty() == original.text("server_join") }
    val liveAccount = liveServer?.account(accountId)?.takeIf { it.joinAt() == original.text("join") }
    val replaced = liveAccount != null && liveAccount.optional("person_public_key") != originalPub
    if (replaced && personKeyId !in liveAccount.stringList("retired_person_key_ids")) {
        return false
    }

    val cap = try {
        route.request("${route.base}/api/v2/auth/keys/capability").body
    } catch (e: SyncProblem) {
        if (e.status != 404) throw e
        null
    }
    if (cap != null && cap.optional("server_id") != serverId) {
        return false
    }
    if (replaced) {
        // Independently verify on the server that the replacement person key is active.
        val expectedPub = liveAccount.optional("person_public_key") ?: return false
        val expectedKid = runCatching { expectedPub.raw(SIGNING_COMMITMENT_LENGTH).kid() }.getOrNull() ?: return false
        val keys = withRefresh { h -> route.request("${route.base}/api/v2/auth/keys", headers = h).body }
        val serverKid = (keys["person_key"] as? JsonObject)?.optional("kid")
        return serverKid == expectedKid && serverKid != personKeyId
    }
    if (cap == null || !cap.supportsPasskeyApproval()) {
        // An absent route or suite alone cannot prove retirement. Only settle when this device
        // alone created the credential, no other past or present device existed, and this
        // server/account/personKey never advertised the approval suite.
        val scopeKey = "$serverId/$accountId/$personKeyId"
        return credential in state.stringList("local_passkeys") &&
            scopeKey !in state.stringList("approval_servers") &&
            doc.objects("devices").size == 1 &&
            doc.objects("devices").single().str("id") == state.str("id") &&
            doc.value("removed").rows("devices").isEmpty() &&
            (cap == null || cap.optional("state") != "unsupported")
    }
    onApprovalObserved(serverId, accountId, personKeyId)
    val me = withRefresh { h -> route.request("${route.base}/api/v2/account/me", headers = h).body }
    require(me.str("id") == accountId)
    require(me["impersonation"] == null || me["impersonation"] == JsonNull)
    if (me.optional("role") == "user") {
        // Demotion alone says nothing about a binding if this account is
        // promoted again. A user may read its own keys but cannot retire a tag.
        val keys = withRefresh { h ->
            val reply = route.request("${route.base}/api/v2/auth/keys", headers = h)
            if (reply.status == 200) reply.body else emptyBody
        }
        val devices = keys["devices"] as? JsonArray ?: return false
        if (devices.any { it !is JsonObject }) return false
        if ("person_key" !in keys) return true
        val kid = (keys["person_key"] as? JsonObject)?.optional("kid") ?: return false
        return kid != personKeyId && runCatching { kid.raw(16) }.isSuccess
    }
    if (me.optional("role") != "admin") return false
    val body = buildJsonObject {
        put("person_key_id", personKeyId)
        put("tag", tag)
    }
    return try {
        withRefreshStatus { h ->
            val mainHeaders = mainProfileHeaders(route, h) ?: run {
                onMainProfileUnavailable()
                return@withRefreshStatus 0
            }
            route.request("${route.base}/api/v2/auth/keys/passkey-approval", "PUT", body, mainHeaders).status
        } == 204
    } catch (conflict: SyncProblem) {
        if (conflict.status != 409) throw conflict
        // Never treat a generic 409 as retired. Independently check GET /auth/keys
        // to verify the original person key is no longer active on this server.
        val keys = withRefresh { h -> route.request("${route.base}/api/v2/auth/keys", headers = h).body }
        // A keyless account omits person_key. Explicit null, missing devices or
        // a truncated kid do not establish what happened to the previous key.
        if ("person_key" !in keys) return keys["devices"] is JsonArray
        val serverKid = (keys["person_key"] as? JsonObject)?.optional("kid") ?: return false
        if (runCatching { serverKid.raw(16) }.isFailure) return false
        when {
            serverKid == personKeyId -> false
            liveAccount != null -> {
                val expected = liveAccount.optional("person_public_key")
                    ?.let { runCatching { it.raw(SIGNING_COMMITMENT_LENGTH).kid() }.getOrNull() }
                expected != null && serverKid == expected
            }
            else -> true
        }
    }
}

/**
 * Retire pending passkey approval tasks independently per original membership and person key.
 * Requires either HTTP 204 or an independently confirmed replacement of the person key via
 * GET /api/v2/auth/keys. Never treats a generic 409 as success.
 */
internal suspend fun PhoneSync.retirePasskeyApprovals(initial: JsonObject): JsonObject {
    var state = initial.queuePasskeyRetirements(initial.book(), initial.book())
    if (state != initial) vault.write(state)
    val tasks = state.rows("passkey_retirements")
    if (tasks.isEmpty()) return pruneLocalPasskeys(state)
    for (original in tasks) {
        val doc = state.book()
        val serverId = original.str("server_id")
        val accountId = original.str("account_id")
        val personKeyId = original.str("person_key_id")
        val originalPub = original.str("person_public_key")

        val liveServer = doc.server(serverId)?.takeIf { it.optional("added_at").orEmpty() == original.text("server_join") }
        val liveAccount = liveServer?.account(accountId)?.takeIf { it.joinAt() == original.text("join") }
        val replaced = liveAccount != null && liveAccount.optional("person_public_key") != originalPub
        if (replaced && personKeyId !in liveAccount.stringList("retired_person_key_ids")) {
            continue
        }

        val resolved = resolveRetirementRoute(state, original, liveAccount != null) ?: continue
        val settled = try {
            settleRetirementWithAuthority(
                original, resolved, state = { state },
                retained = { capturedRetirementRoute(original) },
                onRenewed = { task -> state = state.replaceRow("passkey_retirements", task).also(vault::write) },
                onApprovalObserved = { sid, aid, pkid ->
                    state = state.rememberApprovalServer(sid, aid, pkid).also(vault::write)
                },
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }

        if (settled) {
            state = state.dropRow("passkey_retirements", original.str("id")).also(vault::write)
        }
    }
    return pruneLocalPasskeys(state)
}

internal data class RetirementRoute(
    val route: SyncRoute,
    val headers: Map<String, String>,
    val captured: Boolean = false,
)

private fun JsonObject.retirementHeaders() = buildMap {
    put("Authorization", str("auth"))
    if (hasProfileProof()) {
        put("X-Profile-Id", str("profile_id"))
        put("X-Profile-Token", str("profile_token"))
    }
}

internal suspend fun settleRetirementWithAuthority(
    original: JsonObject,
    selected: RetirementRoute,
    state: () -> JsonObject,
    retained: suspend () -> RetirementRoute?,
    onRenewed: (JsonObject) -> Unit,
    onApprovalObserved: (String, String, String) -> Unit,
): Boolean {
    var needsMain = false
    suspend fun settle(resolved: RetirementRoute): Boolean {
        val route = resolved.route
        var headers = resolved.headers
        var task = original
        require(route.serverId == original.str("server_id"))
        if (resolved.captured) {
            require(route.permitsCredential(original.str("address"), original.value("server").optional("tls_pin")))
            require(headers == original.retirementHeaders())
        }

        suspend fun <T> withRefresh(call: suspend (Map<String, String>) -> T): T = try {
            call(headers)
        } catch (expired: SyncProblem) {
            val refresh = task.optional("refresh")
            // The job's refresh token belongs only to its captured session.
            if (expired.status != 401 || !resolved.captured || refresh == null) throw expired
            val renewed = route.request("${route.base}/api/v2/auth/refresh", "POST", emptyBody.set("refresh_token", refresh)).body
            task = task.set("auth", "Bearer ${renewed.str("access_token")}").set("refresh", renewed.str("refresh_token"))
            onRenewed(task)
            headers = task.retirementHeaders()
            call(headers)
        }

        return settlePasskeyRetirementTask(
            state(), original, route, { call -> withRefresh(call) }, { call -> withRefresh(call) },
            onApprovalObserved = onApprovalObserved,
            onMainProfileUnavailable = { needsMain = true },
        )
    }

    if (settle(selected)) return true
    // Retry only before a PUT, when the active profile cannot manage the
    // primary one. The retained session must pass every server check again.
    if (!needsMain || selected.captured || !original.hasProfileProof()) return false
    val fallback = retained() ?: return false
    if (!fallback.captured || fallback.headers == selected.headers) return false
    return settle(fallback)
}

private suspend fun PhoneSync.capturedRetirementRoute(task: JsonObject): RetirementRoute? {
    if ("auth" !in task || "address" !in task) return null
    val route = attempt {
        http.selectRoute(task.value("server"), task.str("address"), key = true, consent = consent, credentials = true)
    } ?: return null
    return RetirementRoute(route, task.retirementHeaders(), captured = true)
}

private suspend fun PhoneSync.resolveRetirementRoute(
    state: JsonObject,
    task: JsonObject,
    liveMembership: Boolean,
): RetirementRoute? {
    val target = SyncAccount(task.str("server_id"), task.str("account_id"), "", "")
    if (liveMembership) {
        val live = attempt { authenticatedRoute(target, key = true) }
        if (live != null) return RetirementRoute(live.first, live.second)
    }
    // Prefer a fresh verified saved session when available (carries current verified main-profile PIN headers).
    val saved = attempt { savedCleanupSession(target, key = true) }
    if (saved != null) return RetirementRoute(saved.first, saved.second)
    capturedRetirementRoute(task)?.let { return it }
    val departure = state.rows("departures").firstOrNull {
        it.str("server_id") == target.serverId && it.str("account_id") == target.accountId &&
            it.departureJoin() == task.text("join") && "auth" in it && "address" in it
    } ?: return null
    val route = attempt {
        http.selectRoute(departure.value("server"), departure.str("address"), key = true, consent = consent, credentials = true)
    } ?: return null
    return RetirementRoute(route, mapOf("Authorization" to departure.str("auth")))
}

private fun PhoneSync.pruneLocalPasskeys(state: JsonObject): JsonObject {
    val local = state.stringList("local_passkeys")
    if (local.isEmpty()) return state
    val active = state.book().objects("openers").filter { it.str("type") == "passkey" }.map { it.str("id") }.toSet()
    val pending = state.rows("passkey_retirements").map { it.str("credential") }.toSet()
    val kept = local.filter { it in active || it in pending }
    if (kept == local) return state
    return state.putField("local_passkeys", kept.takeIf { it.isNotEmpty() }?.asStrings()).also(vault::write)
}

// A removal may no longer have a live membership. Use only the
// verified account's saved HTTPS origin, never an address from the job.
internal suspend fun PhoneSync.savedCleanupSession(account: SyncAccount, key: Boolean): Pair<SyncRoute, Map<String, String>> {
    val (url, headers) = requireNotNull(session(account))
    val address = emptyBody.set("url", httpsAddress(url)).set("source", "reached")
    val server = emptyBody.set("server_id", account.serverId).with("addresses" to JsonArray(listOf(address)))
    val route = http.selectRoute(server, url, key, consent, credentials = true)
    val bearer = mapOf("Authorization" to headers.getValue("Authorization"))
    val who = route.request("${route.base}/api/v2/account/me", headers = bearer)
    require(who.status == 200 && who.body.str("id") == account.accountId)
    require(who.body["impersonation"] == null || who.body["impersonation"] == kotlinx.serialization.json.JsonNull)
    val verified = requireNotNull(session(account))
    require(verified.first == url && verified.second["Authorization"] == bearer["Authorization"])
    return route to (if (key) verified.second else bearer)
}

internal fun JsonObject.pendingSavedPairings(doc: JsonObject): List<JsonObject> {
    val paid = effectiveMarks()
    return rows("tv_bindings").filter { ref ->
        val sid = ref.str("server_id")
        ref.text("join_id") == EARLIEST && doc.server(sid)?.account(ref.str("account_id")) == null &&
            "$sid/binding/${ref.str("binding")}" !in paid
    }
}

internal suspend fun JsonObject.settleTvSessions(
    doc: JsonObject,
    initial: JsonObject,
    authorize: suspend (SyncAccount) -> Pair<SyncRoute, Map<String, String>>,
): JsonObject {
    var settled = initial
    val saved = pendingSavedPairings(doc).groupBy { it.str("server_id") }
    for (sid in (stringList("servers") + saved.keys).distinct()) {
        val members = doc.server(sid)?.objects("accounts").orEmpty()
        val savedOnly = saved[sid].orEmpty().map { it.str("account_id") }.distinct()
            .map { emptyBody.set("account_id", it) }
        val accounts = members + savedOnly
        if (accounts.isEmpty()) continue
        val refs = rows("tv_bindings").filter { it.str("server_id") == sid }
        fun bindingsSettled() = refs.all { "$sid/binding/${it.str("binding")}" in settled }
        if (tvMarks(sid).all { it in settled } && bindingsSettled()) continue
        var confirmed = members.isNotEmpty()
        for (account in accounts) {
            val uid = account.str("account_id")
            // Another join's binding cannot authorize deletion or rule out a legacy login.
            val owned = refs.filter { it.str("account_id") == uid }
            val exact = owned.filter { it.str("join_id") == account.joinAt() }.map { it.str("binding") }.toSet()
            val legacy = if (exact.isEmpty()) stringList("tv_device_ids").toSet() else emptySet()
            val unknown = exact.isEmpty() && legacy.isEmpty()
            val ok = finishSessionWork {
                val (route, headers) = authorize(SyncAccount(sid, uid, "", ""))
                check(route.serverId == sid)
                endVerifiedSessions(route, headers, exact, legacy, unknown)
            }
            if (!ok) {
                confirmed = false
                continue
            }
            // A clean account-wide review proves older bindings absent too.
            // Those bindings never authorize a delete on the current join.
            val absent = if (unknown) owned.map { it.str("binding") } else exact
            for (binding in absent) settled = settled.set("$sid/binding/$binding", stamp())
        }
        if (confirmed && bindingsSettled()) for (mark in tvMarks(sid)) settled = settled.set(mark, stamp())
    }
    return settled
}

internal suspend fun PhoneSync.deliver(state: JsonObject, inbox: JsonObject, message: JsonObject, retention: String): Long =
    deliverWithPosition(state, inbox, message, retention).first

private suspend fun PhoneSync.deliverWithPosition(state: JsonObject, inbox: JsonObject, message: JsonObject, retention: String): Pair<Long, Long> {
    val id = inbox.str("id")
    val endpoint = "${httpsAddress(state.str("store"))}/v1/inboxes/$id"
    val headers = state.deviceHeaders()
    val frames = SyncFrames(inbox.str("key").raw(32), id.raw(32), "entry")
    val plain = message.toString().encodeToByteArray()
    require(plain.size <= 1983)
    var counter = maxOf(System.currentTimeMillis(), inbox.number("last_entry") + 1)
    repeat(2) {
        require(counter in 1..9_007_199_254_740_991)
        val blob = frames.seal(counter, plain + ByteArray(1983 - plain.size) { 32 })
        try {
            val posted = http.request("$endpoint/entries", "PUT",
                emptyBody.set("entry", blob.b64()).set("retention", retention), headers)
            require(posted.status == 201)
            return counter to posted.body.number("position").also { require(it in 1..9_007_199_254_740_991) }
        } catch (problem: SyncProblem) {
            if (problem.status != 409) throw problem
            counter = http.request("$endpoint/status", headers = headers).body.number("last_entry") + 1
        }
    }
    error("Conflicting TV inbox update")
}

internal suspend fun PhoneSync.revoke(account: SyncAccount, kid: String, kind: String) {
    val (route, headers) = authenticatedRoute(account, key = true)
    val base = route.base + "/api/v2/auth"
    val keys = route.request("$base/keys", headers = headers).body.objects("devices")
    for (key in keys.filter { it.str("kid") == kid && it.str("kind") == kind }) {
        val id = UUID.fromString(key.str("id"))
        require(route.request("$base/keys/devices/$id", "DELETE", headers = headers).status == 204)
    }
}

internal suspend fun PhoneSync.endSessions(account: SyncAccount, bindings: Set<String>) {
    val (route, headers) = authenticatedRoute(account, key = false)
    endVerifiedSessions(route, headers, bindings)
}

internal suspend fun SyncRoute.sessionPages(headers: Map<String, String>, consume: (JsonObject) -> Unit) {
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val url = "$base/api/v2/auth/sessions".toHttpUrl().newBuilder()
        cursor?.let { require(seen.add(it)); url.addQueryParameter("cursor", it) }
        val response = request(url.build().toString(), headers = headers)
        require(response.status == 200)
        val page = response.body.value("page")
        cursor = when (page["has_more"]) {
            JsonPrimitive(true) -> {
                require(response.body.objects("items").isNotEmpty())
                page.str("next_cursor")
            }
            JsonPrimitive(false) -> {
                require("next_cursor" !in page)
                null
            }
            else -> error("Missing session pagination state")
        }
        consume(response.body)
    } while (cursor != null)
}

internal suspend fun endVerifiedSessions(
    route: SyncRoute, headers: Map<String, String>, bindings: Set<String>,
    legacyIds: Set<String> = emptySet(), unknownTv: Boolean = false,
) {
    if (bindings.isEmpty() && legacyIds.isEmpty() && !unknownTv) return
    bindings.forEach { it.raw(32) }
    if (bindings.isNotEmpty()) withdrawTvApprovals(route, headers, bindings)
    val base = route.base + "/api/v2/auth"
    var review = false
    if (unknownTv) {
        // With no identifier we can only prove absence. Check the bounded invitation
        // list first so a redemption racing this read is covered by the session scan.
        val pending = route.request("$base/device/preapprovals", headers = headers)
        check(pending.status == 200 && "page" !in pending.body)
        review = pending.body.objects("items").isNotEmpty()
    }
    suspend fun sessions(): Set<String> {
        val ids = mutableSetOf<String>()
        var currentId: String? = null
        var sawCurrent = false
        route.sessionPages(headers) { page ->
            if (unknownTv) {
                val current = page.value("current_session")
                check(current["current"] == JsonPrimitive(true) && "binding" !in current)
                val id = current.str("id")
                check(currentId == null || currentId == id)
                currentId = id
            }
            for (item in page.objects("items")) {
                val id = item.str("id")
                val binding = if ("binding" in item) item.str("binding").also { it.raw(32) } else null
                if (id == currentId) {
                    check(!sawCurrent && item["current"] == JsonPrimitive(true) && binding == null)
                    sawCurrent = true
                } else if (binding in bindings) {
                    if (unknownTv) check(item["current"] == JsonPrimitive(false))
                    ids.add(id)
                } else if (unknownTv || "device_id" in item && item.str("device_id") in legacyIds) {
                    review = true
                }
            }
        }
        if (unknownTv) check(sawCurrent)
        return ids
    }
    val ids = sessions()
    for (id in ids) {
        val url = "$base/sessions".toHttpUrl().newBuilder().addPathSegment(id).build()
        require(url.pathSegments.last() == id && id !in setOf(".", ".."))
        try {
            require(route.request(url.toString(), "DELETE", headers = headers).status == 204)
        } catch (e: SyncProblem) {
            if (e.status != 404) throw e
        }
    }
    if (ids.isNotEmpty()) check(sessions().isEmpty())
    // A device ID can also identify a manual login or a different pairing.
    check(!review)
}
