package org.siloserver.silo.common.sync

import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class SyncProfile internal constructor(
    val id: String, val name: String, val main: Boolean, val hasPin: Boolean, val selected: Boolean,
    val match: String?, val fixed: Boolean, val picture: String?, val member: Boolean,
    val owner: Boolean, val deleted: Boolean, val child: Boolean,
    val overrides: List<ProfileField> = emptyList(),
    val needsClear: Boolean = false,
    val needsRecovery: Boolean = false,
    val awaitingLibraries: Boolean = false,
    val requestsBlocked: Boolean = false,
    val maximumRating: String = "",
)

class ProfileField internal constructor(val name: String, val field: String, val value: String?)

class ProfileReview internal constructor(
    val account: SyncAccount, val enabled: Boolean, val maximum: Int, val occupied: Int,
    val shared: List<SyncProfile>, val local: List<SyncProfile>, val sensitive: List<ProfileField>,
    val mainPin: Boolean, internal val revision: String,
    val offline: Boolean = false, val detaching: Boolean = false,
    val pendingDeletion: Boolean = false,
    internal val excludedSettings: Set<String>? = null,
    internal val listVersion: Long? = null,
    val suggestedImports: Set<String> = emptySet(),
)

data class ProfileRestrictionEdit(
    val child: Boolean? = null, val requestsBlocked: Boolean? = null, val maximumRating: String? = null,
)

class ProfileChoice(
    val selected: Set<String>, val matches: Map<String, String>, val bring: Set<String>,
    val pin: String? = null, val pins: Map<String, String> = emptyMap(), val clearPins: Set<String> = emptySet(),
    val acceptChanges: Boolean? = null, val order: List<String> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val adopt: Map<String, Set<String>> = emptyMap(),
    val restrictions: Map<String, ProfileRestrictionEdit> = emptyMap(),
)

class ProfileDeletion internal constructor(
    val name: String, val picture: String?, val accounts: List<ProfileImpact>,
    internal val id: String, internal val revision: String,
    val avatar: String?, val avatarUrl: String?,
)

class ProfileImpact internal constructor(
    val account: SyncAccount, val offline: Boolean, val deleted: Boolean, internal val localId: String?,
)

private const val MAX_VERSION = 9007199254740991L
private val limits = setOf("is_child", "max_content_rating", "max_advisory_age", "require_advisory_age", "requests_blocked")
private val fields = limits + setOf("name", "picture", "pin")
private val pinPattern = Regex("[0-9]{4}")
private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

private fun JsonObject.yes(key: String) = this[key] == JsonPrimitive(true)
private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.run { require(!isString); boolean }
private fun JsonObject.ids(key: String) = this[key]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
private fun Iterable<String>.array() = JsonArray(map(::JsonPrimitive))
private fun JsonObject.digest() = toString().encodeToByteArray().hash().b64()
private fun JsonObject.sid() = str("sync_id").also { require(uuid.matches(it)) }
private fun JsonObject.profiles() = value("profiles")
private fun JsonObject.items() = objects("items")
private fun JsonObject.main() = items().firstOrNull() ?: objects("local_only").single { it.flag("is_primary") }
private fun JsonObject.targets() = objects("servers").flatMap { server ->
    server.objects("accounts").map { row ->
        SyncAccount(server.str("server_id"), row.str("account_id"), server.optional("name") ?: server.str("server_id"),
            row.optional("name") ?: row.str("account_id"))
    }
}
private fun JsonObject.row(target: SyncAccount) = requireNotNull(server(target.serverId)?.account(target.accountId))
private fun JsonObject.update(target: SyncAccount, changes: JsonObject): JsonObject {
    val prior = row(target)
    if (changes.all { (key, value) -> prior[key] == value }) return this
    // The consent stamp covers the whole choice, including subsets, pairing and pending deletions.
    val previous = prior.value("changed").optional("uses_profiles")?.let { Instant.parse(it).toEpochMilli() + 1 } ?: 0
    val now = maxOf(stamp(maxOf(previous, System.currentTimeMillis())), prior.optional("added_at").orEmpty())
    val account = JsonObject(prior + changes).with("changed" to prior.value("changed").set("uses_profiles", now))
    val server = requireNotNull(server(target.serverId)).replaceRow("accounts", account) { it.str("account_id") }
    return replaceRow("servers", server) { it.str("server_id") }
}
private fun JsonObject.enabled() = yes("uses_profiles") && !yes("profile_detach")

/** Absence of uses_profiles means the person has not chosen yet. */
internal fun JsonObject.profileSharing(accounts: List<SyncAccount>): Map<SyncAccount, Boolean> =
    accounts.mapNotNull { member ->
        val row = server(member.serverId)?.account(member.accountId) ?: return@mapNotNull null
        if ("uses_profiles" !in row) null else member to row.enabled()
    }.toMap()
private fun JsonObject.selects(id: String) = enabled() && ("profile_selection" !in this || id in ids("profile_selection"))
private fun JsonObject.base() = if ("profile_base_version" in this) number("profile_base_version") else 0L
private fun JsonObject.version() = number("version").also { require(it in 0..MAX_VERSION) }
internal fun JsonObject.revise(items: List<JsonObject>, base: Long): JsonObject {
    val old = profiles()
    val now = stamp()
    val names = mutableSetOf<String>()
    val ids = items.map { p ->
        val name = p.str("name")
        require(name.trim() == name && name.codePointCount(0, name.length) <= 64 && name.none(Char::isISOControl))
        require(names.add(name.lowercase()) && value("removed").member("profiles", p.sid()) == null)
        p.sid()
    }
    require(ids.distinct().size == ids.size && (old.items().isEmpty() || old.str("main") == ids.first()))
    val version = maxOf(base, old.version()) + 1
    require(version <= MAX_VERSION)
    var next = old.set("version", version).with("items" to JsonArray(items))
    if (items.isNotEmpty()) {
        if (old.items().isEmpty()) next = next.stamped("main", JsonPrimitive(ids.first()), now)
        if (ids != old.ids("order")) next = next.stamped("order", ids.array(), now)
    }
    return with("profiles" to next)
}

private fun JsonObject.changeFields(held: JsonObject): Set<String> {
    val overrides = held.rows("overrides").filter { it.sid() == sid() }.map { it.str("field") }
    return rows("changed_here").filter { it.str("by") == "account" }.map { it.str("field") }.toSet() - overrides
}

private fun JsonObject.mergeFields(
    source: JsonObject, changed: Set<String>, excluded: Set<String>, now: String,
): JsonObject {
    var result = this
    for (field in changed) {
        if (field.startsWith("settings.")) {
            val key = field.removePrefix("settings.")
            if (key in excluded) continue
            val text = source.value("settings")[key]?.toString() ?: ""
            result = result.with("settings" to result.value("settings").set(key, text),
                "changed" to result.value("changed").set(field, now))
        } else if (field in fields && field != "pin") {
            result = result.stamped(field, source.getValue(field), now)
        }
    }
    return result
}

private fun JsonObject.eligibleOverride(excluded: Set<String>): Boolean {
    val field = str("field")
    if (field.startsWith("settings.")) return field.removePrefix("settings.") !in excluded
    return field in fields && field != "pin" && "value" in this
}

