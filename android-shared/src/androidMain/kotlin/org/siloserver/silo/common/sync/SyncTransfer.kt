package org.siloserver.silo.common.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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

    /** Set when the person declines, so ending the pairing tells the device to release the relay. */
    @Volatile var declined = false
        private set

    fun decline() {
        declined = true
    }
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
        val wrapKey = info.str("wrapKey").also { require(SyncKemKey.isValidPublicKey(it.raw(KEM_PUBLIC_KEY_LENGTH))) }
        val device = newDevice(random(16).b64(), info.str("name").take(128).also { require(it.isNotBlank()) }, stamp())
            .set("kind", info.str("kind")).set("token_hash", token).set("wrap_key", wrapKey)
        return DevicePairRequest(relay, device)
    }

    // A conflict or a lost response permits a read, never a blind replay.
    private suspend fun checkReconciliation(error: IOException, attempt: Int) {
        currentCoroutineContext().ensureActive()
        if (error is SyncProblem) {
            if (error.status == 412 && attempt < 2) return
            if (error.status != 408 && error.status !in 500..599) throw error
        }
    }

    internal suspend fun register(local: JsonObject, device: JsonObject): JsonObject {
        var state = local.checkPhoneVaultState()
        val id = device.str("id")
        var lastFailure: IOException? = null
        for (attempt in 0..3) {
            val doc = state.book()
            require(doc.value("removed").member("devices", id) == null)
            val matches = doc.objects("devices").filter {
                it.str("id") == id || it.optional("wrap_key") == device.str("wrap_key") ||
                    it.optional("token_hash") == device.str("token_hash")
            }
            if (matches.isNotEmpty()) {
                require(attempt > 0 && matches.single() == device)
                return state
            }
            // The fourth pass can confirm the previous PUT but cannot write.
            if (attempt == 3) throw checkNotNull(lastFailure)
            try {
                return store.registerTransfer(state, device)
            } catch (error: IOException) {
                checkReconciliation(error, attempt)
                lastFailure = error
                val latest = if (attempt == 2) store.confirmTransfer(state) ?: throw error else store.refresh(state)
                if (latest.number("version") <= state.number("version")) throw error
                if (latest.number("epoch") == state.number("epoch")) require(latest.str("key") == state.str("key"))
                state = latest
            }
        }
        error("Sync record changed during pairing")
    }

    suspend fun send(local: JsonObject, request: DevicePairRequest) {
        local.checkPhoneVaultState()
        val relay = request.channel
        val doc = local.book()
        val device = request.device
        if ("record" in local) {
            val state = register(local, device)
            relay.send("listKey", buildJsonObject {
                put("recordId", state.str("record"))
                put("storeURL", state.str("store"))
                put("keyEpoch", state.number("epoch"))
                put("listKey", state.str("key"))
                put("wrapSecret", state.book().str("wrap_secret"))
            })
        } else {
            require(doc.objects("devices").none {
                it.optional("wrap_key") == device.str("wrap_key") || it.optional("token_hash") == device.str("token_hash")
            })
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
        local.checkPhoneVaultState()
        local.checkImport(selected)
        val token = random()
        val wrap = vault.newWrapKey()
        val pair = vault.wrapKey(wrap)
        return try {
            receivePair(http, advertise) { relay, select ->
                accept(local, relay, select, token, wrap, pair, selected)
            }
        } finally {
            pair.destroy()
        }
    }

    internal suspend fun accept(
        local: JsonObject, relay: SyncChannel, select: JsonObject, token: ByteArray,
        wrap: JsonObject, pair: SyncKemKey, selected: Set<SyncAccount>?,
    ): JsonObject {
        val wrapPublicKey = pair.publicKey.b64()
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
            put("wrapKey", wrapPublicKey)
        })
        val message = relay.receive()
        require(message.str("type") == "listKey")
        val incoming = message.str("listKey").raw(32)
        val tokenHash = token.hash().b64()
        fun receiver(doc: JsonObject): String {
            val device = doc.objects("devices").single {
                it.optional("token_hash") == tokenHash || it.optional("wrap_key") == wrapPublicKey
            }
            require(device.str("token_hash") == tokenHash && device.str("wrap_key") == wrapPublicKey)
            require(device.str("kind") == "phone" && doc.value("removed").member("devices", device.str("id")) == null)
            return device.str("id")
        }
        suspend fun hosted(previous: JsonObject? = null): JsonObject {
            val id = message.str("recordId").raw(16)
            val host = httpsAddress(message.str("storeURL"))
            require(host == SyncDefaults.store)
            val record = http.request("$host/v1/records/${id.b64()}", headers = mapOf("Sync-Device-Token" to token.b64()))
            val version = checkedTag(record)
            val data = record.body
            require(data.str("record_id") == id.b64())
            val epoch = data.number("key_epoch")
            val secret = message.str("wrapSecret").raw(32)
            val sentEpoch = message.number("keyEpoch")
            require(sentEpoch > 0 && epoch >= sentEpoch)
            if (previous != null) require(version > previous.number("version") && epoch >= previous.number("epoch"))
            val key = if (epoch == sentEpoch && (data["device_wrapped"] == null || data["device_wrapped"] == JsonNull)) {
                incoming
            } else {
                pair.unwrap(id, epoch, secret, data.str("device_wrapped").raw(WRAPPED_LIST_KEY_LENGTH)).also {
                    if (epoch == sentEpoch) require(MessageDigest.isEqual(incoming, it))
                }
            }
            if (previous != null && epoch == previous.number("epoch")) require(key.b64() == previous.str("key"))
            val doc = SyncRecord.open(data.str("sealed_list"), key, id, epoch)
            require(doc.number("format") == 1L && doc.str("wrap_secret") == secret.b64())
            val deviceId = receiver(doc)
            if (previous != null) require(deviceId == previous.str("id"))
            return emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", deviceId).set("record", id.b64())
                .set("store", host).set("version", version).set("epoch", epoch).set("key", key.b64())
                .set("token", token.b64()).with("doc" to doc, "wrap" to wrap)
        }
        var state = if ("recordId" in message) {
            hosted()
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
            emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id).with("doc" to doc)
        }
        require(relay.receive().str("type") == "done")
        var combined = state.book()
        var lastFailure: IOException? = null
        for (attempt in 0..3) {
            // Recheck the original selection and membership pins on every new
            // store copy. Only the store's actual list can authorize a PUT.
            val merged = store.retainingAuthority(local.adopt(state.with("doc" to combined), selected))
            if ("record" in state) require(receiver(merged.book()) == state.str("id"))
            if (attempt == 3 && state.book() != merged.book()) throw checkNotNull(lastFailure)
            val saved = if (state.book() == merged.book()) merged.also(vault::write) else try {
                store.commitList(merged.with("doc" to state.book()), merged.book())
            } catch (error: IOException) {
                // A successful rekey may already be durable even if a later
                // cleanup failed. Never overwrite that state with an older copy.
                if ("record" !in state || "record" in vault.read()) throw error
                checkReconciliation(error, attempt)
                lastFailure = error
                state = hosted(state)
                combined = mergeOffline(combined, state.book())
                continue
            }
            relay.send("done")
            return saved
        }
        error("Sync record changed during pairing")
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
