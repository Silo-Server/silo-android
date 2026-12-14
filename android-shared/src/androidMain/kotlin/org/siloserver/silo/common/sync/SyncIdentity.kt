package org.siloserver.silo.common.sync

import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class SyncIdentityPrompt internal constructor(
    val server: String, val previous: String, val current: String, val replace: Boolean,
)

enum class IdentityChoice { Continue, Different, Cancel }

typealias ReviewIdentity = suspend (SyncIdentityPrompt) -> IdentityChoice

internal suspend fun JsonObject.replaceIdentity(
    server: String, username: String, created: String?, review: ReviewIdentity,
): Boolean {
    val previous = optional("account_created_at")
    val oldName = optional("name") ?: str("account_id")
    if (previous != null && created != null) {
        if (Instant.parse(previous) == Instant.parse(created)) return false
    } else {
        when (review(SyncIdentityPrompt(server, oldName, username, false))) {
            IdentityChoice.Continue -> return false
            IdentityChoice.Cancel -> throw IdentityDeclined()
            IdentityChoice.Different -> Unit
        }
    }
    if (review(SyncIdentityPrompt(server, oldName, username, true)) != IdentityChoice.Continue) throw IdentityDeclined()
    return true
}

class IdentityDeclined internal constructor() : Exception()

internal fun JsonObject.unverified(key: String) =
    with("accounts" to value("accounts").with(key to value("accounts").value(key).with("unverified" to JsonPrimitive(true))))

internal fun JsonObject.fingerprint() = canonical().encodeToByteArray().hash().b64()

internal fun JsonObject.joinStamp(serverId: String, accountId: String, now: Long): String {
    val server = server(serverId)
    val removed = value("removed")
    val times = listOfNotNull(server?.optional("added_at"), server?.account(accountId)?.optional("added_at"),
        removed.member("servers", serverId)?.str("at"), removed.member("accounts", "$serverId/$accountId")?.str("at"))
    return stamp(maxOf(now, times.maxOfOrNull { Instant.parse(it).toEpochMilli() + 1 } ?: now))
}
