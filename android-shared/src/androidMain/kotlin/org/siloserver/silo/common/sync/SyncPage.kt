package org.siloserver.silo.common.sync

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.siloserver.silo.common.ui.components.FarmAvatars

// The Sync page understands the bundled presets only, independent of any server's live catalog.
internal val syncPagePictures = FarmAvatars(null).categories.flatMap { it.presets }.mapTo(mutableSetOf()) { it.ref }

enum class PageAction { Share, RemoveAccount, RemoveServer, RemoveDevice, RemoveApp, Rename, Picture, Delete }

data class PageTarget(
    val serverId: String, val server: String, val addresses: List<String>,
    val accountId: String? = null, val account: String? = null,
)

sealed interface PagePrompt {
    class Change(val action: PageAction, val details: List<String> = emptyList()) : PagePrompt
    class Access(
        val name: String, val targets: List<PageTarget>, val keys: Int,
        val fromBrowser: Boolean, val destination: String?,
    ) : PagePrompt
}

interface PageReview {
    suspend fun confirm(change: PagePrompt.Change): Boolean
    suspend fun choose(access: PagePrompt.Access): List<PageTarget>
    fun changeDelivered() {}
}

private fun List<String>.strings() = JsonArray(map(::JsonPrimitive))
private fun JsonObject.pageStrings(key: String) = getValue(key).jsonArray.map {
    it.jsonPrimitive.also { p -> require(p.isString) }.content
}
private fun JsonObject.addresses() = rows("addresses").map { it.str("url") }
private fun JsonObject.eligible(account: JsonObject) = optional("sign_in") == "key" &&
    account.optional("role") == "user" && !account.optional("person_key").isNullOrBlank() &&
    !account.optional("person_public_key").isNullOrBlank()

/** Project scalars individually, including every nested record. */
internal fun JsonObject.pagePending(
    departures: List<JsonObject>,
    through: Map<String, Long> = emptyMap(),
    passkeyRetirements: List<JsonObject> = emptyList(),
): JsonArray {
    val removed = value("removed")
    val pending = mutableListOf<JsonObject>()
    fun add(kind: String, row: JsonObject, name: String? = null) {
        val server = row.optional("server_id")?.let { server(it) }
        val account = row.optional("account_id")?.let { server?.account(it) }
        pending += buildJsonObject {
            put("kind", kind)
            name?.let { put("name", it) }
            (server?.optional("name") ?: row.optional("server_id"))?.let { put("server", it) }
            (account?.optional("name") ?: row.optional("account_id"))?.let { put("account", it) }
        }
    }
    for (app in removed.rows("apps")) {
        for (job in app.rows("revocations")) if (job.appPending()) add("app", job, app.str("id").take(8))
    }
    val leaving = departures.map { it.accountKey() }.toMutableSet()
    for (record in removed.rows("accounts")) {
        if (record.owesSignOut()) leaving += record.str("id")
        for (job in record.rows("tv_notices")) {
            val tv = member("devices", job.str("tv_id"))
            val id = job.str("inbox_id")
            if ("settled_at" !in job) add("notice", job, tv?.optional("name"))
            else if ("delivered_position" in job && tv?.value("inbox")?.optional("id") == id &&
                job.number("delivered_position") > (through[id] ?: 0L)) add("ack", job, tv.optional("name"))
        }
    }
    for (id in leaving) {
        if ('/' in id) add("account", emptyBody.set("server_id", id.substringBefore('/')).set("account_id", id.substringAfter('/')))
    }
    for (task in passkeyRetirements) {
        val key = "${task.str("server_id")}/${task.str("account_id")}"
        if (key !in leaving) add("account", emptyBody.set("server_id", task.str("server_id")).set("account_id", task.str("account_id")))
    }
    for (device in removed.rows("devices")) {
        val settled = device.value("settled")
        val reopened = device.value("reopened")
        val name = device.optional("name")
        if (device.stringList("reader_token_hashes").any { it !in settled }) add("inbox", emptyBody, name)
        for (key in device.rows("keys")) {
            val id = key.str("kid")
            if ((settled.optional(id) ?: "") <= (reopened.optional(id) ?: "")) add("device", key, name)
        }
        for (sid in device.pendingTvServers(this)) add("tv", emptyBody.set("server_id", sid), name)
        for (ref in device.rows("tv_bindings")) {
            if ("${ref.str("server_id")}/binding/${ref.str("binding")}" !in settled) add("tv", ref, name)
        }
    }
    return JsonArray(pending)
}

