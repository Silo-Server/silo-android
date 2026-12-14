package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val labels = setOf("name", "platform", "display_kind", "changed")
private val deviceSets = listOf("servers", "tv_device_ids", "reader_token_hashes", "person_key_ids")
private val combined = labels + deviceSets + setOf("keys", "kind", "tv_bindings", "settled", "reopened")
private val keyMarks = setOf("settled_at", "reopened_at")
private val categories = setOf("servers", "accounts", "profiles", "devices", "apps", "openers")

internal fun JsonObject.keyId() = accountKey() + "/" + str("kid")
internal fun JsonObject.intentId(field: String): String {
    val keys = if (field == "tv_notices") listOf("tv_id", "inbox_id", "server_id", "account_id", "join_id")
        else listOf("id", "server_id", "account_id")
    return JsonArray(keys.map { JsonPrimitive(str(it)) }).canonical()
}

internal fun List<JsonObject>.unionSets(base: JsonObject, sets: List<String>): JsonObject {
    var result = base
    for (key in sets) if (any { key in it }) result = result.with(key to flatMap { it.stringList(key) }.stringSet())
    return result
}

private fun JsonObject.readerHashes() = stringList("past_reader_token_hashes") +
    listOfNotNull(value("inbox").optional("reader_token_hash"))

internal fun JsonObject.timeDebts(removed: JsonObject): JsonObject {
    val people = objects("servers").flatMap { it.objects("accounts") }
    return removed.mapRows("devices") { row ->
        val owed = people.filter { it.change("person_key") <= row.str("at") }.mapNotNull { it.personId() }
        if (owed.isEmpty()) row else row.with("person_key_ids" to (row.stringList("person_key_ids") + owed).stringSet())
    }
}

// Marks without a matching reference on the same copy cannot settle another copy's work.
internal fun JsonObject.prepareMerge(): JsonObject {
    val removed = value("removed").mapRows("devices") { record ->
        val servers = record.stringList("servers").toSet()
        val ids = record.stringList("tv_device_ids").toSet()
        val held = servers + record.stringList("reader_token_hashes") + record.rows("keys").map { it.str("kid") } +
            record.rows("tv_bindings").filter { it.str("server_id") in servers }
                .map { it.str("server_id") + "/binding/" + it.str("binding") }
        var row = record
        for (field in listOf("settled", "reopened")) {
            row = row.marks(field, JsonObject(record.value(field).filterKeys { key ->
                key in held || servers.any { key.startsWith("$it/") && key.removePrefix("$it/") in ids }
            }))
        }
        row
    }
    return with("removed" to timeDebts(removed)).mapRows("servers", { it.str("server_id") }) { server ->
        server.mapRows("accounts", { it.str("account_id") }) { account ->
            val held = account.stringList("retired_person_key_ids").toSet()
            var row = account
            for (field in listOf("retired_clear", "retired_reopened")) {
                row = row.marks(field, JsonObject(account.value(field).filterKeys { it in held }))
            }
            row
        }
    }
}

private fun JsonObject.foldDevice(other: JsonObject, live: Boolean): JsonObject {
    val rows = listOf(this, other)
    var result = rows.unionSets(this, deviceSets)
    for (field in listOf("keys", "tv_bindings")) {
        if (rows.none { field in it }) continue
        val entries = rows.flatMap { it.rows(field) }.entriesBy({
            if (field == "keys") it.keyId() else it.str("binding")
        }, ::higher)
        result = result.with(field to JsonArray(entries))
    }
    for (field in listOf("settled", "reopened")) result = result.marks(field, rows.latestMarks(field))
    val held = result.rows("keys").isNotEmpty() || rows.any { "token_hash" in it || "wrap_key" in it }
    if (result.text("kind") == "tv" && (held || (!live && other.text("kind") != "tv"))) result = JsonObject(result - "kind")
    result = JsonObject((result - labels) + rows.map { it.only(labels) }.fields())
    if (rows.any { it.text("display_kind") == "tv" }) result = result.set("display_kind", "tv")
    return result
}

