package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun JsonObject.sameJoin(other: JsonObject) = listOf("serverId", "accountId", "joinId").all { str(it) == other.str(it) }
private fun JsonObject.time(field: String): Instant {
    val raw = str(field)
    val instant = Instant.parse(raw)
    require(stamp(instant.toEpochMilli()) == raw)
    return instant
}

internal fun JsonObject.validOffer(now: Instant): Boolean = runCatching {
    val issued = time("issuedAt")
    val expires = time("expiresAt")
    expires.isAfter(issued) && expires <= issued.plus(30, ChronoUnit.DAYS) && now.isBefore(expires)
}.getOrDefault(false)

// A preapproved device code belongs to one route. Unlike an interactive
// push, this invitation cannot start a new approval on an alternative.
private fun JsonObject.invitationEndpoint(): String? = runCatching {
    httpsAddress(objects("endpoints").single().str("url"))
}.getOrNull()

internal fun JsonObject.savedInvitationEndpoint(): String? =
    invitationEndpoint()?.takeIf { this["url"] == JsonPrimitive(it) }

internal fun JsonObject.checkedScope(): JsonObject {
    val server = str("serverId")
    val account = str("accountId")
    time("joinId")
    return emptyBody.set("serverId", server).set("accountId", account).set("joinId", str("joinId"))
}

internal fun tvSlot(device: String): JsonObject = buildJsonObject {
    put("id", device)
    put("accounts", noItems)
    put("withdrawn", noItems)
    put("offers", noItems)
    put("secrets", noItems)
    put("cursor", 0)
    put("acked", 0)
    put("entry", 0)
    put("note", 0)
}

internal fun JsonObject.ownedLogin(scope: JsonObject) = rows("accounts").singleOrNull { it.sameJoin(scope) }
internal fun JsonObject.withoutOffer(item: JsonObject) =
    with("offers" to JsonArray(rows("offers").filterNot { it.sameJoin(item) }))

/** The read cursor can pass an offer so a later removal still takes effect. Its acknowledgement must wait. */
internal fun JsonObject.ackThrough() = rows("offers").minOfOrNull { it.number("position") - 1 } ?: number("cursor")

internal fun JsonObject.offerSecret(fingerprint: String): JsonObject? =
    member("secrets", fingerprint) ?: member("retiredSecrets", fingerprint)

internal fun JsonObject.mail(item: JsonObject, counter: Long, position: Long, now: Instant): JsonObject {
    require(counter in 1..9_007_199_254_740_991)
    if (counter <= number("entry") || position <= number("cursor")) return this
    val moved = set("cursor", position).set("entry", counter)
    if (item.optional("type") == "refreshFingerprints" && item.validOffer(now)) {
        val spent = item.stringList("fingerprints")
        require(spent.size in 1..16 && spent.distinct().size == spent.size)
        spent.forEach { it.raw(32) }
        return moved.with("refresh" to (stringList("refresh") + spent).asStrings())
    }
    val scope = runCatching { item.time("issuedAt"); item.checkedScope() }.getOrNull() ?: return this
    return when (item.str("type")) {
        "addServer" -> {
            if (!item.validOffer(now) || ownedLogin(scope) != null || rows("withdrawn").any { it.sameJoin(scope) }) return moved
            val fingerprint = item.optional("fingerprint") ?: return moved
            if (item.optional("deviceCode").isNullOrBlank() || offerSecret(fingerprint) == null) return moved
            if (rows("offers").any { it.str("fingerprint") == fingerprint }) return moved
            val url = item.invitationEndpoint() ?: return moved.retireFingerprint(fingerprint, declined = true)
            val accountName = item.optional("accountName")?.takeIf { it.isNotBlank() } ?: scope.str("accountId")
            item.optional("serverName") // Validate the optional display field before saving this offer.
            val offer = item.set("url", url).set("position", position).set("accountName", accountName)
            val previous = rows("offers").firstOrNull { it.sameJoin(scope) }
            val next = if (previous == null) moved else moved.retireOffer(previous)
            next.with("offers" to JsonArray(next.rows("offers") + offer))
        }
        "removeServer" -> {
            val removed = rows("withdrawn").filterNot { it.sameJoin(scope) } + scope
            val held = rows("offers").firstOrNull { it.sameJoin(scope) }
            val next = if (held == null) moved else moved.retireOffer(held)
            next.with("withdrawn" to JsonArray(removed))
        }
        else -> this
    }
}

