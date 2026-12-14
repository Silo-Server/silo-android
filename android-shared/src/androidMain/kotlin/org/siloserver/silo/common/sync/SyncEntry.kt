package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.model.server.AccountEntry

/** Local navigation only. Incoming links always use their validated request. */
enum class SyncEntry { Settings, Accounts, Devices, Join, Receive, Transferred, More, Enroll }

/** Each successful introduction activates its login. Restore the previous choice
 * or the first successful login unless another action changed the active account. */
internal fun restoreSelection(
    previous: AccountEntry?,
    connected: List<AccountEntry>,
    current: AccountEntry?,
    accounts: List<AccountEntry>,
): AccountEntry? {
    if (current == null || current != connected.lastOrNull()) return null
    val candidates = listOfNotNull(previous?.takeUnless { it.needsSignIn }) + connected
    return candidates.firstOrNull { choice ->
        accounts.any { it.localAccountId == choice.localAccountId && it.serverId == choice.serverId &&
            it.serverUserId == choice.serverUserId && !it.needsSignIn }
    }?.takeUnless { it.localAccountId == current.localAccountId }
}

/** A binding from a previous membership does not grant access to a later join. */
internal fun JsonObject.tvMemberships(doc: JsonObject, accounts: List<SyncAccount>): List<String> =
    rows("tv_bindings").mapNotNull { binding ->
        val member = accounts.singleOrNull {
            it.serverId == binding.str("server_id") && it.accountId == binding.str("account_id")
        } ?: return@mapNotNull null
        if (doc.server(member.serverId)?.account(member.accountId)?.joinAt() != binding.str("join_id")) return@mapNotNull null
        "${member.name} · ${member.server}"
    }.distinct()
