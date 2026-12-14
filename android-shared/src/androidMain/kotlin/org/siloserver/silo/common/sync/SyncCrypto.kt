package org.siloserver.silo.common.sync

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.jce.spec.ECNamedCurveSpec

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
internal fun ByteArray.hash() = MessageDigest.getInstance("SHA-256").digest(this)
internal fun ByteArray.kid() = hash().copyOf(16).b64()
private val secureRandom = SecureRandom()
internal fun random(size: Int = 32) = ByteArray(size).also(secureRandom::nextBytes)
internal fun Long.bytes(): ByteArray = ByteBuffer.allocate(8).putLong(this).array()
internal fun BigInteger.fixed(): ByteArray {
    val bytes = toByteArray()
    require(signum() >= 0 && bitLength() <= 256)
    return ByteArray(32).also { bytes.copyInto(it, (32 - bytes.size).coerceAtLeast(0), (bytes.size - 32).coerceAtLeast(0)) }
}
private fun ByteArray.mac(message: ByteArray) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(this@mac, "HmacSHA256"))
    doFinal(message)
}
internal fun ByteArray.derive(salt: ByteArray, label: String): ByteArray =
    salt.mac(this).mac(label.encodeToByteArray() + 1.toByte())

/** Wire keys and signatures are raw X/Y and r/s. Only the platform sees DER. */
internal class SyncKey(val privateKey: PrivateKey, val point: ByteArray) {
    val kid = point.kid()

    fun sign(message: String): String {
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message.encodeToByteArray())
            sign()
        }
        val pair = ASN1Sequence.getInstance(der)
        fun half(i: Int) = ASN1Integer.getInstance(pair.getObjectAt(i)).positiveValue.fixed()
        return (half(0) + half(1)).b64()
    }

    private fun exchange(peer: ByteArray): ByteArray {
        require(peer.size == 65 && peer[0] == 4.toByte())
        val p = curve.curve.decodePoint(peer).normalize()
        require(!p.isInfinity && p.isValid)
        val spec = ECPublicKeySpec(java.security.spec.ECPoint(p.affineXCoord.toBigInteger(), p.affineYCoord.toBigInteger()), params)
        return KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(KeyFactory.getInstance("EC").generatePublic(spec), true)
            generateSecret().also { require(it.size == 32) }
        }
    }

    fun reply(challenge: ByteArray, sealed: JsonObject): JsonObject {
        val epk = sealed.str("epk").raw(65)
        val key = (exchange(epk) + epk + point).derive(challenge, "silo-sync-v1.reply")
        return key.open(sealed.str("nonce").raw(12) + sealed.str("ciphertext").raw(), byteArrayOf()).json()
    }

    fun unwrap(record: ByteArray, epoch: Long, wrapSecret: ByteArray, wrapped: ByteArray): ByteArray {
        require(wrapped.size == 125)
        val epk = wrapped.copyOf(65)
        val key = (exchange(epk) + epk + point + wrapSecret).derive(record, WRAP)
        return key.open(wrapped.copyOfRange(65, 125), aad(WRAP, record, epoch))
    }

    companion object {
        private const val WRAP = "silo-sync-v1.wrap"
        private val curve = CustomNamedCurves.getByName("secp256r1")
        private val params = ECNamedCurveSpec("secp256r1", curve.curve, curve.g, curve.n, curve.h)

        fun fromScalar(scalar: ByteArray): SyncKey {
            val d = BigInteger(1, scalar)
            require(scalar.size == 32 && d.signum() > 0 && d < curve.n)
            val privateKey = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(d, params))
            return SyncKey(privateKey, curve.g.multiply(d).getEncoded(false))
        }

        fun scalar(): ByteArray = generateSequence { random() }.first { BigInteger(1, it) in BigInteger.ONE..<curve.n }

        fun appKey(secret: ByteArray): SyncKey {
            var i = 0
            while (true) {
                val scalar = secret.derive(ByteArray(32), "silo-sync-v1.app-key.sign.${i++}")
                if (BigInteger(1, scalar) in BigInteger.ONE..<curve.n) return fromScalar(scalar)
            }
        }

        fun wrap(record: ByteArray, epoch: Long, secret: ByteArray, recipient: ByteArray, listKey: ByteArray): String {
            val ephemeral = fromScalar(scalar())
            val key = (ephemeral.exchange(recipient) + ephemeral.point + recipient + secret).derive(record, WRAP)
            return (ephemeral.point + key.seal(listKey, aad(WRAP, record, epoch))).b64()
        }
    }
}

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
    if (password == null) return key
    val text = Normalizer.normalize(password, Normalizer.Form.NFC)
    val bytes = text.encodeToByteArray(throwOnInvalidSequence = true)
    require(text.isNotBlank() && bytes.size <= 1024)
    val kdf = PKCS5S2ParametersGenerator(SHA256Digest())
    kdf.init(bytes, "silo-sync-v2.recovery.password\u0000".encodeToByteArray() + record + key, 600000)
    return (kdf.generateDerivedParameters(256) as KeyParameter).key
}
