package org.siloserver.silo.common.sync

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Publish the replacement only inside the new epoch. A removed device never receives its scalar. */
internal fun JsonObject.replaceExposedKeys(removed: JsonObject): JsonObject {
    val exposed = removed.stringList("person_key_ids").toSet()
    if (exposed.isEmpty()) return this
    val cutoff = Instant.parse(removed.str("at")).toEpochMilli()
    return with("servers" to JsonArray(objects("servers").map { server ->
        server.with("accounts" to JsonArray(server.objects("accounts").map accounts@{ row ->
            val old = row.optional("person_public_key")?.raw(SIGNING_COMMITMENT_LENGTH)?.kid() ?: return@accounts row
            if (old !in exposed) return@accounts row
            val prior = row.value("changed").optional("person_key") ?: row.optional("added_at")
            val previous = prior?.let { Instant.parse(it).toEpochMilli() } ?: 0L
            val time = stamp(maxOf(previous + 1, cutoff + 1, System.currentTimeMillis()))
            require(time.length == 24)
            val seed = SyncSigningKey.seed()
            val signer = SyncSigningKey.fromSeed(seed)
            try {
                row.stamped("person_key", JsonPrimitive(seed.b64()), time)
                    .set("person_public_key", signer.publicKey.b64())
                    .with("retired_person_key_ids" to (row.stringList("retired_person_key_ids") + old).asStrings())
            } finally {
                signer.destroy()
                seed.fill(0)
            }
        }))
    }))
}

/** Check the public ID immediately before replacing a key. An unfamiliar server key always needs review. */
internal suspend fun PhoneSync.verifyReplacement(target: SyncAccount, row: JsonObject) {
    val (route, headers) = authenticatedRoute(target, key = true)
    val base = route.base + "/api/v2/auth/keys"
    val keys = route.request(base, headers = headers).body
    val current = keys.value("person_key").str("kid")
    val expected = row.str("person_public_key").raw(SIGNING_COMMITMENT_LENGTH)
    if (current == expected.kid()) return
    require(current in row.stringList("retired_person_key_ids"))
    val response = route.request("$base/person", "PUT", emptyBody.set("person_key", expected.b64()), headers)
    require(response.body.str("person_key_id") == expected.kid())
}

internal fun JsonObject.effectiveMarks(): JsonObject {
    val reopened = value("reopened")
    return JsonObject(value("settled").filter { (id, mark) -> reopened.text(id) < mark.jsonPrimitive.content })
}

internal fun JsonObject.reopenRetired(account: SyncAccount, live: Set<String>, now: String): JsonObject {
    if (live.isEmpty()) return this
    fun JsonObject.active() = accountKey() == account.key() && str("kid") in live
    val devices = mapRows("devices") { device ->
        device.mapRows("past_keys", { it.keyId() }) { key ->
            if (!key.active() || key.appPending()) key
            else key.set("reopened_at", maxOf(now, key.str("settled_at")))
        }
    }
    val removed = value("removed").mapRows("devices") { device ->
        val settled = device.effectiveMarks()
        var reopened = device.value("reopened")
        for (key in device.rows("keys").filter { it.active() }) {
            val kid = key.str("kid")
            if (kid in settled) reopened = reopened.set(kid, maxOf(now, settled.str(kid)))
        }
        if (reopened == device.value("reopened")) device else device.with("reopened" to reopened)
    }
    return devices.with("removed" to removed)
}

/** Server restores can bring back a key that an earlier cleanup settled. */
internal suspend fun PhoneSync.inspectRetiredKeys(doc: JsonObject): JsonObject {
    val settled = doc.rows("devices").flatMap { it.rows("past_keys").filterNot { key -> key.appPending() } } +
        doc.value("removed").rows("devices").flatMap { device ->
            val marks = device.effectiveMarks()
            device.rows("keys").filter { it.str("kid") in marks }
        }
    val candidates = settled.map { it.accountKey() }.toSet()
    var result = doc
    for (account in doc.members().filter { it.key() in candidates }) {
        try {
            val (route, headers) = authenticatedRoute(account, key = true)
            val live = route.request(route.base + "/api/v2/auth/keys", headers = headers).body.objects("devices")
                .filter { it.text("kind") == "device" && it.text("status") in setOf("active", "pending") }
                .map { it.str("kid") }.toSet()
            result = result.reopenRetired(account, live, stamp())
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // No fresh evidence from this account. Keep its existing marks.
        }
    }
    return result
}