private fun JsonObject.adoptOverrides(held: JsonObject, adopted: Set<String>, excluded: Set<String>, now: String): JsonObject {
    var result = this
    for (field in adopted) {
        val row = held.rows("overrides").single { it.sid() == sid() && it.str("field") == field }
        require(row.eligibleOverride(excluded))
        if (field.startsWith("settings.")) {
            val value = row["value"]?.toString().orEmpty()
            result = result.with("settings" to result.value("settings").set(field.removePrefix("settings."), value),
                "changed" to result.value("changed").set(field, now))
        } else result = result.stamped(field, row.getValue("value"), now)
    }
    return result
}

private fun importProfile(source: JsonObject, id: String, excluded: Set<String>, held: JsonObject): JsonObject {
    val now = stamp()
    val initial = buildJsonObject {
        put("sync_id", id)
        put("added_at", now)
        put("picture", "")
        put("pin", buildJsonObject { put(if (source.flag("has_pin")) "keep" else "clear", true) })
        put("pin_recovery_required", source.flag("has_pin"))
        put("changed", emptyBody.set("pin", now).set("pin_recovery_required", now))
        put("is_child", false)
        put("max_content_rating", "")
        put("max_advisory_age", JsonNull)
        put("require_advisory_age", false)
        put("requests_blocked", false)
    }
    val overrides = held.rows("overrides").filter { it.sid() == id }.map { it.str("field") }
    val keys = source.value("settings").keys.map { "settings.$it" }
    val imported = initial.mergeFields(source, (fields.intersect(source.keys) + keys) - overrides.toSet(), excluded, now)
    if ("sync_id" !in source) return imported
    val stamps = imported.value("changed")
    return imported.with("changed" to JsonObject(stamps + stamps.mapKeys { "recovered.${it.key}" }))
        .stamped("recovered_version", JsonPrimitive(held.version()), now)
}

private fun JsonObject.needsRecovery() = value("pin").yes("keep") && this["pin_recovery_required"] != JsonPrimitive(false)

// A rebuild can raise the local set version after every accepted source. Compare
// the version that supplied each profile, independently of these local increments.
private fun JsonObject.recoverFrom(held: JsonObject, participating: Boolean, version: Long): Boolean {
    val sourceVersion = if ("recovered_version" in this) number("recovered_version") else version
    return held.flag("participating") && (!participating || held.version() > version) && held.version() > sourceVersion
}

private fun JsonObject.recoverNewer(member: JsonObject, excluded: Set<String>, held: JsonObject, now: String): JsonObject {
    val marks = value("changed")
    val baseline = marks.optional("recovered_version")
    val keys = (value("settings").keys + member.value("settings").keys).map { "settings.$it" }
    val tracked = fields + keys + "pin_recovery_required"
    fun previous(field: String) = marks.optional("recovered.$field") ?: baseline
    val edited = tracked.filter { field -> previous(field)?.let { change(field) > it } == true }.toSet()
    val overrides = held.rows("overrides").filter { it.sid() == sid() }.map { it.str("field") }
    val incoming = fields.intersect(member.keys) + member.value("settings").keys.map { "settings.$it" }
    val eligible = incoming - overrides.toSet() - member.changeFields(held) - edited
    var result = mergeFields(member, eligible, excluded, now)
        .stamped("recovered_version", JsonPrimitive(held.version()), now)
    // GET reports presence only. Keep verified digits and never infer a PIN
    // removal from an unprotected source.
    if (member.flag("has_pin") && "pin" !in edited && "pin_recovery_required" !in edited &&
        "set" !in value("pin") && !needsRecovery()) {
        result = result.stamped("pin", emptyBody.with("keep" to JsonPrimitive(true)), now)
            .stamped("pin_recovery_required", JsonPrimitive(true), now)
    }
    // Retain the original edit time for merging against another device. The
    // next server must still recognize edits made before this source arrived.
    val nextMarks = result.value("changed").toMutableMap()
    for (field in tracked) {
        val sourceTime = if (field in edited) previous(field) else result.change(field)
        if (!sourceTime.isNullOrEmpty()) nextMarks["recovered.$field"] = JsonPrimitive(sourceTime)
    }
    return result.with("changed" to JsonObject(nextMarks))
}

private fun JsonObject.wire(excluded: Set<String>): JsonObject = buildJsonObject {
    put("sync_id", sid())
    for (key in fields) put(key, getValue(key))
    val reset = mutableListOf<String>()
    put("settings", buildJsonObject {
        for ((key, value) in value("settings")) {
            if (key in excluded) continue
            require(value.jsonPrimitive.isString)
            val text = value.jsonPrimitive.content
            if (text.isEmpty()) reset.add(key) else put(key, wireJson.parseToJsonElement(text))
        }
    })
    if (reset.isNotEmpty()) put("settings_reset", reset.sorted().array())
}

/** V2 always preserves omitted members. Only confirmed tombstones can populate delete_ids. */
internal fun profileBody(doc: JsonObject, target: SyncAccount, held: JsonObject, excluded: Set<String>): JsonObject {
    val account = doc.row(target)
    val detach = account.yes("profile_detach") && account["uses_profiles"] == JsonPrimitive(false)
    require(detach || account.enabled())
    if (detach) require(held.version() == account.base())
    val active = held.flag("participating")
    val version = doc.profiles().version()
    require(version > held.version() && (active || (!detach && held.version() == account.base())))
    val matches = account.value("profile_matches")
    val pairs = mutableListOf<JsonObject>()
    val used = mutableSetOf<String>()
    val deletes = mutableListOf<String>()
    val local = held.objects("local_only")
    val selected = doc.profiles().items().filter { account.selects(it.sid()) }
    if (!detach) {
        require(selected.first().sid() == doc.profiles().str("main"))
        for ((id, localId) in account.value("profile_deletions")) {
            require(doc.value("removed").member("profiles", id) != null && doc.profiles().items().none { it.sid() == id })
            val member = held.items().singleOrNull { it.sid() == id } ?: continue
            require(active && member != held.main() && member["id"] == localId && id !in held.ids("hidden_by_owner"))
            deletes.add(id)
        }
        var additions = 0
        for ((i, item) in selected.withIndex()) {
            val id = item.sid()
            if (id in held.ids("hidden_by_owner")) continue
            val member = held.items().singleOrNull { it.sid() == id }
            val matched = matches.optional(id)
            if (member != null && matched != null) require(member.str("id") == matched)
            val existing = member?.str("id") ?: matched
            if (item.needsRecovery()) {
                // Never make a recovered, protected profile usable without its PIN on another account.
                require(member?.yes("has_pin") == true || local.any { it.str("id") == matched && it.yes("has_pin") })
            }
            if (i == 0) require(existing == held.main().str("id") && (!active || member == held.main()))
            if (existing == null) {
                additions++
            } else {
                require(used.add(existing))
                if (member == null && i != 0) {
                    require(local.any { it.str("id") == existing && !it.flag("is_primary") })
                    pairs.add(emptyBody.set("sync_id", id).set("local_id", existing))
                }
            }
        }
        val maximum = held.number("max_profiles")
        require(maximum == 0L || additions <= (maximum - held.items().size - local.size).coerceAtLeast(0))
        val retained = (local + held.items()).filter { it.str("id") !in used && it.optional("sync_id") !in deletes }
        require(selected.none { p -> retained.any { it.str("name").equals(p.str("name"), true) } })
    }
    return buildJsonObject {
        put("set", buildJsonObject {
            put("version", version)
            put("base_version", held.version())
            put("intent", if (detach) "detach" else if (active) "update" else "join")
            put("selected", JsonArray(selected.map { it.wire(excluded) }))
            if (deletes.isNotEmpty()) put("delete_ids", deletes.array())
        })
        if (pairs.isNotEmpty()) put("pairs", JsonArray(pairs))
        held.optional("edits_token")?.takeIf { it.isNotEmpty() }?.let { put("edits_seen", it) }
    }
}

