package org.siloserver.silo.common.sync

import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingApproval
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.model.auth.DeviceCodeFormat
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry

class TvPairingRequest internal constructor(
    internal val relay: SyncChannel,
    internal val hello: JsonObject,
) : PairRequest {
    override fun disconnect() { (relay as? SyncRelay)?.disconnect() }
    val name = hello.str("tvName").take(128)

    internal fun approval(choice: CompanionPairingDestination, started: JsonObject, completed: Int, count: Int) =
        CompanionPairingApproval(
            targetName = name,
            serverName = choice.server.displayName,
            userCode = started.str("userCode"),
            serverMatchCode = started.str("matchCode"),
            serverHost = DeviceCodeFormat.host(choice.server.url),
            accountName = choice.account.username,
            position = completed + 1,
            total = count,
            isFollowUp = completed > 0,
        )

    // Confirmed installs that have yet to receive their shared inbox.
    internal val awaitingInbox = mutableMapOf<String, JsonObject>()
}

internal class SyncTvSender(
    private val http: SyncTransport,
    private val registry: ServerRegistry,
    private val approver: CompanionDeviceLoginApprover,
) {
    suspend fun send(
        local: JsonObject,
        request: TvPairingRequest,
        choices: List<CompanionPairingDestination>,
        checkpoint: (JsonObject) -> Unit,
        confirm: suspend (CompanionPairingDestination, JsonObject) -> Boolean,
        outcome: (CompanionPairingDestination, String?) -> Unit,
    ) = supervisorScope {
        require(choices.isNotEmpty())
        val relay = request.relay
        val sent = mutableSetOf<String>()
        val memberships = mutableListOf<JsonObject>()
        val usedBindings = mutableSetOf<String>()
        val id = random(16).b64()
        val added = stamp()
        require(request.hello.optional("state") != "login" || choices.size == 1)
        val doc = local.book()
        // An unrelated hosted list does not authorize an inbox for a local login.
        fun member(server: String, user: String, slot: String): JsonObject? {
            val owner = local.value("accounts").value("$server/$user")
            if ("unverified" in owner || owner.optional("account")?.let { it != slot } == true) return null
            return doc.server(server)?.account(user)
        }
        val planInbox = "record" in local && choices.any { choice ->
            val sid = registry.entries.value.singleOrNull { it.id == choice.server.id }?.verifiedServerId
            val login = registry.accounts.value.singleOrNull { it.localAccountId == choice.account.id && it.serverId == choice.server.id }
            val uid = login?.serverUserId
            sid != null && uid != null && member(sid, uid, login.localAccountId) != null
        }
        fun save(inbox: JsonObject? = null, openingHash: String? = null) {
            val tv = buildJsonObject {
                put("id", id)
                put("name", request.name)
                put("kind", "tv")
                put("platform", request.hello.optional("tvPlatform") ?: "tv")
                put("tv_device_ids", JsonArray(listOf(JsonPrimitive(request.hello.str("tvDeviceId")))))
                put("servers", JsonArray(sent.sorted().map(::JsonPrimitive)))
                put("tv_bindings", JsonArray(memberships.sortedBy { it.str("binding") }))
                put("added_at", added)
                if (inbox != null) {
                    put("inbox", inbox)
                    put("changed", emptyBody.set("inbox", added))
                }
                if (openingHash != null) put("past_reader_token_hashes", listOf(openingHash).asStrings())
            }
            val delivered = inbox != null && inbox.stringList("fingerprints").isNotEmpty()
            checkpoint(emptyBody.set("type", "tv").with("device" to tv))
            if (delivered) request.awaitingInbox.clear()
        }
        var waitingForResult: String? = null
        var pendingRead: Deferred<JsonObject>? = null
        var withdraw: (suspend () -> Unit)? = null
        suspend fun push(choice: CompanionPairingDestination) {
            val address = runCatching { httpsAddress(choice.server.url.removeSuffix("/")) }.getOrNull()
            val registered = registry.entries.value.singleOrNull { it.id == choice.server.id }
            if (address == null || registered == null || registered.url.removeSuffix("/") != address) {
                outcome(choice, "unreachable")
                return
            }
            val serverId = try {
                SyncSignIn(http, "").identity(address)
            } catch (_: IOException) {
                outcome(choice, "unreachable")
                return
            }
            val expected = request.hello.optional("serverIdentity")
            if ((registered.verifiedServerId != null && registered.verifiedServerId != serverId) ||
                (expected != null && expected != serverId)) {
                outcome(choice, "identity_mismatch")
                return
            }
            val user = registry.accounts.value.singleOrNull { it.localAccountId == choice.account.id && it.serverId == registered.id }
            val accountId = user?.serverUserId
            if (accountId == null || user.needsSignIn) {
                outcome(choice, "auth_failed")
                return
            }
            // Check the device sign-in contract before disclosing the account to the TV.
            val capability = try {
                http.request("$address/api/v2/auth/device/capability").body
            } catch (_: IOException) {
                outcome(choice, "unreachable")
                return
            }
            if (capability.optional("state") != "available" || capability["session_binding"] != JsonPrimitive(true)) {
                outcome(choice, "auth_failed")
                return
            }
            // An upgraded login may predate cached deployment identities. The
            // live HTTPS probe above must also agree with the scoped lookup below.
            val account = member(serverId, accountId, user.localAccountId)
            val server = account?.let { doc.server(serverId) }
            val join = account?.joinAt() ?: EARLIEST
            val push = buildJsonObject {
                put("serverURL", address)
                put("serverName", choice.server.displayName)
                put("serverIdentity", serverId)
                put("accountId", accountId)
                put("joinId", join)
                put("accountName", user.username?.takeIf { it.isNotBlank() } ?: accountId)
                if (planInbox) put("storeURL", httpsAddress(local.str("store")))
                val alternatives = server?.rows("addresses").orEmpty().mapNotNull { row ->
                    val url = runCatching { httpsAddress(row.str("url")) }.getOrNull() ?: return@mapNotNull null
                    emptyBody.set("url", url).set("kind", row.optional("kind") ?: "public")
                }
                val primary = emptyBody.set("url", address).set("kind", "public")
                put("endpoints", JsonArray((listOf(primary) + alternatives).distinctBy { it.str("url") }.take(8)))
            }
            relay.send("pushServer", push)
            val started = relay.receive()
            require(started.str("serverURL") == address)
            if (started.str("type") == "serverResult" && started.str("status") == "failed") {
                outcome(choice, started.optional("error") ?: "auth_failed")
                return
            }
            require(started.str("type") == "deviceStarted")
            waitingForResult = address
            val binding = started.str("binding").also { it.raw(32) }
            require(usedBindings.add(binding))
            val code = started.str("userCode")
            var displayCode = code
            suspend fun verified(): Boolean {
                val lookup = (approver.lookup(choice, code) as? ApiResult.Success)?.data ?: return false
                val known = registered.verifiedServerId == serverId || account != null
                displayCode = lookup.userCode ?: code
                return lookup.status == "pending" && lookup.temporary != true &&
                    (lookup.clientPurpose == null || lookup.clientPurpose == "device_login") &&
                    lookup.binding == binding && lookup.matchCode == started.str("matchCode") &&
                    (lookup.serverId == serverId || known && lookup.serverId == null) &&
                    DeviceCodeFormat.normalize(displayCode) == DeviceCodeFormat.normalize(code)
            }
            // A temporary lookup failure leaves the TV polling. A second
            // lookup may identify the request for denial, never approval.
            if (request.awaitingInbox.isNotEmpty()) withdraw = { if (verified()) approver.deny(choice, code) }
            check(verified()) { "TV lookup failed" }
            withdraw = { approver.deny(choice, code) }
            // Keep one read across the prompt, approval and any denial.
            // Cancelling a direct socket read would close the connection.
            val response = async(start = CoroutineStart.UNDISPATCHED) { relay.receive() }
            pendingRead = response
            val prompt = async { confirm(choice, started.set("userCode", displayCode)) }
            val accepted = try {
                select {
                    response.onAwait { false }
                    prompt.onAwait { it }
                }
            } finally {
                prompt.cancelAndJoin()
            }
            if (response.isCompleted) {
                val early = response.await()
                require(early.str("type") == "serverResult" && early.str("serverURL") == address && early.str("status") == "failed")
                waitingForResult = null
                withdraw = null
                outcome(choice, early.optional("error") ?: "auth_failed")
                return
            }
            check(accepted) { "Cancelled" }
            check(registry.entries.value.any { it.id == registered.id && it.url == registered.url &&
                (it.verifiedServerId == null || it.verifiedServerId == serverId) })
            check(registry.accounts.value.any { it.localAccountId == user.localAccountId && it.serverId == registered.id &&
                it.serverUserId == accountId && !it.needsSignIn })
            sent.add(serverId)
            memberships.add(emptyBody.set("server_id", serverId).set("account_id", accountId).set("join_id", join).set("binding", binding))
            save()
            require(approver.approve(choice, code) is ApiResult.Success)
            withdraw = null
            val result = response.await()
            waitingForResult = null
            require(result.str("type") == "serverResult" && result.str("serverURL") == address)
            when (result.str("status")) {
                "signedIn" -> {
                    if (planInbox && account != null) {
                        request.awaitingInbox[choice.key] = memberships.last()
                            .set("label", listOfNotNull(choice.account.username, choice.server.displayName).joinToString(" · "))
                        save()
                    }
                    outcome(choice, null)
                }
                "failed" -> outcome(choice, result.optional("error") ?: "auth_failed")
                else -> error("Invalid server result")
            }
        }
        suspend fun finish() {
            if (request.awaitingInbox.isNotEmpty()) http.handoffInbox(local, relay, ::save)
            relay.finish()
        }
        for ((index, choice) in choices.withIndex()) {
            try {
                push(choice)
            } catch (failure: Exception) {
                // The final inbox belongs to every successful push. A cancel
                // frame ends the channel, so finish the pending result first.
                try {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(15_000) {
                            withdraw?.invoke()
                            if (request.awaitingInbox.isNotEmpty()) {
                                waitingForResult?.let { address ->
                                    val result = pendingRead?.await() ?: relay.receive()
                                    require(result.str("type") == "serverResult" && result.str("serverURL") == address)
                                    require(result.str("status") in setOf("signedIn", "failed"))
                                }
                                finish()
                            } else {
                                relay.send("cancel", emptyBody.set("reason", "user-cancelled"))
                            }
                        }
                    }
                } catch (cleanup: Exception) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
                choices.drop(index).forEach { outcome(it, "auth_failed") }
                throw failure
            } finally {
                pendingRead?.cancel()
                pendingRead = null
            }
        }
        finish()
    }
}

