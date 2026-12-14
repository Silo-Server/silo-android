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
)

/** Describe remaining actions without exposing cleanup authority, keys or fingerprints. */
internal fun JsonObject.pendingSignOuts(): List<PendingSignOut> {
    val doc = book()
    val removed = doc.value("removed")
    val jobs = rows("departures")
    val pending = mutableListOf<PendingSignOut>()
    for (job in jobs) {
        val app = removed.rows("apps").any { record ->
            record.rows("revocations").any { it.accountKey() == job.accountKey() && it.appPending() }
        }
        val tv = job.stringList("bindings").isNotEmpty() || job.stringList("legacy_ids").isNotEmpty() ||
            job["unknown_tv"] == JsonPrimitive(true)
        pending += PendingSignOut(
            job.optional("name") ?: job.str("account_id"), job.optional("server_name") ?: job.str("server_id"),
            tv && "tv_done" !in job, job.stringList("keys").isNotEmpty() && "keys_done" !in job,
            app && "apps_done" !in job, "logout_done" !in job,
        )
    }
    for (record in removed.rows("accounts").filter { it.owesSignOut() }) {
        val id = record.str("id")
        if (jobs.any { it.accountKey() == id }) continue
        val sid = id.substringBefore('/')
        pending += PendingSignOut(id.substringAfter('/'), doc.server(sid)?.optional("name") ?: sid, logout = true)
    }
    for (tv in removed.rows("devices")) {
        for (sid in tv.pendingTvServers(doc)) {
            val server = requireNotNull(doc.server(sid))
            for (row in server.rows("accounts")) {
                pending += PendingSignOut(row.optional("name") ?: row.str("account_id"),
                    server.optional("name") ?: sid, televisions = true)
            }
        }
    }
    return pending.distinct()
}
