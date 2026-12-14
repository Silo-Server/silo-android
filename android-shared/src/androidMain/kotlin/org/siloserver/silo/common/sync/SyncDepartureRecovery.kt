package org.siloserver.silo.common.sync

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Verify manual cleanup using a later sign-in. It never receives a
 * logout, refresh or delete request on behalf of the missing login. */
internal suspend fun SyncRoute.verifyDeparture(
    doc: JsonObject,
    job: JsonObject,
    headers: Map<String, String>,
    now: Long = System.currentTimeMillis(),
): JsonObject? {
    require(serverId == job.str("server_id") && "auth" !in job)
    val removed = doc.value("removed")
    val account = removed.member("accounts", job.accountKey()) ?: return null
    val at = job.str("removed_at")
    if (at == EARLIEST || account.departureAt() != at) return null
    val bindings = job.stringList("bindings").toSet()
    val legacy = job.stringList("legacy_ids").toSet()
    val api = "$base/api/v2/auth"
    if (bindings.isNotEmpty()) {
        val pending = request("$api/device/preapprovals", headers = headers)
        require(pending.status == 200)
        if (pending.body.objects("items").any { it.str("binding") in bindings }) return null
    }

    // A local login marker is not a server session ID. With no original
    // bearer we cannot identify which earlier session is ours. Require a
    // newer current login and no remaining candidate on any page.
    var currentId: String? = null
    var foundCurrent = false
    var unresolved = false
    sessionPages(headers) { page ->
        val current = page.value("current_session")
        val id = current.str("id")
        val opened = Instant.parse(current.str("created_at"))
        require(current["current"] == JsonPrimitive(true) && (currentId == null || currentId == id))
        currentId = id
        if (!opened.isAfter(Instant.parse(at))) unresolved = true
        for (session in page.objects("items")) {
            if (session.str("id") == id) {
                require(session["current"] == JsonPrimitive(true))
                foundCurrent = true
            } else {
                require(session["current"] == JsonPrimitive(false))
                if (!Instant.parse(session.str("created_at")).isAfter(opened) ||
                    job["unknown_tv"] == JsonPrimitive(true) || session.optional("device_id") in legacy) unresolved = true
            }
            if (session.optional("binding") in bindings) unresolved = true
        }
    }
    if (unresolved || !foundCurrent) return null

    val checks = removed.rows("apps").flatMap { it.rows("revocations") }
        .filter { it.accountKey() == job.accountKey() && it.appPending() }
    val keys = job.stringList("keys").toSet() + checks.map { it.str("id") }
    if (keys.isNotEmpty()) {
        val listing = request("$api/keys", headers = headers)
        require(listing.status == 200)
        if (listing.body.objects("devices").any { it.str("kid") in keys && it.str("status") != "revoked" }) return null
    }
    // An unused player grant may still be redeemed until the skew window closes.
    if (checks.any { Instant.ofEpochMilli(now) < Instant.parse(it.str("issued_at")).plusSeconds(360) }) return null
    val history = removed.mapRows("apps") { app ->
        val jobs = app.rows("revocations")
        if (jobs.none { it in checks }) app else app.with("revocations" to JsonArray(jobs.map { grant ->
            if (grant !in checks) grant else {
                require(app.str("id") == grant.str("id"))
                val reopened = grant.optional("reopened_at")?.let { Instant.parse(it).toEpochMilli() + 1 } ?: now
                grant.set("settled_at", stamp(maxOf(now, reopened)))
            }
        }))
    }
    val confirmed = if (account.owesSignOut()) account.set("server_signout_at", stamp(now)) else account
    return doc.with("removed" to history.replaceRow("accounts", confirmed))
}

suspend fun PhoneSync.retryDeparture(recovery: String): Boolean = run { local ->
    val state = store.refresh(local)
    val job = state.rows("departures").singleOrNull { "auth" !in it && it.fingerprint() == recovery }
        ?: throw SyncReviewChanged()
    if (!state.published(job)) return@run false
    val saved = job.value("saved")
    val marker = tokens.savedLoginId(saved.str("server"), saved.str("account"))
    if (marker == saved.str("login")) {
        // The original session became readable again. Use normal cleanup.
        return@run drainDepartures(state).member("departures", job.str("id")) == null
    }
    val target = SyncAccount(job.str("server_id"), job.str("account_id"), "", "")
    val (route, headers) = savedCleanupSession(target, key = true)
    val doc = state.book()
    val confirmed = route.verifyDeparture(doc, job, headers) ?: return@run false
    val current = session(target) ?: return@run false
    if (current.first != route.base || current.second["Authorization"] != headers["Authorization"] ||
        tokens.savedLoginId(saved.str("server"), saved.str("account")) != marker) return@run false
    profiles.forgetSession(target.serverId, target.accountId, job.departureJoin())
    val next = if (doc == confirmed) state else store.commitList(state, confirmed, revoking = true)
    vault.write(next.dropRow("departures", job.str("id")))
    true
}
