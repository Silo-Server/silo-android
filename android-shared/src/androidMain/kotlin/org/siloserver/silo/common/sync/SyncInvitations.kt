package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private fun JsonObject.inboxMessage(account: SyncAccount, join: String, address: String, fingerprint: String): JsonObject {
    val expires = Instant.parse(str("expires_at"))
    val issued = Instant.now()
    require(expires.isAfter(issued))
    return buildJsonObject {
        put("type", "addServer")
        put("serverId", account.serverId)
        put("accountId", account.accountId)
        put("joinId", join)
        put("serverName", account.server)
        put("endpoints", JsonArray(listOf(emptyBody.set("url", address).set("kind", "public"))))
        put("deviceCode", str("device_code"))
        put("fingerprint", fingerprint)
        put("issuedAt", stamp(issued.toEpochMilli()))
        put("expiresAt", stamp(minOf(expires, issued.plusSeconds(30L * 86400)).toEpochMilli()))
    }
}

internal suspend fun PhoneSync.inviteTv(state: JsonObject, tvId: String, account: SyncAccount): JsonObject {
    val doc = state.book()
    val tv = doc.publicDevice(tvId)
    require(tv.str("kind") == "tv")
    val inbox = tv.value("inbox")
    val id = inbox.str("id")
    val status = http.request("${httpsAddress(state.str("store"))}/v1/inboxes/$id/status", headers = state.deviceHeaders()).body
    val note = status.optional("note")?.raw(2040)
    var inventory = inbox
    if (note != null) {
        val number = ByteBuffer.wrap(note).long
        if (number > inbox.number("last_note")) {
            val keys = SyncFrames(inbox.str("key").raw(32), id.raw(32), "note")
            val plain = keys.open(note, number).json()
            val prints = plain.getValue("fingerprints").jsonArray
            require(plain.str("type") == "fingerprints" && prints.size <= 16 && prints.distinct().size == prints.size)
            prints.forEach { it.jsonPrimitive.content.raw(32) }
            inventory = inventory.with("fingerprints" to prints).set("last_note", number)
        }
    }
    val used = inventory.stringList("used_fingerprints")
    val fingerprint = inventory.stringList("fingerprints").first { it !in used }.also { it.raw(32) }
    val server = requireNotNull(doc.server(account.serverId))
    val join = requireNotNull(server.account(account.accountId)).str("added_at")
    val (route, sessionHeaders) = authenticatedRoute(account, key = false)
    val capability = route.request(route.base + "/api/v2/auth/device/capability").body
    require(capability.str("state") == "available" && capability["preapprove"] == JsonPrimitive(true))
    val profiles = route.request(route.base + "/api/v2/profiles", headers = sessionHeaders).body.objects("items")
    val main = profiles.single { it["is_primary"] == JsonPrimitive(true) }
    val headers = if (sessionHeaders["X-Profile-Id"] == null && main["has_pin"] != JsonPrimitive(true)) {
        sessionHeaders + ("X-Profile-Id" to main.str("id"))
    } else sessionHeaders
    require(headers["X-Profile-Id"] == main.str("id"))
    if (main["has_pin"] == JsonPrimitive(true)) require(!headers["X-Profile-Token"].isNullOrBlank())
    val url = route.base
    val reserved = inventory.with("used_fingerprints" to (used + fingerprint).asStrings())
    val ref = emptyBody.set("server_id", account.serverId).set("account_id", account.accountId)
        .set("join_id", join).set("binding", fingerprint)
    val nextTv = tv.with("inbox" to reserved, "servers" to (tv.stringList("servers") + account.serverId).asStrings())
        .replaceRow("tv_bindings", ref) { it.str("binding") }
    val next = store.commitList(state, doc.replaceRow("devices", nextTv))
    val endpoint = "$url/api/v2/auth/device"
    val approval = route.request("$endpoint/preapprove", "POST", buildJsonObject {
        put("device_name", tv.str("name"))
        put("device_platform", tv.optional("platform") ?: "tv")
        put("binding", fingerprint)
    }, headers).body
    val approvalId = UUID.fromString(approval.str("id")).toString()
    val job = ref.set("id", approvalId).set("tv", tvId).set("inbox", id)
        .with("message" to approval.inboxMessage(account, join, url, fingerprint))
    val staged = next.replaceRow("invitations", job).also(vault::write)
    return reconcileInvitations(staged)
}

data class TvInvitation(val id: String, val tv: String, val name: String)

