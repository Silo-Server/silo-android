package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun JsonObject.inboxMessage(account: SyncAccount, join: String, address: String, fingerprint: String): JsonObject {
    val expires = Instant.parse(str("expires_at"))
    val issued = Instant.now()
    require(expires.isAfter(issued))
    return buildJsonObject {
        put("type", "addServer")
        put("serverId", account.serverId)
        put("accountId", account.accountId)
        put("accountName", account.name.ifBlank { account.accountId })
        put("joinId", join)
        put("serverName", account.server)
        put("endpoints", JsonArray(listOf(emptyBody.set("url", address).set("kind", "public"))))
        put("deviceCode", str("device_code"))
        put("fingerprint", fingerprint)
        put("issuedAt", stamp(issued.toEpochMilli()))
        put("expiresAt", stamp(minOf(expires, issued.plusSeconds(30L * 86400)).toEpochMilli()))
    }
}

internal fun JsonObject.tvNote(inbox: JsonObject): JsonObject? {
    val note = optional("note")?.raw(2040) ?: return null
    val number = ByteBuffer.wrap(note).long
    if (number !in 1..9_007_199_254_740_991 || number < inbox.number("last_note")) return null
    val keys = SyncFrames(inbox.str("key").raw(32), inbox.str("id").raw(32), "note")
    val plain = keys.open(note, number).json()
    require(plain.str("type") == "fingerprints" && "fingerprints" in plain)
    for (field in listOf("fingerprints", "declined")) {
        val values = plain.stringList(field)
        require(values.size <= 16 && values.distinct().size == values.size)
        values.forEach { it.raw(32) }
    }
    return plain.set("number", number)
}

private suspend fun waitingApprovals(route: SyncRoute, headers: Map<String, String>, bindings: Set<String>): List<JsonObject> {
    val response = route.request("${route.base}/api/v2/auth/device/preapprovals", headers = headers)
    return response.body.objects("items").filter { it.str("binding") in bindings }
}

internal suspend fun withdrawTvApprovals(route: SyncRoute, headers: Map<String, String>, bindings: Set<String>) {
    val matches = waitingApprovals(route, headers, bindings)
    for (row in matches) {
        val id = UUID.fromString(row.str("id"))
        try {
            require(route.request("${route.base}/api/v2/auth/device/preapprovals/$id", "DELETE", headers = headers).status == 204)
        } catch (e: SyncProblem) {
            if (e.status != 404) throw e // Redemption raced withdrawal. The session scan follows.
        }
    }
    if (matches.isNotEmpty()) check(waitingApprovals(route, headers, bindings).isEmpty())
}

suspend fun PhoneSync.inviteWithPin(device: SyncDevice, account: SyncAccount, profile: String, pin: String) = run {
    inviteTv(store.refresh(it), device.id, account, profile, pin)
    Unit
}