internal suspend fun PhoneSync.settlePastKeys(doc: JsonObject): JsonObject {
    var updated = doc
    for (device in doc.objects("devices")) {
        if (device.rows("past_keys").isEmpty()) continue
        val keys = device.objects("past_keys").map { key ->
            val sid = key.str("server_id")
            val uid = key.str("account_id")
            if (doc.server(sid)?.account(uid) == null || !key.appPending()) return@map key
            if (!finishSessionWork { revoke(SyncAccount(sid, uid, "", ""), key.str("kid"), "device") }) return@map key
            val reopened = key.optional("reopened_at")?.let { Instant.parse(it).toEpochMilli() + 1 } ?: 0
            key.set("settled_at", stamp(maxOf(reopened, System.currentTimeMillis())))
        }
        updated = updated.replaceRow("devices", device.with("past_keys" to JsonArray(keys)))
    }
    return updated
}

internal suspend fun PhoneSync.settleDeviceKeys(doc: JsonObject, record: JsonObject): JsonObject {
    var settled = record.effectiveMarks()
    fun paid(kid: String) {
        val reopened = record.value("reopened").optional(kid)?.let { Instant.parse(it).toEpochMilli() + 1 } ?: 0
        settled = settled.set(kid, stamp(maxOf(reopened, System.currentTimeMillis())))
    }
    val exposed = record.stringList("person_key_ids")
    for (target in doc.members()) {
        val row = requireNotNull(doc.server(target.serverId)?.account(target.accountId))
        val owed = exposed.filter { it !in settled && it in row.stringList("retired_person_key_ids") }
        if (owed.isEmpty()) continue
        if (!finishSessionWork { verifyReplacement(target, row) }) continue
        for (kid in owed) paid(kid)
    }
    for (key in record.rows("keys")) {
        val kid = key.str("kid")
        if (kid in settled) continue
        val serverId = key.str("server_id")
        val accountId = key.str("account_id")
        val row = doc.server(serverId)?.account(accountId) ?: continue
        if (row.stringList("retired_person_key_ids").any { it in exposed && it !in settled }) continue
        if (finishSessionWork { revoke(SyncAccount(serverId, accountId, "", ""), kid, "device") }) {
            paid(kid)
        }
    }
    return JsonObject(record.value("settled") + settled)
}

internal fun JsonObject.departureJoin(): String =
    (optional("join_id") ?: value("saved").optional("join")).orEmpty().ifEmpty { EARLIEST }

/** Enrich an already queued departure after a conflict. Never attach keys belonging to a rejoin. */
private fun JsonObject.withEvidence(doc: JsonObject): JsonObject {
    val join = departureJoin()
    val live = doc.server(str("server_id"))?.account(str("account_id"))
    if (live != null && live.joinAt() != join) return this
    val devices = doc.rows("devices") + doc.value("removed").rows("devices")
    val keys = devices.flatMap { it.rows("keys") + it.rows("past_keys") }
        .filter { it.accountKey() == accountKey() }.map { it.str("kid") }
    var tvs = value("tv_history")
    for (device in devices.filter { it.isTvRecord() }) {
        val id = device.str("id")
        val old = tvs.value(id)
        val exact = device.rows("tv_bindings").filter { it.accountKey() == accountKey() && it.text("join_id") == join }
        val row = emptyBody.with(
            "ids" to (old.stringList("ids") + device.stringList("tv_device_ids")).asStrings(),
            "bindings" to (old.stringList("bindings") + exact.map { it.str("binding") }).asStrings(),
        )
        tvs = tvs.with(id to row)
    }
    val pairs = tvs.keys.map { tvs.value(it) }
    val legacy = pairs.filter { it.stringList("bindings").isEmpty() }
    var result = with("tv_history" to tvs,
        "keys" to (stringList("keys") + keys).asStrings(),
        "bindings" to (stringList("bindings") + pairs.flatMap { it.stringList("bindings") }).asStrings(),
        "legacy_ids" to legacy.flatMap { it.stringList("ids") }.asStrings(),
        "unknown_tv" to JsonPrimitive(legacy.any { it.stringList("ids").isEmpty() }))
    if (result["tv_history"] != get("tv_history")) result = JsonObject(result - "tv_done")
    if (result["keys"] != get("keys")) result = JsonObject(result - "keys_done")
    return result
}