// Keep confirmed bindings separate from the proposed approvals in the
// shared device row. Only the local encrypted vault holds recovery labels.
internal fun JsonObject.queueTvCheckpoint(edit: JsonObject, request: TvPairingRequest): JsonObject {
    val tv = edit.value("device")
    val next = queue(edit)
    if (request.awaitingInbox.isEmpty() || tv.value("inbox").stringList("fingerprints").isNotEmpty()) return next
    val work = emptyBody.set("id", tv.str("id")).with("confirmed" to JsonArray(request.awaitingInbox.values.toList()))
    return next.replaceRow("pending_tv_inboxes", work)
}

internal fun JsonObject.tvRecoveryLabels(device: JsonObject): List<String> {
    val job = member("pending_tv_inboxes", device.str("id")) ?: return emptyList()
    return job.rows("confirmed").filter { confirmed ->
        device.rows("tv_bindings").any { it == JsonObject(confirmed - "label") }
    }.map { it.str("label") }
}

internal suspend fun SyncTransport.handoffInbox(
    local: JsonObject,
    relay: SyncChannel,
    checkpoint: (JsonObject?, String?) -> Unit,
) {
    val token = random()
    val key = random()
    // Closure by hash also works if the store creates the inbox but the reply never arrives.
    checkpoint(null, token.hash().b64())
    val creation = request(local.recordPath() + "/inboxes", "POST",
        emptyBody.set("reader_token_hash", token.hash().b64()), local.deviceHeaders())
    val id = creation.body.str("inbox_id").also { it.raw(32) }
    val inbox = buildJsonObject {
        put("id", id)
        put("key", key.b64())
        put("reader_token_hash", token.hash().b64())
        put("fingerprints", noItems)
        put("used_fingerprints", noItems)
        put("last_entry", 0)
        put("last_note", 0)
    }
    checkpoint(inbox, null)
    relay.send("tvInbox", buildJsonObject {
        put("storeURL", local.str("store"))
        put("inboxId", id)
        put("inboxKey", key.b64())
        put("readerToken", token.b64())
    })
    val response = relay.receive()
    require(response.str("type") == "tvFingerprints")
    val fingerprints = response.getValue("fingerprints").jsonArray
    require(fingerprints.size in 1..16 && fingerprints.distinct().size == fingerprints.size)
    fingerprints.forEach { it.jsonPrimitive.content.raw(32) }
    checkpoint(inbox.with("fingerprints" to fingerprints), null)
}