internal fun JsonObject.retireOffer(offer: JsonObject, declined: Boolean = false): JsonObject {
    return discardUninstalled(offer).withoutOffer(offer).retireFingerprint(offer.str("fingerprint"), declined)
}

private fun JsonObject.retireFingerprint(fingerprint: String, declined: Boolean): JsonObject {
    val next = dropRow("secrets", fingerprint).dropRow("retiredSecrets", fingerprint)
    if (!declined) return next
    val history = (stringList("declined") - fingerprint + fingerprint).takeLast(16)
    return next.with("declined" to JsonArray(history.map(::JsonPrimitive))).set("publish", 1)
}

// A single-use approval may have been collected but not installed. A
// withdrawal, expiry or decline must clean up that server session too.
private fun JsonObject.discardUninstalled(offer: JsonObject): JsonObject {
    val id = offer.str("fingerprint")
    val received = member("received", id) ?: return this
    val login = received.value("tokens")
    val logout = emptyBody.set("id", id).set("serverId", received.str("serverId")).set("url", received.str("url"))
        .set("access", login.str("access_token")).set("refresh", login.str("refresh_token"))
    return dropRow("received", id).replaceRow("logouts", logout)
}

internal fun JsonObject.closeReader(): JsonObject {
    val closing = rows("offers").fold(this) { slot, offer -> slot.discardUninstalled(offer) }
    return JsonObject(closing - "inbox" - "pendingNote" - "pendingThrough" - "declined" - "publish" - "retiredSecrets" - "refresh")
        .with("offers" to noItems, "secrets" to noItems)
}

internal fun JsonObject.addSecrets(): JsonObject {
    val current = rows("secrets")
    val secrets = current + List(16 - current.size) {
        val secret = random()
        emptyBody.set("id", secret.hash().b64()).set("value", secret.b64())
    }
    return with("secrets" to JsonArray(secrets))
}

internal fun JsonObject.fingerprints() = JsonArray(rows("secrets").map { JsonPrimitive(it.str("id")) })

internal fun JsonObject.nextRetirement(): Instant? {
    if ("inbox" !in this || stringList("refresh").isEmpty()) return null
    val held = rows("offers").map { it.str("fingerprint") }.toSet()
    return rows("retiredSecrets").filterNot { it.str("id") in held }.minOfOrNull { it.time("until") }
}

internal class TvInbox(private val http: SyncTransport, private val clock: () -> Instant) {
    constructor(http: SyncTransport) : this(http, Instant::now)

    suspend fun refresh(
        original: JsonObject,
        save: (JsonObject) -> Unit,
        applyRemovals: suspend (JsonObject) -> JsonObject,
    ): JsonObject {
        var current = original
        // Earlier readers saved the first usable address alongside the original
        // endpoints. Retire ambiguous choices before processing newer entries.
        for (offer in original.rows("offers")) {
            if (offer.savedInvitationEndpoint() == null) current = current.retireOffer(offer, declined = true)
        }
        if (current != original) save(current)
        if ("inbox" !in current) return current
        try {
            current = applyRemovals(read(current, save))
            ack(current) { current = it; save(it) }
        } catch (problem: SyncProblem) {
            if (problem.status != 404) throw problem
            current = current.closeReader().also(save)
        }
        return current
    }

