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
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry

class TvPairingRequest internal constructor(
    internal val relay: SyncChannel,
    internal val hello: JsonObject,
) {
    fun disconnect() { (relay as? SyncRelay)?.disconnect() }
    val name = hello.str("tvName").take(128)
    // Confirmed installs that have yet to receive their shared inbox.
    internal val awaitingInbox = mutableMapOf<String, JsonObject>()
}

internal class SyncTvSender(
    private val http: SyncTransport,
    private val registry: ServerRegistry,
    private val approver: CompanionDeviceLoginApprover,
) {
    suspend fun start(link: String): TvPairingRequest {
        val relay = SyncRelay(http, PairCode.parse(link), receiver = false)
        try {
            val hello = relay.select("tv")
            require(hello.str("state") in setOf("setup", "login") && hello.str("tvDeviceId").length <= 128)
            return TvPairingRequest(relay, hello)
        } catch (e: Exception) {
            relay.disconnect()
            throw e
        }
    }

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
        var signedIn = false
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
            val server = local.book().server(serverId)
            val account = server?.account(accountId)
            if (account == null && registered.verifiedServerId != serverId) {
                outcome(choice, "identity_mismatch")
                return
            }
            val join = account?.optional("added_at") ?: "0000-01-01T00:00:00.000Z"
            val push = buildJsonObject {
                put("serverURL", address)
                put("serverName", choice.server.displayName)
                put("serverIdentity", serverId)
                put("accountId", accountId)
                put("joinId", join)
                put("accountName", user.username?.takeIf { it.isNotBlank() } ?: accountId)
                if ("record" in local) put("storeURL", httpsAddress(local.str("store")))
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
            suspend fun verified(): Boolean {
                val lookup = (approver.lookup(choice, code) as? ApiResult.Success)?.data ?: return false
                return lookup.binding == binding && lookup.matchCode == started.str("matchCode") &&
                    (lookup.serverId == null || lookup.serverId == serverId)
            }
            // A temporary lookup failure leaves the TV polling. A second
            // lookup may identify the request for denial, never approval.
            if (signedIn && "record" in local) withdraw = { if (verified()) approver.deny(choice, code) }
            check(verified()) { "TV lookup failed" }
            withdraw = { approver.deny(choice, code) }
            // Keep one read across the prompt, approval and any denial.
            // Cancelling a direct socket read would close the connection.
            val response = async(start = CoroutineStart.UNDISPATCHED) { relay.receive() }
            pendingRead = response
            val prompt = async { confirm(choice, started) }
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
                    signedIn = true
                    if ("record" in local) {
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
            if (signedIn && "record" in local) http.handoffInbox(local, relay, ::save)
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
                            if (signedIn && "record" in local) {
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
