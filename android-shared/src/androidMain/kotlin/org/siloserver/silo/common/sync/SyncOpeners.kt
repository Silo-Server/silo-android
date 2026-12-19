package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val RECOVERY = "silo-recovery-v1"
private const val PASSWORD = "silo-recovery-v2"
private const val APP = "silo-app-key-v1"
private const val HOSTED = "https://syncstore.siloserver.org"
private val boxAad = "silo-sync-v1.opener-key".encodeToByteArray()

internal class SyncKit private constructor(
    private val prefix: String,
    val store: String,
    val record: String,
    private val key: ByteArray,
) {
    val type = if (prefix == APP) "app-key" else "recovery"
    val item = "$prefix.$record.${key.b64()}" + if (store == HOSTED) "" else ".${store.encodeToByteArray().b64()}"

    fun secret(password: String?): ByteArray {
        require((prefix == PASSWORD) == (password != null))
        return recoverySecret(record.raw(16), key, password)
    }

    companion object {
        fun create(store: String, record: String, app: Boolean = false, protected: Boolean = false): SyncKit {
            record.raw(16)
            return SyncKit(if (app) APP else if (protected) PASSWORD else RECOVERY, httpsAddress(store), record, random())
        }
        fun parseRecovery(item: String): SyncKit {
            require(item.length <= 4096)
            return parse(item).also { require(it.type == "recovery") }
        }

        fun parse(item: String): SyncKit {
            val parts = item.trim().split(".")
            require(parts.size in 3..4 && parts[0] in setOf(RECOVERY, PASSWORD, APP))
            val host = parts.getOrNull(3)?.raw()?.decodeToString(throwOnInvalidSequence = true) ?: HOSTED
            parts[1].raw(16)
            return SyncKit(parts[0], httpsAddress(host), parts[1], parts[2].raw(32))
        }
    }
}

fun isSyncRecoveryKit(item: String): Boolean = runCatching { SyncKit.parseRecovery(item) }.isSuccess

internal class OpenedList(val doc: JsonObject, val listKey: ByteArray, val record: ByteArray, val epoch: Long) {
    val wrapSecret = doc.str("wrap_secret").raw(32)

    fun wrap(publicKey: ByteArray) = SyncKemKey.wrap(record, epoch, wrapSecret, publicKey, listKey)

    fun device(device: JsonObject) = buildJsonObject {
        put("token_hash", device.str("token_hash"))
        device.optional("wrap_key")?.let { put("wrapped", wrap(it.raw(KEM_PUBLIC_KEY_LENGTH))) }
    }

    fun seal(revoking: Boolean = false) = SyncRecord.seal(doc, listKey, record, epoch, revoking)

    fun opener(type: String, secret: ByteArray, deviceId: String?, challenge: String?, passkey: PasskeyResult? = null): NewOpener {
        require(if (passkey == null) type == "app-key" || type == "recovery" else type == "passkey")
        val app = if (type == "app-key") SyncSigningKey.appKey(secret) else null
        val kemSeed = SyncKemKey.seed()
        val kem = SyncKemKey.fromSeed(kemSeed)
        val boxKey = secret.derive(record, "$SYNC_PROTOCOL_VERSION.opener.$type")
        val plainBox = kemSeed + kem.publicKey + wrapSecret
        return try {
            val id = app?.kid ?: passkey?.id ?: random(16).b64()
            val box = boxKey.seal(plainBox, boxAad)
            val row = buildJsonObject {
                put("type", type)
                put("id", id)
                put("public_key", kem.publicKey.b64())
                put("added_at", stamp())
                if (deviceId != null) put("device", deviceId)
            }
            val upload = buildJsonObject {
                put("type", type)
                put("id", id)
                put("box", box.b64())
                put("wrapped", wrap(kem.publicKey))
                if (app != null) {
                    put("app_key", buildJsonObject {
                        put("public_key", app.publicKey.b64())
                        put("challenge", requireNotNull(challenge))
                        put("sig", app.sign("$SYNC_PROTOCOL_VERSION.opener.$challenge.${record.b64()}"))
                    })
                } else if (passkey != null) {
                    val proof = if ("pq_key" in passkey.proof) passkey.proof
                        else passkey.proof.set("pq_key", SyncSigningKey.passkeyCommitment(secret, record))
                    put("passkey", proof)
                } else {
                    put("recovery", buildJsonObject {
                        put("token_hash", secret.derive(record, "silo-sync-v1.recovery.token").hash().b64())
                    })
                }
            }
            NewOpener(row, upload)
        } finally {
            app?.destroy()
            kem.destroy()
            kemSeed.fill(0)
            boxKey.fill(0)
            plainBox.fill(0)
        }
    }

    companion object {
        fun open(response: JsonObject, kit: SyncKit, secret: ByteArray): OpenedList {
            val kid = if (kit.type == "app-key") {
                val key = SyncSigningKey.appKey(secret)
                try { key.kid } finally { key.destroy() }
            } else null
            return open(response, kit.record, kit.type, kid, secret)
        }

        fun open(response: JsonObject, recordId: String, type: String, kid: String?, secret: ByteArray): OpenedList {
            require(response.str("record_id") == recordId)
            val record = recordId.raw(16)
            val epoch = response.number("key_epoch")
            val opener = response.objects("openers").single { it.str("type") == type && (kid == null || it.str("id") == kid) }
            val boxKey = secret.derive(record, "$SYNC_PROTOCOL_VERSION.opener.$type")
            val plain = try {
                boxKey.open(opener.str("box").raw(OPENER_BOX_LENGTH), boxAad)
            } finally {
                boxKey.fill(0)
            }
            val seed = plain.copyOf(KEM_SEED_LENGTH)
            val boxPublicKey = plain.copyOfRange(KEM_SEED_LENGTH, KEM_SEED_LENGTH + KEM_PUBLIC_KEY_LENGTH)
            val wrap = plain.copyOfRange(KEM_SEED_LENGTH + KEM_PUBLIC_KEY_LENGTH, plain.size)
            val key = try {
                require(SyncKemKey.isValidPublicKey(boxPublicKey))
                SyncKemKey.fromSeed(seed)
            } finally {
                seed.fill(0)
                plain.fill(0)
            }
            val listKey = try {
                require(key.publicKey.contentEquals(boxPublicKey))
                key.unwrap(record, epoch, wrap, opener.str("wrapped").raw(WRAPPED_LIST_KEY_LENGTH))
            } finally {
                key.destroy()
            }
            val doc = SyncRecord.open(response.str("sealed_list"), listKey, record, epoch)
            require(doc.number("format") == 1L && doc.str("wrap_secret") == wrap.b64())
            require(doc.objects("openers").single { it.openerKey() == opener.openerKey() }.str("public_key") == key.publicKey.b64())
            return OpenedList(doc, listKey, record, epoch)
        }
    }
}
internal class NewOpener(val row: JsonObject, val upload: JsonObject)