internal fun JsonObject.departures(previous: JsonObject, previousId: String = str("id")): JsonObject {
    val doc = book()
    var state = this
    for (account in previous.members()) {
        val sid = account.serverId
        val uid = account.accountId
        val original = requireNotNull(previous.server(sid))
        val join = requireNotNull(original.account(uid)).joinAt()
        if (doc.server(sid)?.account(uid)?.joinAt() == join) continue
        val membership = account.key()
        val history = doc.value("removed").member("accounts", membership) ?: continue
        if (history.str("at") < join) continue
        val aliases = state.value("pending_aliases")
        if (aliases.value(membership).optional("join") == join) {
            state = state.with("pending_aliases" to JsonObject(aliases - membership))
        }
        val saved = value("accounts").value(membership)
        if ("login" !in saved || saved.optional("join")?.let { it.ifEmpty { EARLIEST } != join } == true) continue
        val mine = previous.publicDevice(previousId).rows("keys").firstOrNull { it.accountKey() == membership }
        val job = buildJsonObject {
            put("id", JsonArray(listOf(sid, uid, join).map(::JsonPrimitive)).canonical())
            put("server_id", sid)
            put("account_id", uid)
            put("join_id", join)
            put("name", account.name)
            put("server_name", account.server)
            put("saved", JsonObject(saved - "alias"))
            put("removed_at", history.departureAt())
            put("server", JsonObject(original.filterKeys { it in setOf("server_id", "tls_pin", "addresses") }))
            if (mine != null) put("own", mine.str("kid"))
        }.withEvidence(previous)
        state = state.replaceRow("departures", job).with("accounts" to JsonObject(state.value("accounts") - membership))
    }
    for (job in state.rows("departures")) {
        var updated = job.withEvidence(doc)
        // A newly learned grant can belong to the old join even if the account has rejoined.
        if ("apps_done" in job && doc.value("removed").rows("apps").any { app ->
                app.rows("revocations").any { it.accountKey() == job.accountKey() && it.appPending() }
            }) updated = JsonObject(updated - "apps_done")
        if (updated != job) state = state.replaceRow("departures", updated)
    }
    return state
}

/** Capture the exact original login in the same encrypted snapshot that
 * introduces a departure. Never persist a replacement credential here. */
internal suspend fun JsonObject.withDepartureAuthority(capture: suspend (JsonObject) -> JsonObject?): JsonObject {
    var state = this
    for (job in rows("departures")) {
        if ("auth" in job || "logout_done" in job) continue
        val captured = capture(JsonObject(job - "detached")) ?: continue
        require(captured["id"] == job["id"] && captured["saved"] == job["saved"] && "auth" in captured)
        state = state.replaceRow("departures", captured)
    }
    return state
}

/** The durable credential must precede local sign-out. A replacement
 * login belongs to a new session and can never stand in for this one. */
internal suspend fun JsonObject.detachDeparture(
    login: suspend () -> String?,
    capture: suspend () -> JsonObject?,
    detach: suspend () -> Boolean,
    forgetProfiles: (String) -> Unit,
    save: (JsonObject) -> Unit,
) {
    val marker = value("saved").str("login")
    var job = this
    if ("auth" !in job) {
        // Older clients could write detached without capturing authority.
        if ("detached" in job) {
            job = JsonObject(job - "detached")
            save(job)
        }
        if (login() != marker) return
        job = capture()?.takeIf { "auth" in it } ?: return
        save(job)
    }
    if ("detached" in job) return
    if ("login_detached" !in job) {
        if (login() == marker && !detach()) return
        job = job.set("login_detached", stamp())
        save(job)
    }
    // The token write may have committed before cancellation. Eviction is idempotent
    // and belongs to the original membership even if a new login now uses the slot.
    forgetProfiles(job.departureJoin())
    save(job.set("detached", stamp()))
}

