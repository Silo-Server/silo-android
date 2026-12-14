package org.siloserver.silo.common.sync

import java.io.IOException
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
    ) {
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
                if (inbox != null) put("inbox", inbox)
                if (openingHash != null) put("past_reader_token_hashes", listOf(openingHash).asStrings())
            }
            checkpoint(emptyBody.set("type", "tv").with("device" to tv))
        }
        for (choice in choices) {
            val address = runCatching { httpsAddress(choice.server.url.removeSuffix("/")) }.getOrNull()
            val registered = registry.entries.value.singleOrNull { it.id == choice.server.id }
            if (address == null || registered == null || registered.url.removeSuffix("/") != address) {
                outcome(choice, "unreachable")
                continue
            }
            val serverId = try {
                SyncSignIn(http, "").identity(address)
            } catch (_: IOException) {
                outcome(choice, "unreachable")
                continue
            }
            val expected = request.hello.optional("serverIdentity")
            if ((registered.verifiedServerId != null && registered.verifiedServerId != serverId) ||
                (expected != null && expected != serverId)) {
                outcome(choice, "identity_mismatch")
                continue
            }
            val user = registry.accounts.value.singleOrNull { it.localAccountId == choice.account.id && it.serverId == registered.id }
            val accountId = user?.serverUserId
            if (accountId == null || user.needsSignIn) {
                outcome(choice, "auth_failed")
                continue
            }
            val server = local.book().server(serverId)
            val account = server?.account(accountId)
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
                continue
            }
            require(started.str("type") == "deviceStarted")
            val binding = started.str("binding").also { it.raw(32) }
            require(usedBindings.add(binding))
            val code = started.str("userCode")
            val lookup = (approver.lookup(choice, code) as? ApiResult.Success)?.data ?: error("TV lookup failed")
            require(lookup.binding == binding && lookup.matchCode == started.str("matchCode"))
            require(lookup.serverId == null || lookup.serverId == serverId)
            if (!confirm(choice, started)) {
                approver.deny(choice, code)
                relay.send("cancel", emptyBody.set("reason", "user-cancelled"))
                error("Cancelled")
            }
            sent.add(serverId)
            memberships.add(emptyBody.set("server_id", serverId).set("account_id", accountId).set("join_id", join).set("binding", binding))
            save()
            require(approver.approve(choice, code) is ApiResult.Success)
            val result = relay.receive()
            require(result.str("type") == "serverResult" && result.str("serverURL") == address)
            when (result.str("status")) {
                "signedIn" -> {
                    signedIn = true
                    outcome(choice, null)
                }
                "failed" -> outcome(choice, result.optional("error") ?: "auth_failed")
                else -> error("Invalid server result")
            }
        }
        if (signedIn && "record" in local) http.handoffInbox(local, relay, ::save)
        relay.finish()
    }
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
