package org.siloserver.silo.common.sync

import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal val noItems = JsonArray(emptyList())
internal fun stamp(ms: Long = System.currentTimeMillis()): String =
    DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.ofEpochMilli(ms))

internal fun JsonObject.rows(key: String): List<JsonObject> = if (containsKey(key)) objects(key) else emptyList()
internal fun JsonObject.value(key: String): JsonObject = this[key]?.jsonObject ?: emptyBody
internal fun JsonObject.set(key: String, value: String) = with(key to JsonPrimitive(value))
internal fun JsonObject.set(key: String, value: Long) = with(key to JsonPrimitive(value))
internal fun JsonObject.replaceRow(field: String, item: JsonObject, id: (JsonObject) -> String = { it.str("id") }): JsonObject {
    val rows = rows(field).filterNot { id(it) == id(item) } + item
    return with(field to JsonArray(rows.sortedBy(id)))
}
internal fun JsonObject.dropRow(field: String, id: String): JsonObject =
    with(field to JsonArray(rows(field).filterNot { it.str("id") == id }))
internal fun JsonObject.member(field: String, id: String) = rows(field).singleOrNull { it.str("id") == id }
internal fun JsonObject.server(server: String) = objects("servers").singleOrNull { it.str("server_id") == server }
internal fun JsonObject.account(account: String) = objects("accounts").singleOrNull { it.str("account_id") == account }
internal fun JsonObject.accountKey() = str("server_id") + "/" + str("account_id")
internal fun JsonObject.openerKey() = str("type") + "/" + str("id")
internal fun JsonObject.publicDevice(id: String) = requireNotNull(member("devices", id))
internal fun JsonObject.bump() = set("version", number("version") + 1)
internal fun JsonObject.stamped(field: String, value: JsonElement, time: String) =
    with(field to value, "changed" to value("changed").set(field, time))

internal fun initialList(deviceId: String, name: String, time: String): JsonObject = buildJsonObject {
    put("format", 1)
    put("version", 1)
    put("wrap_secret", random().b64())
    listOf("servers", "apps", "openers").forEach { put(it, noItems) }
    put("profiles", buildJsonObject { put("version", 0); put("items", noItems) })
    put("removed", buildJsonObject {
        listOf("servers", "accounts", "devices", "profiles", "apps", "openers").forEach { put(it, noItems) }
    })
    put("devices", JsonArray(listOf(newDevice(deviceId, name, time))))
}

internal fun newDevice(id: String, name: String, time: String) = buildJsonObject {
    put("id", id)
    put("name", name)
    put("kind", "phone")
    put("platform", "android")
    put("added_at", time)
    put("keys", noItems)
}

