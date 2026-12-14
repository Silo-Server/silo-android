package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class UnsupportedListFormat : IllegalArgumentException()
internal class DifferentListSecret : IllegalArgumentException()

/** Bound nesting before deserialization, and detect repeated keys before the JSON parser collapses them. */
internal fun readListBytes(bytes: ByteArray): JsonObject {
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    checkKeys(text, 32)
    return wireJson.parseToJsonElement(text).validated().jsonObject
}

private fun checkKeys(text: String, depth: Int) {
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
                    require(scopes.isNotEmpty() && scopes.last().add(key))
                }
            }
        }
    }
    require(scopes.isEmpty())
}

internal fun settingValue(text: String): JsonElement {
    checkKeys(text, 64)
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

/** Check the structure and the private/public pair of every account before adopting a record. */
internal fun JsonObject.validateList(): JsonObject {
    if (number("format") != 1L) throw UnsupportedListFormat()
    number("version")
    str("wrap_secret").raw(32)
    val removed = getValue("removed").jsonObject
    for (name in listOf("servers", "accounts", "devices", "openers", "apps", "profiles")) {
        removed.objects(name).forEach { it.str("id"); it.str("at") }
    }
    for (record in removed.objects("devices")) {
        val keys = record.rows("keys")
        require(keys.distinctBy { it.accountKey() to it.str("kid") }.size == keys.size)
        record.stringList("reader_token_hashes").forEach { it.raw(32) }
    }
    for (server in objects("servers")) {
        server.str("server_id")
        server.optional("tls_pin")?.raw(32)
        for (address in server.objects("addresses")) {
            serverAddress(address.str("url"))
            address.str("seen_at")
            if ("source" in address) require(address.str("source") in setOf("reported", "reached"))
            if ("pinned" in address) require(address["pinned"] == JsonPrimitive(true))
        }
        for (account in server.objects("accounts")) {
            account.str("account_id")
            require(("person_key" in account) == ("person_public_key" in account))
            if ("person_key" in account) {
                val key = SyncKey.fromScalar(account.str("person_key").raw(32))
                require(key.point.b64() == account.str("person_public_key"))
            }
        }
    }
    val profiles = getValue("profiles").jsonObject
    profiles.number("version")
    for (item in profiles.objects("items")) {
        item.str("sync_id")
        for (value in item.value("settings").values) {
            val stored = value.jsonPrimitive
            require(stored.isString)
            if (stored.content.isNotEmpty()) settingValue(stored.content)
        }
    }
    for (device in objects("devices")) {
        device.str("id")
        device.optional("wrap_key")?.raw(65)
        device.value("inbox").optional("reader_token_hash")?.raw(32)
        device.stringList("past_reader_token_hashes").forEach { it.raw(32) }
        for (ref in device.rows("tv_bindings")) {
            ref.str("server_id")
            ref.str("account_id")
            ref.str("join_id")
            ref.str("binding").raw(32)
        }
    }
    for (app in objects("apps")) app.str("id")
    for (opener in objects("openers")) {
        require(opener.str("type") in setOf("app-key", "recovery", "passkey"))
        opener.str("id")
        opener.str("public_key").raw(65)
    }
    return this
}
