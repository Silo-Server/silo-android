package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry

enum class SyncMembershipStatus { Synced, NotSynced, NeedsAttention, NeedsSignIn, Paired }

class EnrollmentRow internal constructor(
    val id: String,
    val name: String,
    val serverName: String,
    val host: String?,
    val status: SyncMembershipStatus,
    internal val server: String,
    internal val user: String?,
    internal val verified: String?,
    internal val origin: String?,
) {
    val group get() = verified?.let { "verified/$it" } ?: "local/$server"
    val eligible get() = origin != null && !user.isNullOrBlank() &&
        (status == SyncMembershipStatus.NotSynced || status == SyncMembershipStatus.NeedsAttention)

    internal fun matches(login: EnrollmentLogin) = id == login.account && user == login.user &&
        server == login.server && verified == login.verifiedServer && origin == login.origin
}

internal fun JsonObject.enrollmentRows(
    doc: JsonObject, accounts: List<AccountEntry>, servers: List<ServerEntry>, shared: Set<String>,
): List<EnrollmentRow> {
    val entries = servers.associateBy { it.id }
    return accounts.map { login ->
        val server = entries[login.serverId]
        val origin = server?.let { runCatching { it.url.savedSyncAddress() }.getOrNull() }
        val verified = server?.verifiedServerId?.takeIf { it.isNotBlank() }
        val user = login.serverUserId?.takeIf { it.isNotBlank() }
        val status = when {
            login.localAccountId in shared -> SyncMembershipStatus.Paired
            login.needsSignIn -> SyncMembershipStatus.NeedsSignIn
            user == null || origin == null -> SyncMembershipStatus.NeedsAttention
            else -> membershipStatus(doc, verified, origin, user)
        }
        val host = origin?.substringAfter("://")?.substringBefore('/')
        val display = server?.displayName?.takeUnless { it.isBlank() || it == server.url } ?: host.orEmpty()
        EnrollmentRow(login.localAccountId, login.username?.takeIf { it.isNotBlank() } ?: user.orEmpty(),
            display, host?.takeUnless { it == display }, status, login.serverId, user, verified, origin)
    }
}

private fun JsonObject.membershipStatus(doc: JsonObject, verified: String?, origin: String, user: String): SyncMembershipStatus {
    val members = doc.objects("servers").filter { server ->
        server.account(user) != null && if (verified != null) server.str("server_id") == verified
        else server.rows("addresses").any { it.str("url") == origin }
    }
    if (members.isEmpty()) return SyncMembershipStatus.NotSynced
    val server = members.singleOrNull() ?: return SyncMembershipStatus.NeedsAttention
    val key = server.str("server_id") + "/" + user
    val join = requireNotNull(server.account(user)).joinAt()
    val owner = value("accounts").value(key)
    val restoring = value("introductions").value(key)
    val pending = restoring.optional("join") == join && restoring.optional("status") != AccountAccess.Connected.name
    val failed = owner.optional("join") in setOf(null, join) &&
        ("unverified" in owner || "device_failed" in owner || "person_failed" in owner)
    return if (failed || pending) SyncMembershipStatus.NeedsAttention else SyncMembershipStatus.Synced
}

/** Collapse aliases only after a verified deployment identifies the same personal account. */
internal fun List<EnrollmentRow>.orderedForEnrollment(activeId: String?): List<EnrollmentRow> {
    val order = compareBy<EnrollmentRow> { it.id != activeId }.thenBy { it.serverName.lowercase() }
        .thenBy { it.group }.thenBy { it.name.lowercase() }.thenBy { it.id }
    val seen = mutableSetOf<Pair<String, String>>()
    return sortedWith(compareByDescending<EnrollmentRow> { it.eligible }.then(order)).filter {
        it.verified == null || it.user == null || it.status == SyncMembershipStatus.Paired || seen.add(it.verified to it.user)
    }.sortedWith(order)
}

/** A reported endpoint may be promoted by a direct login or link, never by a Sync restore alone. */
internal fun JsonObject.reachedForEnrollment(server: JsonObject?, address: String, login: String?, link: Boolean): Boolean {
    if (link || server?.rows("addresses")?.singleOrNull { it.str("url") == address }?.optional("source") != "reported") return true
    return login != null && value("accounts").values.none { (it as? JsonObject)?.optional("login") == login }
}
