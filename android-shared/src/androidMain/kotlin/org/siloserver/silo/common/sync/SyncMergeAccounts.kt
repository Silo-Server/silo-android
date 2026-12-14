package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val EARLIEST = "0000-01-01T00:00:00.000Z"

internal fun JsonObject.joinAt() = optional("added_at") ?: EARLIEST
internal fun JsonObject.departureAt() = optional("departure_at") ?: str("at")
internal fun JsonObject.owesSignOut() = departureAt() != EARLIEST && "server_signout_at" !in this

/** A newer server removal raises the merge barrier without creating another departure. */
internal fun JsonObject.liftAccountFloor(at: String): JsonObject =
    if (at <= str("at")) this else removal(this, emptyBody.set("id", str("id")).set("at", at)
        .set("departure_at", departureAt()), "accounts")

internal fun JsonObject.prune(after: String, keep: Set<String>): JsonObject {
    if (after.isEmpty()) return this
    fun later(key: String): Boolean {
        val stamp = when {
            "account_id" in this && key in profileFields -> "uses_profiles"
            key == "person_public_key" -> "person_key"
            else -> key
        }
        return change(stamp) > after
    }
    var row = JsonObject(filterKeys { it in keep || it == "added_at" || later(it) })
        .marks("changed", JsonObject(value("changed").filterKeys(::later)))
    for (field in listOf("retired_clear", "retired_reopened")) {
        val times = value(field)
        row = row.marks(field, JsonObject(times.filterKeys { times.str(it) > after }))
    }
    if ("settings" in this) row = row.with("settings" to JsonObject(value("settings").filterKeys { later("settings.$it") }))
    return row
}

private fun JsonObject.rank() = text("server_joined_at") + " " + text("added_at")

private fun mergeAccount(a: JsonObject, b: JsonObject): JsonObject {
    if (a.rank() != b.rank()) {
        val (current, old) = if (a.rank() > b.rank()) a to b else b to a
        val retired = current.stringList("retired_person_key_ids") + old.personIds()
        return if (retired.isEmpty()) current else current.with("retired_person_key_ids" to retired.stringSet())
    }
    val rows = listOf(a, b)
    // A newer review replaces every part of the consent decision, including absent selections.
    val consent = rows.maxWith(compareBy<JsonObject> { it.change("uses_profiles") }
        .thenBy {
            when (it["uses_profiles"]) {
                JsonPrimitive(false) -> 2
                JsonPrimitive(true) -> 1
                else -> 0
            }
        }.thenBy(listOrder) { it.only(profileFields).canonical() })
    var result = JsonObject(rows.fields(profileFields) + consent.only(profileFields))
    rows.mapNotNull { it.optional("account_created_at") }.minOrNull()?.let { result = result.set("account_created_at", it) }
    for (field in listOf("retired_clear", "retired_reopened")) result = result.marks(field, rows.latestMarks(field))
    result = rows.unionSets(result, listOf("retired_person_key_ids"))
    val pairs = rows.filter { "person_key" in it }
    val winner = pairs.maxWithOrNull(compareBy<JsonObject> { it.change("person_key") }
        .thenBy(listOrder) { it.str("person_public_key") }.thenBy { it.change("person_public_key") }) ?: return result
    var changed = result.value("changed")
    for (field in listOf("person_key", "person_public_key")) {
        result = result.with(field to winner.getValue(field))
        changed = changed.putField(field, winner.value("changed")[field])
    }
    result = result.marks("changed", changed)
    val lost = pairs.mapNotNull { it.personId() }.filterNot { it == winner.personId() }
    if (lost.isNotEmpty()) result = result.with("retired_person_key_ids" to (result.stringList("retired_person_key_ids") + lost).stringSet())
    return result
}

private fun mergeAddress(a: JsonObject, b: JsonObject): JsonObject {
    val rows = listOf(a, b)
    if (a["server_joined_at"] != b["server_joined_at"]) return rows.maxBy { it.str("server_joined_at") }
    var result = rows.map { JsonObject(it - "source" - "pinned") }
        .maxWith(compareBy<JsonObject> { it.str("seen_at") }.thenBy(listOrder) { it.canonical() })
    val source = listOf("reached", "reported").firstOrNull { source -> rows.any { it.text("source") == source } }
    if (source != null) result = result.set("source", source)
    if (rows.any { it["pinned"] == JsonPrimitive(true) }) result = result.with("pinned" to JsonPrimitive(true))
    return result
}

