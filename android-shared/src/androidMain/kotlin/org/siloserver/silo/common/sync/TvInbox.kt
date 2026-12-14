package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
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

internal fun JsonObject.mail(item: JsonObject, counter: Long, position: Long, now: Instant): JsonObject {
    require(counter in 1..9_007_199_254_740_991)
    if (counter <= number("entry") || position <= number("cursor")) return this
    val moved = set("cursor", position).set("entry", counter)
    val scope = runCatching { item.time("issuedAt"); item.checkedScope() }.getOrNull() ?: return moved
    return when (item.str("type")) {
        "addServer" -> {
            if (!item.validOffer(now) || ownedLogin(scope) != null || rows("withdrawn").any { it.sameJoin(scope) }) return moved
            val fingerprint = item.optional("fingerprint") ?: return moved
            if (item.optional("deviceCode").isNullOrBlank() || rows("secrets").none { it.str("id") == fingerprint }) return moved
            val url = item.rows("endpoints").firstNotNullOfOrNull { runCatching { httpsAddress(it.str("url")) }.getOrNull() } ?: return moved
            val offer = item.set("url", url).set("position", position)
            moved.with("offers" to JsonArray(rows("offers").filterNot { it.sameJoin(scope) } + offer))
        }
        "removeServer" -> {
            val removed = rows("withdrawn").filterNot { it.sameJoin(scope) } + scope
            moved.withoutOffer(scope).with("withdrawn" to JsonArray(removed))
        }
        else -> moved
    }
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

internal class TvInbox(private val http: SyncTransport) {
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
            val blob = row.str("entry").raw(2040)
            val counter = ByteBuffer.wrap(blob).long
            val item = frames.open(blob, counter).also { require(it.size == 1983) }.json()
            slot = slot.mail(item, counter, position, Instant.now()).set("cursor", position)
            save(slot)
        }
        val now = Instant.now()
        slot = slot.with("offers" to JsonArray(slot.rows("offers").filter { it.validOffer(now) }))
        save(slot)
        return slot
    }

    suspend fun ack(slot: JsonObject, save: (JsonObject) -> Unit) {
        val through = slot.ackThrough()
        if (through <= slot.number("acked") && slot.rows("secrets").size == 16 && "pendingNote" !in slot) return
        val inbox = slot.value("inbox")
        val id = inbox.str("inboxId")
        val endpoint = "${httpsAddress(inbox.str("storeURL"))}/v1/inboxes/$id"
        val headers = mapOf("Sync-Inbox-Token" to inbox.str("readerToken"))
        val pending = if ("pendingNote" in slot) slot else {
            val next = slot.addSecrets()
            val note = next.number("note") + 1
            val plain = emptyBody.set("type", "fingerprints").with("fingerprints" to next.fingerprints()).toString()
                .padEnd(1983, ' ').encodeToByteArray()
            val blob = SyncFrames(inbox.str("inboxKey").raw(32), id.raw(32), "note").seal(note, plain)
            next.set("note", note).set("pendingNote", blob.b64()).also(save)
        }
        val body = emptyBody.set("through", through).set("note", pending.str("pendingNote"))
        require(http.request("$endpoint/ack?v=2", "POST", body, headers).status == 204)
        save(JsonObject(pending - "pendingNote").set("acked", through))
    }
}
