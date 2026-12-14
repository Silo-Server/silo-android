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
            val old = row.optional("person_public_key")?.raw(65)?.kid() ?: return@accounts row
            if (old !in exposed) return@accounts row
            val prior = row.value("changed").optional("person_key") ?: row.optional("added_at")
            val previous = prior?.let { Instant.parse(it).toEpochMilli() } ?: 0L
            val time = stamp(maxOf(previous + 1, cutoff + 1, System.currentTimeMillis()))
            require(time.length == 24)
            val scalar = SyncKey.scalar()
            val signer = SyncKey.fromScalar(scalar)
            row.stamped("person_key", JsonPrimitive(scalar.b64()), time)
                .set("person_public_key", signer.point.b64())
                .with("retired_person_key_ids" to (row.stringList("retired_person_key_ids") + old).asStrings())
        }))
    }))
}

/** Check the public ID immediately before replacing a key. An unfamiliar server key always needs review. */
internal suspend fun PhoneSync.verifyReplacement(target: SyncAccount, row: JsonObject) {
    val (route, headers) = authenticatedRoute(target, key = true)
    val base = route.base + "/api/v2/auth/keys"
    val keys = route.request(base, headers = headers).body
    val current = keys.value("person_key").str("kid")
    val expected = row.str("person_public_key").raw(65)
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

/** Local exit work stores only the verified route, affected key IDs, and the exact login marker to detach. */
internal fun JsonObject.departures(previous: JsonObject, previousId: String = str("id")): JsonObject {
    val doc = book()
    var state = this
    for (account in previous.members()) {
        val sid = account.serverId
        val uid = account.accountId
        val original = requireNotNull(previous.server(sid))
        val join = original.account(uid)?.optional("added_at") ?: continue
        if (doc.server(sid)?.account(uid)?.optional("added_at") == join) continue
        val membership = "$sid/$uid"
        val history = doc.value("removed").member("accounts", membership) ?: continue
        if (history.str("at") < join) continue
        val saved = value("accounts").value(membership)
        if ("login" !in saved || saved.optional("join")?.let { it != join } == true) continue
        val affected = previous.rows("devices").flatMap { device ->
            (device.rows("keys") + device.rows("past_keys")).filter { it.accountKey() == membership }.map { it.str("kid") }
        }
        val refs = previous.rows("devices").flatMap { device ->
            device.rows("tv_bindings").filter { it.accountKey() == membership && it.str("join_id") == join }.map { it.str("binding") }
        }
        val mine = previous.publicDevice(previousId).rows("keys").firstOrNull { it.accountKey() == membership }
        val job = buildJsonObject {
            put("id", JsonArray(listOf(sid, uid, join).map(::JsonPrimitive)).canonical())
            put("server_id", sid)
            put("account_id", uid)
            put("saved", JsonObject(saved - "alias"))
            put("created", stamp())
            put("removed_at", history.str("at"))
            put("server", JsonObject(original.filterKeys { it in setOf("server_id", "tls_pin", "addresses") }))
            put("keys", affected.asStrings())
            put("bindings", refs.asStrings())
            if (mine != null) put("own", mine.str("kid"))
        }
        state = state.replaceRow("departures", job).with("accounts" to JsonObject(state.value("accounts") - membership))
    }
    return state
}

internal suspend fun PhoneSync.drainDepartures(initial: JsonObject): JsonObject {
    var state = initial
    for (original in state.rows("departures")) {
        val saved = original.value("saved")
        val localServer = saved.str("server")
        val localAccount = saved.str("account")
        val marker = saved.str("login")
        val target = SyncAccount(original.str("server_id"), original.str("account_id"), "", "")
        var job = original
        if ("auth" !in job && tokens.savedLoginId(localServer, localAccount) == marker) {
            job = captureDeparture(job) ?: continue
            state = state.replaceRow("departures", job).also(vault::write)
        }
        if (tokens.savedLoginId(localServer, localAccount) == marker &&
            !tokens.signOutSavedLogin(localServer, localAccount, marker)) continue
        profiles.forgetSession(target.serverId, target.accountId)
        if ("auth" !in job) continue
        // Wait for publication before leaving on behalf of other installations.
        val pending = state.rows("edits").any { it.str("type") == "leave" && it.accountKey() == job.accountKey() }
        if (pending && Instant.parse(job.str("created")).plusSeconds(60).isAfter(Instant.now())) continue
        if (pending && state.book().value("removed").rows("apps").any { app ->
            app.rows("revocations").any { it.accountKey() == job.accountKey() && it.appPending() }
        }) continue
        var connection: SyncRoute? = null
        if (!finishSessionWork { connection = http.selectRoute(job.value("server"), job.str("address"), true, consent) }) continue
        val route = requireNotNull(connection)
        var headers = mapOf("Authorization" to job.str("auth"))
        val bindings = job.stringList("bindings").toSet()
        val base = route.base + "/api/v2/auth"
        suspend fun complete(field: String, work: suspend () -> Unit) {
            if (field in job) return
            if (finishSessionWork {
                try {
                    work()
                } catch (expired: SyncProblem) {
                    val token = job.optional("refresh")
                    if (expired.status != 401 || token == null || "logout_done" in job) throw expired
                    val renewed = route.request("$base/refresh", "POST", emptyBody.set("refresh_token", token)).body
                    job = job.set("auth", "Bearer ${renewed.str("access_token")}").set("refresh", renewed.str("refresh_token"))
                    state = state.replaceRow("departures", job).also(vault::write)
                    headers = mapOf("Authorization" to job.str("auth"))
                    work()
                }
            }) {
                job = job.set(field, stamp())
                state = state.replaceRow("departures", job).also(vault::write)
            }
        }
        if (!pending) {
            complete("tv_done") { if (bindings.isNotEmpty()) endVerifiedSessions(route, headers, bindings) }
            complete("apps_done") {
                val (next, finished) = finishDepartureApps(state, job, route, headers)
                state = next
                check(finished)
            }
            // Unredeemed grants may still arrive. Keep authority to revoke them until settled.
            if ("apps_done" !in job) continue
        }
        complete("keys_done") {
            val known = if (pending) listOfNotNull(job.optional("own")) else job.stringList("keys")
            val devices = route.request("$base/keys", headers = headers).body.objects("devices")
            for (key in devices.filter { it.str("kid") in known && it.str("kind") == "device" }
                .sortedBy { it.str("kid") == job.optional("own") }) {
                val id = UUID.fromString(key.str("id"))
                require(route.request("$base/keys/devices/$id", "DELETE", headers = headers).status == 204)
            }
        }
        // A refused key deletion does not settle an independent password session.
        complete("logout_done") {
            try {
                require(route.request("$base/logout", "POST", emptyBody, headers).status == 204)
            } catch (e: SyncProblem) {
                if (e.status != 401 || e.problem != "session_expired") throw e
            }
        }
        if ("logout_done" in job && "keys_done" in job && "tv_done" in job && "apps_done" in job) {
            val doc = state.book()
            val removed = doc.value("removed")
            val old = removed.member("accounts", job.accountKey())
            if (old != null && "server_signout_at" !in old && old.str("at") == job.optional("removed_at")) {
                val next = removed.replaceRow("accounts", old.set("server_signout_at", stamp()))
                state = store.commitList(state, doc.with("removed" to next), revoking = true)
            }
            state = state.dropRow("departures", job.str("id")).also(vault::write)
        }
    }
    return state
}