/** An account edit is persisted before uploading and can be replayed on a fresh record after a 412. */
internal fun JsonObject.applyAccount(edit: JsonObject, deviceId: String): JsonObject {
    val serverId = edit.str("server_id")
    val accountId = edit.str("account_id")
    val time = edit.str("at")
    val removed = value("removed")
    val identity = edit.accountKey()
    val previous = server(serverId)
    val prior = previous?.account(accountId)
    val originalJoin = edit.optional("join")
    if (originalJoin != null && prior?.joinAt() != originalJoin) return this
    if ("reviewed" in edit && prior?.fingerprint() != edit.str("reviewed")) return this
    if ("server_join" in edit && previous?.optional("added_at") != edit.optional("server_join")) return this
    if ("replace" in edit) {
        require(prior != null && "reviewed" in edit)
        val cleared = withoutAccount(serverId, accountId, time)
        val next = JsonObject(edit - "replace" - "reviewed" - "join" - "server_join")
            .set("at", stamp(Instant.parse(time).toEpochMilli() + 1))
        return cleared.applyAccount(cleared.fenceJoin(next), deviceId)
    }
    for ((type, id) in listOf("servers" to serverId, "accounts" to identity)) {
        val tombstone = removed.member(type, id) ?: continue
        val at = tombstone.str("at")
        // Only a join made after observing this removal can reintroduce an absent membership.
        if (at >= time || (originalJoin == null && at != edit.optional("removed_$type"))) return this
    }
    if ("new_server" in edit && previous != null && originalJoin == null) {
        // Another device joined independently while this edit was pending. Rebuild the
        // original join and merge its provenance instead of treating it as a rename.
        val branch = with("servers" to noItems).applyAccount(JsonObject(edit - "new_server"), deviceId)
        return mergeOffline(this, branch)
    }
    val pin = edit.optional("tls_pin")
    pin?.raw(32)
    val password = "password" in edit
    require(pin != null || "reported" in edit || password)
    previous?.optional("tls_pin")?.let { if (it != pin) throw SyncPinMismatch() }
    // A working key proves this entry even after a restore that changed the reported time.
    if ("fresh" in edit && prior != null) {
        val old = requireNotNull(prior.optional("account_created_at"))
        require(Instant.parse(old) == Instant.parse(edit.str("account_created_at")))
    }

    val account = (prior ?: buildJsonObject {
        put("account_id", accountId)
        put("added_at", time)
        val retired = removed.member("accounts", identity)?.stringList("person_key_ids").orEmpty()
        if (retired.isNotEmpty()) put("retired_person_key_ids", retired.asStrings())
    }).let { current ->
        var row = current
        for (field in listOf("name", "role", "uses_profiles")) {
            val next = edit[field] ?: continue
            if ((row.value("changed").optional(field) ?: "") < time) row = row.stamped(field, next, time)
        }
        if ("account_created_at" !in row) edit.optional("account_created_at")?.let {
            val created = DateTimeFormatterBuilder().appendInstant(6).toFormatter().format(Instant.parse(it))
            row = row.set("account_created_at", created)
        }
        edit.optional("retired")?.let { retired ->
            row = row.with("retired_person_key_ids" to (row.stringList("retired_person_key_ids") + retired).asStrings())
        }
        edit.optional("person_key")?.let { key ->
            val seed = key.raw(SIGNING_SEED_LENGTH)
            val person = try {
                SyncSigningKey.fromSeed(seed)
            } finally {
                seed.fill(0)
            }
            try {
                if (row.optional("person_key") != key) {
                    if ("person_key" in row) {
                        require("reviewed" in edit)
                        val old = row.str("person_public_key").raw(SIGNING_COMMITMENT_LENGTH).kid()
                        row = row.with("retired_person_key_ids" to (row.stringList("retired_person_key_ids") + old).asStrings())
                    }
                    require(JsonPrimitive(person.kid) !in (row["retired_person_key_ids"] as? JsonArray ?: noItems))
                    row = row.stamped("person_key", JsonPrimitive(key), time).set("person_public_key", person.publicKey.b64())
                }
            } finally {
                person.destroy()
            }
        }
        row
    }
    val url = serverAddress(edit.str("address"))
    val address = previous?.rows("addresses")?.singleOrNull { it.str("url") == url } ?: emptyBody
    val reached = buildJsonObject {
        address.forEach { (key, value) -> put(key, value) }
        put("url", url)
        put("source", if ("reported" in edit) address.optional("source") ?: "reported" else "reached")
        put("seen_at", after(time, address.optional("seen_at")))
        put("kind", address.optional("kind") ?: "public")
        if ("pinned" in address || "pinned" in edit) put("pinned", true)
    }
    val server = (previous ?: buildJsonObject {
        put("server_id", serverId)
        put("name", edit.str("server_name"))
        put("sign_in", "key")
        put("added_at", time)
    }).let { if (pin != null && it.optional("tls_pin") == null) it.stamped("tls_pin", JsonPrimitive(pin), time) else it }
        .replaceRow("accounts", account) { it.str("account_id") }
        .replaceRow("addresses", reached) { it.str("url") }
    val mode = if (password) "password" else "key"
    val listing = if (server.text("sign_in") == mode) server else {
        server.stamped("sign_in", JsonPrimitive(mode), after(time, server.change("sign_in").ifEmpty { null }))
    }
    val result = replaceRow("servers", listing) { it.str("server_id") }
    if (password) return result
    val device = publicDevice(deviceId)
    val key = buildJsonObject {
        put("server_id", serverId)
        put("account_id", accountId)
        put("kid", edit.str("device_kid"))
        put("added_at", time)
    }
    val old = device.rows("keys").singleOrNull { it.accountKey() == identity }
    var updated = device
    if (old?.str("kid") != key.str("kid")) {
        if (old != null) updated = updated.replaceRow("past_keys", old) { it.accountKey() + "/" + it.str("kid") }
        updated = updated.replaceRow("keys", key) { it.accountKey() }
    }
    return result.replaceRow("devices", updated)
}