internal fun JsonObject.invitations(): List<TvInvitation> = rows("invitations").map { row ->
    val account = book().server(row.str("server_id"))?.account(row.str("account_id"))
    TvInvitation(row.str("id"), row.str("tv"), account?.optional("name") ?: row.str("account_id"))
}

suspend fun PhoneSync.withdraw(invitation: TvInvitation) = run {
    val local = store.refresh(it)
    val item = requireNotNull(local.member("invitations", invitation.id))
    require(item.str("tv") == invitation.tv)
    val state = local.replaceRow("invitations", item.set("withdraw", stamp())).also(vault::write)
    reconcileInvitations(state)
    Unit
}

private suspend fun PhoneSync.withdraw(item: JsonObject, account: SyncAccount) {
    val leaving = vault.read().rows("departures").singleOrNull { it.accountKey() == item.accountKey() }
    val (route, headers) = if (leaving == null) authenticatedRoute(account, key = false) else {
        val (base, credentials) = requireNotNull(session(account))
        http.selectRoute(leaving.value("server"), base, false, consent) to credentials
    }
    val id = UUID.fromString(item.str("id"))
    try {
        require(route.request("${route.base}/api/v2/auth/device/preapprovals/$id", "DELETE", headers = headers).status == 204)
    } catch (e: SyncProblem) {
        if (e.status != 404) throw e
    }
}

/** Keep a pending send across crashes, including a lost response after the store accepted the write. */
internal suspend fun PhoneSync.reconcileInvitations(local: JsonObject): JsonObject {
    var state = local
    for (item in local.rows("invitations")) {
        try {
            val target = SyncAccount(item.str("server_id"), item.str("account_id"), "", "")
            val doc = state.book()
            val tv = doc.member("devices", item.str("tv"))
            val inbox = tv?.value("inbox")
            val message = item.value("message")
            val id = item.str("inbox")
            val join = doc.server(target.serverId)?.account(target.accountId)?.optional("added_at")
            val expired = !message.validOffer(Instant.now())
            val cancelled = "withdraw" in item || tv == null || inbox?.optional("id") != id || join != item.str("join_id")
            if (cancelled || expired) {
                if (!expired) withdraw(item, target)
                state = state.dropRow("invitations", item.str("id")).also(vault::write)
                continue
            }
            val current = requireNotNull(inbox)
            val address = httpsAddress(state.str("store"))
            val status = http.request("$address/v1/inboxes/$id/status", headers = state.deviceHeaders()).body
            if ("sent" in item) {
                if (status.number("waiting") == 0L) {
                    withdraw(item, target)
                    state = state.dropRow("invitations", item.str("id")).also(vault::write)
                }
                continue
            }
            val frame = item.sealedInvitation(current, status.number("last_entry"), System.currentTimeMillis())
            if (frame !== item) state = state.replaceRow("invitations", frame).also(vault::write)
            val body = emptyBody.set("entry", frame.str("sealed")).set("retention", "offer")
            try {
                require(http.request("$address/v1/inboxes/$id/entries", "PUT", body, state.deviceHeaders()).status == 201)
            } catch (problem: SyncProblem) {
                // An earlier write could have arrived. Preserve the approval and retry with a new number.
                if (problem.status == 409) {
                    state = state.replaceRow("invitations", JsonObject(item - "sealed" - "counter")).also(vault::write)
                }
                continue
            }
            val newest = maxOf(current.number("last_entry"), frame.number("counter"))
            val delivered = requireNotNull(tv).with("inbox" to current.set("last_entry", newest))
            state = state.replaceRow("invitations", item.set("sent", stamp())).also(vault::write)
            state = store.commitList(state, doc.replaceRow("devices", delivered))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An offline server or full inbox does not block the remaining invitations.
        }
    }
    return state
}

/** An uncertain retry must reuse the same counter, IV and ciphertext. */
internal fun JsonObject.sealedInvitation(inbox: JsonObject, lastEntry: Long, now: Long): JsonObject {
    if ("sealed" in this) return this
    val counter = maxOf(now, inbox.number("last_entry") + 1, lastEntry + 1)
    require(counter in 1..9_007_199_254_740_991)
    val frames = SyncFrames(inbox.str("key").raw(32), inbox.str("id").raw(32), "entry")
    val bytes = value("message").toString().encodeToByteArray()
    require(bytes.size <= 1983)
    val sealed = frames.seal(counter, bytes + ByteArray(1983 - bytes.size) { 32 })
    return set("counter", counter).set("sealed", sealed.b64())
}
