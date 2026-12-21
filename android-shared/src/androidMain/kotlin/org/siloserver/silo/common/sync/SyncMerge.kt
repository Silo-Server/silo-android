package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val profileFields = setOf("uses_profiles", "profile_selection", "profile_matches", "profile_deletions",
    "profile_detach", "profile_base_version", "profile_reviewed_edits")

// Compare Unicode scalars, including supplementary characters that sort differently as UTF-16.
internal val listOrder = Comparator<String> { a, b ->
    var i = 0
    while (i < minOf(a.length, b.length) && a.codePointAt(i) == b.codePointAt(i)) {
        i += Character.charCount(a.codePointAt(i))
    }
    if (i == minOf(a.length, b.length)) a.length.compareTo(b.length) else a.codePointAt(i).compareTo(b.codePointAt(i))
}

internal fun JsonObject.text(field: String) = optional(field).orEmpty()
internal fun JsonObject.change(field: String) = value("changed").text(field)
internal fun JsonObject.personId() = optional("person_public_key")?.raw(SIGNING_COMMITMENT_LENGTH)?.kid()
internal fun JsonObject.personIds() = stringList("retired_person_key_ids") + listOfNotNull(personId())
internal fun List<String>.stringSet() = JsonArray(distinct().sortedWith(listOrder).map(::JsonPrimitive))
internal fun JsonObject.only(fields: Set<String>) = JsonObject(filterKeys { it in fields })
internal fun JsonObject.putField(key: String, item: JsonElement?) =
    if (item == null) JsonObject(this - key) else with(key to item)
internal fun JsonObject.marks(key: String, marks: JsonObject) = putField(key, marks.takeIf { it.isNotEmpty() })

internal fun List<JsonObject>.entriesBy(
    id: (JsonObject) -> String, merge: (JsonObject, JsonObject) -> JsonObject,
): List<JsonObject> = groupBy(id).toSortedMap(listOrder).values.map { it.reduce(merge) }

internal fun higher(a: JsonObject, b: JsonObject): JsonObject =
    if (listOrder.compare(a.canonical(), b.canonical()) < 0) b else a

internal fun List<JsonObject>.latestMarks(key: String): JsonObject {
    val maps = map { it.value(key) }
    return JsonObject(maps.flatMap { it.keys }.associateWith { field -> JsonPrimitive(maps.maxOf { it.text(field) }) })
}

internal fun List<JsonObject>.fields(skip: Set<String> = emptySet(), stamped: Boolean = true): JsonObject {
    if (size == 1) return JsonObject(first() - skip)
    val keys = flatMap { it.keys }.toSet() - skip
    val result = mutableMapOf<String, JsonElement>()
    for (key in keys) {
        if (stamped && key == "changed") {
            val marks = latestMarks(key)
            if (marks.isNotEmpty()) result[key] = marks
            continue
        }
        val best = maxWith(compareBy<JsonObject> { if (stamped) it.change(key) else "" }
            .thenBy(listOrder) { it[key]?.canonical().orEmpty() })
        best[key]?.let { result[key] = it }
    }
    return JsonObject(result)
}

private fun JsonObject.normalizeSets(sets: List<String>, marks: List<String> = listOf("changed")): JsonObject {
    var out = this
    for (key in sets) if (key in this) out = out.with(key to stringList(key).stringSet())
    for (key in marks) if (key in this && value(key).isEmpty()) out = JsonObject(out - key)
    return out
}

internal fun JsonObject.mapRows(
    key: String,
    id: (JsonObject) -> String = { it.str("id") },
    transform: (JsonObject) -> JsonObject = { it },
): JsonObject {
    if (key !in this) return this
    val rows = objects(key)
    val indexed = rows.associateBy(id)
    require(indexed.size == rows.size)
    return with(key to JsonArray(indexed.toSortedMap(listOrder).values.map(transform)))
}

private fun JsonObject.normalDevice(removed: Boolean): JsonObject {
    val sets = listOf("servers", "tv_device_ids") + if (removed) listOf("reader_token_hashes", "person_key_ids")
        else listOf("past_reader_token_hashes")
    val marks = if (removed) listOf("changed", "settled", "reopened") else listOf("changed")
    var device = normalizeSets(sets, marks).mapRows("tv_bindings", { it.str("binding") })
    for (key in if (removed) listOf("keys") else listOf("keys", "past_keys")) {
        device = device.mapRows(key, { it.keyId() })
    }
    if (!removed && "inbox" in device) {
        val inbox = device.value("inbox").normalizeSets(listOf("used_fingerprints"), emptyList())
        device = device.with("inbox" to inbox)
    }
    return device
}

private fun JsonObject.ordered(): JsonObject {
    val byId = objects("items").associateBy { it.str("sync_id") }
    val order = (listOf(text("main")) + stringList("order") + byId.keys.sortedWith(listOrder)).distinct()
    return with("items" to JsonArray(order.mapNotNull(byId::get)))
}

