package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.checkImport(selected: Set<SyncAccount>?) {
    require("record" !in this && "creating" !in this && book().number("format") == 1L)
    val members = book().members()
    require(selected != null || members.isEmpty())
    require(members.containsAll(selected.orEmpty()))
}

/** A new record has its own devices, grants, profile choices and removal history.
 * Only explicitly selected new memberships and their own local signing aliases may cross. */
internal fun JsonObject.adopt(incoming: JsonObject, selected: Set<SyncAccount>?): JsonObject {
    checkImport(selected)
    val previous = book()
    val remote = incoming.book()
    require(remote.number("format") == 1L)
    val own = previous.publicDevice(str("id"))
    val id = incoming.str("id")
    require(remote.value("removed").member("devices", id) == null)
    val sameList = previous.str("wrap_secret") == remote.str("wrap_secret")
    // A forced exit can leave revocations in the local vault. Keep each
    // original job, including its saved authority, outside the shared list.
    // Approval capability is scoped to a server, account and person key.
    // Credential provenance and seen tombstones belong to just one list.
    val cleanup = passkeyCleanup(sameList)
    val adopted = JsonObject(incoming + cleanup)
    if (sameList) {
        var merged = mergeOffline(previous, remote).disconnectDepartedApps(previous, remote)
        require(merged.value("removed").member("devices", id) == null)
        if (merged.member("devices", id) == null) merged = merged.replaceRow("devices", newDevice(id, own.str("name"), stamp()))
        return adopted.with("doc" to merged, "accounts" to value("accounts"),
            "departures" to (get("departures") ?: noItems), "invitations" to (get("invitations") ?: noItems))
            .departures(previous, str("id")).introductions()
    }
    var doc = remote
    val accepted = mutableSetOf<String>()
    for (member in selected.orEmpty()) {
        val sid = member.serverId
        val uid = member.accountId
        val identity = "$sid/$uid"
        val localServer = requireNotNull(previous.server(sid))
        val server = doc.server(sid)
        val history = doc.value("removed")
        if (history.member("accounts", identity) != null || history.member("servers", sid) != null) continue
        if (server != null && (server.optional("tls_pin") == null || server["tls_pin"] != localServer["tls_pin"])) throw SyncPinMismatch()
        val account = requireNotNull(localServer.account(uid))
        val held = server?.account(uid)
        if (held != null) {
            // An unrelated list can reuse both numeric IDs. Leave its identity and consent intact.
            if (held["account_created_at"] != null && held["account_created_at"] == account["account_created_at"] &&
                held["person_public_key"] != null && held["person_public_key"] == account["person_public_key"]) accepted += identity
            continue
        }
        val imported = JsonObject(account - profileFields - "server_joined_at")
            .with("changed" to JsonObject(account.value("changed") - profileFields))
        val base = server ?: localServer.with("accounts" to noItems)
        val joined = base.replaceRow("accounts", imported) { it.str("account_id") }
        doc = doc.replaceRow("servers", joined) { it.str("server_id") }
        accepted += identity
    }
    val keys = own.rows("keys").filter { it.accountKey() in accepted }
    val past = own.rows("past_keys").filter { it.accountKey() in accepted }
    var device = (doc.member("devices", id) ?: newDevice(id, own.str("name"), stamp()))
        .with("keys" to JsonArray(keys))
    if (past.isNotEmpty()) device = device.with("past_keys" to JsonArray(past))
    val aliases = JsonObject(value("accounts").filterKeys { it in accepted })
    var result = adopted.with("doc" to doc.replaceRow("devices", device), "accounts" to aliases)
    for (member in previous.members()) {
        val key = "${member.serverId}/${member.accountId}"
        if (key !in accepted && doc.server(member.serverId)?.account(member.accountId) != null) result = result.unverified(key)
    }
    return result.with("departures" to (get("departures") ?: noItems),
        "invitations" to JsonArray(rows("invitations").map { it.set("withdraw", stamp()) })).introductions()
}

/** An offline issuer may have granted a player after the other copy recorded a departure.
 * Use the membership on the issuing copy to distinguish an old grant from a deliberate rejoin. */
internal fun JsonObject.disconnectDepartedApps(vararg sources: JsonObject): JsonObject {
    val removed = value("removed")
    var result = this
    val now = stamp()
    for (app in rows("apps")) {
        val uid = app.optional("account_id")?.takeIf { it.isNotBlank() } ?: continue
        val sid = app.stringList("servers").singleOrNull() ?: continue
        val accountAt = removed.member("accounts", "$sid/$uid")?.str("at")
        val serverAt = removed.member("servers", sid)?.str("at")
        if (serverAt == null && (accountAt == null || accountAt == EARLIEST)) continue
        if (server(sid)?.account(uid) != null && sources.none {
                it.carriedDepartedApp(app.str("id"), sid, uid, accountAt, serverAt)
            }) continue
        result = result.withoutApp(app, now)
    }
    return if (result == this) this else result.bump()
}

private fun JsonObject.carriedDepartedApp(
    id: String, sid: String, uid: String, accountAt: String?, serverAt: String?,
): Boolean {
    val app = member("apps", id) ?: return false
    if (app.optional("account_id") != uid || sid !in app.stringList("servers")) return false
    val server = server(sid)
    val prior = server?.account(uid)
    if (prior == null) {
        // Older clients could retain a grant after removing its membership.
        val removed = value("removed")
        return removed.member("accounts", "$sid/$uid") != null || removed.member("servers", sid) != null
    }
    return (accountAt != null && prior.joinAt() <= accountAt) ||
        (serverAt != null && (prior.optional("server_joined_at") ?: server.joinAt()) <= serverAt)
}