private suspend fun PhoneSync.pageReceipts(state: JsonObject): Map<String, Long> {
    if ("record" !in state) return emptyMap()
    val doc = state.book()
    val notices = doc.value("removed").rows("accounts").flatMap { it.rows("tv_notices") }
    val receipts = mutableMapOf<String, Long>()
    for (tv in doc.rows("devices")) {
        val id = tv.value("inbox").optional("id") ?: continue
        if (notices.none { it.str("inbox_id") == id && "delivered_position" in it }) continue
        try {
            id.raw(32)
            val url = "${httpsAddress(state.str("store"))}/v1/inboxes/$id/status"
            val status = http.request(url, headers = state.deviceHeaders()).body
            if ("acknowledged_through" in status) receipts[id] = status.number("acknowledged_through")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed status read leaves the notice unconfirmed.
        }
    }
    return receipts
}

// A previous record's cleanup can outlive it on this phone. A paired
// browser may see pending work only for a membership in the current list.
private fun JsonObject.visibleRetirements(jobs: List<JsonObject>) = jobs.filter { job ->
    val server = server(job.str("server_id"))
    server != null && server.text("added_at") == job.text("server_join") &&
        server.account(job.str("account_id"))?.joinAt() == job.text("join")
}

internal fun JsonObject.pageView(
    currentId: String, departures: List<JsonObject> = emptyList(), through: Map<String, Long> = emptyMap(),
    unverified: Set<String> = emptySet(),
    passkeyRetirements: List<JsonObject> = emptyList(),
): JsonObject {
    val doc = this
    val profiles = value("profiles")
    return buildJsonObject {
        put("version", doc.number("version"))
        val pending = doc.pagePending(departures, through, doc.visibleRetirements(passkeyRetirements))
        if (pending.isNotEmpty()) put("pending", pending)
        put("servers", JsonArray(doc.objects("servers").map { s ->
            buildJsonObject {
                put("serverId", s.str("server_id"))
                s.optional("name")?.let { put("name", it) }
                s.optional("owner_label")?.let { put("ownerLabel", it) }
                s.optional("sign_in")?.let { put("signIn", it) }
                put("addresses", s.addresses().filter { pageOrigin(it) != null }.strings())
                put("accounts", JsonArray(s.rows("accounts").map { a ->
                    buildJsonObject {
                        put("accountId", a.str("account_id"))
                        a.optional("name")?.let { put("name", it) }
                        a.optional("role")?.let { put("role", it) }
                        put("canGrant", s.eligible(a) && "${s.str("server_id")}/${a.str("account_id")}" !in unverified)
                        put("usesProfiles", a["uses_profiles"] == JsonPrimitive(true) && a["profile_detach"] != JsonPrimitive(true))
                        if (a["uses_profiles"] == JsonPrimitive(true) && "profile_selection" in a) put("profileSelection", a.pageStrings("profile_selection").strings())
                    }
                }))
            }
        }))
        put("devices", JsonArray(doc.objects("devices").map { d ->
            buildJsonObject {
                put("id", d.str("id"))
                d.optional("name")?.let { put("name", it) }
                d.optional("kind")?.let { put("kind", it) }
                d.optional("added_at")?.let { put("addedAt", it) }
                put("current", d.str("id") == currentId)
            }
        }))
        put("apps", JsonArray(doc.objects("apps").map { a ->
            buildJsonObject {
                put("id", a.str("id"))
                a.optional("name")?.let { put("name", it) }
                a.optional("added_at")?.let { put("addedAt", it) }
                a.optional("account_id")?.let { put("accountId", it) }
                put("servers", if ("servers" in a) a.pageStrings("servers").strings() else noItems)
            }
        }))
        put("profiles", JsonArray(profiles.objects("items").map { p ->
            buildJsonObject {
                put("syncId", p.str("sync_id"))
                p.optional("name")?.let { put("name", it) }
                put("main", p.str("sync_id") == profiles.optional("main"))
                p.optional("picture")?.takeIf { it in syncPagePictures }?.let { put("picture", it) }
            }
        }))
    }
}

