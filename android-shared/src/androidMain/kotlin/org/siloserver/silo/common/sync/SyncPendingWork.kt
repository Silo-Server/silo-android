package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class PendingSignOut(
    val account: String,
    val server: String,
    val televisions: Boolean = false,
    val keys: Boolean = false,
    val players: Boolean = false,
    val logout: Boolean = false,
    val recovery: String? = null,
)

/** Describe remaining actions without exposing cleanup authority, keys or fingerprints. */
internal fun JsonObject.pendingSignOuts(): List<PendingSignOut> {
    val doc = book()
    val removed = doc.value("removed")
    val jobs = rows("departures")
    val pending = linkedMapOf<String, PendingSignOut>()
    fun add(id: String, row: PendingSignOut) {
        val existing = pending[id]
        pending[id] = existing?.copy(
            televisions = existing.televisions || row.televisions,
            keys = existing.keys || row.keys,
            players = existing.players || row.players,
            logout = existing.logout || row.logout,
            recovery = existing.recovery ?: row.recovery,
        ) ?: row
    }
    for (job in jobs) {
        val app = removed.rows("apps").any { record ->
            record.rows("revocations").any { it.accountKey() == job.accountKey() && it.appPending() }
        }
        val tv = job.stringList("bindings").isNotEmpty() || job.stringList("legacy_ids").isNotEmpty() ||
            job["unknown_tv"] == JsonPrimitive(true)
        add(job.accountKey(), PendingSignOut(
            job.optional("name") ?: job.str("account_id"), job.optional("server_name") ?: job.str("server_id"),
            tv && "tv_done" !in job, job.stringList("keys").isNotEmpty() && "keys_done" !in job,
            app && "apps_done" !in job, "logout_done" !in job,
            recovery = if ("auth" !in job && "logout_done" !in job) job.fingerprint() else null,
        ))
    }
    for (record in removed.rows("accounts").filter { it.owesSignOut() }) {
        val id = record.str("id")
        if (jobs.any { it.accountKey() == id }) continue
        val sid = id.substringBefore('/')
        add(id, PendingSignOut(id.substringAfter('/'), doc.server(sid)?.optional("name") ?: sid, logout = true))
    }
    for (tv in removed.rows("devices")) {
        for (ref in tv.pendingSavedPairings(doc)) {
            val sid = ref.str("server_id")
            add(ref.accountKey(), PendingSignOut(ref.str("account_id"), doc.server(sid)?.optional("name") ?: sid,
                televisions = true))
        }
        for (sid in tv.pendingTvServers(doc)) {
            val server = requireNotNull(doc.server(sid))
            for (row in server.rows("accounts")) {
                val uid = row.str("account_id")
                add("$sid/$uid", PendingSignOut(row.optional("name") ?: uid,
                    server.optional("name") ?: sid, televisions = true))
            }
        }
    }
    return pending.values.toList()
}