private fun JsonObject.withLatestTimes(rows: List<JsonObject>, keys: Set<String>): JsonObject {
    var result = this
    for (key in keys) rows.mapNotNull { it.optional(key) }.maxOrNull()?.let { result = result.set(key, it) }
    return result
}

internal fun removal(a: JsonObject, b: JsonObject, kind: String): JsonObject {
    val skip = when (kind) {
        "devices" -> combined
        "accounts" -> setOf("person_key_ids", "tv_notices", "server_signout_at", "departure_at")
        "apps" -> setOf("revocations")
        else -> emptySet()
    }
    val x = JsonObject(a - skip)
    val y = JsonObject(b - skip)
    val first = if (a["at"] == b["at"]) higher(x,y) == x
        else if (kind == "devices") a.str("at") < b.str("at") else a.str("at") > b.str("at")
    var winner = if (first) a else b
    if (kind == "devices") {
        winner = winner.foldDevice(if (first) b else a, live = false)
        if (x == y && a["kind"] != b["kind"]) winner = JsonObject(winner - "kind")
    }
    val rows = listOf(a,b)
    if (kind == "accounts") {
        winner = rows.unionSets(winner, listOf("person_key_ids"))
        val departure = maxOf(a.departureAt(), b.departureAt())
        winner = JsonObject(winner - "server_signout_at" - "departure_at")
        if (departure < winner.str("at")) winner = winner.set("departure_at", departure)
        if (departure != EARLIEST) winner = winner.withLatestTimes(rows.filter { it.departureAt() == departure }, setOf("server_signout_at"))
    }
    if (kind == "accounts" || kind == "apps") {
        val field = if (kind == "accounts") "tv_notices" else "revocations"
        val times = if (kind == "accounts") setOf("settled_at") else keyMarks
        if (rows.any { field in it }) {
            val jobs = rows.flatMap { it.rows(field) }.entriesBy({ it.intentId(field) }) { i, j ->
                val omit = times + "issued_at" + if (kind == "accounts") setOf("delivered_position") else emptySet()
                var merged = higher(JsonObject(i - omit), JsonObject(j - omit))
                    .set("issued_at", minOf(i.str("issued_at"),j.str("issued_at"))).withLatestTimes(listOf(i,j), times)
                if (kind == "accounts") {
                    // Either delivered copy of this same scoped notice is sufficient.
                    val positions = listOf(i, j).filter { "delivered_position" in it }.map { it.number("delivered_position") }
                    positions.minOrNull()?.let { merged = merged.set("delivered_position", it) }
                }
                merged
            }
            winner = winner.with(field to JsonArray(jobs))
        }
    }
    return winner
}

private fun JsonObject.removalPart(): JsonObject {
    var part = only(setOf("kind", "token_hash", "wrap_key", "tv_device_ids", "tv_bindings"))
    for (key in listOf("name", "platform", "kind")) {
        val label = this[key] ?: continue
        val target = if (key == "kind") "display_kind" else key
        val time = value("changed").optional(key)
        part = if (time == null) part.with(target to label) else part.stamped(target, label, time)
    }
    val past = rows("past_keys")
    val keys = (rows("keys") + past).map { it.only(setOf("server_id", "account_id", "kid")) }
    if (keys.isNotEmpty()) part = part.with("keys" to JsonArray(keys.entriesBy({ it.keyId() }, ::higher)))
    for (field in listOf("settled", "reopened")) {
        var values = emptyBody
        for (key in past) {
            val time = key.optional(field + "_at") ?: continue
            val kid = key.str("kid")
            values = values.set(kid, maxOf(values.text(kid), time))
        }
        part = part.marks(field, values)
    }
    val hashes = readerHashes()
    if (hashes.isNotEmpty()) part = part.with("reader_token_hashes" to hashes.stringSet())
    return part
}