private fun JsonObject.unverifiedMemberships() = value("accounts").keys.filterTo(mutableSetOf()) {
    "unverified" in value("accounts").value(it)
}

internal fun JsonObject.pageTargets(unverified: Set<String> = emptySet()) = objects("servers").flatMap { s ->
    val id = s.str("server_id")
    val addresses = s.addresses()
    val target = PageTarget(id, s.optional("name") ?: id, addresses)
    when {
        addresses.isEmpty() || addresses.any { pageOrigin(it) == null } -> emptyList()
        s.optional("sign_in") == "password" -> listOf(target)
        else -> s.rows("accounts").filter { s.eligible(it) && "$id/${it.str("account_id")}" !in unverified }.map { a ->
            target.copy(accountId = a.str("account_id"), account = a.optional("name") ?: a.str("account_id"))
        }
    }
}

internal const val GRANT_SINGLE_FRAME_MAX_BYTES = 8_192
internal const val GRANT_MAX_CHUNKS = 23
internal const val GRANT_RETURN_LINK_MAX_BYTES = 24_576
internal const val GRANT_RELAY_MAX_BYTES = GRANT_SINGLE_FRAME_MAX_BYTES * GRANT_MAX_CHUNKS

internal class PagePlayer(val name: String, val keys: List<String>) {
    init {
        require(name.isNotBlank() && name.codePointCount(0, name.length) <= 128 && name.none(Char::isISOControl))
        require(keys.size in 1..32 && keys.distinct().size == keys.size)
        keys.forEach { it.raw(SIGNING_COMMITMENT_LENGTH) }
    }
}

internal class PageLink(val player: PagePlayer, val callback: String?, val relay: PairCode?)

internal fun parsePageLink(link: String, page: String, relay: String): PageLink {
    require(page.startsWith("https://") && pageOrigin(page) == page)
    val prefix = "$page/allow#v1."
    require(link.startsWith(prefix) && link.length <= 65_536)
    val req = link.removePrefix(prefix).raw().json()
    val player = PagePlayer(req.str("name"), listOf(req.str("key")) +
        if ("keys" in req) req.pageStrings("keys") else emptyList())
    require(("return" in req) xor ("relay" in req))
    if ("return" in req) {
        val callback = req.str("return")
        val uri = URI(callback)
        require(uri.isAbsolute && uri.rawFragment == null && uri.scheme.lowercase() !in setOf("javascript", "data"))
        return PageLink(player, callback, null)
    }
    val r = req.value("relay")
    require((if ("url" in r) r.str("url") else "https://pair.siloserver.org") == relay)
    return PageLink(player, null, PairCode(r.str("session").raw(16), r.str("key").raw(32)))
}

internal fun JsonObject.requestedTargets(available: List<PageTarget>): List<PageTarget> {
    val targets = objects("accounts").map { request ->
        val id = request.str("serverId")
        val account = if ("addressesOnly" in request) {
            require(request["addressesOnly"] == JsonPrimitive(true) && "accountId" !in request)
            null
        } else request.str("accountId")
        available.single { it.serverId == id && it.accountId == account }
    }
    require(targets.isNotEmpty() && targets.distinct().size == targets.size)
    return targets
}

internal class PageGrants(val doc: JsonObject, val reply: JsonObject)