internal suspend fun PhoneSync.inviteTv(
    state: JsonObject, tvId: String, account: SyncAccount, pinProfile: String? = null, pin: String? = null,
): JsonObject {
    val doc = state.book()
    val tv = doc.publicDevice(tvId)
    require(tv.str("kind") == "tv")
    val inbox = tv.value("inbox")
    val id = inbox.str("id")
    // A retry can arrive after another screen queued this same account for delivery.
    if (state.invitations().any { it.tv == tvId && it.matches(account) }) return state
    val status = http.request("${httpsAddress(state.str("store"))}/v1/inboxes/$id/status", headers = state.deviceHeaders()).body
    val note = status.tvNote(inbox)
    val inventory = if (note == null || note.number("number") == inbox.number("last_note")) inbox else {
        inbox.with("fingerprints" to note.getValue("fingerprints")).set("last_note", note.number("number"))
    }
    val used = inventory.stringList("used_fingerprints")
    val stock = inventory.stringList("fingerprints")
    val fingerprint = stock.firstOrNull { it !in used }
    if (fingerprint == null) {
        // Exclude local sends which have not yet reached the reader.
        val sending = state.rows("invitations").filter { it.optional("inbox") == id && "sent" !in it }
            .map { it.str("binding") }
        val spent = stock.filter { it in used && it !in sending }.distinct().take(16)
        if (spent.isNotEmpty()) {
            val now = Instant.now()
            val message = emptyBody.set("type", "refreshFingerprints").set("issuedAt", stamp(now.toEpochMilli()))
                .set("expiresAt", stamp(now.plusSeconds(30L * 86400).toEpochMilli())).with("fingerprints" to spent.asStrings())
            val counter = deliver(state, inventory, message, "offer")
            val updated = tv.with("inbox" to inventory.set("last_entry", counter))
            store.commitList(state, doc.replaceRow("devices", updated))
        }
        error("Waiting for the TV to replenish its invitation keys")
    }
    fingerprint.raw(32)
    val server = requireNotNull(doc.server(account.serverId))
    val join = requireNotNull(server.account(account.accountId)).joinAt()
    val (route, sessionHeaders) = authenticatedRoute(account, key = false)
    val url = httpsAddress(route.endpoint)
    if (route.presented != null) {
        // The TV receives only a URL. Check it without the phone's deployment key before reserving a fingerprint.
        val identity = http.request("$url/api/v2/system/identity")
        require(identity.status == 200 && identity.body.str("server_id") == account.serverId)
    }
    val capability = route.request(route.base + "/api/v2/auth/device/capability").body
    require(capability.str("state") == "available" && capability["preapprove"] == JsonPrimitive(true))
    val profiles = route.request(route.base + "/api/v2/profiles", headers = sessionHeaders).body.objects("items")
    val main = profiles.single { it["is_primary"] == JsonPrimitive(true) }
    val profile = main.str("id")
    require(sessionHeaders["X-Profile-Id"] == profile ||
        (sessionHeaders["X-Profile-Id"] == null && sessionHeaders["X-Profile-Token"] == null))
    val headers = if (main["has_pin"] == JsonPrimitive(true) && sessionHeaders["X-Profile-Token"].isNullOrBlank()) {
        if (pinProfile != profile || pin.isNullOrEmpty()) throw EnrollmentPinRequired(profile)
        val bearer = mapOf("Authorization" to sessionHeaders.getValue("Authorization"))
        route.enrollmentHeaders(bearer, profile, pin).also { require(it["X-Profile-Id"] == profile) }
    } else {
        sessionHeaders + ("X-Profile-Id" to profile)
    }
    val reserved = inventory.with("used_fingerprints" to (used + fingerprint).asStrings())
    val ref = emptyBody.set("server_id", account.serverId).set("account_id", account.accountId)
        .set("join_id", join).set("binding", fingerprint)
    val nextTv = tv.with("inbox" to reserved, "servers" to (tv.stringList("servers") + account.serverId).asStrings())
        .replaceRow("tv_bindings", ref) { it.str("binding") }
    val next = store.commitList(state, doc.replaceRow("devices", nextTv))
    val endpoint = "${route.base}/api/v2/auth/device"
    // A lost creation response has no recoverable device code. Withdraw by binding on retry.
    val opening = ref.set("id", fingerprint).set("tv", tvId).set("inbox", id).set("withdraw", stamp())
    vault.write(next.replaceRow("invitations", opening))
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

data class TvInvitation(
    val id: String,
    val tv: String,
    val name: String,
    private val serverId: String,
    private val accountId: String,
    val sent: Boolean,
    private val active: Boolean,
) {
    fun matches(account: SyncAccount): Boolean =
        active && account.serverId == serverId && account.accountId == accountId
}

internal fun JsonObject.invitations(): List<TvInvitation> {
    val jobs = rows("invitations")
    if (jobs.isEmpty()) return emptyList()
    val doc = book()
    val now = Instant.now()
    return jobs.map { row ->
        val serverId = row.str("server_id")
        val accountId = row.str("account_id")
        val account = doc.server(serverId)?.account(accountId)
        val tv = row.str("tv")
        val inbox = doc.member("devices", tv)?.value("inbox")?.optional("id")
        val active = "withdraw" !in row && inbox != null && inbox == row.optional("inbox") &&
            account != null && account.joinAt() == row.optional("join_id") &&
            ("message" !in row || row.value("message").validOffer(now))
        TvInvitation(row.str("id"), tv, account?.optional("name") ?: accountId, serverId, accountId, "sent" in row, active)
    }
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
        http.selectRoute(leaving.value("server"), base, false, consent, credentials = true) to credentials
    }
    withdrawTvApprovals(route, headers, setOf(item.str("binding")))
}