    suspend fun read(original: JsonObject, save: (JsonObject) -> Unit): JsonObject {
        val inbox = original.value("inbox")
        val id = inbox.str("inboxId")
        val key = inbox.str("inboxKey").raw(32)
        val salt = id.raw(32)
        val endpoint = "${httpsAddress(inbox.str("storeURL"))}/v1/inboxes/$id"
        val headers = mapOf("Sync-Inbox-Token" to inbox.str("readerToken"))
        val frames = SyncFrames(key, salt, "entry")
        val response = http.request("$endpoint?after=${original.number("cursor")}&v=2", headers = headers)
        var slot = original
        for (row in response.body.objects("entries")) {
            val position = row.number("position")
            if (position <= slot.number("cursor")) continue
            // Position belongs to the store. Only an authenticated, readable entry can advance entry.
            slot = try {
                val blob = row.str("entry").raw(2040)
                val counter = ByteBuffer.wrap(blob).long
                val item = frames.open(blob, counter).also { require(it.size == 1983) }.json()
                slot.mail(item, counter, position, clock())
            } catch (_: Exception) {
                slot
            }.set("cursor", position)
        }
        // Reduce an entire response before retiring spares, including offers after a refresh request.
        val now = clock()
        for (offer in slot.rows("offers")) {
            if (!offer.validOffer(now)) slot = slot.retireOffer(offer)
        }
        // Another phone can still deliver a previously reserved offer for a full invitation lifetime.
        val held = slot.rows("offers").map { it.str("fingerprint") }.toSet()
        val retired = slot.rows("retiredSecrets").filter { it.str("id") in held || it.time("until") > now }
        val requested = slot.stringList("refresh").toSet() - held
        val spares = slot.rows("secrets")
        val retiring = spares.filter { it.str("id") in requested }.take((64 - retired.size).coerceAtLeast(0))
        if (retiring.isNotEmpty() || "retiredSecrets" in slot) {
            val until = stamp(now.plus(30, ChronoUnit.DAYS).toEpochMilli())
            slot = slot.with("secrets" to JsonArray(spares - retiring.toSet()),
                "retiredSecrets" to JsonArray(retired + retiring.map { it.set("until", until) }))
        }
        if ("refresh" in slot) {
            // Only retain blocked requests for current stock. Delayed offers
            // get first claim before each retry, including on an empty read.
            val waiting = slot.rows("secrets").map { it.str("id") }.filter { it in requested }
            slot = if (waiting.isEmpty()) JsonObject(slot - "refresh") else slot.with("refresh" to waiting.asStrings())
        }
        if (slot != original) save(slot)
        return slot
    }

    suspend fun ack(slot: JsonObject, save: (JsonObject) -> Unit) {
        val through = slot.ackThrough()
        if (through <= slot.number("acked") && slot.rows("secrets").size == 16 && "pendingNote" !in slot && "publish" !in slot) return
        val inbox = slot.value("inbox")
        val id = inbox.str("inboxId")
        val endpoint = "${httpsAddress(inbox.str("storeURL"))}/v1/inboxes/$id"
        val headers = mapOf("Sync-Inbox-Token" to inbox.str("readerToken"))
        val pending = if ("pendingNote" in slot) slot else {
            val next = JsonObject(slot - "publish").addSecrets()
            val note = next.number("note") + 1
            var message = emptyBody.set("type", "fingerprints").with("fingerprints" to next.fingerprints())
            next["declined"]?.let { message = message.with("declined" to it) }
            val plain = message.toString()
                .padEnd(1983, ' ').encodeToByteArray()
            val blob = SyncFrames(inbox.str("inboxKey").raw(32), id.raw(32), "note").seal(note, plain)
            next.set("note", note).set("pendingNote", blob.b64()).set("pendingThrough", through).also(save)
        }
        val position = if ("pendingThrough" in pending) pending.number("pendingThrough") else through
        val body = emptyBody.set("through", position).set("note", pending.str("pendingNote"))
        require(http.request("$endpoint/ack?v=2", "POST", body, headers).status == 204)
        val confirmed = JsonObject(pending - "pendingNote" - "pendingThrough").set("acked", position)
        save(confirmed)
        // A decision can follow an uncertain note write. Publish the changed stock after its retry.
        if (position < through || confirmed.rows("secrets").size < 16 || "publish" in confirmed) ack(confirmed, save)
    }
}

/** Only the retired session may be used for its logout. Persist a rotation before another attempt. */
internal suspend fun finishTvLogout(http: SyncTransport, job: JsonObject, save: (JsonObject) -> Unit) {
    val base = httpsAddress(job.str("url")) + "/api/v2/auth"
    suspend fun logout(access: String) {
        require(http.request("$base/logout", "POST", emptyBody, mapOf("Authorization" to "Bearer $access")).status == 204)
    }
    try {
        logout(job.str("access"))
    } catch (expired: SyncProblem) {
        if (expired.status != 401) throw expired
        val refreshed = try {
            http.request("$base/refresh", "POST", emptyBody.set("refresh_token", job.str("refresh"))).body
        } catch (invalid: SyncProblem) {
            if (invalid.status == 401) return
            throw invalid
        }
        val next = job.set("access", refreshed.str("access_token")).set("refresh", refreshed.str("refresh_token"))
        save(next)
        logout(next.str("access"))
    }
}