internal fun JsonObject.prepareGrants(
    player: PagePlayer,
    targets: List<PageTarget>,
    now: Long,
    viaRelay: Boolean = false,
): PageGrants {
    val available = pageTargets()
    require(targets.isNotEmpty() && targets.distinct().size == targets.size && available.containsAll(targets))
    val keys = player.keys.iterator()
    var doc = this
    val entries = targets.map { target ->
        val server = requireNotNull(server(target.serverId))
        buildJsonObject {
            put("serverId", target.serverId)
            put("name", server.optional("name").orEmpty())
            put("addresses", target.addresses.strings())
            val id = target.accountId ?: return@buildJsonObject
            val account = requireNotNull(server.account(id))
            val seed = account.str("person_key").raw(SIGNING_SEED_LENGTH)
            val person = try {
                SyncSigningKey.fromSeed(seed)
            } finally {
                seed.fill(0)
            }
            val kid: String
            try {
                require(person.publicKey.b64() == account.str("person_public_key"))
                require(keys.hasNext())
                val appKey = keys.next()
                kid = appKey.raw(SIGNING_COMMITMENT_LENGTH).kid()
                require(doc.member("apps", kid) == null && doc.value("removed").member("apps", kid) == null)
                val payload = buildJsonObject {
                    put("purpose", "grant")
                    put("server_id", target.serverId)
                    put("account_id", id)
                    put("iat", now / 1000)
                    put("exp", now / 1000 + 300)
                    put("grant_id", random(16).b64())
                    put("origins", target.addresses.map { requireNotNull(pageOrigin(it)) }.distinct().strings())
                    put("app_key", appKey)
                    put("app_name", player.name)
                }.toString().encodeToByteArray().b64()
                put("accountId", id)
                put("grant", buildJsonObject {
                    put("kid", person.kid)
                    put("payload", payload)
                    put("sig", person.sign("$SYNC_PROTOCOL_VERSION.grant.$payload"))
                })
            } finally {
                person.destroy()
            }
            doc = doc.replaceRow("apps", buildJsonObject {
                put("id", kid)
                put("name", player.name)
                put("added_at", stamp(now))
                put("account_id", id)
                put("servers", listOf(target.serverId).strings())
            })
        }
    }
    val reply = emptyBody.with("servers" to JsonArray(entries))
    val limit = if (viaRelay) GRANT_RELAY_MAX_BYTES else GRANT_RETURN_LINK_MAX_BYTES
    require(reply.toString().encodeToByteArray().size <= limit)
    return PageGrants(doc, reply)
}

internal fun JsonObject.pageChange(change: JsonObject, current: String): PagePrompt.Change {
    fun server() = requireNotNull(server(change.str("serverId")))
    fun JsonObject.label(id: String) = optional("name")?.takeIf(String::isNotBlank) ?: str(id)
    return when (change.str("kind")) {
        "deleteSavedCopy" -> PagePrompt.Change(PageAction.Delete)
        "removeServer" -> {
            val s = server()
            PagePrompt.Change(PageAction.RemoveServer, listOf(s.label("server_id")) + s.addresses() +
                s.rows("accounts").map { it.label("account_id") })
        }
        "removeAccount" -> {
            val s = server()
            val a = requireNotNull(s.account(change.str("accountId")))
            PagePrompt.Change(PageAction.RemoveAccount, listOf(a.label("account_id"), s.label("server_id")) + s.addresses())
        }
        "removeDevice" -> {
            val d = requireNotNull(member("devices", change.str("deviceId")))
            require(d.str("id") != current)
            PagePrompt.Change(PageAction.RemoveDevice, listOf(d.label("id"), d.str("id")))
        }
        "removeApp" -> {
            val app = requireNotNull(member("apps", change.str("appId")))
            val servers = if ("servers" in app) app.pageStrings("servers") else emptyList()
            val details = servers.flatMap { id ->
                val s = server(id)
                val account = app.optional("account_id")
                listOfNotNull(s?.label("server_id") ?: id, account?.let { s?.account(it)?.label("account_id") ?: it })
            }
            PagePrompt.Change(PageAction.RemoveApp, listOf(app.label("id"), app.str("id")) + details)
        }
        "renameProfile", "setProfilePicture" -> {
            val profile = value("profiles").objects("items").single { it.str("sync_id") == change.str("syncId") }
            val old = profile.label("sync_id")
            if (change.str("kind") == "renameProfile") {
                val name = change.str("name").trim()
                require(name.codePointCount(0, name.length) <= 64 && name.none(Char::isISOControl))
                PagePrompt.Change(PageAction.Rename, listOf(old, name))
            } else {
                val preset = change.str("picture")
                require(preset in syncPagePictures)
                PagePrompt.Change(PageAction.Picture, listOf(old, preset))
            }
        }
        else -> error("Unsupported page change")
    }
}

