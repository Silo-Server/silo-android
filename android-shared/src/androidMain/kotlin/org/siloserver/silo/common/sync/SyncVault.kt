package org.siloserver.silo.common.sync

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val PHONE_VAULT_VERSION = 2L

/**
 * True only for an unversioned legacy stub created before Sync was ever used:
 * exactly `id` and `doc`, where `doc` is a valid empty format-1 version-1 initial list
 * holding only this device with no keys, servers, openers, apps, profiles or tombstones.
 */
internal fun JsonObject.isEmptyLegacyPhoneStub(): Boolean {
    if (keys != setOf("id", "doc")) return false
    val id = optional("id")?.takeIf { runCatching { it.raw(16) }.isSuccess } ?: return false
    val doc = this["doc"] as? JsonObject ?: return false
    if (runCatching { doc.validateList() }.isFailure) return false
    if (doc.number("format") != 1L || doc.number("version") != 1L) return false
    if (runCatching { doc.str("wrap_secret").raw(32) }.isFailure) return false
    if (doc.rows("servers").isNotEmpty() || doc.rows("apps").isNotEmpty() || doc.rows("openers").isNotEmpty()) return false
    val profiles = doc.value("profiles")
    if (profiles.number("version") != 0L || profiles.rows("items").isNotEmpty() || "main" in profiles || "order" in profiles) {
        return false
    }
    val removed = doc.value("removed")
    if (listOf("servers", "accounts", "devices", "profiles", "apps", "openers").any { removed.rows(it).isNotEmpty() }) {
        return false
    }
    val devices = doc.rows("devices")
    if (devices.size != 1) return false
    val own = devices.single()
    if (own.str("id") != id || own.rows("keys").isNotEmpty()) return false
    val forbidden = setOf("wrap_key", "token_hash", "inbox", "past_keys", "tv_bindings", "tv_device_ids", "servers", "past_reader_token_hashes")
    return forbidden.none { it in own }
}

/**
 * Strict version check for persisted phone Sync vaults.
 * An empty unversioned legacy stub is upgraded in memory (preserving its generated id and wrap_secret).
 * Any valuable unversioned v1 vault or unknown future version fails closed without modifying stored state.
 */
internal fun JsonObject.requireSupportedPhoneVault(): JsonObject {
    if (isEmpty()) return this
    if ("vault_version" !in this) {
        if (isEmptyLegacyPhoneStub()) return set("vault_version", PHONE_VAULT_VERSION)
        throw UnsupportedVaultFormat()
    }
    val version = this["vault_version"]?.jsonPrimitive?.takeIf { !it.isString }?.let {
        runCatching { it.whole() }.getOrNull()
    }
    if (version != PHONE_VAULT_VERSION) throw UnsupportedVaultFormat()
    if ("wrap" in this && "alias" in value("wrap")) throw UnsupportedVaultFormat()
    return this
}

/**
 * Guard for phone vault states coming from any RecordVault (including in-memory vaults).
 * Fails closed on explicit unsupported versions, unversioned synced/enrolled v1 state, or v1 keys.
 */
internal fun JsonObject.checkPhoneVaultState(): JsonObject {
    if (isEmpty()) return this
    if ("vault_version" in this) return requireSupportedPhoneVault()
    if (isEmptyLegacyPhoneStub()) return set("vault_version", PHONE_VAULT_VERSION)
    if ("record" in this || "creating" in this || "wrap" in this || "app_key" in this ||
        "pending_delete" in this || "pending_recovery" in this || "accounts" in this
    ) {
        throw UnsupportedVaultFormat()
    }
    if ("doc" in this) {
        val doc = value("doc")
        for (device in doc.rows("devices")) {
            val wrapKey = device.optional("wrap_key") ?: continue
            val raw = runCatching { wrapKey.raw(KEM_PUBLIC_KEY_LENGTH) }.getOrNull()
            if (raw == null || !SyncKemKey.isValidPublicKey(raw)) throw UnsupportedVaultFormat()
        }
        for (opener in doc.rows("openers")) {
            val publicKey = opener.optional("public_key") ?: continue
            val raw = runCatching { publicKey.raw(KEM_PUBLIC_KEY_LENGTH) }.getOrNull()
            if (raw == null || !SyncKemKey.isValidPublicKey(raw)) throw UnsupportedVaultFormat()
        }
        for (server in doc.rows("servers")) {
            for (account in server.rows("accounts")) {
                val pub = account.optional("person_public_key") ?: continue
                if (runCatching { pub.raw(SIGNING_COMMITMENT_LENGTH) }.isFailure) throw UnsupportedVaultFormat()
            }
        }
    }
    return this
}

/** Serialized by the owning coordinator. The ciphertext and all credentials are excluded from backup. */
internal class SyncVault(context: Context, purpose: String) : RecordVault {
    private val phone = purpose == "phone"
    private val name = "org.siloserver.sync.$purpose"
    private val dir = context.noBackupFilesDir
    private val file = AtomicFile(File(dir, name))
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