// Automatic copies have no separate grant for an external artwork host.
internal fun profileAvatarUrl(base: String, path: String?) = base.toHttpUrl().let { origin ->
    path?.let(origin::resolve)?.takeIf {
        origin.isHttps && it.isHttps && it.host == origin.host && it.port == origin.port &&
            it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
    }
}

private class Destination(
    val http: SyncTransport,
    val account: SyncAccount, val base: String, val headers: Map<String, String>,
    val held: JsonObject, val signed: Boolean,
)

private fun JsonObject.fingerprint(target: SyncAccount, held: JsonObject) =
    buildJsonObject {
        put("server", target.server)
        put("account", row(target))
        put("set", profiles())
        put("held", held)
    }.digest()

private fun JsonObject.activeEdits(held: JsonObject) =
    held.items().filter { selects(it.sid()) && it.changeFields(held).isNotEmpty() }

private fun JsonObject.webDeletes(held: JsonObject, doc: JsonObject) =
    held.rows("deleted_here").filter { deletion ->
        deletion.str("by") == "account" && selects(deletion.sid()) &&
            doc.profiles().items().any { it.sid() == deletion.sid() } && held.items().none { it.sid() == deletion.sid() }
    }.map { it.sid() }

private fun JsonObject.sensitive(held: JsonObject) = activeEdits(held).flatMap { p ->
    p.changeFields(held).filter { it != "picture" && it != "name" && !it.startsWith("settings.") }
        .map { field ->
            val value = if (field == "pin") p.flag("has_pin").toString() else p[field]?.jsonPrimitive?.content
            ProfileField(p.str("name"), field, value)
        }
}

