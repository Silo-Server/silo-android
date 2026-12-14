package org.siloserver.silo.common.sync

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.appPending(): Boolean =
    "settled_at" !in this || (optional("reopened_at") ?: "") >= str("settled_at")

/** An unredeemed grant can still arrive for five minutes, plus one minute of clock skew. */
internal suspend fun settleApp(
    job: JsonObject,
    read: suspend () -> List<JsonObject>,
    revoke: suspend (UUID) -> Unit,
    // A slow response may arrive past the cutoff with a pre-expiry snapshot.
    readStartedAt: Long = System.currentTimeMillis(),
): JsonObject {
    if (!job.appPending()) return job
    suspend fun live() = read().filter { it.str("kid") == job.str("id") && it.str("status") != "revoked" }
    val matches = live()
    if (matches.isEmpty()) {
        if (Instant.ofEpochMilli(readStartedAt) < Instant.parse(job.str("issued_at")).plusSeconds(360)) return job
    } else {
        val key = matches.single()
        require(key.str("kind") == "app" && key.str("enrolled_by") == "grant")
        revoke(UUID.fromString(key.str("id")))
        if (live().isNotEmpty()) return job
    }
    val next = job.optional("reopened_at")?.let { Instant.parse(it).toEpochMilli() + 1 } ?: readStartedAt
    return job.set("settled_at", stamp(maxOf(readStartedAt, next)))
}

internal suspend fun SyncRoute.settleAppJob(job: JsonObject, headers: Map<String, String>): JsonObject {
    val keys = "$base/api/v2/auth/keys"
    return settleApp(job,
        read = { request(keys, headers = headers).body.objects("devices") },
        revoke = { id -> require(request("$keys/devices/$id", "DELETE", headers = headers).status == 204) })
}

/** The departing account is no longer selectable. Use its retained session before signing out. */
internal suspend fun PhoneSync.finishDepartureApps(
    state: JsonObject,
    job: JsonObject,
    route: SyncRoute,
    headers: Map<String, String>,
): Pair<JsonObject, Boolean> {
    val doc = state.book()
    val removed = doc.value("removed")
    var updated = removed
    var done = true
    for (app in removed.rows("apps")) {
        val actions = app.rows("revocations")
        val results = actions.map { row ->
            if (!row.appPending() || row.accountKey() != job.accountKey()) return@map row
            require(row.str("id") == app.str("id"))
            route.settleAppJob(row, headers).also { if (it.appPending()) done = false }
        }
        if (actions != results) updated = updated.replaceRow("apps", app.with("revocations" to JsonArray(results)))
    }
    val next = if (updated == removed) state else store.commitList(state, doc.with("removed" to updated), revoking = true)
    return next to done
}
