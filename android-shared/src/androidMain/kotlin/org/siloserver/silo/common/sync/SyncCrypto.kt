package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.signers.MLDSASigner

internal const val SYNC_PROTOCOL_VERSION = "silo-sync-v2"
internal const val SYNC_SIGNATURE_SUITE = "ML-DSA-44-SHA256-KID"
internal const val SYNC_PASSKEY_APPROVAL_SUITE = "ML-DSA-44-PASSKEY-APPROVAL-V1"
internal const val SYNC_SEALED_REPLY_SUITE = "MLKEM768-HKDF-SHA256-AES256GCM"

internal const val SIGNING_SEED_LENGTH = 32
internal const val SIGNING_VERIFYING_KEY_LENGTH = 1312
internal const val SIGNING_COMMITMENT_LENGTH = 32
internal const val SIGNING_RAW_SIGNATURE_LENGTH = 2420
internal const val SIGNING_SIGNATURE_LENGTH = SIGNING_VERIFYING_KEY_LENGTH + SIGNING_RAW_SIGNATURE_LENGTH

internal const val KEM_SEED_LENGTH = 64
internal const val KEM_PUBLIC_KEY_LENGTH = 1184
internal const val KEM_CIPHERTEXT_LENGTH = 1088
internal const val WRAPPED_LIST_KEY_LENGTH = KEM_CIPHERTEXT_LENGTH + 12 + 32 + 16
internal const val OPENER_BOX_LENGTH = 12 + KEM_SEED_LENGTH + KEM_PUBLIC_KEY_LENGTH + 32 + 16

internal val wireJson = Json { ignoreUnknownKeys = true }

internal fun ByteArray.json() = wireJson.parseToJsonElement(decodeToString(throwOnInvalidSequence = true)).jsonObject
internal fun JsonObject.str(key: String) = requireNotNull(optional(key)).also { require(it.isNotBlank()) }
internal fun JsonObject.optional(key: String) = this[key]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
internal fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.whole()
internal fun JsonObject.objects(key: String) = (getValue(key) as JsonArray).map { it.jsonObject }
internal fun JsonObject.with(vararg values: Pair<String, JsonElement>) = JsonObject(this + values)
internal fun ByteArray.b64(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
internal fun String.raw(size: Int? = null): ByteArray {
    if (size != null) require(length == (size * 8 + 5) / 6)
    return Base64.getUrlDecoder().decode(this).also {
        require((size == null || size == it.size) && it.b64() == this)
    }
}
internal fun ByteArray.hash(): ByteArray = MessageDigest.getInstance("SHA-256").digest(this)
internal fun ByteArray.kid(): String = hash().copyOf(16).b64()
private val secureRandom = SecureRandom()
internal fun random(size: Int = 32) = ByteArray(size).also(secureRandom::nextBytes)
internal fun Long.bytes(): ByteArray = ByteBuffer.allocate(8).putLong(this).array()
private fun ByteArray.mac(message: ByteArray) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(this@mac, "HmacSHA256"))
    doFinal(message)
}
internal fun ByteArray.derive(salt: ByteArray, label: String): ByteArray {
    val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
    return effectiveSalt.mac(this).mac(label.encodeToByteArray() + 1.toByte())
}

