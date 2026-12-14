package org.siloserver.silo.common.sync

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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

internal suspend fun PhoneSync.settleDeviceKeys(doc: JsonObject, record: JsonObject): JsonObject {
    var settled = record.value("settled")
    val exposed = record.stringList("person_key_ids")
    for (target in doc.members()) {
        val row = requireNotNull(doc.server(target.serverId)?.account(target.accountId))
        val owed = exposed.filter { it !in settled && it in row.stringList("retired_person_key_ids") }
        if (owed.isEmpty()) continue
        if (!finishSessionWork { verifyReplacement(target, row) }) continue
        for (kid in owed) settled = settled.set(kid, stamp())
    }
    for (key in record.rows("keys")) {
        val kid = key.str("kid")
        if (kid in settled) continue
        val serverId = key.str("server_id")
        val accountId = key.str("account_id")
        val row = doc.server(serverId)?.account(accountId) ?: continue
        if (row.stringList("retired_person_key_ids").any { it in exposed && it !in settled }) continue
        if (finishSessionWork { revoke(SyncAccount(serverId, accountId, "", ""), kid, "device") }) {
            settled = settled.set(kid, stamp())
        }
    }
    return settled
}

/** Local exit work stores only the verified route, affected key IDs, and the exact login marker to detach. */
internal fun JsonObject.departures(previous: JsonObject): JsonObject {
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
            device.rows("keys").filter { it.accountKey() == membership }.map { it.str("kid") }
        }
        val refs = previous.rows("devices").flatMap { device ->
            device.rows("tv_bindings").filter { it.accountKey() == membership && it.str("join_id") == join }.map { it.str("binding") }
        }
        val mine = previous.publicDevice(str("id")).rows("keys").firstOrNull { it.accountKey() == membership }
        val job = buildJsonObject {
            put("id", JsonArray(listOf(sid, uid, join).map(::JsonPrimitive)).canonical())
            put("server_id", sid)
            put("account_id", uid)
            put("saved", JsonObject(saved - "alias"))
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
            val (url, auth) = session(target) ?: continue
            if (tokens.savedLoginId(localServer, localAccount) != marker) continue
            job = job.set("address", url).set("auth", auth.getValue("Authorization"))
            state = state.replaceRow("departures", job).also(vault::write)
        }
        if (tokens.savedLoginId(localServer, localAccount) == marker &&
            !tokens.signOutSavedLogin(localServer, localAccount, marker)) continue
        profiles.forgetSession(target.serverId, target.accountId)
        val done = "auth" !in job || finishSessionWork {
            val route = http.selectRoute(job.value("server"), job.str("address"), true, consent)
            val headers = mapOf("Authorization" to job.str("auth"))
            val bindings = job.stringList("bindings").toSet()
            if (bindings.isNotEmpty()) endVerifiedSessions(route, headers, bindings)
            val base = route.base + "/api/v2/auth"
            val known = job.stringList("keys")
            val devices = route.request("$base/keys", headers = headers).body.objects("devices")
            for (key in devices.filter { it.str("kid") in known && it.str("kind") == "device" }
                .sortedBy { it.str("kid") == job.optional("own") }) {
                val id = UUID.fromString(key.str("id"))
                require(route.request("$base/keys/devices/$id", "DELETE", headers = headers).status == 204)
            }
            try {
                route.request("$base/logout", "POST", emptyBody, headers)
            } catch (e: SyncProblem) {
                if (e.status != 401) throw e
            }
        }
        if (done) state = state.dropRow("departures", job.str("id")).also(vault::write)
    }
    return state
}