internal class SyncProfiles(
    private val http: SyncTransport,
    private val store: SyncStore,
    private val consent: org.siloserver.silo.network.CleartextOriginConsent? = null,
    private val session: suspend (SyncAccount) -> Pair<String, Map<String, String>>?,
) {
    companion object {
        fun pending(doc: JsonObject): Boolean = pendingProfiles(doc).isNotEmpty()
        fun pendingProfiles(doc: JsonObject): List<SyncAccount> = doc.targets().filter {
            val row = doc.row(it)
            row.yes("profile_detach") || row.value("profile_deletions").isNotEmpty() ||
                (row.enabled() && row.base() < doc.profiles().version())
        }
    }

    private data class Membership(val server: String, val account: String, val join: String)
    private fun SyncAccount.membership(row: JsonObject) = Membership(serverId, accountId, row.joinAt())
    private class Cache(val tag: String, val held: JsonObject)
    private val cache = mutableMapOf<Pair<String, Membership>, Cache>()
    private val refused = mutableMapOf<Membership, String>()
    private val outstanding = mutableMapOf<Membership, SyncAccount>()
    val needsReview: Set<SyncAccount> get() = outstanding.values.toSet()

    fun forgetSession(server: String, account: String, join: String? = null) {
        fun matches(key: Membership) = key.server == server && key.account == account && (join == null || key.join == join)
        cache.keys.removeAll { matches(it.second) }
        refused.keys.removeAll(::matches)
        outstanding.keys.removeAll(::matches)
    }

    private suspend fun read(doc: JsonObject, target: SyncAccount): Destination {
        val (address, headers) = session(target) ?: throw IOException()
        val server = requireNotNull(doc.server(target.serverId))
        val row = doc.row(target)
        val route = http.selectRoute(server, address, key = false, consent, credentials = true)
        val base = route.base + "/api/v2"
        val response = route.request("$base/auth/keys/capability")
        val cap = response.body
        require(cap.str("server_id") == target.serverId)
        if (!cap.yes("profile_set_v2")) throw UnsupportedProfileSet()
        val slot = target.membership(row)
        val key = address to slot
        val last = cache[key]
        val result = route.request("$base/profiles/set", headers = if (last != null) headers + ("If-None-Match" to last.tag) else headers)
        val held = if (result.status == 304) requireNotNull(last).held else result.body
        held.version()
        if (held.optional("edits_token") == null || "participating" !in held) throw UnsupportedProfileSet()
        require(held.number("max_profiles") in 0..Int.MAX_VALUE.toLong())
        val local = held.objects("local_only")
        val members = held.items()
        val active = held.flag("participating")
        require(active == members.isNotEmpty() && local.count { it.flag("is_primary") } == (if (active) 0 else 1))
        require(members.map { it.sid() }.distinct().size == members.size)
        val all = local + members
        require(all.map { it.str("id") }.distinct().size == all.size)
        all.forEach { it.str("name"); it.flag("has_pin") }
        if (row.enabled() && (row.webDeletes(held, doc).isNotEmpty() || row.sensitive(held).isNotEmpty() ||
                members.any { row.selects(it.sid()) && it.yes("awaiting_libraries") })) {
            outstanding[slot] = target
        } else outstanding.remove(slot)
        result.etag?.let { cache[key] = Cache(it, held) }
        return Destination(route, target, base, headers, held, cap.yes("profile_set") && cap.supportsV2Keys() &&
            row.optional("role") != "admin" && row.optional("person_key") != null && server.optional("sign_in") == "key")
    }

    private suspend fun manifest(dest: Destination, headers: Map<String, String> = dest.headers) =
        dest.http.request(dest.base + "/settings/contract", headers = headers).body.objects("definitions")
            .mapNotNull { it.str("key").takeIf { _ -> "server_local" in it && it.flag("server_local") } }.toSet()

    private suspend fun verify(dest: Destination, id: String, pin: String): String {
        require(pinPattern.matches(pin) && id.matches(Regex("[A-Za-z0-9_-]+")))
        val response = dest.http.request(dest.base + "/profiles/$id/verify-pin", "POST", emptyBody.set("pin", pin), dest.headers).body
        if (!response.yes("valid")) throw ProfilePinRequired()
        return response.str("profile_token")
    }

    internal suspend fun access(doc: JsonObject, account: SyncAccount, syncId: String, id: String, pin: String?): ProfileAccess? {
        val dest = read(doc, account)
        val member = dest.held.items().singleOrNull { it.sid() == syncId && it.str("id") == id } ?: return null
        if ("pin" in member.changeFields(dest.held)) return null
        val token = if (member.flag("has_pin")) verify(dest, id, pin ?: return null) else null
        return ProfileAccess(account, id, token, dest.headers.getValue("Authorization").encodeToByteArray().hash().b64())
    }

    private suspend fun tryAccess(doc: JsonObject, account: SyncAccount, syncId: String, id: String, pin: String?) = try {
        access(doc, account, syncId, id, pin)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // An offline account or a different PIN on one server cannot prove or block another membership.
        null
    }

    suspend fun proofs(doc: JsonObject, face: ProfileFace, pin: String?, only: SyncAccount?): List<ProfileAccess> {
        val item = doc.profiles().items().single { it.sid() == face.id }
        val recovering = item.needsRecovery()
        if (recovering) require(pin != null && pinPattern.matches(pin))
        else if (only == null) require(pin == item.value("pin").optional("set"))
        return buildList {
            for ((account, id) in face.members) {
                if (only != null && only != account) continue
                val row = doc.server(account.serverId)?.account(account.accountId) ?: continue
                if (!row.selects(face.id) || row.value("profile_matches").optional(face.id) != id) continue
                val proof = tryAccess(doc, account, face.id, id, pin) ?: continue
                if (!recovering || proof.token != null) add(proof)
            }
        }
    }

    private suspend fun main(dest: Destination, pin: String?): Map<String, String> {
        val main = dest.held.main()
        val id = main.str("id")
        val headers = (dest.headers - "X-Profile-Token") + ("X-Profile-Id" to id)
        if (!main.flag("has_pin")) return headers
        if (pin == null || !pinPattern.matches(pin)) throw ProfilePinRequired()
        return headers + ("X-Profile-Token" to verify(dest, id, pin))
    }

    private class EnrollmentDelivery(private val checkCurrent: suspend () -> Unit) {
        var committed = false
        var checking = false
        suspend fun check() {
            checking = true
            checkCurrent()
            checking = false
        }
    }

    private suspend fun enrollmentOutcome(
        local: JsonObject, account: SyncAccount, checkCurrent: suspend () -> Unit,
        action: suspend (EnrollmentDelivery) -> EnrollmentProfileOutcome,
    ): EnrollmentProfileOutcome {
        val attempt = EnrollmentDelivery(checkCurrent)
        attempt.check()
        if ("unverified" in local.value("accounts").value(account.key())) throw SyncReviewChanged()
        return try {
            action(attempt)
        } catch (failure: Exception) {
            if (attempt.checking || failure is CancellationException || failure is SyncReviewChanged) throw failure
            when {
                failure is UnsupportedProfileSet -> EnrollmentProfileOutcome.Unsupported
                failure is ProfilePinRequired -> EnrollmentProfileOutcome.RequiresPin
                !attempt.committed && (failure is IllegalArgumentException ||
                    failure is SyncProblem && failure.status in setOf(409, 412, 422)) -> EnrollmentProfileOutcome.ReviewRequired
                else -> EnrollmentProfileOutcome.Unavailable
            }
        }
    }

    private fun delivered(doc: JsonObject, account: SyncAccount): EnrollmentProfileOutcome =
        if (account.membership(doc.row(account)) in outstanding) EnrollmentProfileOutcome.AwaitingLibraries
        else EnrollmentProfileOutcome.Synced

    suspend fun enroll(
        local: JsonObject, account: SyncAccount, syncProfiles: Boolean, retry: Boolean, pin: String?,
        checkCurrent: suspend () -> Unit,
    ): EnrollmentProfileOutcome = enrollmentOutcome(local, account, checkCurrent) { attempt ->
        val doc = local.book()
        val row = doc.row(account)
        if ("uses_profiles" in row) {
            if (!row.enabled()) return@enrollmentOutcome EnrollmentProfileOutcome.Separate
            if (!retry) return@enrollmentOutcome EnrollmentProfileOutcome.Synced
            attempt.committed = true
            // The choice is already in the list. Deliver it without rebuilding the selection.
            val dest = read(doc, account)
            attempt.check()
            val auth = main(dest, pin)
            val excluded = manifest(dest, auth)
            val folded = foldEdits(doc, dest, excluded)
            attempt.check()
            val state = if (folded == doc) local else store.commitProfiles(local, folded)
            send(state, dest, auth, excluded, attempt)
        } else if (!syncProfiles) {
            attempt.check()
            store.commitProfiles(local, doc.update(account, emptyBody.with("uses_profiles" to JsonPrimitive(false))))
            return@enrollmentOutcome EnrollmentProfileOutcome.Separate
        } else {
            val dest = read(doc, account)
            val held = dest.held
            require(held.rows("deleted_here").none { it.str("by") == "account" })
            require(held.items().none { doc.value("removed").member("profiles", it.sid()) != null })
            val draft = review(doc, dest, enrollment = true)
            val choice = draft.defaultChoice(pin)
            applyChoice(local, draft, choice, attempt, automatic = true)
        }
        delivered(doc, account)
    }

    suspend fun enrollmentReview(
        local: JsonObject, account: SyncAccount, checkCurrent: suspend () -> Unit,
    ): ProfileReview {
        checkCurrent()
        val doc = local.book()
        if ("uses_profiles" in doc.row(account) || "unverified" in local.value("accounts").value(account.key())) {
            throw SyncReviewChanged()
        }
        val draft = review(doc, read(doc, account), enrollment = true)
        checkCurrent()
        return draft
    }

    suspend fun applyEnrollment(
        local: JsonObject, review: ProfileReview, choice: ProfileChoice, checkCurrent: suspend () -> Unit,
    ): EnrollmentProfileOutcome = enrollmentOutcome(local, review.account, checkCurrent) { attempt ->
        applyChoice(local, review, choice, attempt, automatic = false)
        delivered(local.book(), review.account)
    }

    suspend fun review(local: JsonObject, account: SyncAccount): ProfileReview {
        val doc = local.book()
        val row = doc.row(account)
        val dest = try {
            read(doc, account)
        } catch (failure: IOException) {
            if (!row.enabled() && !row.yes("profile_detach")) throw failure
            return ProfileReview(account, row.enabled(), 0, 0, emptyList(), emptyList(), emptyList(),
                false, "", offline = true, detaching = row.yes("profile_detach"))
        }
        return review(doc, dest, enrollment = false)
    }

    private suspend fun review(doc: JsonObject, dest: Destination, enrollment: Boolean): ProfileReview {
        val account = dest.account
        val row = doc.row(account)
        val held = dest.held
        val members = held.items()
        val locals = held.objects("local_only")
        val excluded = if (enrollment || held.rows("overrides").any { it.str("field").startsWith("settings.") }) {
            manifest(dest)
        } else emptySet()
        val source = doc.profiles().items()
        val initial = source.isEmpty()
        val byId = members.associateBy { it.sid() }
        val reviewed = source.map { p ->
            val active = byId[p.sid()]
            if (active != null && p.recoverFrom(held, row.enabled(), doc.profiles().version())) {
                p.recoverNewer(active, excluded, held, stamp())
            } else p
        }
        val missing = members.filter { p -> source.none { it.sid() == p.sid() } && doc.value("removed").member("profiles", p.sid()) == null }
        val deleted = if (enrollment) held.rows("deleted_here").filter { it.str("by") == "account" }.map { it.sid() }
            else row.webDeletes(held, doc)
        val sensitive = if (enrollment) JsonObject(row - "profile_selection")
            .with("uses_profiles" to JsonPrimitive(true)).sensitive(held) else row.sensitive(held)
        val shared = (reviewed + missing).ifEmpty { listOf(held.main()) }.mapIndexed { index, p ->
            val id = p.optional("sync_id") ?: p.str("id")
            val active = byId[id]
            val suggested = when {
                index == 0 -> held.main()
                active != null -> active
                else -> locals.singleOrNull { !it.flag("is_primary") && it.str("name").equals(p.str("name"), ignoreCase = !enrollment) }
            }
            val on = enrollment || index == 0 || initial || (p in reviewed && (!row.enabled() || row.selects(id)))
            SyncProfile(id, p.str("name"), index == 0, p.value("pin").containsKey("set") || p.needsRecovery() || suggested?.yes("has_pin") == true ||
                active?.changeFields(held)?.contains("pin") == true,
                on, suggested?.str("id"), index == 0 || active != null, p.optional("picture"), p in reviewed && row.selects(id),
                held.rows("overrides").any { it.sid() == id } || id in held.ids("hidden_by_owner"),
                id in deleted, p.yes("is_child"),
                overrides = held.rows("overrides").filter { it.sid() == id && it.eligibleOverride(excluded) }.map {
                    val value = it["value"]
                    ProfileField(p.str("name"), it.str("field"), if (value is JsonPrimitive) value.content else value?.toString())
                },
                needsClear = p.value("pin").yes("clear") &&
                    (active == null || !row.enabled() || held.version() > doc.profiles().version()),
                needsRecovery = p.needsRecovery() || (enrollment && p !in reviewed && p.yes("has_pin")),
                awaitingLibraries = active?.yes("awaiting_libraries") == true,
                requestsBlocked = p.yes("requests_blocked"), maximumRating = p.optional("max_content_rating").orEmpty())
        }
        val local = locals.filterNot { it.flag("is_primary") }.map {
            SyncProfile(it.str("id"), it.str("name"), false, it.flag("has_pin"), false, null, false, null, false, false, false, false)
        }
        val suggested = if (enrollment && sensitive.isEmpty() && deleted.isEmpty()) {
            val names = shared.map { it.name.lowercase() }.toMutableSet()
            val matched = shared.mapNotNull { it.match }.toSet()
            local.filter { it.id !in matched && names.add(it.name.lowercase()) }.map { it.id }.toSet()
        } else emptySet()
        return ProfileReview(account, row.enabled(), held.number("max_profiles").toInt(), members.size + locals.size,
            shared, local, sensitive, held.main().flag("has_pin"), doc.fingerprint(account, held),
            suggestedImports = suggested,
            detaching = row.yes("profile_detach"), pendingDeletion = row.value("profile_deletions").isNotEmpty(),
            excludedSettings = excluded.takeIf { enrollment }, listVersion = if (enrollment) doc.version() else null)
    }

    private suspend fun localDetails(dest: Destination, headers: Map<String, String> = dest.headers): Map<String, JsonObject> {
        val details = dest.http.request(dest.base + "/profiles", headers = headers).body.items()
        return details.associateBy { it.str("id") }
    }

    suspend fun apply(local: JsonObject, review: ProfileReview, choice: ProfileChoice) {
        applyChoice(local, review, choice, null, automatic = false)
    }

    private suspend fun applyChoice(
        local: JsonObject, review: ProfileReview, choice: ProfileChoice, enrollment: EnrollmentDelivery?, automatic: Boolean,
    ) {
        val doc = local.book()
        val target = review.account
        if (enrollment != null) require(review.listVersion == doc.version() && "uses_profiles" !in doc.row(target))
        val dest = read(doc, target)
        val held = dest.held
        require(doc.fingerprint(target, held) == review.revision)
        val old = doc.row(target)
        require(!old.yes("profile_detach") && old.value("profile_deletions").isEmpty())
        val selected = choice.selected
        val main = review.shared.first()
        require(main.id in selected && selected.all { id -> review.shared.any { it.id == id } })
        require(choice.restrictions.keys.all { enrollment != null && !automatic && it != main.id && it in selected })
        require(choice.bring.all { id -> review.local.any { it.id == id } && id !in choice.matches.values })
        require(choice.matches.keys.all { it in selected } && choice.matches.values.distinct().size == choice.matches.size)
        require(choice.pins.values.all { pinPattern.matches(it) } && choice.pins.keys.none { it in choice.clearPins })
        require((choice.pins.keys + choice.clearPins).all { it in selected || it in choice.bring })
        val deleted = review.shared.any { it.deleted } || old.webDeletes(held, doc).isNotEmpty()
        if (review.sensitive.isNotEmpty() || deleted) require(choice.acceptChanges != null)
        require(choice.acceptChanges != true || !deleted)
        enrollment?.check()
        // Automatic enrollment validates the complete proposed set before requesting a PIN.
        val verified = if (automatic) null else main(dest, choice.pin)
        val excluded = manifest(dest, verified ?: dest.headers)
        if (enrollment != null) require(review.excludedSettings == excluded)
        val items = mutableListOf<JsonObject>()
        val matches = mutableMapOf<String, JsonElement>()
        val order = choice.order.ifEmpty { review.shared.map { it.id } }
        require(order.size == review.shared.size && order.toSet() == review.shared.map { it.id }.toSet() && order.first() == main.id)
        val now = stamp()
        suspend fun add(key: String, match: String?, existing: JsonObject?, member: JsonObject?) {
            val id = existing?.sid() ?: member?.sid() ?: UUID.randomUUID().toString()
            val localRow = if (member == null) held.objects("local_only").singleOrNull { it.str("id") == match } else null
            val source = member ?: localRow
            var item = when {
                existing == null -> {
                    // Older summaries omit the source hash and restrictions. Never infer defaults
                    // that would clear these on the profile we are importing.
                    if (enrollment != null) requireNotNull(source).requireProfileSummary()
                    if (localRow != null) require(localRow.keys.containsAll(limits + setOf("settings", "picture")))
                    importProfile(requireNotNull(source), id, excluded, held)
                }
                key in selected && member != null && existing.recoverFrom(held, old.enabled(), doc.profiles().version()) ->
                    existing.recoverNewer(member, excluded, held, now)
                else -> existing
            }
            if (key in selected || key in choice.bring) {
                if (match != null) matches[id] = JsonPrimitive(match)
                val edits = if (member != null && (enrollment != null || old.selects(id))) member.changeFields(held) else emptySet()
                if (edits.isNotEmpty()) {
                    val allowed = if (choice.acceptChanges == true) edits else edits - limits
                    item = item.mergeFields(requireNotNull(member), allowed, excluded, now)
                }
                item = item.adoptOverrides(held, choice.adopt[key].orEmpty(), excluded, now)
                choice.names[key]?.trim()?.let { name ->
                    if (review.shared.singleOrNull { it.id == key }?.name != name) {
                        item = item.stamped("name", JsonPrimitive(name), now)
                    }
                }
                choice.restrictions[key]?.let { change ->
                    change.child?.let { item = item.stamped("is_child", JsonPrimitive(it), now) }
                    change.requestsBlocked?.let { item = item.stamped("requests_blocked", JsonPrimitive(it), now) }
                    change.maximumRating?.let { item = item.stamped("max_content_rating", JsonPrimitive(it), now) }
                }
                if (automatic && id !in held.ids("hidden_by_owner")) {
                    require(!item.needsRecovery())
                    // Recovery can change a shared limit even when the resulting item
                    // agrees with this server. Check both sides before committing.
                    for (prior in listOfNotNull(existing, source)) {
                        require(limits.all { it in prior && prior[it] == item[it] })
                    }
                }
                val declined = "pin" in edits && choice.acceptChanges == false
                val pin = when {
                    declined -> null
                    key == main.id && "pin" in edits && member?.yes("has_pin") == true -> choice.pin
                    enrollment != null && key == main.id && item.needsRecovery() &&
                        key !in choice.clearPins && source?.yes("has_pin") == true -> choice.pin
                    else -> choice.pins[key]
                }
                val clear = !declined && key in choice.clearPins
                val matching = localRow != null || !old.enabled() || held.version() > doc.profiles().version()
                if (matching && source?.yes("has_pin") == true && item.value("pin").yes("clear")) {
                    require(clear || pin != null)
                }
                if ("pin" in edits && choice.acceptChanges == true) {
                    if (requireNotNull(member).flag("has_pin")) {
                        requireNotNull(pin)
                        if (key != main.id) verify(dest, member.str("id"), pin)
                    } else require(clear)
                } else if (item.needsRecovery() && pin != null) {
                    if (source?.yes("has_pin") == true && (member != null || existing == null)) {
                        if (source.str("id") != held.main().str("id") || pin != choice.pin) verify(dest, source.str("id"), pin)
                    } else {
                        // A saved match alone cannot establish that a server still protects this profile.
                        require(doc.targets().any { candidate ->
                            val row = doc.row(candidate)
                            val matchId = row.value("profile_matches").optional(id) ?: return@any false
                            row.selects(id) && tryAccess(doc, candidate, id, matchId, pin)?.token != null
                        })
                    }
                }
                if (pin != null || clear) {
                    item = item.stamped("pin",
                        buildJsonObject { if (clear) put("clear", true) else put("set", requireNotNull(pin)) }, now)
                    item = item.stamped("pin_recovery_required", JsonPrimitive(false), now)
                }
            }
            items.add(item)
        }
        for (key in order) {
            val profile = review.shared.single { it.id == key }
            val existing = doc.profiles().items().singleOrNull { it.sid() == key }
            if (key !in selected && existing == null) continue
            val match = if (profile.fixed) profile.match else choice.matches[key]
            add(key, match, existing, held.items().singleOrNull { it.sid() == key })
        }
        for (id in choice.bring) add(id, id, null, null)
        val updated = doc.revise(items, held.version()).update(target, buildJsonObject {
            put("uses_profiles", true)
            put("profile_detach", false)
            put("profile_matches", JsonObject(matches))
            if (held.strOrEmptyToken().isNotEmpty()) put("profile_reviewed_edits", held.digest())
            put("profile_base_version", held.version())
            if (selected.size != review.shared.size || "profile_selection" in old) {
                put("profile_selection", items.map { it.sid() }.filter { id ->
                    id in selected || id !in review.shared.map { it.id }
                }.array())
            }
        })
        require(items.size <= 64)
        profileBody(updated, target, held, excluded)
        enrollment?.check()
        val auth = verified ?: main(dest, choice.pin)
        enrollment?.check()
        val saved = store.commitProfiles(local, updated)
        enrollment?.committed = true
        val sent = send(saved, dest, auth, excluded, enrollment)
        if (enrollment == null) refresh(sent)
    }

    suspend fun retryDeletion(local: JsonObject, review: ProfileReview, pin: String?) {
        val doc = local.book()
        val dest = read(doc, review.account)
        val row = doc.row(review.account)
        require(review.pendingDeletion && row.enabled() && row.value("profile_deletions").isNotEmpty())
        require(doc.fingerprint(review.account, dest.held) == review.revision)
        require(row.webDeletes(dest.held, doc).isEmpty() && row.sensitive(dest.held).isEmpty())
        val delivered = refresh(local, review.account, main(dest, pin))
        require(delivered.book().row(review.account).value("profile_deletions").isEmpty())
    }

    private suspend fun libraryTarget(local: JsonObject, review: ProfileReview, id: String): Pair<Destination, String> {
        val doc = local.book()
        val dest = read(doc, review.account)
        val row = doc.row(review.account)
        require(row.selects(id) && doc.fingerprint(review.account, dest.held) == review.revision)
        val member = dest.held.items().single { it.sid() == id && it.yes("is_child") && it.yes("awaiting_libraries") }
        val localId = member.str("id")
        require(member != dest.held.main() && row.value("profile_matches").str(id) == localId &&
            localId.matches(Regex("[A-Za-z0-9_-]+")))
        return dest to localId
    }

    private suspend fun libraries(dest: Destination) =
        dest.http.request(dest.base + "/user/libraries",
            headers = dest.headers - "X-Profile-Id" - "X-Profile-Token").body.items()
            .associate { it.str("id") to it.str("name") }

    suspend fun libraries(local: JsonObject, review: ProfileReview, id: String): Map<String, String> =
        libraries(libraryTarget(local, review, id).first)

    suspend fun assignLibraries(local: JsonObject, review: ProfileReview, id: String, selected: Set<String>, pin: String?) {
        val (dest, localId) = libraryTarget(local, review, id)
        require(selected.isNotEmpty() && libraries(dest).keys.containsAll(selected))
        val auth = main(dest, pin)
        val body = buildJsonObject {
            put("library_restrictions_enabled", true)
            put("allowed_library_ids", selected.array())
        }
        dest.http.request(dest.base + "/profiles/$localId", "PATCH", body, auth)
        read(local.book(), review.account)
    }

    suspend fun separate(local: JsonObject, account: SyncAccount, pin: String?) {
        val doc = local.book()
        val row = doc.row(account)
        require(row.enabled() || row.yes("profile_detach"))
        val dest = try { read(doc, account) } catch (_: IOException) { null }
        val base = dest?.held?.version() ?: row.base()
        val pending = dest?.held?.flag("participating") ?: true
        val auth = if (pending && dest != null) main(dest, pin) else null
        val changed = doc.update(account, buildJsonObject {
            put("uses_profiles", false)
            put("profile_detach", pending)
            put("profile_base_version", base)
            put("profile_matches", emptyBody)
            put("profile_deletions", emptyBody)
            if ("profile_selection" in doc.row(account)) put("profile_selection", noItems)
        })
        val saved = store.commitProfiles(local, if (pending) changed.revise(doc.profiles().items(), base) else changed)
        outstanding.remove(account.membership(row))
        if (pending && dest != null) send(saved, dest, auth)
    }

    suspend fun deletion(local: JsonObject, syncId: String): ProfileDeletion {
        val doc = local.book()
        require(syncId != doc.profiles().str("main"))
        val profile = doc.profiles().items().single { it.sid() == syncId }
        val accounts = mutableListOf<ProfileImpact>()
        var photo: JsonObject? = null
        var scope = doc.profiles()
        for (account in doc.targets()) {
            val row = doc.row(account)
            if (!row.selects(syncId)) continue
            val dest = try { read(doc, account) } catch (_: IOException) { null }
            val held = dest?.held
            val deleted = held?.rows("deleted_here")?.singleOrNull { it.sid() == syncId }?.takeUnless {
                held.items().any { member -> member.sid() == syncId }
            }
            if (held != null && (!held.flag("participating") || syncId in held.ids("hidden_by_owner") ||
                    deleted?.optional("by") == "owner")) continue
            val id = if (held == null) row.value("profile_matches").optional(syncId)
                else held.items().singleOrNull { it.sid() == syncId }?.str("id")
            if (id == null && deleted == null) continue
            if (photo == null && dest != null && id != null && profile.optional("picture")?.startsWith("sha256:") == true &&
                dest.held.items().any { it.sid() == syncId && it["picture"] == profile["picture"] }) {
                photo = localDetails(dest)[id]?.takeIf { it.optional("sync_id") == syncId && it.optional("avatar_source") == "upload" }
            }
            accounts.add(ProfileImpact(account, held == null, deleted != null, id))
            scope = scope.set("${account.serverId}/${account.accountId}", doc.fingerprint(account, held ?: emptyBody))
        }
        return ProfileDeletion(profile.str("name"), profile.optional("picture"), accounts, syncId, scope.digest(),
            photo?.optional("avatar"), photo?.optional("avatar_url")?.takeIf { it.startsWith("https://") })
    }

    suspend fun delete(local: JsonObject, review: ProfileDeletion, account: SyncAccount, typedName: String, pin: String?) {
        val id = review.id
        val doc = local.book()
        require(typedName == review.name)
        val dest = read(doc, account)
        val auth = main(dest, pin)
        val fresh = deletion(local, id)
        require(fresh.revision == review.revision && fresh.accounts.any { it.account == account && !it.offline })
        require(dest.held.version() <= doc.profiles().version())
        val removed = doc.value("removed").replaceRow("profiles", emptyBody.set("id", id).set("at", stamp()))
        var changed = doc.revise(doc.profiles().items().filterNot { it.sid() == id }, dest.held.version())
            .with("removed" to removed)
        for (target in doc.targets()) {
            val row = doc.row(target)
            if (!row.selects(id)) continue
            val impact = fresh.accounts.singleOrNull { it.account == target }
            changed = changed.update(target, buildJsonObject {
                if (impact?.localId != null) put("profile_deletions", row.value("profile_deletions").set(id, impact.localId))
                put("profile_matches", JsonObject(row.value("profile_matches") - id))
                if ("profile_selection" in row) put("profile_selection", (row.ids("profile_selection") - id).array())
            })
        }
        val saved = store.commitProfiles(local, changed)
        refresh(saved, account, auth)
    }

    private val artwork by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    }

    // A server can resize an upload. Only its original hash travels with later copies.
    private suspend fun copyPicture(
        doc: JsonObject, dest: Destination, item: JsonObject, auth: Map<String, String>?, enrollment: EnrollmentDelivery?,
    ) {
        val id = item.sid()
        val picture = item.str("picture")
        require(Regex("sha256:[a-f0-9]{64}").matches(picture))
        for (account in doc.targets()) {
            if (account == dest.account || !doc.row(account).selects(id)) continue
            val source = try { read(doc, account) } catch (_: IOException) { continue }
            val member = source.held.items().singleOrNull { it.sid() == id && it.optional("picture") == picture } ?: continue
            if (source.held.rows("overrides").any { it.sid() == id && it.str("field") == "picture" }) continue
            val info = localDetails(source)[member.str("id")] ?: continue
            if (info.optional("sync_id") != id || info.optional("avatar_source") != "upload") continue
            val url = profileAvatarUrl(source.base, info.optional("avatar_url")) ?: continue
            // The artwork host receives no login headers, cookies or profile credentials.
            val file = artwork.newCall(Request.Builder().url(url).build()).execute().use { response ->
                require(response.isSuccessful)
                val body = requireNotNull(response.body)
                val type = requireNotNull(body.contentType())
                require(type.type == "image" && type.subtype in setOf("jpeg", "webp", "png"))
                require(!body.source().request(10L * 1024 * 1024 + 1))
                body.bytes().toRequestBody(type)
            }
            if (read(doc, account).held != source.held) continue
            val current = read(doc, dest.account)
            if (current.held.rows("overrides").any { it.sid() == id && it.str("field") == "picture" }) return
            val target = current.held.items().singleOrNull { it.sid() == id } ?: return
            if (target.optional("picture") == picture || "picture" in target.changeFields(current.held)) return
            val localId = target.str("id").also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("source_sha256", picture.removePrefix("sha256:"))
                .addFormDataPart("avatar", "avatar", file).build()
            val request = Request.Builder().url(current.base + "/profiles/$localId/avatar").put(form)
            val headers = if (current.base == dest.base && auth != null) auth else main(current, null)
            headers.forEach { (k, v) -> request.header(k, v) }
            enrollment?.check()
            current.http.execute(request.build())
            return
        }
    }

    private suspend fun send(
        state: JsonObject, dest: Destination, auth: Map<String, String>? = null, excluded: Set<String>? = null,
        enrollment: EnrollmentDelivery? = null,
    ): JsonObject {
        val doc = state.book()
        enrollment?.check()
        val updated = deliver(doc, dest, auth, excluded, enrollment)
        enrollment?.check()
        return if (updated == doc) state else store.commitProfiles(state, updated)
    }

    private suspend fun deliver(
        doc: JsonObject, dest: Destination, auth: Map<String, String>?, excluded: Set<String>?,
        enrollment: EnrollmentDelivery? = null,
    ): JsonObject {
        val row = doc.row(dest.account)
        val held = dest.held
        val version = doc.profiles().version()
        val detach = row.yes("profile_detach")
        val slot = dest.account.membership(row)
        val done = if (detach) !held.flag("participating") else held.flag("participating") &&
            version == held.version() && held.strOrEmptyToken().isEmpty()
        if (done && !detach) {
            require(row.value("profile_deletions").keys.none { id -> held.items().any { it.sid() == id } })
            require(held.items().all { row.selects(it.sid()) && row.value("profile_matches").optional(it.sid()).let { id ->
                id == null || id == it.str("id")
            } })
        }
        var awaiting = emptyList<String>()
        var awaitingLibraries = held.items().any { it.yes("awaiting_libraries") }
        val ids = if (done) held.items() else {
            val body = profileBody(doc, dest.account, held, excluded ?: manifest(dest))
            val pins = body.value("set").objects("selected").filter { "set" in it.value("pin") }
                .map { it.value("pin") }.let { JsonArray(it).toString().encodeToByteArray().hash().b64() }
            require(auth != null || refused[slot] != pins)
            val url = dest.base + "/profiles/set"
            val result = try {
                if (dest.signed) {
                    val challenge = dest.http.request(dest.base + "/auth/keys/challenge", "POST", emptyBody).body
                    require(challenge.str("server_id") == dest.account.serverId)
                    val personSeed = row.str("person_key").raw(SIGNING_SEED_LENGTH)
                    val personKey = try {
                        SyncSigningKey.fromSeed(personSeed)
                    } finally {
                        personSeed.fill(0)
                    }
                    val envelope = try {
                        signSyncEnvelope("profile-set", challenge, body.set("account_id", dest.account.accountId), personKey)
                    } finally {
                        personKey.destroy()
                    }
                    enrollment?.check()
                    dest.http.request(url, "PUT", envelope)
                } else {
                    dest.http.request(url, "PUT", body, auth ?: main(dest, null))
                }
            } catch (e: SyncProblem) {
                if (e.status == 429 || e.problem == "profile_verification_required") refused[slot] = pins
                throw e
            }
            require(result.body.version() == version)
            refused.remove(slot)
            awaiting = result.body.ids("awaiting_pictures")
            awaitingLibraries = result.body.ids("awaiting_libraries").isNotEmpty()
            result.body.objects("profiles")
        }
        for (item in doc.profiles().items()) {
            if (!row.selects(item.sid()) || item.optional("picture")?.startsWith("sha256:") != true) continue
            if (item.sid() in awaiting || done && ids.any { it.sid() == item.sid() && it["picture"] != item["picture"] }) {
                copyPicture(doc, dest, item, auth, enrollment)
            }
        }
        if (awaitingLibraries && !detach) outstanding[slot] = dest.account else outstanding.remove(slot)
        return doc.update(dest.account, buildJsonObject {
            put("profile_base_version", if (done) held.version() else version)
            if ("profile_reviewed_edits" in row) put("profile_reviewed_edits", "")
            put("profile_detach", false)
            put("profile_deletions", emptyBody)
            put("profile_matches", buildJsonObject {
                for (p in ids) if (row.selects(p.sid())) put(p.sid(), p.str("id"))
            })
        })
    }

    private fun JsonObject.strOrEmptyToken() = requireNotNull(optional("edits_token"))

    private fun foldEdits(doc: JsonObject, dest: Destination, excluded: Set<String>): JsonObject {
        val row = doc.row(dest.account)
        val held = dest.held
        require(held.version() <= doc.profiles().version())
        if (!row.enabled() || !held.flag("participating") || held.strOrEmptyToken().isEmpty() ||
            row.optional("profile_reviewed_edits") == held.digest()) return doc
        require(row.webDeletes(held, doc).isEmpty() && row.sensitive(held).isEmpty())
        val changes = row.activeEdits(held).associateBy { it.sid() }
        val items = doc.profiles().items().map { p ->
            val source = changes[p.sid()] ?: return@map p
            p.mergeFields(source, source.changeFields(held), excluded, stamp())
        }
        return if (items != doc.profiles().items() || held.version() == doc.profiles().version()) {
            doc.revise(items, held.version())
        } else doc
    }

    /** Read every participating source before writing. Each account can finish independently. */
    suspend fun refresh(local: JsonObject, verified: SyncAccount? = null, auth: Map<String, String>? = null, wakeServer: String? = null): JsonObject {
        var state = local
        var doc = state.book()
        outstanding.keys.retainAll(doc.targets().filter { doc.row(it).enabled() }.map { it.membership(doc.row(it)) }.toSet())
        val ready = mutableListOf<Pair<Destination, Set<String>>>()
        // A wake can trigger delivery to other accounts only after its own server
        // contributed changes. Read each destination's edits before sending.
        val targets = doc.targets().sortedBy { wakeServer != null && wakeServer != it.serverId }
        var propagate = wakeServer == null
        for (target in targets) {
            if (!propagate && wakeServer != target.serverId) continue
            val row = doc.row(target)
            if (!row.enabled() && !row.yes("profile_detach")) continue
            try {
                val dest = read(doc, target)
                val excluded = manifest(dest)
                val folded = foldEdits(doc, dest, excluded)
                propagate = propagate || folded.profiles().items() != doc.profiles().items()
                doc = folded
                ready.add(dest to excluded)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Retain the last complete snapshot if this account is offline or requires review.
            }
        }
        if (doc != state.book()) state = store.commitProfiles(state, doc)
        for ((dest, excluded) in ready) {
            val current = state.book()
            val updated = try {
                deliver(current, dest, auth.takeIf { dest.account == verified }, excluded)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // A stale destination snapshot leaves only this account pending.
                continue
            }
            // A list conflict invalidates the remaining deliveries. Let the caller refresh.
            if (updated != current) state = store.commitProfiles(state, updated)
        }
        return state
    }
}