private suspend fun PhoneSync.snapshot() = run { local -> store.refresh(local) }

// Never hold the phone lock across a prompt. Revalidate the complete snapshot, including keys,
// under the lock before the conditional write. A conflict requires another approval.
private suspend fun <T> PhoneSync.approved(state: JsonObject, block: suspend (JsonObject) -> T) = run {
    val fresh = store.refresh(it)
    require(fresh == state)
    currentCoroutineContext().ensureActive()
    block(fresh)
}

private suspend fun PhoneSync.applyPageChange(state: JsonObject, change: JsonObject) = approved(state) { local ->
    val doc = local.book()
    val prompt = doc.pageChange(change, local.str("id"))
    when (prompt.action) {
        PageAction.Delete -> store.delete(local, local.number("version"))
        PageAction.RemoveDevice -> removeDevice(local, change.str("deviceId"))
        PageAction.RemoveApp -> removeApp(local, change.str("appId"))
        PageAction.RemoveServer -> removeServer(local, change.str("serverId"))
        PageAction.RemoveAccount -> {
            val sid = change.str("serverId")
            val uid = change.str("accountId")
            val server = requireNotNull(doc.server(sid))
            val account = requireNotNull(server.account(uid))
            removeAccount(local, SyncAccount(sid, uid, server.optional("name") ?: sid, account.optional("name") ?: uid))
        }
        PageAction.Rename, PageAction.Picture -> {
            val profilesSet = doc.value("profiles")
            val field = if (prompt.action == PageAction.Picture) "picture" else "name"
            val items = profilesSet.objects("items").map {
                if (it.str("sync_id") != change.str("syncId")) it
                else it.stamped(field, JsonPrimitive(prompt.details.last()), stamp())
            }
            val saved = store.commitList(local, doc.revise(items, profilesSet.number("version")))
            profiles.refresh(saved)
        }
        PageAction.Share -> error("Unexpected change")
    }
    prompt.action == PageAction.Delete
}

/** The encrypted phone vault keeps the original signed reply through its
 * redemption window. Reapproval can resend it after a lost PUT response,
 * relay interruption or callback failure. The shared list only holds apps. */
internal suspend fun JsonObject.issueGrants(
    player: PagePlayer,
    targets: List<PageTarget>,
    destination: String,
    now: Long,
    journal: (JsonObject) -> Unit,
    commit: suspend (JsonObject, JsonObject) -> Unit,
    viaRelay: Boolean = destination == "relay",
): JsonObject {
    val doc = book()
    val available = doc.pageTargets(unverifiedMemberships())
    require(targets.isNotEmpty() && targets.distinct().size == targets.size && available.containsAll(targets))
    val ids = player.keys.take(targets.count { it.accountId != null }).map { it.raw(SIGNING_COMMITMENT_LENGTH).kid() }
    if (ids.isEmpty()) return doc.prepareGrants(player, targets, now, viaRelay).reply
    val scope = buildJsonObject {
        put("list", doc.str("wrap_secret"))
        put("destination", destination)
        put("via_relay", viaRelay)
        put("name", player.name)
        put("keys", player.keys.strings())
        put("targets", JsonArray(targets.map { target ->
            val server = requireNotNull(doc.server(target.serverId))
            buildJsonObject {
                put("server", target.serverId)
                put("name", target.server)
                put("addresses", target.addresses.strings())
                target.accountId?.let { uid ->
                    val member = requireNotNull(server.account(uid))
                    put("account", uid)
                    put("join", member.joinAt())
                    put("signer", member.str("person_public_key"))
                }
            }
        }))
    }.fingerprint()
    val saved = rows("grant_replies").filter { now >= it.number("issued") && now < it.number("expires") }
    val prior = saved.singleOrNull { it.str("id") == scope }
    if (prior != null) {
        val apps = prior.objects("apps")
        require(apps.map { it.str("id") } == ids)
        require(ids.none { doc.value("removed").member("apps", it) != null })
        if (apps.all { doc.member("apps", it.str("id")) == it }) return prior.value("reply")
        // The conditional write may never have reached the store. Retry
        // exactly those rows only if none has appeared in the meantime.
        require(ids.none { doc.member("apps", it) != null })
        commit(this, apps.fold(doc) { next, app -> next.replaceRow("apps", app) })
        return prior.value("reply")
    }
    val result = doc.prepareGrants(player, targets, now, viaRelay)
    val entry = emptyBody.set("id", scope).set("issued", now).set("expires", (now / 1000 + 300) * 1000)
        .with("apps" to JsonArray(ids.map { requireNotNull(result.doc.member("apps", it)) }), "reply" to result.reply)
    val prepared = with("grant_replies" to JsonArray(saved.takeLast(31) + entry))
    journal(prepared)
    commit(prepared, result.doc)
    return result.reply
}