internal fun List<JsonObject>.removals(): JsonObject {
    val inputs = map { it.value("removed") }
    var result = inputs.fields(categories, stamped = false)
    for (kind in categories) {
        val records = inputs.flatMap { it.rows(kind) }.entriesBy({ it.str("id") }) { a,b -> removal(a,b,kind) }
        result = result.with(kind to JsonArray(records))
    }
    val devices = result.rows("devices").associateBy { it.str("id") }.toMutableMap()
    for (side in this) {
        val servers = side.objects("servers")
        val ids = servers.map { it.str("server_id") } + side.value("removed").rows("servers").map { it.str("id") }
        val keys = servers.flatMap { it.objects("accounts") }.flatMap { it.personIds() }
        for (device in side.objects("devices")) {
            val id = device.str("id")
            val record = devices[id] ?: continue
            var part = device.removalPart()
            if (device.text("kind") == "tv") part = part.with("servers" to (ids + device.stringList("servers")).stringSet())
            if (keys.isNotEmpty()) part = part.with("person_key_ids" to keys.stringSet())
            devices[id] = record.foldDevice(part, live = true)
        }
    }
    val openers = result.rows("openers").associateBy { it.str("id") }.toMutableMap()
    for ((id, copies) in flatMap { it.objects("openers") }.groupBy { it.openerKey() }) {
        val owners = copies.map { it.text("device") }.toSet()
        val revoked = id.startsWith("app-key/") && (owners.size > 1 || owners.any { it in devices })
        if (!revoked && id !in openers) continue
        val at = copies.maxOf { it.str("added_at") }
        if (at > openers[id]?.text("at").orEmpty()) openers[id] = emptyBody.set("id", id).set("at", at)
    }
    return result.with("devices" to JsonArray(devices.values.toList()), "openers" to JsonArray(openers.values.toList()))
}

internal fun List<JsonObject>.mergeDevice(): JsonObject {
    var out = unionSets(fields(setOf("keys", "past_keys", "past_reader_token_hashes")), listOf("servers", "tv_device_ids"))
    if (any { "tv_bindings" in it }) {
        val bindings = flatMap { it.rows("tv_bindings") }.entriesBy({ it.str("binding") }, ::higher)
        out = out.with("tv_bindings" to JsonArray(bindings))
    }
    if (any { it.text("kind") == "tv" }) out = out.set("kind", "tv")
    val inboxes = map { it.value("inbox") }
    if (inboxes.all { it.isNotEmpty() }) {
        val winner = if (inboxes.first()["id"] == inboxes.last()["id"]) {
            var inbox = inboxes.unionSets(inboxes.fields(stamped = false), listOf("used_fingerprints"))
            for (field in listOf("last_note", "last_entry")) inbox = inbox.set(field, inboxes.maxOf { it.number(field) })
            if (inboxes.first()["last_note"] != inboxes.last()["last_note"]) {
                inbox = inbox.with("fingerprints" to inboxes.maxBy { it.number("last_note") }.getValue("fingerprints"))
            }
            inbox
        } else maxWith(compareBy<JsonObject> { it.change("inbox") }.thenBy(listOrder) { it.value("inbox").str("id") }).value("inbox")
        out = out.with("inbox" to winner)
    }
    val hashes = flatMap { it.readerHashes() }.filterNot { it == out.value("inbox").optional("reader_token_hash") }
    if (hashes.isNotEmpty()) out = out.with("past_reader_token_hashes" to hashes.stringSet())

    val live = flatMap { it.rows("keys") }.map { JsonObject(it - keyMarks) }
    val past = flatMap { it.rows("past_keys") }
    val dead = past.map { it.keyId() }.toSet()
    val seen = (live + past).entriesBy({ it.keyId() }) { a, b ->
        val x = JsonObject(a - keyMarks)
        val y = JsonObject(b - keyMarks)
        val entry = if (x["added_at"] == y["added_at"]) higher(x,y) else minOf(x,y,compareBy { it.str("added_at") })
        entry.withLatestTimes(listOf(a,b), keyMarks)
    }
    val chosen = seen.filterNot { it.keyId() in dead }.groupBy { it.accountKey() }.values.map { group ->
        group.maxWith(compareBy<JsonObject> { it.str("added_at") }.thenBy(listOrder) { it.str("kid") })
    }
    if (any { "keys" in it }) out = out.with("keys" to JsonArray(chosen))
    val retired = seen - chosen.toSet()
    if (retired.isNotEmpty()) out = out.with("past_keys" to JsonArray(retired))
    return out
}