/** ML-DSA-44 (FIPS 204) signing key. Wire public keys are 32-byte SHA-256 commitments of the 1,312-byte verifying key. */
internal class SyncSigningKey private constructor(
    private val privateParams: MLDSAPrivateKeyParameters,
    val verifyingKey: ByteArray,
    val publicKey: ByteArray,
) {
    val kid: String = publicKey.kid()

    /** Hedged FIPS 204 signature prefixed with the 1,312-byte verifying key (3,732 raw bytes). */
    fun sign(message: String): String = sign(message.encodeToByteArray()).b64()

    fun sign(message: ByteArray): ByteArray {
        val signer = MLDSASigner()
        signer.init(true, ParametersWithRandom(privateParams, secureRandom))
        signer.update(message, 0, message.size)
        val raw = signer.generateSignature()
        require(raw.size == SIGNING_RAW_SIGNATURE_LENGTH)
        return verifyingKey + raw
    }

    fun destroy() {
        privateParams.destroy()
    }

    companion object {
        private const val APP_KEY_SIGN_LABEL = "$SYNC_PROTOCOL_VERSION.app-key.sign"
        private const val PASSKEY_SIGN_LABEL = "$SYNC_PROTOCOL_VERSION.passkey.sign"

        fun seed(): ByteArray = random(SIGNING_SEED_LENGTH)

        fun fromSeed(seed: ByteArray): SyncSigningKey {
            require(seed.size == SIGNING_SEED_LENGTH)
            // Bouncy Castle retains its input and clears it on destroy(). Enrollment
            // still needs the caller's seed after checking a temporary signer's ID.
            val params = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_44, seed.copyOf())
            val vk = params.publicKey
            require(vk.size == SIGNING_VERIFYING_KEY_LENGTH)
            return SyncSigningKey(params, vk, vk.hash())
        }

        fun verify(commitment: ByteArray, message: ByteArray, combined: ByteArray): Boolean {
            if (commitment.size != SIGNING_COMMITMENT_LENGTH || combined.size != SIGNING_SIGNATURE_LENGTH) return false
            val vk = combined.copyOfRange(0, SIGNING_VERIFYING_KEY_LENGTH)
            if (!MessageDigest.isEqual(vk.hash(), commitment)) return false
            val sig = combined.copyOfRange(SIGNING_VERIFYING_KEY_LENGTH, SIGNING_SIGNATURE_LENGTH)
            val verifier = MLDSASigner()
            verifier.init(false, MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_44, vk))
            verifier.update(message, 0, message.size)
            return verifier.verifySignature(sig)
        }

        fun appKey(secret: ByteArray): SyncSigningKey {
            require(secret.size == 32)
            val derived = secret.derive(ByteArray(32), APP_KEY_SIGN_LABEL)
            return try {
                fromSeed(derived)
            } finally {
                derived.fill(0)
            }
        }

        fun passkeyKey(prf: ByteArray, recordId: ByteArray): SyncSigningKey {
            require(prf.size == 32 && recordId.size == 16)
            val derived = prf.derive(recordId, PASSKEY_SIGN_LABEL)
            return try {
                fromSeed(derived)
            } finally {
                derived.fill(0)
            }
        }

        fun passkeyCommitment(prf: ByteArray, recordId: ByteArray): String {
            val key = passkeyKey(prf, recordId)
            return try {
                key.publicKey.b64()
            } finally {
                key.destroy()
            }
        }

        fun passkeyProofInput(challenge: String, recordId: String, credentialId: String, deviceTokenHash: String): String {
            recordId.raw(16)
            require(credentialId.raw().size in 1..1023)
            deviceTokenHash.raw(32)
            return "$SYNC_PROTOCOL_VERSION.passkey.open.$challenge.$recordId.$credentialId.$deviceTokenHash"
        }

        fun signPasskeyOpen(
            prf: ByteArray,
            challenge: String,
            recordId: String,
            credentialId: String,
            deviceTokenHash: String,
        ): String {
            val input = passkeyProofInput(challenge, recordId, credentialId, deviceTokenHash)
            val key = passkeyKey(prf, recordId.raw(16))
            return try {
                key.sign(input)
            } finally {
                key.destroy()
            }
        }
    }
}

