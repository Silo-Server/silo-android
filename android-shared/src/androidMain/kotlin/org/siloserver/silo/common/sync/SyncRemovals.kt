package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun Iterable<String>.asStrings() = JsonArray(distinct().sorted().map(::JsonPrimitive))
internal fun JsonObject.stringList(key: String) = this[key]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }

private fun JsonObject.tombstone(type: String, id: String, time: String, details: JsonObject = emptyBody): JsonObject {
    val old = value("removed").member(type, id)?.let { if (type == "accounts") JsonObject(it - "server_signout_at" - "departure_at") else it }
    val row = JsonObject((old ?: emptyBody) + details).set("id", id).set("at", time)
    return with("removed" to value("removed").replaceRow(type, row))
}

internal fun JsonObject.withoutApp(app: JsonObject, requested: String): JsonObject {
    val time = maxOf(requested, app.optional("added_at") ?: requested)
    val id = app.str("id")
    val servers = app.stringList("servers")
    val owner = app.optional("account_id")
    val work = servers.flatMap { sid ->
        // A grant with one owner still identifies the account after its server has left the list.
        val accounts = if (!owner.isNullOrBlank() && servers.size == 1 && sid.isNotBlank()) listOf(owner)
        else server(sid)?.objects("accounts").orEmpty().map { it.str("account_id") }.filter { owner == null || it == owner }
        accounts.map { uid -> emptyBody.set("id", id).set("server_id", sid).set("account_id", uid).set("issued_at", time) }
    }
    return dropRow("apps", id).tombstone("apps", id, time, emptyBody.with("revocations" to JsonArray(work)))
}

internal fun JsonObject.withoutAccount(sid: String, uid: String, time: String): JsonObject {
    val server = requireNotNull(server(sid))
    val account = requireNotNull(server.account(uid))
    val join = account.joinAt()
    val tomb = value("removed").member("accounts", "$sid/$uid") ?: emptyBody
    val notices = objects("devices").filter { it.optional("kind") == "tv" && "inbox" in it }.map {
        val tv = it.str("id")
        val inbox = it.value("inbox").str("id")
        val id = JsonArray(listOf(tv, inbox, sid, uid, join).map(::JsonPrimitive)).canonical()
        emptyBody.set("id", id).set("server_id", sid).set("account_id", uid).set("join_id", join)
            .set("issued_at", time).set("tv_id", tv).set("inbox_id", inbox)
    }
    val ids = tomb.stringList("person_key_ids") + account.stringList("retired_person_key_ids") +
        listOfNotNull(account.optional("person_public_key")?.raw(SIGNING_COMMITMENT_LENGTH)?.kid())
    val details = buildJsonObject {
        put("person_key_ids", ids.asStrings())
        put("tv_notices", JsonArray((tomb.rows("tv_notices") + notices).distinctBy { it.str("id") }.sortedBy { it.str("id") }))
    }
    var next = this
    for (app in objects("apps").filter { it.optional("account_id") == uid && sid in it.stringList("servers") }) {
        next = next.withoutApp(app, time)
    }
    val accounts = server.objects("accounts").filterNot { it.str("account_id") == uid }
    next = next.tombstone("accounts", "$sid/$uid", maxOf(join, time), details)
    if (accounts.isEmpty()) {
        val remaining = objects("servers").filterNot { it.str("server_id") == sid }
        val floor = maxOf(server.joinAt(), join, time)
        val removed = next.value("removed").mapRows("accounts") { old ->
            if (old.str("id").startsWith("$sid/")) old.liftAccountFloor(floor) else old
        }
        return next.with("servers" to JsonArray(remaining), "removed" to removed).tombstone("servers", sid, floor)
    }
    return next.replaceRow("servers", server.with("accounts" to JsonArray(accounts))) { it.str("server_id") }
}

internal fun JsonObject.requestLeave(account: SyncAccount, at: String): JsonObject {
    val before = book()
    val membership = requireNotNull(before.server(account.serverId)?.account(account.accountId))
    val edit = emptyBody.set("type", "leave").set("at", at).set("server_id", account.serverId)
        .set("account_id", account.accountId).set("join", membership.joinAt())
    return queue(edit).departures(before)
}

internal suspend fun PhoneSync.removeServer(local: JsonObject, serverId: String): JsonObject {
    val members = local.book().members().filter { it.serverId == serverId }
    require(members.isNotEmpty())
    val time = stamp()
    val staged = members.fold(local) { state, account -> state.requestLeave(account, time) }
    return sendRemoval(staged)
}

internal suspend fun PhoneSync.removeAccount(local: JsonObject, account: SyncAccount): JsonObject =
    sendRemoval(local.requestLeave(account, stamp()))

internal suspend fun PhoneSync.removeApp(local: JsonObject, id: String): JsonObject {
    val app = requireNotNull(local.book().member("apps", id))
    val edit = emptyBody.set("type", "disconnect").set("id", id).set("at", stamp()).set("join", app.text("added_at"))
    return sendRemoval(local.queue(edit))
}

internal suspend fun PhoneSync.removeDevice(local: JsonObject, id: String): JsonObject {
    require(local.str("id") != id)
    val device = local.book().publicDevice(id)
    val job = emptyBody.set("id", id).set("at", stamp()).set("join", device.text("added_at"))
    return sendRemoval(local.replaceRow("device_removals", job))
}

private suspend fun PhoneSync.sendRemoval(staged: JsonObject): JsonObject {
    val saved = store.persistRemoval(staged)
    return try {
        finishRemovals(store.refresh(detachDepartures(saved)))
    } catch (e: java.io.IOException) {
        if (e is SyncPinMismatch) throw e
        drainDepartures(vault.read())
    }
}

internal fun JsonObject.requiresRotation() = optional("kind") != "tv" || "wrap_key" in this || "token_hash" in this ||
    rows("keys").isNotEmpty() || rows("past_keys").isNotEmpty()

internal fun JsonObject.withoutDevice(id: String, time: String, projectedServers: kotlinx.serialization.json.JsonElement? = null): JsonObject {
    val doc = this
    val device = doc.publicDevice(id)
    val hashes = device.stringList("past_reader_token_hashes") + listOfNotNull(device.value("inbox").optional("reader_token_hash"))
    val rotate = device.requiresRotation()
    val details = buildJsonObject {
        if (rotate) {
            val kids = doc.objects("servers").flatMap { server ->
                server.objects("accounts").flatMap { it.personIds() }
            } + doc.value("removed").rows("accounts").flatMap { it.stringList("person_key_ids") }
            put("person_key_ids", kids.asStrings())
        }
        for (field in listOf("kind", "name", "platform", "tv_device_ids", "tv_bindings", "servers")) device[field]?.let { put(field, it) }
        if (device.isTvRecord()) {
            put("servers", (device.stringList("servers") + doc.objects("servers").map { it.str("server_id") }).asStrings())
            if (rotate) put("display_kind", "tv")
        }
        put("reader_token_hashes", hashes.asStrings())
        put("keys", JsonArray(device.rows("keys") + device.rows("past_keys")))
    }
    var changed = doc.dropRow("devices", id).tombstone("devices", id, time, details)
    val keep = doc.objects("openers").filter { opener ->
        if (opener.optional("device") != id) true else {
            changed = changed.tombstone("openers", opener.openerKey(), time)
            false
        }
    }
    changed = changed.with("openers" to JsonArray(keep))
    if (rotate) changed = if (projectedServers != null) changed.with("servers" to projectedServers)
        else changed.replaceExposedKeys(requireNotNull(changed.value("removed").member("devices", id)))
    return changed
}
