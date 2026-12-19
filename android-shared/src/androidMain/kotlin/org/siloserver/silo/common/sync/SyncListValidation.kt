package org.siloserver.silo.common.sync

import java.time.LocalDateTime
import java.time.format.DateTimeParseException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

open class UnsupportedListFormat : IllegalArgumentException()
class UnsupportedVaultFormat : UnsupportedListFormat()
internal class DifferentListSecret : IllegalArgumentException()

/** Bound nesting before deserialization, and detect repeated keys before the JSON parser collapses them. */
internal fun readListBytes(bytes: ByteArray): JsonObject {
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    val unique = checkKeys(text, 32)
    val doc = wireJson.parseToJsonElement(text).jsonObject
    // A newer format may use numbers or fields outside the current schema.
    if ("format" in doc && doc.number("format") > 1) throw UnsupportedListFormat()
    require(unique)
    return doc.validated().jsonObject
}

private fun checkKeys(text: String, depth: Int): Boolean {
    var unique = true
    val scopes = ArrayDeque<MutableSet<String>>()
    var i = 0
    while (i < text.length) {
        when (text[i++]) {
            '{', '[' -> {
                require(scopes.size < depth)
                scopes.addLast(mutableSetOf())
            }
            '}', ']' -> {
                require(scopes.isNotEmpty())
                scopes.removeLast()
            }
            '"' -> {
                val start = i - 1
                var escaped = false
                while (i < text.length && text[i] != '"') {
                    if (text[i] == '\\') { escaped = true; i++ }
                    i++
                }
                require(i < text.length)
                val end = ++i
                while (i < text.length && text[i] in " \t\r\n") i++
                if (i < text.length && text[i] == ':') {
                    val key = if (escaped) wireJson.parseToJsonElement(text.substring(start, end)).jsonPrimitive.content
                        else text.substring(start + 1, end - 1)
                    require(scopes.isNotEmpty())
                    if (!scopes.last().add(key)) unique = false
                }
            }
        }
    }
    require(scopes.isEmpty())
    return unique
}

internal fun settingValue(text: String): JsonElement {
    require(checkKeys(text, 64))
    return wireJson.parseToJsonElement(text).validated(setting = true)
}

// JsonPrimitive compares numeric spellings. Normalize whole numbers before comparing versions
// so 3, 3.0 and 3e0 represent the same list. Embedded settings allow finite doubles instead.
private fun JsonElement.validated(setting: Boolean = false): JsonElement = when (this) {
    is JsonObject -> JsonObject(mapValues { (name, value) ->
        name.encodeToByteArray(throwOnInvalidSequence = true)
        value.validated(setting)
    })
    is JsonArray -> JsonArray(map { it.validated(setting) })
    is JsonPrimitive -> when {
        isString -> also { content.encodeToByteArray(throwOnInvalidSequence = true) }
        this === JsonNull || booleanOrNull != null -> this
        setting -> JsonPrimitive(content.toDouble().also { require(it.isFinite()) }.let { if (it == 0.0) 0.0 else it })
        else -> JsonPrimitive(whole())
    }
}

internal fun JsonPrimitive.whole(): Long {
    require(!isString)
    val n = content.toDouble()
    require(n in 0.0..9_007_199_254_740_991.0 && n.toLong().toDouble() == n)
    return n.toLong()
}