/** ML-KEM-768 (FIPS 203) encapsulation/decapsulation key for sealed replies and list key wraps. */
internal class SyncKemKey private constructor(
    private val privateParams: MLKEMPrivateKeyParameters,
    val publicKey: ByteArray,
) {
    private fun decapsulate(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size == KEM_CIPHERTEXT_LENGTH)
        return MLKEMExtractor(privateParams).extractSecret(ciphertext).also { require(it.size == 32) }
    }

    fun reply(challenge: ByteArray, sealed: JsonObject): JsonObject {
        require(challenge.size == 32 && sealed.size == 3)
        val epk = sealed.str("epk").raw(KEM_CIPHERTEXT_LENGTH)
        val nonce = sealed.str("nonce").raw(12)
        val ciphertext = sealed.str("ciphertext").raw()
        val z = decapsulate(epk)
        val key = (z + epk + publicKey).derive(challenge, REPLY_LABEL)
        return try {
            key.open(nonce + ciphertext, byteArrayOf()).json()
        } finally {
            z.fill(0)
            key.fill(0)
        }
    }

    fun unwrap(record: ByteArray, epoch: Long, secret: ByteArray, wrapped: ByteArray): ByteArray {
        require(record.size == 16 && secret.size == 32 && wrapped.size == WRAPPED_LIST_KEY_LENGTH)
        val epk = wrapped.copyOf(KEM_CIPHERTEXT_LENGTH)
        val z = decapsulate(epk)
        val key = (z + epk + publicKey + secret).derive(record, WRAP_LABEL)
        return try {
            key.open(wrapped.copyOfRange(KEM_CIPHERTEXT_LENGTH, wrapped.size), aad(WRAP_LABEL, record, epoch))
                .also { require(it.size == 32) }
        } finally {
            z.fill(0)
            key.fill(0)
        }
    }

    fun destroy() {
        privateParams.destroy()
    }

    companion object {
        private const val REPLY_LABEL = "$SYNC_PROTOCOL_VERSION.reply"
        private const val WRAP_LABEL = "$SYNC_PROTOCOL_VERSION.wrap"
        private const val MLKEM_Q = 3329

        fun seed(): ByteArray = random(KEM_SEED_LENGTH)

        /** FIPS 203 section 7.2 modulus check: every 12-bit coefficient in the first 1,152 bytes must be < 3329. */
        fun isValidPublicKey(raw: ByteArray): Boolean {
            if (raw.size != KEM_PUBLIC_KEY_LENGTH) return false
            var i = 0
            while (i < 1152) {
                val b0 = raw[i].toInt() and 0xff
                val b1 = raw[i + 1].toInt() and 0xff
                val b2 = raw[i + 2].toInt() and 0xff
                val c0 = b0 or ((b1 and 0x0f) shl 8)
                val c1 = (b1 ushr 4) or (b2 shl 4)
                if (c0 >= MLKEM_Q || c1 >= MLKEM_Q) return false
                i += 3
            }
            return true
        }

        fun fromSeed(seed: ByteArray): SyncKemKey {
            require(seed.size == KEM_SEED_LENGTH)
            val params = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, seed)
            val pub = params.publicKey
            require(isValidPublicKey(pub))
            return SyncKemKey(params, pub)
        }

        fun wrap(
            record: ByteArray,
            epoch: Long,
            secret: ByteArray,
            recipient: ByteArray,
            listKey: ByteArray,
        ): String {
            require(record.size == 16 && secret.size == 32 && listKey.size == 32 && isValidPublicKey(recipient))
            val pubParams = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, recipient)
            val enc = MLKEMGenerator(secureRandom).generateEncapsulated(pubParams)
            return try {
                val z = enc.secret
                val epk = enc.encapsulation
                val key = try {
                    (z + epk + recipient + secret).derive(record, WRAP_LABEL)
                } finally {
                    z.fill(0)
                }
                try {
                    (epk + key.seal(listKey, aad(WRAP_LABEL, record, epoch))).b64()
                } finally {
                    key.fill(0)
                }
            } finally {
                enc.destroy()
            }
        }
    }
}

private fun approvalScope(serverId: String, accountId: String, personKeyId: String): String {
    require(serverId.isNotEmpty() && accountId.isNotEmpty())
    personKeyId.raw(16)
    return "${serverId.encodeToByteArray().b64()}.${accountId.encodeToByteArray().b64()}.$personKeyId"
}

internal fun passkeyApprovalTag(serverId: String, accountId: String, personKeyId: String, credentialId: String): String {
    val cred = credentialId.raw()
    require(cred.size in 1..1023)
    val prefix = "$SYNC_PROTOCOL_VERSION.admin.tag.${approvalScope(serverId, accountId, personKeyId)}.".encodeToByteArray()
    return (prefix + cred).hash().b64()
}

internal fun passkeyApprovalKey(
    serverId: String,
    accountId: String,
    personKeyId: String,
    prf: ByteArray,
    recordId: ByteArray,
): SyncSigningKey {
    require(prf.size == 32 && recordId.size == 16)
    val seed = prf.derive(recordId, "$SYNC_PROTOCOL_VERSION.admin.sign.${approvalScope(serverId, accountId, personKeyId)}")
    return try {
        SyncSigningKey.fromSeed(seed)
    } finally {
        seed.fill(0)
    }
}

internal fun passkeyApprovalBinding(
    serverId: String,
    accountId: String,
    personKeyId: String,
    credentialId: String,
    prf: ByteArray,
    recordId: ByteArray,
): JsonObject {
    val tag = passkeyApprovalTag(serverId, accountId, personKeyId, credentialId)
    val key = passkeyApprovalKey(serverId, accountId, personKeyId, prf, recordId)
    return try {
        buildJsonObject {
            put("person_key_id", personKeyId)
            put("tag", tag)
            put("key", key.publicKey.b64())
        }
    } finally {
        key.destroy()
    }
}

internal fun passkeyApprovalInput(
    purpose: String,
    serverId: String,
    accountId: String,
    personKeyId: String,
    deviceKey: String,
    challenge: String,
    replyKey: String,
): String {
    require(purpose == "introduce" || purpose == "sign-in")
    deviceKey.raw(SIGNING_COMMITMENT_LENGTH)
    challenge.raw(32)
    require(SyncKemKey.isValidPublicKey(replyKey.raw(KEM_PUBLIC_KEY_LENGTH)))
    return "$SYNC_PROTOCOL_VERSION.admin.approve.$purpose.${approvalScope(serverId, accountId, personKeyId)}.$deviceKey.$challenge.$replyKey"
}