/** Record a first choice without detaching profiles that another device has since shared. */
suspend fun PhoneSync.keepProfilesSeparate(account: SyncAccount, expectedVersion: Long) = run { local ->
    val state = store.refresh(local)
    val doc = state.book()
    val version = if ("record" in state) state.number("version") else 0L
    if (version != expectedVersion || account !in doc.members() || "uses_profiles" in doc.row(account) ||
        "unverified" in state.value("accounts").value(account.key())) throw SyncReviewChanged()
    store.commitProfiles(state, doc.update(account, emptyBody.with("uses_profiles" to JsonPrimitive(false))))
    Unit
}

suspend fun PhoneSync.retryProfileDeletion(review: ProfileReview, pin: String?) =
    run { profiles.retryDeletion(store.refresh(it), review, pin) }

suspend fun PhoneSync.profileLibraries(review: ProfileReview, id: String) =
    run { profiles.libraries(store.refresh(it), review, id) }

suspend fun PhoneSync.assignProfileLibraries(review: ProfileReview, id: String, libraries: Set<String>, pin: String?) =
    run { profiles.assignLibraries(store.refresh(it), review, id, libraries, pin) }

/** A picker row is keyed by the shared profile ID. Each destination retains its own profile ID. */
data class ProfileFace(
    val id: String, val name: String, val picture: String?, val child: Boolean,
    val hasPin: Boolean, val members: Map<SyncAccount, String>,
)

