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
        val join = row.joinAt()
        val status = when {
            prior.text("join") == join && "status" in prior -> prior.str("status")
            "unverified" in saved -> AccountAccess.SignIn.name
            "login" in saved || previous?.server(sid)?.account(uid)?.joinAt() == join -> continue
            "person_key" !in row && "alias" !in saved -> AccountAccess.SignIn.name
            else -> AccountAccess.Waiting.name
        }
        pending = pending.with(key to emptyBody.set("join", join).set("status", status))
    }
    return putField("introductions", pending.takeIf { it.isNotEmpty() })
}

internal fun JsonObject.accessStatus(account: SyncAccount, result: AccountAccess): JsonObject {
    val row = book().server(account.serverId)?.account(account.accountId) ?: return this
    val entry = emptyBody.set("join", row.joinAt()).set("status", result.name)
    return with("introductions" to value("introductions").with(account.key() to entry))
}

internal fun JsonObject.access(account: SyncAccount): AccountAccess? =
    value("introductions").value(account.key()).optional("status")?.let { AccountAccess.valueOf(it) }

/** Registry URLs can predate canonical wire addresses. Preserve their local storage IDs. */
internal fun String.savedSyncAddress() = normalizedServerAddress(this, typed = true)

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
    val choices = if (localAccountId == null) matching.ifEmpty { verified } else matching
    return choices.singleOrNull { address != null && runCatching { it.url.savedSyncAddress() }.getOrNull() == address } ?: choices.singleOrNull()
}

/** Group verified aliases visually. Keep each card's actual server and download slot. */
fun List<AccountServerGroup>.groupVerifiedServers(): List<AccountServerGroup> =
    groupBy { group ->
        val verified = group.server.verifiedServerId?.takeIf { it.isNotBlank() }
        if (verified == null) "local/${group.server.id}" else "verified/$verified"
    }.values.map { aliases ->
        aliases.first().copy(accounts = aliases.flatMap { it.accounts }.sortedBy { it.account.addedAtEpochMs })
    }

/** A pending introduction must not take ownership of an existing saved login. */
internal fun JsonObject.stageAlias(key: String, alias: String, join: String): JsonObject {
    val staged = emptyBody.set("alias", alias).set("join", join)
    return with("pending_aliases" to value("pending_aliases").with(key to staged))
}

internal fun JsonObject.isPendingAlias(key: String, join: String): Boolean =
    value("pending_aliases").value(key).optional("join") == join

internal fun JsonObject.signInAlias(key: String, join: String): String? {
    val staged = value("pending_aliases").value(key)
    if (staged.optional("join") == join) return staged.str("alias")
    val owner = value("accounts").value(key)
    return owner.optional("alias")?.takeIf {
        "device_failed" !in owner && owner.optional("join")?.let { it.ifEmpty { EARLIEST } == join } != false
    }
}

internal fun JsonObject.commitOwner(key: String, owner: JsonObject) =
    with("accounts" to value("accounts").with(key to owner),
        "pending_aliases" to JsonObject(value("pending_aliases") - key),
        "introductions" to JsonObject(value("introductions") - key))