internal suspend fun PhoneSync.detachDepartures(initial: JsonObject): JsonObject {
    var state = initial
    for (original in state.rows("departures")) {
        val saved = original.value("saved")
        val server = saved.str("server")
        val account = saved.str("account")
        original.detachDeparture(
            login = { tokens.savedLoginId(server, account) },
            capture = { captureDeparture(JsonObject(original - "detached")) },
            detach = { tokens.signOutSavedLogin(server, account, saved.str("login")) },
            forgetProfiles = { join -> profiles.forgetSession(original.str("server_id"), original.str("account_id"), join) },
            save = { state = state.replaceRow("departures", it).also(vault::write) },
        )
    }
    return state
}

internal fun JsonObject.published(job: JsonObject): Boolean = "record" !in this ||
    rows("edits").none { it.str("type") == "leave" && it.accountKey() == job.accountKey() }

internal fun JsonObject.departureComplete() = listOf("tv_done", "apps_done", "keys_done", "logout_done").all { it in this }

/** A retryable failure preserves authority. A definitive refusal still needs a separate logout. */
internal suspend fun SyncRoute.finishDeparture(
    initial: JsonObject,
    published: Boolean,
    save: (JsonObject) -> Unit,
    settleApps: suspend (Map<String, String>) -> Boolean,
): JsonObject {
    if (!published) return initial
    var job = initial
    var headers = mapOf("Authorization" to job.str("auth"))
    val base = "${this.base}/api/v2/auth"
    suspend fun complete(field: String, work: suspend () -> Unit): Boolean {
        if (field in job) return true
        var refused = false
        val success = finishSessionWork {
            try {
                try {
                    work()
                } catch (expired: SyncProblem) {
                    val token = job.optional("refresh")
                    if (expired.status != 401 || token == null || "logout_done" in job) throw expired
                    val renewed = request("$base/refresh", "POST", emptyBody.set("refresh_token", token)).body
                    job = job.set("auth", "Bearer ${renewed.str("access_token")}").set("refresh", renewed.str("refresh_token"))
                    save(job)
                    headers = mapOf("Authorization" to job.str("auth"))
                    work()
                }
            } catch (failure: SyncProblem) {
                refused = failure.status == 403
                throw failure
            }
        }
        if (success) {
            job = job.set(field, stamp())
            save(job)
        }
        return success || refused
    }
    if (!complete("tv_done") {
            endVerifiedSessions(this, headers, job.stringList("bindings").toSet(),
                job.stringList("legacy_ids").toSet(), job["unknown_tv"] == JsonPrimitive(true))
        }) return job
    if (!complete("apps_done") { check(settleApps(headers)) }) return job
    if (!complete("keys_done") {
            val known = job.stringList("keys")
            val devices = request("$base/keys", headers = headers).body.objects("devices")
            for (key in devices.filter { it.str("kid") in known && it.str("kind") == "device" }
                .sortedBy { it.str("kid") == job.optional("own") }) {
                val id = UUID.fromString(key.str("id"))
                require(request("$base/keys/devices/$id", "DELETE", headers = headers).status == 204)
            }
        }) return job
    complete("logout_done") {
        try {
            require(request("$base/logout", "POST", emptyBody, headers).status == 204)
        } catch (e: SyncProblem) {
            if (e.status != 401 || e.problem != "session_expired") throw e
        }
    }
    return job
}

internal suspend fun PhoneSync.drainDepartures(initial: JsonObject): JsonObject {
    var state = detachDepartures(initial)
    for (original in state.rows("departures")) {
        if ("auth" !in original || "detached" !in original || !state.published(original)) continue
        var job = original
        if (!job.departureComplete()) {
            var connection: SyncRoute? = null
            if (!finishSessionWork { connection = http.selectRoute(job.value("server"), job.str("address"), true, consent, credentials = true) }) continue
            val route = requireNotNull(connection)
            job = route.finishDeparture(job, state.published(job), { updated ->
                state = state.replaceRow("departures", updated).also(vault::write)
            }) { headers ->
                val (next, finished) = finishDepartureApps(state, original, route, headers)
                state = next
                finished
            }
        }
        if (!job.departureComplete()) continue
        val doc = state.book()
        val removed = doc.value("removed")
        val old = removed.member("accounts", job.accountKey())
        if (old != null && old.owesSignOut() && old.departureAt() == job.optional("removed_at")) {
            val next = removed.replaceRow("accounts", old.set("server_signout_at", stamp()))
            state = store.commitList(state, doc.with("removed" to next), revoking = true)
        }
        state = state.dropRow("departures", job.str("id")).also(vault::write)
    }
    return state
}