internal fun JsonObject.fenceJoin(edit: JsonObject): JsonObject {
    val sid = edit.str("server_id")
    var result = edit
    val current = server(sid)
    if (current == null) result = result.with("new_server" to JsonPrimitive(true))
    else current.optional("added_at")?.let { result = result.set("server_join", it) }
    for ((type, id) in listOf("servers" to sid, "accounts" to edit.accountKey())) {
        value("removed").member(type, id)?.let { result = result.set("removed_$type", it.str("at")) }
    }
    return result
}

internal fun JsonObject.replay(operations: List<JsonObject>, deviceId: String): JsonObject {
    var doc = this
    for (edit in operations) {
        doc = when (edit.str("type")) {
            "leave" -> {
                val sid = edit.str("server_id")
                val uid = edit.str("account_id")
                if (doc.server(sid)?.account(uid)?.joinAt() != edit.str("join").ifEmpty { EARLIEST }) doc
                else doc.withoutAccount(sid, uid, edit.str("at"))
            }
            "disconnect" -> {
                val app = doc.member("apps", edit.str("id"))
                if (app == null || app.text("added_at") != edit.optional("join")) doc else doc.withoutApp(app, edit.str("at"))
            }
            "sign_in" -> {
                val sid = edit.str("server_id")
                val server = doc.server(sid)
                if (server == null || server.text("added_at") != edit.str("join") || server.change("sign_in") >= edit.str("at")) doc
                else doc.replaceRow("servers", server.stamped("sign_in", edit.getValue("mode"), edit.str("at"))) { it.str("server_id") }
            }
            "connections" -> doc.applyConnections(edit)
            "account" -> doc.applyAccount(edit, deviceId)
            "tv" -> {
                val tv = edit.value("device")
                val id = tv.str("id")
                if (doc.value("removed").member("devices", id) != null) continue
                // A retry can meet a rotated inbox. Keep its stamp and the closing work for the loser.
                val current = doc.member("devices", id)
                doc.replaceRow("devices", if (current == null) tv else listOf(current, tv).mergeDevice())
            }
            else -> error("Unsupported Sync edit")
        }
    }
    return if (doc == this || doc.number("version") > number("version")) doc else doc.bump()
}

private fun after(time: String, prior: String?): String =
    if (prior == null || time > prior) time else stamp(Instant.parse(prior).toEpochMilli() + 1)

internal fun JsonObject.applyConnections(edit: JsonObject): JsonObject {
    var server = server(edit.str("server_id")) ?: return this
    if (server.str("added_at") != edit.str("join") || server.optional("tls_pin") != edit.str("old")) return this
    val source = server.rows("addresses").singleOrNull { it.str("url") == edit.str("from") } ?: return this
    val pin = edit.str("next").also { it.raw(32) }
    val time = edit.str("at")
    val pinned = edit.str("transport") == "pin"
    if (pin != edit.str("old")) {
        if (!pinned && !(edit.str("transport") == "validated" && source.str("url").startsWith("https://") &&
                source.optional("source") == "reached")) throw SyncPinMismatch()
        server = server.stamped("tls_pin", JsonPrimitive(pin), after(time, server.value("changed").optional("tls_pin")))
    }
    if (pinned && "pinned" !in source) {
        val row = source.with("pinned" to JsonPrimitive(true)).set("seen_at", after(time, source.optional("seen_at")))
        server = server.replaceRow("addresses", row) { it.str("url") }
    }
    for (offer in edit.rows("offers")) {
        val url = serverAddress(offer.str("url"))
        val prior = server.rows("addresses").singleOrNull { it.str("url") == url }
        if (prior?.optional("kind") == offer.str("kind") && "source" in prior) continue
        val row = (prior ?: emptyBody).set("url", url).set("kind", offer.str("kind"))
            .set("source", prior?.optional("source") ?: "reported").set("seen_at", after(time, prior?.optional("seen_at")))
        server = server.replaceRow("addresses", row) { it.str("url") }
    }
    return replaceRow("servers", server) { it.str("server_id") }
}