private suspend fun PhoneSync.issue(
    state: JsonObject,
    player: PagePlayer,
    targets: List<PageTarget>,
    destination: String,
    viaRelay: Boolean = destination == "relay",
) = approved(state) { local ->
    local.issueGrants(player, targets, destination, System.currentTimeMillis(), vault::write, { prepared, doc ->
        store.commitList(prepared, doc)
    }, viaRelay = viaRelay)
}

internal fun grantFrames(grants: JsonObject, id: String? = null): List<JsonObject> {
    val bytes = grants.toString().encodeToByteArray()
    require(bytes.size <= GRANT_RELAY_MAX_BYTES)
    if (bytes.size <= GRANT_SINGLE_FRAME_MAX_BYTES) {
        return listOf(if (id != null) grants.set("id", id) else grants)
    }
    val count = (bytes.size + GRANT_SINGLE_FRAME_MAX_BYTES - 1) / GRANT_SINGLE_FRAME_MAX_BYTES
    require(count in 2..GRANT_MAX_CHUNKS)
    return List(count) { index ->
        val chunk = bytes.copyOfRange(
            index * GRANT_SINGLE_FRAME_MAX_BYTES,
            minOf((index + 1) * GRANT_SINGLE_FRAME_MAX_BYTES, bytes.size),
        )
        buildJsonObject {
            if (id != null) put("id", id)
            put("index", index.toLong())
            put("count", count.toLong())
            put("data", chunk.b64())
        }
    }
}

private suspend fun SyncRelay.sendGrants(grants: JsonObject, id: String? = null): Int {
    val frames = grantFrames(grants, id)
    for (frame in frames) send("grants", frame)
    return frames.size
}

private suspend fun SyncRelay.sendView(view: JsonObject): Int {
    val bytes = view.toString().encodeToByteArray()
    val count = (bytes.size + 8191) / 8192
    require(count in 1..32)
    repeat(count) { index ->
        val data = bytes.copyOfRange(index * 8192, minOf((index + 1) * 8192, bytes.size))
        send("pageView", emptyBody.set("index", index.toLong()).set("count", count.toLong()).set("data", data.b64()))
    }
    return count
}

private class PageDisconnected : Exception()