internal fun JsonObject.profileFaces(serverId: String, userId: String): List<ProfileFace> {
    val targets = targets().filter { row(it).enabled() }
    if (targets.none { it.serverId == serverId && it.accountId == userId }) return emptyList()
    return profiles().items().mapNotNull { p ->
        val members = targets.mapNotNull { account ->
            val row = row(account)
            val id = row.value("profile_matches").optional(p.sid())
            if (id != null && row.selects(p.sid())) account to id else null
        }.toMap()
        if (members.isEmpty()) null else ProfileFace(p.sid(), p.str("name"), p.optional("picture"),
            p.yes("is_child"), p.needsRecovery() || "set" in p.value("pin"), members)
    }
}

suspend fun PhoneSync.profileFaces(serverId: String, userId: String): List<ProfileFace> =
    run { it.book().profileFaces(serverId, userId) }

class ProfileAccess internal constructor(val account: SyncAccount, val id: String, internal val token: String?, internal val session: String) {
    fun matchesSession(accessToken: String): Boolean = "Bearer $accessToken".encodeToByteArray().hash().b64() == session
}

/** The caller keeps these proofs only while this picker is open. Never copy a proof across accounts. */
suspend fun PhoneSync.profileAccess(face: ProfileFace, pin: String?, only: SyncAccount? = null): List<ProfileAccess> =
    run { local -> profiles.proofs(store.refresh(local).book(), face, pin, only) }

suspend fun PhoneSync.useProfileAccess(face: ProfileFace, access: ProfileAccess, select: suspend (String, String?) -> Unit) =
    run { local ->
        val doc = store.refresh(local).book()
        val row = doc.row(access.account)
        require(row.selects(face.id) && row.value("profile_matches").optional(face.id) == access.id)
        require(session(access.account)?.second?.get("Authorization")?.encodeToByteArray()?.hash()?.b64() == access.session)
        select(access.id, access.token)
    }