internal fun signPasskeyApproval(
    purpose: String,
    serverId: String,
    accountId: String,
    personKeyId: String,
    deviceKey: String,
    challenge: String,
    replyKey: String,
    credentialId: String,
    prf: ByteArray,
    recordId: ByteArray,
): JsonObject {
    val input = passkeyApprovalInput(purpose, serverId, accountId, personKeyId, deviceKey, challenge, replyKey)
    val tag = passkeyApprovalTag(serverId, accountId, personKeyId, credentialId)
    val key = passkeyApprovalKey(serverId, accountId, personKeyId, prf, recordId)
    return try {
        buildJsonObject {
            put("tag", tag)
            put("sig", key.sign(input))
        }
    } finally {
        key.destroy()
    }
}

internal fun JsonObject.supportsV2Keys(): Boolean =
    optional("state") == "available" &&
        optional("protocol") == SYNC_PROTOCOL_VERSION &&
        (this["signature_suites"] as? JsonArray)?.contains(JsonPrimitive(SYNC_SIGNATURE_SUITE)) == true &&
        (this["sealed_reply_suites"] as? JsonArray)?.contains(JsonPrimitive(SYNC_SEALED_REPLY_SUITE)) == true

internal fun JsonObject.supportsPasskeyApproval(): Boolean =
    (this["signature_suites"] as? JsonArray)?.contains(JsonPrimitive(SYNC_PASSKEY_APPROVAL_SUITE)) == true

internal fun aad(label: String, record: ByteArray, epoch: Long) = label.encodeToByteArray() + 0.toByte() + record + epoch.bytes()
internal fun ByteArray.seal(data: ByteArray, aad: ByteArray, nonce: ByteArray = random(12)): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(this, "AES"), GCMParameterSpec(128, nonce))
    if (aad.isNotEmpty()) cipher.updateAAD(aad)
    return nonce + cipher.doFinal(data)
}
internal fun ByteArray.open(sealed: ByteArray, aad: ByteArray): ByteArray {
    require(sealed.size >= 28)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(this, "AES"), GCMParameterSpec(128, sealed, 0, 12))
    if (aad.isNotEmpty()) cipher.updateAAD(aad)
    return cipher.doFinal(sealed, 12, sealed.size - 12)
}

internal class SyncFrames(key: ByteArray, id: ByteArray, direction: String) {
    private val inbox = direction == "entry" || direction == "note"
    private val macLabel = if (inbox) "silo-sync-v1.inbox.mac.$direction" else "mac $direction"
    private val encLabel = if (inbox) "silo-sync-v1.inbox.enc.$direction" else "enc $direction"
    private val auth = key.derive(id, macLabel)
    private val enc = SecretKeySpec(key.derive(id, encLabel), "AES")
    private fun tag(body: ByteArray) = auth.mac(macLabel.encodeToByteArray() + 0.toByte() + body)

    fun seal(counter: Long, data: ByteArray, iv: ByteArray = random(16)): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, enc, IvParameterSpec(iv))
        val body = counter.bytes() + iv + cipher.doFinal(data)
        return body + tag(body)
    }

    fun open(blob: ByteArray, counter: Long): ByteArray {
        require(blob.size >= 72 && (blob.size - 56) % 16 == 0)
        val n = blob.size - 32
        require(MessageDigest.isEqual(tag(blob.copyOf(n)), blob.copyOfRange(n, blob.size)))
        require(ByteBuffer.wrap(blob).long == counter)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, enc, IvParameterSpec(blob, 8, 16))
        return cipher.doFinal(blob, 24, n - 24)
    }
}

internal fun recoverySecret(record: ByteArray, key: ByteArray, password: String?): ByteArray {
    require(record.size == 16 && key.size == 32)
    if (password == null) return key.copyOf()
    val text = Normalizer.normalize(password, Normalizer.Form.NFC)
    val bytes = text.encodeToByteArray(throwOnInvalidSequence = true)
    require(text.isNotBlank() && bytes.size <= 1024)
    val kdf = PKCS5S2ParametersGenerator(SHA256Digest())
    kdf.init(bytes, "silo-sync-v2.recovery.password\u0000".encodeToByteArray() + record + key, 600000)
    return (kdf.generateDerivedParameters(256) as KeyParameter).key
}
