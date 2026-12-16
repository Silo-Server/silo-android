package org.siloserver.silo.common.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

/** Only labels leave this module. A confirmation never holds a bearer or refresh token. */
data class SyncMatchSummary(
    val keep: List<SyncAccount>,
    val add: List<SyncAccount>,
    val remove: List<SavedSyncLogin>,
    val shared: Boolean,
    val blocked: Boolean,
) {
    val empty get() = keep.isEmpty() && add.isEmpty()
    val canRemove get() = !blocked && keep.isNotEmpty() && add.isEmpty() && remove.isNotEmpty()
}

class SyncDeviceMatch internal constructor(internal val plan: MatchPlan) {
    val summary = SyncMatchSummary(plan.keep.keys.toList(), plan.add.keys.toList(),
        plan.remove.map { SavedSyncLogin(it.slot, it.name, it.address) }, plan.saved.any { it.shared }, plan.blocked)
}

internal data class MatchLogin(
    val server: String,
    val slot: String,
    val verified: String?,
    val user: String?,
    val name: String,
    val address: String,
    val login: String?,
    val expired: Boolean,
    val shared: Boolean,
) {
    override fun toString() = "MatchLogin(<redacted>)"
}

internal data class MatchPlan(
    val record: String,
    val version: Long,
    val joins: Map<SyncAccount, String>,
    val saved: List<MatchLogin>,
    val active: String?,
    val keep: Map<SyncAccount, MatchLogin>,
    val add: Map<SyncAccount, AccountAccess>,
    val remove: List<MatchLogin>,
    val blocked: Boolean,
) {
    override fun toString() = "MatchPlan(<redacted>)"

    fun requireCurrent(current: MatchPlan) {
        if (blocked || current != this) throw SyncReviewChanged()
    }
}

internal fun JsonObject.requirePublishedList() {
    if ("record" !in this || number("version") <= 0 || rows("edits").isNotEmpty() ||
        rows("device_removals").isNotEmpty() || listOf("pending_delete", "pending_recovery", "creating",
            "provisional", "retire_openers", "unavailable").any { it in this }) throw SyncReviewChanged()
}

internal fun JsonObject.deviceMatch(saved: List<MatchLogin>, active: String?): MatchPlan {
    requirePublishedList()
    val doc = book()
    val accounts = doc.members()
    val personal = saved.filterNot { it.shared }
    val paired = saved.filter { it.shared }
    var blocked = rows("departures").isNotEmpty() || saved.distinctBy { it.slot }.size != saved.size
    val keep = linkedMapOf<SyncAccount, MatchLogin>()
    val add = linkedMapOf<SyncAccount, AccountAccess>()
    val joins = linkedMapOf<SyncAccount, String>()
    fun SyncAccount.contains(login: MatchLogin) =
        doc.server(serverId)?.rows("addresses")?.any { it.str("url") == login.address } == true
    fun SyncAccount.matches(login: MatchLogin) = serverId == login.verified && accountId == login.user
    for (member in accounts) {
        val row = requireNotNull(doc.server(member.serverId)?.account(member.accountId))
        val join = row.joinAt()
        joins[member] = join
        val owner = value("accounts").value(member.key())
        val candidates = personal.filter { member.matches(it) }
        if (candidates.size > 1 || paired.any { it.user == member.accountId &&
                (member.matches(it) || member.contains(it)) }) blocked = true
        val local = candidates.singleOrNull()
        if (local != null && !local.expired && local.login != null && member.contains(local) &&
            "unverified" !in owner && owner.optional("join") == join && owner.optional("login") == local.login &&
            owner.optional("account") == local.slot && owner.optional("server") == local.server) {
            keep[member] = local
        } else {
            // Never replace a saved manual login as a side effect of restoring other accounts.
            add[member] = if (local != null || "unverified" in owner ||
                ("person_key" !in row && signInAlias(member.key(), join) == null)) AccountAccess.SignIn
            else AccountAccess.Waiting
        }
    }
    val remove = mutableListOf<MatchLogin>()
    for (login in personal) {
        if (accounts.any { it.matches(login) }) continue
        // Legacy slots and moved addresses cannot be identified by their display names.
        if (login.user.isNullOrBlank() || login.login.isNullOrBlank() ||
            (login.verified == null && accounts.any { it.contains(login) || it.accountId == login.user }) ||
            accounts.any { value("accounts").value(it.key()).optional("login") == login.login } ||
            paired.any { it.user == login.user && (it.server == login.server || it.address == login.address ||
                (it.verified != null && it.verified == login.verified)) }) {
            blocked = true
            continue
        }
        remove += login
    }
    return MatchPlan(str("record"), number("version"), joins, saved, active, keep, add, remove, blocked)
}

/** The caller finishes push cleanup before asking for the final live check. */
typealias ReviewedSignOut = suspend (server: String, slot: String, login: String, recheck: suspend () -> Unit) -> Boolean

internal suspend fun MatchPlan.removeExtras(
    read: suspend () -> MatchPlan,
    switch: suspend (server: String, slot: String) -> Unit,
    signOut: ReviewedSignOut,
) {
    if (keep.isEmpty() || add.isNotEmpty() || remove.isEmpty()) throw SyncReviewChanged()
    requireCurrent(read())
    var expected = this
    if (remove.any { it.slot == active }) {
        val retained = keep.values.first()
        switch(retained.server, retained.slot)
        expected = copy(active = retained.slot)
        expected.requireCurrent(read())
    }
    for (extra in remove) {
        currentCoroutineContext().ensureActive()
        val removed = signOut(extra.server, extra.slot, requireNotNull(extra.login)) {
            expected.requireCurrent(read())
            currentCoroutineContext().ensureActive()
        }
        if (!removed) throw SyncReviewChanged()
        expected = expected.copy(saved = expected.saved - extra, remove = expected.remove - extra)
    }
}
