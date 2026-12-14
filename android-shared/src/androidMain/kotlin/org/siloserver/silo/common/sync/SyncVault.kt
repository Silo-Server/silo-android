package org.siloserver.silo.common.sync

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Serialized by the owning coordinator. The ciphertext and all credentials are excluded from backup. */
internal class SyncVault(context: Context, purpose: String) : RecordVault {
    private val name = "org.siloserver.sync.$purpose"
    private val file = AtomicFile(File(context.noBackupFilesDir, name))
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    @Suppress("DEPRECATION")
    private fun aes(alias: String, authenticated: Boolean = false): SecretKey {
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        if (authenticated) {
            spec.setUserAuthenticationRequired(true)
            if (Build.VERSION.SDK_INT >= 30) {
                spec.setUserAuthenticationParameters(60, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG)
            } else {
                spec.setUserAuthenticationValidityDurationSeconds(60)
            }
        }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(spec.build())
            generateKey()
        }
    }

    private fun lock(alias: String, value: ByteArray, authenticated: Boolean = false): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aes(alias, authenticated))
        cipher.updateAAD(alias.encodeToByteArray())
        return cipher.iv + cipher.doFinal(value)
    }

    private fun unlock(alias: String, bytes: ByteArray, authenticated: Boolean = false): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aes(alias, authenticated), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(alias.encodeToByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    override fun read(): JsonObject {
        val bytes = try { file.readFully() } catch (_: FileNotFoundException) {
            check(!file.baseFile.exists())
            return emptyBody
        }
        return unlock(name, bytes).json()
    }

    override fun write(doc: JsonObject) {
        val encrypted = lock(name, doc.toString().encodeToByteArray())
        val out = file.startWrite()
        try {
            out.write(encrypted)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        check(read() == doc)
    }

    override fun lockAppKey(item: String) = lock("$name.app", item.encodeToByteArray(), true).b64()
    override fun unlockAppKey(sealed: String) = unlock("$name.app", sealed.raw(), true).decodeToString(throwOnInvalidSequence = true)

    override fun signingKey(id: String, create: Boolean): SyncKey = deviceKey("sign", id, create)

    override fun newWrapKey(): JsonObject = buildJsonObject {
        if (Build.VERSION.SDK_INT >= 31) {
            val id = random(16).b64()
            deviceKey("wrap", id, true)
            put("alias", id)
        } else {
            put("sealed", lock("$name.wrap", SyncKey.scalar()).b64())
        }
    }

    override fun wrapKey(info: JsonObject): SyncKey = info.optional("alias")?.let { deviceKey("wrap", it, false) }
        ?: SyncKey.fromScalar(unlock("$name.wrap", info.str("sealed").raw()))

    private fun deviceKey(role: String, id: String, create: Boolean): SyncKey {
        id.raw(16)
        val alias = "$name.$role.$id"
        if (create) {
            check(!keys.containsAlias(alias))
            val purpose = if (role == "sign") {
                KeyProperties.PURPOSE_SIGN
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                KeyProperties.PURPOSE_AGREE_KEY
            } else {
                error("Keystore key agreement requires Android 12")
            }
            val spec = KeyGenParameterSpec.Builder(alias, purpose).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            if (role == "sign") spec.setDigests(KeyProperties.DIGEST_SHA256)
            if (Build.VERSION.SDK_INT >= 28 && role == "sign") {
                try {
                    KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                        initialize(spec.setIsStrongBoxBacked(true).build())
                        generateKeyPair()
                    }
                } catch (_: android.security.keystore.StrongBoxUnavailableException) {
                    spec.setIsStrongBoxBacked(false)
                }
            }
            if (!keys.containsAlias(alias)) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                initialize(spec.build())
                generateKeyPair()
            }
        }
        val public = keys.getCertificate(alias).publicKey as ECPublicKey
        return SyncKey(keys.getKey(alias, null) as PrivateKey, byteArrayOf(4) + public.w.affineX.fixed() + public.w.affineY.fixed())
    }
}

internal interface RecordVault {
    fun signingKey(id: String, create: Boolean = false): SyncKey = error("No device signing key")
    fun read(): JsonObject = error("No saved state")
    fun write(doc: JsonObject)
    fun lockAppKey(item: String): String
    fun unlockAppKey(sealed: String): String = error("Device authentication required")
    fun newWrapKey(): JsonObject
    fun wrapKey(info: JsonObject): SyncKey
}