private fun JsonObject.normalList(): JsonObject {
    val history = value("removed").mapRows("devices") { it.normalDevice(true) }
        .mapRows("servers").mapRows("profiles").mapRows("openers")
        .mapRows("accounts") { it.normalizeSets(listOf("person_key_ids"), emptyList()).mapRows("tv_notices") }
        .mapRows("apps") { it.mapRows("revocations", { job -> job.intentId("revocations") }) }
    val profiles = value("profiles").normalizeSets(emptyList())
        .mapRows("items", { it.str("sync_id") }) { it.normalizeSets(emptyList()) }.ordered()
    return with("removed" to history, "profiles" to profiles)
        .mapRows("devices") { it.normalDevice(false) }
        .mapRows("apps") { it.normalizeSets(listOf("servers")) }
        .mapRows("openers", { it.openerKey() }) { it.normalizeSets(emptyList()) }
        .mapRows("servers", { it.str("server_id") }) { server ->
            server.normalizeSets(emptyList()).mapRows("addresses", { it.str("url") })
                .mapRows("accounts", { it.str("account_id") }) {
                    it.normalizeSets(listOf("retired_person_key_ids"), listOf("changed", "retired_clear", "retired_reopened"))
                }
        }
}

// Settings keep their source spelling in the document. Only version comparison uses parsed values.
private fun JsonObject.comparable(): JsonObject {
    val profiles = if ("profiles" in this) value("profiles") else this
    val items = profiles.objects("items").map { item ->
        if ("settings" !in item) item else item.with("settings" to JsonObject(item.value("settings").mapValues { (_, value) ->
            val text = (value as JsonPrimitive).content
            if (text.isEmpty()) noItems else JsonArray(listOf(settingValue(text)))
        }))
    }
    val content = profiles.with("items" to JsonArray(items))
    return if ("profiles" in this) with("profiles" to content) else content
}

private fun JsonObject.versioned(inputs: List<JsonObject>): JsonObject {
    val highest = inputs.maxOf { it.number("version") }
    val candidate = set("version", highest)
    for (input in inputs) {
        if (input.number("version") != highest || input == candidate || input.comparable() == candidate.comparable()) continue
        require(highest < 9_007_199_254_740_991L)
        return candidate.bump()
    }
    return candidate
}

private fun List<JsonObject>.profiles(removed: JsonObject): JsonObject {
    val gone = removed.rows("profiles").associate { it.str("id") to it.str("at") }
    val items = flatMap { it.objects("items") }.groupBy { it.str("sync_id") }.mapNotNull { (id, rows) ->
        val last = rows.maxOf { it.text("added_at") }
        val cutoff = gone[id]
        if (cutoff != null && last <= cutoff) return@mapNotNull null
        val same = rows.filter { it.text("added_at") == last }
        var item = same.fields(setOf("settings"))
        if (same.any { "settings" in it }) {
            val names = same.flatMap { it.value("settings").keys }.distinct()
            val settings = names.associateWith { key ->
                val winner = same.filter { key in it.value("settings") }
                    .maxWith(compareBy<JsonObject> { it.change("settings.$key") }
                        .thenBy(listOrder) { it.value("settings").getValue(key).canonical() })
                winner.value("settings").getValue(key)
            }
            item = item.with("settings" to JsonObject(settings))
        }
        item.prune(cutoff.orEmpty(), setOf("sync_id"))
    }
    var profile = fields(setOf("main", "items", "version")).with("items" to JsonArray(items))
    val ids = items.map { it.str("sync_id") }.toSet()
    val main = filter { it.optional("main") in ids }.minWithOrNull(compareBy<JsonObject> { it.change("main") }
        .thenBy(listOrder) { it.str("main") })
    if (main != null) {
        // An unstamped winner must stay unstamped when another copy joins the merge.
        val changed = profile.value("changed").putField("main", main.value("changed")["main"])
        profile = profile.set("main", main.str("main")).marks("changed", changed)
    }
    return profile.ordered().versioned(this)
}

internal fun mergeOffline(left: JsonObject, right: JsonObject): JsonObject {
    if (left.number("format") != 1L || right.number("format") != 1L) throw UnsupportedListFormat()
    if (left.str("wrap_secret") != right.str("wrap_secret")) throw DifferentListSecret()
    val initial = listOf(left.normalList(), right.normalList())
    val copies = initial.map { it.prepareMerge() }
    val (servers, removed) = copies.mergeServers(copies.removals())
    var result = copies.fields(setOf("version", "servers", "profiles", "removed", "devices", "apps", "openers"), stamped = false)
        .with("servers" to servers, "profiles" to copies.map { it.value("profiles") }.profiles(removed))
    for (field in listOf("devices", "apps", "openers")) {
        val gone = removed.rows(field).map { it.str("id") }.toSet()
        fun id(row: JsonObject) = if (field == "openers") row.openerKey() else row.str("id")
        val live = copies.flatMap { it.rows(field) }.filterNot { id(it) in gone }.entriesBy(::id) { a, b ->
            val rows = listOf(a,b)
            when (field) {
                "devices" -> rows.mergeDevice()
                "apps" -> rows.unionSets(rows.fields(), listOf("servers"))
                else -> rows.fields()
            }
        }
        result = result.with(field to JsonArray(live))
    }
    return result.with("removed" to result.timeDebts(removed)).normalList().versioned(initial)
}
