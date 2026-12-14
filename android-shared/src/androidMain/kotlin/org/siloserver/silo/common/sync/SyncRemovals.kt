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
    val old = value("removed").member(type, id)
    val row = JsonObject((old ?: emptyBody) + details).set("id", id).set("at", time)
    return with("removed" to value("removed").replaceRow(type, row))
}

private fun JsonObject.withoutApp(app: JsonObject, time: String): JsonObject {
    val id = app.str("id")
    val work = app.stringList("servers").flatMap { sid ->
        server(sid)?.objects("accounts").orEmpty().filter {
            "account_id" !in app || it.str("account_id") == app.optional("account_id")
        }.map { account -> emptyBody.set("id", id).set("server_id", sid).set("account_id", account.str("account_id")).set("issued_at", time) }
    }
    return dropRow("apps", id).tombstone("apps", id, time, emptyBody.with("revocations" to JsonArray(work)))
}

internal fun JsonObject.withoutAccount(sid: String, uid: String, time: String): JsonObject {
    val server = requireNotNull(server(sid))
    val account = requireNotNull(server.account(uid))
    val join = account.optional("added_at") ?: "0001-01-01T00:00:00.000Z"
    val tomb = value("removed").member("accounts", "$sid/$uid") ?: emptyBody
    val notices = objects("devices").filter { it.optional("kind") == "tv" && "inbox" in it }.map {
        val tv = it.str("id")
        val inbox = it.value("inbox").str("id")
        val id = JsonArray(listOf(tv, inbox, sid, uid, join).map(::JsonPrimitive)).canonical()
        emptyBody.set("id", id).set("server_id", sid).set("account_id", uid).set("join_id", join)
            .set("issued_at", time).set("tv_id", tv).set("inbox_id", inbox)
    }
    val ids = tomb.stringList("person_key_ids") + account.stringList("retired_person_key_ids") +
        listOfNotNull(account.optional("person_public_key")?.raw(65)?.kid())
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
        return next.with("servers" to JsonArray(remaining)).tombstone("servers", sid, maxOf(join, time))
    }
    return next.replaceRow("servers", server.with("accounts" to JsonArray(accounts))) { it.str("server_id") }
}

internal suspend fun PhoneSync.removeServer(local: JsonObject, serverId: String): JsonObject {
    val doc = local.book()
    val accounts = requireNotNull(doc.server(serverId)).objects("accounts")
    val time = stamp()
    val changed = accounts.fold(doc) { next, account -> next.withoutAccount(serverId, account.str("account_id"), time) }
    return finishRemovals(store.commitList(local, changed))
}

internal suspend fun PhoneSync.removeAccount(local: JsonObject, account: SyncAccount): JsonObject =
    finishRemovals(store.commitList(local, local.book().withoutAccount(account.serverId, account.accountId, stamp())))

internal suspend fun PhoneSync.removeApp(local: JsonObject, id: String): JsonObject {
    val doc = local.book()
    return finishRemovals(store.commitList(local, doc.withoutApp(requireNotNull(doc.member("apps", id)), stamp())))
}

internal suspend fun PhoneSync.removeDevice(local: JsonObject, id: String): JsonObject {
    require(local.str("id") != id)
    val doc = local.book()
    val device = doc.publicDevice(id)
    val hashes = device.stringList("past_reader_token_hashes") + listOfNotNull(device.value("inbox").optional("reader_token_hash"))
    val rotate = device.optional("kind") != "tv" || "wrap_key" in device || "token_hash" in device ||
        device.rows("keys").isNotEmpty() || device.rows("past_keys").isNotEmpty()
    val details = buildJsonObject {
        if (rotate) {
            val kids = doc.objects("servers").flatMap { server ->
                server.objects("accounts").mapNotNull { it.optional("person_public_key")?.raw(65)?.kid() }
            }
            put("person_key_ids", kids.asStrings())
        }
        for (field in listOf("kind", "name", "platform", "tv_device_ids", "tv_bindings", "servers")) device[field]?.let { put(field, it) }
        put("reader_token_hashes", hashes.asStrings())
        put("keys", JsonArray(device.rows("keys") + device.rows("past_keys")))
    }
    var changed = doc.dropRow("devices", id).tombstone("devices", id, stamp(), details)
    val keep = doc.objects("openers").filter { opener ->
        if (opener.optional("device") != id) true else {
            changed = changed.tombstone("openers", opener.openerKey(), stamp())
            false
        }
    }
    changed = changed.with("openers" to JsonArray(keep))
    if (rotate) changed = changed.replaceExposedKeys(requireNotNull(changed.value("removed").member("devices", id)))
    val next = if (rotate || keep.size != doc.objects("openers").size) store.rekey(local, changed)
        else store.commitList(local, changed)
    return finishRemovals(next)
}