private suspend fun <T> SyncRelay.whileConnected(prompt: suspend () -> T): T = coroutineScope {
    val watch = launch {
        try {
            receive()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
        throw PageDisconnected()
    }
    try {
        prompt()
    } finally {
        watch.cancelAndJoin()
    }
}

private suspend fun PhoneSync.browser(relay: SyncRelay, review: PageReview, original: JsonObject) {
    var sent = 1L // select
    val ids = mutableSetOf<String>()
    var localView: JsonObject? = null
    while (true) {
        val state = localView ?: snapshot()
        localView = null
        val doc = state.book()
        require(state["record"] == original["record"] && state["id"] == original["id"] &&
            state["store"] == original["store"])
        val unverified = state.unverifiedMemberships()
        sent += relay.sendView(doc.pageView(state.str("id"), state.rows("departures"), pageReceipts(state), unverified, state.rows("passkey_retirements")))
        val frame = relay.receive()
        require(frame.number("ack") == sent)
        val id = frame.str("id")
        require(id.length <= 64 && ids.add(id))
        var deleted = false
        var grants: JsonObject? = null
        val status = try {
            when (frame.str("type")) {
                "pageChange" -> {
                    val change = frame.value("change")
                    val prompt = doc.pageChange(change, state.str("id"))
                    if (relay.whileConnected { review.confirm(prompt) }) {
                        deleted = applyPageChange(state, change)
                        "done"
                    } else "declined"
                }
                "grantRequest" -> {
                    val player = PagePlayer(frame.str("appName"), listOf(frame.str("appKey")) +
                        if ("appKeys" in frame) frame.pageStrings("appKeys") else emptyList())
                    val requested = frame.requestedTargets(doc.pageTargets(unverified))
                    require(requested.count { it.accountId != null } <= player.keys.size)
                    val viaRelay = when (frame["viaRelay"]) {
                        null, JsonPrimitive(false) -> false
                        JsonPrimitive(true) -> true
                        else -> throw IllegalArgumentException("Invalid grant destination")
                    }
                    val prompt = PagePrompt.Access(player.name, requested, player.keys.size, true, null)
                    if (relay.whileConnected { review.choose(prompt) } == requested) {
                        grants = issue(state, player, requested, "browser", viaRelay = viaRelay)
                        "done"
                    } else "declined"
                }
                else -> error("Unknown request")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PageDisconnected) {
            throw e
        } catch (_: Exception) {
            "failed"
        }
        if (grants == null) {
            val local = if (!deleted && status != "declined") run { saved -> saved } else null
            val unsaved = local != null && (local.rows("edits").isNotEmpty() || local.rows("device_removals").isNotEmpty())
            if (unsaved) localView = local
            val pending = unsaved || (status == "done" && local != null &&
                local.book().run {
                    pagePending(local.rows("departures"), pageReceipts(local),
                        visibleRetirements(local.rows("passkey_retirements"))).isNotEmpty()
                })
            relay.send("pageChangeResult", buildJsonObject {
                put("id", id)
                put("status", if (unsaved) "failed" else status)
                if (pending) put("pending", true)
            })
            sent++
        } else {
            sent += relay.sendGrants(grants, id)
        }
        if (grants == null && !deleted) review.changeDelivered()
        if (grants != null || deleted) {
            val last = relay.receive()
            require(last.str("type") == "done" && last.number("ack") == sent)
            relay.close()
            return
        }
    }
}

private suspend fun conversation(relay: SyncRelay, action: suspend (SyncRelay) -> Unit) {
    try {
        withTimeout(300_000) {
            action(relay)
        }
    } catch (error: Exception) {
        withContext(NonCancellable) {
            withTimeoutOrNull(2_000) {
                val reason = if (error is CancellationException) "cancelled" else "protocol_error"
                try {
                    relay.send("cancel", emptyBody.set("reason", reason))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Cleanup is best effort. The original failure still reaches the caller.
                }
            }
        }
        throw error
    } finally {
        relay.disconnect()
    }
}

suspend fun PhoneSync.openPage(request: PagePairRequest, review: PageReview) {
    conversation(request.relay) { relay ->
        val original = snapshot()
        if (review.confirm(PagePrompt.Change(PageAction.Share))) browser(relay, review, original)
    }
}

/** A callback is returned only after all approved app records are durable. */
suspend fun PhoneSync.openPage(link: String, review: PageReview): String? {
    if (link.startsWith("https://siloserver.org/pair#")) {
        val code = PairCode.parse(link)
        require(code.link == link)
        openPage(preparePairing(link, PairPurpose.Page) as PagePairRequest, review)
        return null
    }
    val request = parsePageLink(link, SyncDefaults.page, SyncDefaults.relay)
    val state = snapshot()
    val player = request.player
    val options = state.book().pageTargets(state.unverifiedMemberships())
    val selected = review.choose(PagePrompt.Access(player.name, options, player.keys.size, false, request.callback))
    if (selected.isEmpty()) return null
    if (request.callback != null) {
        val reply = issue(state, player, selected, request.callback, viaRelay = false)
        val encoded = reply.toString().encodeToByteArray().b64()
        require(encoded.length <= 32_768)
        return request.callback + "#grants=" + encoded
    }
    conversation(SyncRelay(http, requireNotNull(request.relay), receiver = false)) { relay ->
        relay.select("app")
        relay.sendGrants(issue(state, player, selected, "relay", viaRelay = true))
        relay.finish()
    }
    return null
}