private val timestamp = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}([0-9]{3})?Z""")
private val pinDigits = Regex("[0-9]{4}")

private fun String.checkTime(micros: Boolean = false) {
    require(length == (if (micros) 27 else 24) && timestamp.matches(this))
    try {
        LocalDateTime.parse(dropLast(1))
    } catch (invalid: DateTimeParseException) {
        throw IllegalArgumentException("Invalid list timestamp", invalid)
    }
}

private fun JsonObject.kemKey(field: String) {
    val bytes = str(field).raw(KEM_PUBLIC_KEY_LENGTH)
    require(SyncKemKey.isValidPublicKey(bytes))
}

private fun JsonObject.strings(field: String): List<String> =
    getValue(field).jsonArray.map { it.jsonPrimitive.also { primitive -> require(primitive.isString) }.content }

private fun JsonObject.distinctRows(field: String, id: String = "id"): List<JsonObject> =
    objects(field).also { entries -> require(entries.distinctBy { it.str(id) }.size == entries.size) }

private fun JsonObject.checkTimes(vararg fields: String) {
    for (field in fields) if (field in this) str(field).checkTime()
}

private fun JsonObject.checkMarks(vararg fields: String) {
    for (field in fields) {
        val marks = value(field)
        for (key in marks.keys) marks.str(key).checkTime()
    }
}

private fun JsonObject.checkStrings(vararg fields: String) {
    for (field in fields) if (field in this) require(getValue(field).jsonPrimitive.isString)
}

private fun JsonObject.checkBooleans(vararg fields: String) {
    for (field in fields) if (field in this) {
        val primitive = getValue(field).jsonPrimitive
        require(!primitive.isString && primitive.booleanOrNull != null)
    }
}

private fun JsonObject.checkEntry(vararg fields: String) {
    checkStrings(*fields)
    checkTimes("added_at")
    checkMarks("changed")
}

private fun JsonObject.checkAccount() {
    checkEntry("name", "role")
    checkTimes("server_joined_at")
    if ("account_created_at" in this) str("account_created_at").checkTime(micros = true)
    require(("person_key" in this) == ("person_public_key" in this))
    if ("person_key" in this) {
        val seed = str("person_key").raw(SIGNING_SEED_LENGTH)
        val key = try {
            SyncSigningKey.fromSeed(seed)
        } finally {
            seed.fill(0)
        }
        try {
            require(key.publicKey.b64() == str("person_public_key").also { it.raw(SIGNING_COMMITMENT_LENGTH) })
        } finally {
            key.destroy()
        }
    }
    if ("retired_person_key_ids" in this) strings("retired_person_key_ids")
    require("retired_clear_at" !in this && "retired_reopened_at" !in this)
    checkMarks("retired_clear", "retired_reopened")
    checkBooleans("uses_profiles", "profile_detach")
    if ("profile_base_version" in this) number("profile_base_version")
    if ("profile_selection" in this) {
        val ids = strings("profile_selection")
        require("" !in ids && ids.distinct().size == ids.size)
    }
    for (field in listOf("profile_matches", "profile_deletions")) {
        val matches = value(field)
        require("" !in matches && matches.keys.map { matches.str(it) }.distinct().size == matches.size)
    }
}

private fun JsonObject.checkProfiles() {
    number("version")
    checkStrings("main")
    if ("order" in this) strings("order")
    checkMarks("changed")
    for (item in distinctRows("items", "sync_id")) {
        item.checkEntry("name", "picture", "max_content_rating")
        item.checkBooleans("is_child", "require_advisory_age", "requests_blocked")
        if ("max_advisory_age" in item && item["max_advisory_age"] !== JsonNull) item.number("max_advisory_age")
        if ("pin" in item) {
            val pin = item.value("pin")
            require(pin.size == 1)
            when (pin.keys.single()) {
                "set" -> require(pinDigits.matches(pin.str("set")))
                "clear", "keep" -> require(pin.values.single() == JsonPrimitive(true))
                else -> throw IllegalArgumentException("Unknown profile PIN operation")
            }
        }
        for (value in item.value("settings").values) {
            val stored = value.jsonPrimitive
            require(stored.isString)
            if (stored.content.isNotEmpty()) settingValue(stored.content)
        }
    }
}

private fun JsonObject.checkDevice(removed: Boolean) {
    require("tv_device_id" !in this)
    checkStrings("name", "kind", "platform")
    checkMarks("changed")
    for (field in listOf("servers", "tv_device_ids")) if (field in this) strings(field)
    val hashes = if (removed) "reader_token_hashes" else "past_reader_token_hashes"
    if (hashes in this) strings(hashes).forEach { it.raw(32) }
    if ("tv_bindings" in this) for (ref in distinctRows("tv_bindings", "binding")) {
        ref.str("server_id")
        ref.str("account_id")
        ref.str("join_id").checkTime()
        ref.str("binding").raw(32)
    }
    // A live device has one key per account. History can hold several distinct kids.
    for (field in if (removed) listOf("keys") else listOf("keys", "past_keys")) {
        val seen = mutableSetOf<Triple<String, String, String?>>()
        for (key in rows(field)) {
            val kid = key.str("kid")
            require(seen.add(Triple(key.str("server_id"), key.str("account_id"), kid.takeIf { removed || field == "past_keys" })))
            if (!removed) key.str("added_at").checkTime()
            if (field == "past_keys") {
                require("settled" !in key)
                key.checkTimes("settled_at", "reopened_at")
            }
        }
    }
    if (removed) {
        checkStrings("display_kind")
        checkMarks("settled", "reopened")
        if ("person_key_ids" in this) strings("person_key_ids")
        return
    }
    checkTimes("added_at")
    checkStrings("token_hash")
    if ("wrap_key" in this) kemKey("wrap_key")
    if ("inbox" in this) {
        val inbox = value("inbox")
        inbox.str("id")
        inbox.str("key")
        if ("reader_token_hash" in inbox) inbox.str("reader_token_hash").raw(32)
        inbox.strings("fingerprints")
        inbox.strings("used_fingerprints")
        inbox.number("last_entry")
        inbox.number("last_note")
    }
}

/** Check the structure and the private/public pair of every account before adopting a record. */
internal fun JsonObject.validateList(): JsonObject {
    val format = number("format")
    if (format > 1) throw UnsupportedListFormat()
    require(format == 1L)
    number("version")
    str("wrap_secret").raw(32)
    val removed = getValue("removed").jsonObject
    for (name in listOf("servers", "accounts", "devices", "openers", "apps", "profiles")) {
        for (record in removed.distinctRows(name)) {
            record.str("at").checkTime()
            if (name == "devices") record.checkDevice(removed = true)
            if (name == "accounts") {
                if ("person_key_ids" in record) record.strings("person_key_ids")
                record.checkTimes("server_signout_at", "departure_at")
                if ("departure_at" in record) require(record.str("departure_at") < record.str("at"))
                require("server_signout_at" !in record || record.departureAt() != EARLIEST)
                if ("tv_notices" in record) for (job in record.distinctRows("tv_notices")) {
                    require(job.accountKey() == record.str("id"))
                    val identity = listOf("tv_id", "inbox_id", "server_id", "account_id", "join_id")
                        .map { JsonPrimitive(job.str(it)) }
                    require(job.str("id") == JsonArray(identity).canonical())
                    job.str("join_id").checkTime()
                    job.str("issued_at").checkTime()
                    job.checkTimes("settled_at")
                    if ("delivered_position" in job) require(job.number("delivered_position") in 1..9_007_199_254_740_991)
                }
            }
        }
    }
    for (server in distinctRows("servers", "server_id")) {
        server.checkEntry("name", "owner_label", "sign_in")
        if ("tls_pin" in server) server.str("tls_pin").raw(32)
        for (address in server.distinctRows("addresses", "url")) {
            serverAddress(address.str("url"))
            address.checkStrings("kind")
            address.str("seen_at").checkTime()
            address.checkTimes("server_joined_at")
            if ("source" in address) require(address.str("source") in setOf("reported", "reached"))
            if ("pinned" in address) require(address["pinned"] == JsonPrimitive(true))
        }
        for (account in server.distinctRows("accounts", "account_id")) account.checkAccount()
    }
    getValue("profiles").jsonObject.checkProfiles()
    for (device in distinctRows("devices")) device.checkDevice(removed = false)
    for (app in distinctRows("apps")) {
        app.checkEntry("name", "account_id")
        if ("servers" in app) app.strings("servers")
    }
    val seen = mutableSetOf<String>()
    for (opener in objects("openers")) {
        require(opener.str("type") in setOf("app-key", "recovery", "passkey"))
        require(seen.add(opener.openerKey()))
        opener.checkEntry("device")
        opener.str("added_at").checkTime()
        opener.kemKey("public_key")
    }
    return this
}
