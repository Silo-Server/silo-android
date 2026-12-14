package org.siloserver.silo.common.sync

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class DevicePairRequest internal constructor(
    internal val channel: SyncRelay,
    internal val device: JsonObject,
) : PairRequest {
    override fun disconnect() = channel.disconnect()
    val name = device.str("name").take(128)
}

/** Only the explicitly selected personal device intent can receive a list. */
internal class SyncTransfer(
    private val vault: RecordVault,
    private val http: SyncTransport,
    private val store: SyncStore,
    private val name: String,
) {
    suspend fun prepare(link: String): DevicePairRequest {
        val relay = SyncRelay(http, PairCode.parse(link), receiver = false)
        try {
            relay.select("device")
            return selectedDevice(relay)
        } catch (e: Exception) {
            relay.disconnect()
            throw e
        }
    }

    internal suspend fun selectedDevice(relay: SyncRelay): DevicePairRequest {
        val info = relay.receive()
        require(info.str("type") == "deviceInfo" && info.str("kind") in setOf("phone", "tablet", "computer", "desktop", "mac"))
        val token = info.str("tokenHash").also { it.raw(32) }
        val point = info.str("wrapKey").also { it.raw(65) }
        val device = newDevice(random(16).b64(), info.str("name").take(128).also { require(it.isNotBlank()) }, stamp())
            .set("kind", info.str("kind")).set("token_hash", token).set("wrap_key", point)
        return DevicePairRequest(relay, device)
    }

    suspend fun send(local: JsonObject, request: DevicePairRequest) {
        val relay = request.channel
        val doc = local.book()
        val device = request.device
        require(doc.objects("devices").none {
            it.optional("wrap_key") == device.str("wrap_key") || it.optional("token_hash") == device.str("token_hash")
        })
        if ("record" in local) {
            val state = store.registerTransfer(local, device)
            relay.send("listKey", buildJsonObject {
                put("recordId", state.str("record"))
                put("storeURL", state.str("store"))
                put("keyEpoch", state.number("epoch"))
                put("listKey", state.str("key"))
                put("wrapSecret", state.book().str("wrap_secret"))
            })
        } else {
            val key = random()
            val list = SyncRecord.seal(doc, key, ByteArray(16), 0).raw(131072)
            relay.send("listKey", emptyBody.set("listKey", key.b64()))
            repeat(16) { index ->
                val bytes = list.copyOfRange(index * 8192, (index + 1) * 8192)
                relay.send("listChunk", emptyBody.set("index", index.toLong()).set("data", bytes.b64()))
            }
            relay.send("listDone", emptyBody.set("chunks", 16).set("sha256", list.hash().b64()))
        }
        relay.finish()
    }

    suspend fun receive(local: JsonObject, selected: Set<SyncAccount>? = null, advertise: (String?) -> Unit): JsonObject {
        local.checkImport(selected)
        val token = random()
        val wrap = vault.newWrapKey()
        val pair = vault.wrapKey(wrap)
        return receivePair(http, advertise) { relay, select ->
            accept(local, relay, select, token, wrap, pair, selected)
        }
    }

    private suspend fun accept(
        local: JsonObject, relay: SyncRelay, select: JsonObject, token: ByteArray,
        wrap: JsonObject, pair: SyncKey, selected: Set<SyncAccount>?,
    ): JsonObject {
        relay.send("hello", buildJsonObject {
            put("intent", "device")
            put("tvName", name)
            put("selectNonce", select.str("nonce"))
            put("supportedVersions", JsonArray(listOf(JsonPrimitive(2))))
        })
        relay.send("deviceInfo", buildJsonObject {
            put("name", name)
            put("kind", "phone")
            put("tokenHash", token.hash().b64())
            put("wrapKey", pair.point.b64())
        })
        val message = relay.receive()
        require(message.str("type") == "listKey")
        val incoming = message.str("listKey").raw(32)
        val state = if ("recordId" in message) {
            val id = message.str("recordId").raw(16)
            val host = httpsAddress(message.str("storeURL"))
            require(host == SyncDefaults.store)
            val record = http.request("$host/v1/records/${id.b64()}", headers = mapOf("Sync-Device-Token" to token.b64()))
            val version = checkedTag(record)
            val data = record.body
            require(data.str("record_id") == id.b64())
            val epoch = data.number("key_epoch")
            val secret = message.str("wrapSecret").raw(32)
            require(epoch >= message.number("keyEpoch"))
            val unwrapped = pair.unwrap(id, epoch, secret, data.str("device_wrapped").raw(125))
            if (epoch == message.number("keyEpoch")) require(MessageDigest.isEqual(incoming, unwrapped))
            val doc = SyncRecord.open(data.str("sealed_list"), unwrapped, id, epoch)
            require(doc.number("format") == 1L && doc.str("wrap_secret") == secret.b64())
            val device = doc.objects("devices").single {
                it.optional("token_hash") == token.hash().b64() && it.optional("wrap_key") == pair.point.b64()
            }
            emptyBody.set("id", device.str("id")).set("record", id.b64()).set("store", host).set("version", version)
                .set("epoch", epoch).set("key", unwrapped.b64()).set("token", token.b64()).with("doc" to doc, "wrap" to wrap)
        } else {
            require(listOf("storeURL", "keyEpoch", "wrapSecret").none { it in message })
            val collected = TransferChunks()
            while (true) {
                val frame = relay.receive()
                if (frame.str("type") == "listDone") {
                    collected.finish(frame.number("chunks"), frame.str("sha256"))
                    break
                }
                require(frame.str("type") == "listChunk")
                collected.add(frame.number("index"), frame.str("data").raw(8192))
            }
            val doc = SyncRecord.open(collected.bytes().b64(), incoming, ByteArray(16), 0)
            require(doc.number("format") == 1L)
            val id = if (local.book()["wrap_secret"] == doc["wrap_secret"]) local.str("id") else random(16).b64()
            emptyBody.set("id", id).with("doc" to doc)
        }
        require(relay.receive().str("type") == "done")
        val merged = store.retainingAuthority(local.adopt(state, selected))
        val saved = if (state.book() == merged.book()) merged.also(vault::write)
            else store.commitList(merged.with("doc" to state.book()), merged.book())
        relay.send("done")
        return saved
    }
}

internal class TransferChunks {
    private val buffer = ByteArrayOutputStream()
    private var finished = false
    fun add(index: Long, data: ByteArray) {
        require(!finished && index in 0..15 && data.size == 8192 && index * 8192 == buffer.size().toLong())
        buffer.write(data)
    }
    fun finish(count: Long, digest: String): ByteArray {
        require(!finished && (count == 8L || count == 16L) && count * 8192 == buffer.size().toLong())
        val data = buffer.toByteArray()
        require(MessageDigest.isEqual(data.hash(), digest.raw(32)))
        finished = true
        return data
    }
    fun bytes(): ByteArray {
        check(finished)
        return buffer.toByteArray()
    }
}
