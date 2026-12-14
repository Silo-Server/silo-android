package org.siloserver.silo.common.sync

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
            if (problem.status !in listOf(408, 429, 500, 502, 503, 504) || attempt == 2) return false
            val seconds = problem.retrySeconds ?: 1L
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

internal fun JsonObject.pendingCleanup(): Boolean {
    val removed = value("removed")
    if (removed.rows("accounts").any { it.rows("tv_notices").any { job -> "settled_at" !in job } }) return true
    if (removed.rows("apps").any { it.rows("revocations").any { job -> job.appPending() } }) return true
    if (rows("devices").any { device -> device.rows("past_keys").any {
        it.appPending() && server(it.str("server_id"))?.account(it.str("account_id")) != null
    } }) return true
    val people = rows("servers").flatMap { it.rows("accounts") }.flatMap { it.personIds() }.toSet()
    return removed.rows("devices").any { device ->
        val marks = device.effectiveMarks()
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
        for (ref in device.rows("tv_bindings")) {
            val server = ref.str("server_id")
            val binding = ref.str("binding")
            val mark = "$server/binding/$binding"
            if (mark in settled) continue
            val target = SyncAccount(server, ref.str("account_id"), "", "")
            if (!finishSessionWork { endSessions(target, setOf(binding)) }) continue
            settled = settled.set(mark, stamp())
        }
        for (server in device.stringList("servers")) {
            val refs = device.rows("tv_bindings").filter { it.str("server_id") == server }
            if (refs.isEmpty() || refs.any { "$server/binding/${it.str("binding")}" !in settled }) continue
            val ids = device.stringList("tv_device_ids")
            for (key in if (ids.isEmpty()) listOf(server) else ids.map { "$server/$it" }) {
                if (key !in settled) settled = settled.set(key, stamp())
            }
        }
        if (settled.isNotEmpty()) pending = pending.replaceRow("devices", device.with("settled" to settled))
    }
    doc = doc.with("removed" to pending)
    val next = if (doc != base) store.commitList(state, doc, revoking = true) else state
    return drainDepartures(reconcileInvitations(next))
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

internal suspend fun endVerifiedSessions(route: SyncRoute, headers: Map<String, String>, bindings: Set<String>) {
    require(bindings.isNotEmpty())
    bindings.forEach { it.raw(32) }
    withdrawTvApprovals(route, headers, bindings)
    val base = route.base + "/api/v2/auth"
    suspend fun sessions(): Set<String> {
        val ids = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val url = "$base/sessions".toHttpUrl().newBuilder()
            cursor?.let { require(seen.add(it)); url.addQueryParameter("cursor", it) }
            val response = route.request(url.build().toString(), headers = headers).body
            for (item in response.objects("items")) {
                if (item.optional("binding") in bindings) ids.add(item.str("id"))
            }
            cursor = response.optional("next_cursor")?.takeIf { it.isNotEmpty() }
        } while (cursor != null)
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
}