private fun mergeServer(a: JsonObject, b: JsonObject): JsonObject {
    val rows = listOf(a,b)
    val same = a["added_at"] == b["added_at"]
    val pins = rows.mapNotNull { it.optional("tls_pin") }
    var result = if (same) {
        val merged = rows.fields(setOf("addresses", "accounts"))
        if (pins.size == 1) merged.set("tls_pin", pins.single()) else merged
    } else {
        val current = rows.maxBy { it.text("added_at") }
        val members = current.objects("accounts").map { it.str("account_id") }.toSet()
        if (pins.distinct().size > 1 && members.isNotEmpty() && rows.any { server ->
                server.objects("accounts").any { it.str("account_id") !in members }
            }) throw SyncPinMismatch()
        current
    }
    if (same || (pins.size == 2 && pins.first() == pins.last())) {
        val addresses = rows.flatMap { it.objects("addresses") }.entriesBy({ it.str("url") }, ::mergeAddress)
        result = result.with("addresses" to JsonArray(addresses))
    }
    val accounts = rows.flatMap { it.objects("accounts") }.entriesBy({ it.str("account_id") }, ::mergeAccount)
    return result.with("accounts" to JsonArray(accounts))
}

internal fun List<JsonObject>.mergeServers(removed: JsonObject): Pair<JsonArray, JsonObject> {
    val barriers = removed.rows("servers").associate { it.str("id") to it.str("at") }
    val records = removed.rows("accounts").associateBy { it.str("id") }.toMutableMap()
    for ((id, record) in records) {
        val at = barriers[id.substringBefore('/')] ?: continue
        records[id] = record.liftAccountFloor(at)
    }
    fun cutoff(id: String, at: String): String {
        val whenRemoved = records[id]?.text("at").orEmpty()
        return if (whenRemoved == EARLIEST) at else maxOf(at, whenRemoved)
    }
    // A synthetic record at the earliest time carries lost key IDs without removing a membership.
    fun retire(id: String, account: JsonObject, at: String) {
        val ids = account.personIds()
        if (ids.isEmpty()) return
        val bare = emptyBody.set("id", id).set("at", EARLIEST).with("person_key_ids" to ids.stringSet())
        val existing = records[id]
        records[id] = if (existing != null) removal(existing, bare, "accounts")
            else bare.liftAccountFloor(at)
    }
    val previous = mutableMapOf<String, JsonObject>()
    val candidates = flatMap { it.objects("servers") }.mapNotNull { server ->
        val sid = server.str("server_id")
        val at = barriers[sid].orEmpty()
        val joined = server.optional("added_at") ?: EARLIEST
        val live = at.isEmpty() || joined > at
        fun origin(row: JsonObject) = if ("server_joined_at" in row) row else row.set("server_joined_at", joined)
        val accounts = server.objects("accounts").map(::origin).filter { account ->
            val id = sid + "/" + account.str("account_id")
            if (live) {
                val other = previous.put(id, account)
                if (other != null && other.rank() != account.rank()) {
                    retire(id, if (other.rank() < account.rank()) other else account, at)
                }
            }
            val barrier = cutoff(id,at)
            val keep = live && account.str("server_joined_at") > at && (barrier.isEmpty() || account.text("added_at") > barrier)
            if (!keep) retire(id, account, at)
            keep
        }
        if (!live) null else server.with("accounts" to JsonArray(accounts),
            "addresses" to JsonArray(server.objects("addresses").map(::origin)))
    }
    val servers = candidates.entriesBy({ it.str("server_id") }, ::mergeServer).map { row ->
        val sid = row.str("server_id")
        val at = barriers[sid].orEmpty()
        val joined = row.optional("added_at") ?: EARLIEST
        fun trim(entry: JsonObject) = if (entry.text("server_joined_at") == joined) JsonObject(entry - "server_joined_at") else entry
        val addresses = row.objects("addresses").filter {
            at.isEmpty() || (it.str("seen_at") > at && it.str("server_joined_at") > at)
        }.map(::trim)
        val accounts = row.objects("accounts").map { account ->
            val id = sid + "/" + account.str("account_id")
            var item = trim(account.prune(cutoff(id,at),
                setOf("account_id", "account_created_at", "server_joined_at", "retired_person_key_ids")))
            val lost = account.personId()?.takeIf { "person_public_key" !in item }
            val ids = records[id]?.stringList("person_key_ids").orEmpty() +
                item.stringList("retired_person_key_ids") + listOfNotNull(lost)
            if (ids.isNotEmpty()) {
                item = item.with("retired_person_key_ids" to ids.stringSet())
                records[id]?.let { records[id] = it.with("person_key_ids" to ids.stringSet()) }
            }
            item
        }
        row.prune(at, setOf("server_id", "addresses", "accounts"))
            .with("accounts" to JsonArray(accounts), "addresses" to JsonArray(addresses))
    }
    return JsonArray(servers) to removed.with("accounts" to JsonArray(records.values.toList()))
}
