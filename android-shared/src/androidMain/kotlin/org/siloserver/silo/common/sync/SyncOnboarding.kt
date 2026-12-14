package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.AccountServerGroup
import org.siloserver.silo.model.server.ServerEntry

data class SavedSyncLogin(val localId: String, val name: String, val server: String)
enum class AccountAccess { Waiting, Approval, Offline, SignIn, ChangedKey, Connected }

internal fun SyncAccount.key() = "$serverId/$accountId"

internal fun JsonObject.introductions(previous: JsonObject? = null): JsonObject {
    val doc = book()
    var pending = emptyBody
    for (account in doc.members()) {
        val sid = account.serverId
        val uid = account.accountId
        val key = account.key()
        val row = requireNotNull(doc.server(sid)?.account(uid))
        val saved = value("accounts").value(key)
        val prior = value("introductions").value(key)
        val join = row.text("added_at")
        val status = when {
            prior.text("join") == join && "status" in prior -> prior.str("status")
            "unverified" in saved -> AccountAccess.SignIn.name
            "login" in saved || previous?.server(sid)?.account(uid)?.text("added_at") == join -> continue
            "person_key" !in row && "alias" !in saved -> AccountAccess.SignIn.name
            else -> AccountAccess.Waiting.name
        }
        pending = pending.with(key to emptyBody.set("join", join).set("status", status))
    }
    return putField("introductions", pending.takeIf { it.isNotEmpty() })
}

internal fun JsonObject.accessStatus(account: SyncAccount, result: AccountAccess): JsonObject {
    val row = book().server(account.serverId)?.account(account.accountId) ?: return this
    val entry = emptyBody.set("join", row.text("added_at")).set("status", result.name)
    return with("introductions" to value("introductions").with(account.key() to entry))
}

internal fun JsonObject.access(account: SyncAccount): AccountAccess? =
    value("introductions").value(account.key()).optional("status")?.let { AccountAccess.valueOf(it) }

/** Preserve the account's local credential and download namespace when its public URL changes. */
internal fun verifiedEntry(
    servers: List<ServerEntry>, accounts: List<AccountEntry>, sid: String, uid: String, address: String?,
    localAccountId: String? = null,
): ServerEntry? {
    val verified = servers.filter { it.verifiedServerId == sid }
    val matching = verified.filter { server ->
        accounts.any { it.serverId == server.id && it.serverUserId == uid &&
            (localAccountId == null || it.localAccountId == localAccountId) }
    }
    val choices = matching.ifEmpty { verified }
    return choices.singleOrNull { it.url.removeSuffix("/") == address } ?: choices.singleOrNull()
}

/** Group verified aliases visually. Keep each card's actual server and download slot. */
fun List<AccountServerGroup>.groupVerifiedServers(): List<AccountServerGroup> =
    groupBy { group ->
        val verified = group.server.verifiedServerId?.takeIf { it.isNotBlank() }
        if (verified == null) "local/${group.server.id}" else "verified/$verified"
    }.values.map { aliases ->
        aliases.first().copy(accounts = aliases.flatMap { it.accounts }.sortedBy { it.account.addedAtEpochMs })
    }
