package org.siloserver.silo.common.sync

import java.util.UUID
import kotlinx.serialization.json.JsonObject

class PendingSignIn internal constructor(
    val account: SyncAccount,
    val name: String,
    val platform: String,
    val address: String?,
    val at: String,
    internal val device: String,
    internal val kid: String,
)

internal fun JsonObject.pendingSignIn(account: SyncAccount): PendingSignIn {
    require(str("status") == "pending" && str("kind") == "device")
    return PendingSignIn(
        account, str("name"), str("platform"), optional("enrolled_ip_address")?.takeIf(String::isNotBlank),
        str("enrolled_at"), UUID.fromString(str("id")).toString(), str("kid").also { it.raw(16) },
    )
}

private suspend fun SyncRoute.pending(account: SyncAccount, headers: Map<String, String>): List<PendingSignIn> =
    request("$base/api/v2/auth/keys/pending", headers = headers).body.objects("items").map { it.pendingSignIn(account) }

suspend fun PhoneSync.pendingSignIns(account: SyncAccount): List<PendingSignIn> = run {
    val doc = store.refresh(it).book()
    require(doc.server(account.serverId)?.account(account.accountId)?.optional("role") == "admin")
    val (route, headers) = authenticatedRoute(account, key = true)
    route.pending(account, headers)
}

suspend fun PhoneSync.answerSignIn(item: PendingSignIn, allow: Boolean) = run {
    val doc = store.refresh(it).book()
    val account = item.account
    require(doc.server(account.serverId)?.account(account.accountId)?.optional("role") == "admin")
    val (route, headers) = authenticatedRoute(account, key = true)
    route.answerPending(item, headers, allow)
}

internal suspend fun SyncRoute.answerPending(item: PendingSignIn, headers: Map<String, String>, allow: Boolean) {
    val current = pending(item.account, headers).single { it.device == item.device }
    require(current.kid == item.kid && current.name == item.name && current.platform == item.platform &&
        current.address == item.address && current.at == item.at)
    val decision = if (allow) "approve" else "deny"
    require(request("$base/api/v2/auth/keys/pending/${item.device}/$decision", "POST", emptyBody, headers).status == 204)
}