/** Keep a pending send across crashes, including a lost response after the store accepted the write. */
internal suspend fun PhoneSync.reconcileInvitations(local: JsonObject): JsonObject {
    var state = discoverInvitations(local)
    var storeThrottled = false
    for (item in state.rows("invitations")) {
        try {
            val target = SyncAccount(item.str("server_id"), item.str("account_id"), "", "")
            val doc = state.book()
            val tv = doc.member("devices", item.str("tv"))
            val inbox = tv?.value("inbox")
            val message = item.value("message")
            val id = item.str("inbox")
            val join = doc.server(target.serverId)?.account(target.accountId)?.joinAt()
            val expired = "message" in item && !message.validOffer(Instant.now())
            val cancelled = "withdraw" in item || tv == null || inbox?.optional("id") != id || join != item.str("join_id")
            if (cancelled || expired) {
                if (!expired) withdraw(item, target)
                state = state.dropRow("invitations", item.str("id")).also(vault::write)
                continue
            }
            // Withdrawals above use the member server, independently of the store.
            if (storeThrottled) continue
            val current = requireNotNull(inbox)
            val address = httpsAddress(state.str("store"))
            val status = try {
                http.request("$address/v1/inboxes/$id/status", headers = state.deviceHeaders()).body
            } catch (problem: SyncProblem) {
                if (problem.isRateLimited && !problem.isLimitReached) storeThrottled = true
                continue
            }
            if ("sent" in item) {
                val declined = status.tvNote(current)?.stringList("declined").orEmpty()
                val handled = "position" in item && "acknowledged_through" in status &&
                    item.number("position") <= status.number("acknowledged_through")
                if (item.str("binding") in declined || handled) {
                    withdraw(item, target)
                    state = state.dropRow("invitations", item.str("id")).also(vault::write)
                }
                continue
            }
            val frame = item.sealedInvitation(current, status.number("last_entry"), System.currentTimeMillis())
            if (frame !== item) state = state.replaceRow("invitations", frame).also(vault::write)
            val body = emptyBody.set("entry", frame.str("sealed")).set("retention", "offer")
            val position = try {
                val response = http.request("$address/v1/inboxes/$id/entries", "PUT", body, state.deviceHeaders())
                require(response.status == 201)
                response.body.number("position")
            } catch (problem: SyncProblem) {
                // An earlier write could have arrived. Preserve the approval and retry with a new number.
                if (problem.status == 409) {
                    state = state.replaceRow("invitations", JsonObject(item - "sealed" - "counter")).also(vault::write)
                }
                if (problem.isRateLimited && !problem.isLimitReached) storeThrottled = true
                continue
            }
            val newest = maxOf(current.number("last_entry"), frame.number("counter"))
            val delivered = requireNotNull(tv).with("inbox" to current.set("last_entry", newest))
            state = state.replaceRow("invitations", item.set("sent", stamp()).set("position", position)).also(vault::write)
            state = store.commitList(state, doc.replaceRow("devices", delivered))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // An offline server or full inbox does not block the remaining invitations.
        }
    }
    return state
}

/** Another phone may be the only device online after the approving phone has left. */
private suspend fun PhoneSync.discoverInvitations(local: JsonObject): JsonObject {
    val doc = local.book()
    val references = doc.rows("devices").flatMap { tv ->
        val inbox = tv.value("inbox").optional("id") ?: return@flatMap emptyList()
        tv.rows("tv_bindings").filter { it.str("binding") in tv.value("inbox").stringList("used_fingerprints") }
            .map { it.set("tv", tv.str("id")).set("inbox", inbox) }
    }
    var state = local
    for ((key, refs) in references.groupBy { it.accountKey() }) {
        try {
            val account = SyncAccount(refs.first().str("server_id"), refs.first().str("account_id"), "", "")
            val (route, headers) = authenticatedRoute(account, key = false)
            val pending = waitingApprovals(route, headers, refs.map { it.str("binding") }.toSet())
            val jobs = state.rows("invitations").filterNot { job ->
                job.accountKey() == key && "sent" in job && "withdraw" !in job &&
                    pending.none { it.str("id") == job.str("id") }
            }
            var updated = state.with("invitations" to JsonArray(jobs))
            for (row in pending) {
                val ref = refs.singleOrNull { it.str("binding") == row.str("binding") } ?: continue
                if (jobs.any { it.str("binding") == ref.str("binding") }) continue
                val job = ref.set("id", UUID.fromString(row.str("id")).toString()).set("remote", stamp()).set("sent", stamp())
                updated = updated.replaceRow("invitations", job)
            }
            if (updated != state) state = updated.also(vault::write)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Keep the last confirmed approvals until this account is reachable.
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