    private fun lock(alias: String, value: ByteArray, authenticated: Boolean = false, aad: String = alias): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aes(alias, authenticated))
        cipher.updateAAD(aad.encodeToByteArray())
        return cipher.iv + cipher.doFinal(value)
    }

    private fun unlock(alias: String, bytes: ByteArray, authenticated: Boolean = false, aad: String = alias): ByteArray {
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, aes(alias, authenticated), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad.encodeToByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    private fun writeAtomic(target: AtomicFile, bytes: ByteArray) {
        val out = target.startWrite()
        try {
            out.write(bytes)
            target.finishWrite(out)
        } catch (e: Exception) {
            target.failWrite(out)
            throw e
        }
    }

    private fun readRaw(): JsonObject {
        val bytes = try { file.readFully() } catch (_: FileNotFoundException) {
            check(!file.baseFile.exists())
            return emptyBody
        }
        val plain = unlock(name, bytes)
        return try {
            plain.json()
        } finally {
            plain.fill(0)
        }
    }

    override fun read(): JsonObject {
        val doc = readRaw()
        return if (phone) doc.requireSupportedPhoneVault() else doc
    }

    override fun write(doc: JsonObject) {
        val payload = if (phone) {
            if (file.baseFile.exists()) readRaw().requireSupportedPhoneVault()
            if ("vault_version" in doc) doc.requireSupportedPhoneVault()
            else doc.set("vault_version", PHONE_VAULT_VERSION)
        } else {
            doc
        }
        val plain = payload.toString().encodeToByteArray()
        val encrypted = try {
            lock(name, plain)
        } finally {
            plain.fill(0)
        }
        writeAtomic(file, encrypted)
        check(read() == payload)
    }

    override fun lockAppKey(item: String): String {
        val plain = item.encodeToByteArray()
        return try {
            lock("$name.app", plain, true).b64()
        } finally {
            plain.fill(0)
        }
    }

    override fun unlockAppKey(sealed: String): String {
        val plain = unlock("$name.app", sealed.raw(), true)
        return try {
            plain.decodeToString(throwOnInvalidSequence = true)
        } finally {
            plain.fill(0)
        }
    }

    /** Device ML-DSA-44 signing seed sealed under AndroidKeyStore AES-256-GCM in noBackupFilesDir. */
    override fun signingKey(id: String, create: Boolean): SyncSigningKey {
        id.raw(16)
        val aad = "$name.sign.$id"
        val keyFile = AtomicFile(File(dir, aad))
        if (create) {
            check(!keyFile.baseFile.exists())
            val seed = SyncSigningKey.seed()
            return try {
                val sealed = lock("$name.sign", seed, aad = aad)
                writeAtomic(keyFile, sealed)
                val verified = unlock("$name.sign", keyFile.readFully(), aad = aad)
                try {
                    check(verified.contentEquals(seed))
                } finally {
                    verified.fill(0)
                }
                SyncSigningKey.fromSeed(seed)
            } finally {
                seed.fill(0)
            }
        }
        if (!keyFile.baseFile.exists() && keys.containsAlias(aad)) {
            throw UnsupportedVaultFormat()
        }
        val seed = unlock("$name.sign", keyFile.readFully(), aad = aad)
        return try {
            if (seed.size != SIGNING_SEED_LENGTH) throw UnsupportedVaultFormat()
            SyncSigningKey.fromSeed(seed)
        } finally {
            seed.fill(0)
        }
    }

    /** Device ML-KEM-768 wrapping seed sealed under AndroidKeyStore AES-256-GCM. */
    override fun newWrapKey(): JsonObject = buildJsonObject {
        val seed = SyncKemKey.seed()
        try {
            put("sealed", lock("$name.wrap", seed).b64())
        } finally {
            seed.fill(0)
        }
    }

    override fun wrapKey(info: JsonObject): SyncKemKey {
        if ("alias" in info) throw UnsupportedVaultFormat()
        val seed = unlock("$name.wrap", info.str("sealed").raw())
        return try {
            if (seed.size != KEM_SEED_LENGTH) throw UnsupportedVaultFormat()
            SyncKemKey.fromSeed(seed)
        } finally {
            seed.fill(0)
        }
    }
}

internal interface RecordVault {
    fun read(): JsonObject = emptyBody
    fun write(doc: JsonObject)
    fun signingKey(id: String, create: Boolean = false): SyncSigningKey = error("No device signing key")
    fun lockAppKey(item: String): String = error("No app key lock")
    fun unlockAppKey(sealed: String): String = error("No app key lock")
    fun newWrapKey(): JsonObject = emptyBody
    fun wrapKey(info: JsonObject): SyncKemKey
}
