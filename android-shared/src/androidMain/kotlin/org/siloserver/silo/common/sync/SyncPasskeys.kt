package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl

interface SyncPlatform {
    suspend fun integrityToken(requestHash: String): String?
    suspend fun backup(item: String)
    suspend fun transferredItem(): String?
    suspend fun clearBackup()
}

// A provider belongs to the foreground Activity only for the duration of a prompt.
interface SyncPasskeys {
    suspend fun create(request: String): String
    suspend fun get(request: String): String
}

class SyncPrfUnavailable : Exception()
class SyncPasskeyServiceMismatch : IllegalArgumentException()

internal class PasskeyResult(val id: String, val secret: ByteArray, val proof: JsonObject)

internal class PasskeyRequest(options: JsonObject) {
    val challenge = options.str("challenge").also { require(it.raw().size >= 16) }
    private val rp = options.str("rp_id").also {
        if (it != SyncDefaults.page.toHttpUrl().host) throw SyncPasskeyServiceMismatch()
    }
    private val extensions = emptyBody.with("prf" to emptyBody.with("eval" to
        emptyBody.set("first", "silo-sync-v1.prf".encodeToByteArray().b64())))

    private fun JsonObject.credentialId(): String {
        require(str("type") == "public-key")
        val id = str("id")
        require(id == str("rawId") && id.raw().size in 1..1023)
        return id
    }

    private fun JsonObject.prf() = value("clientExtensionResults").value("prf")
    private fun JsonObject.secret() = prf().value("results").optional("first")?.raw(32) ?: throw SyncPrfUnavailable()

    private suspend fun assertion(provider: SyncPasskeys, only: String? = null): JsonObject {
        val request = buildJsonObject {
            put("challenge", if (only == null) challenge else random().b64())
            put("rpId", rp)
            put("userVerification", "required")
            put("extensions", extensions)
            if (only != null) put("allowCredentials", JsonArray(listOf(emptyBody.set("type", "public-key").set("id", only))))
        }
        val answer = provider.get(request.toString()).encodeToByteArray().json()
        if (only != null) require(answer.credentialId() == only)
        return answer
    }

    suspend fun register(provider: SyncPasskeys, record: String, name: String): PasskeyResult {
        record.raw(16)
        val request = buildJsonObject {
            put("challenge", challenge)
            put("rp", emptyBody.set("name", "Silo").set("id", rp))
            put("user", emptyBody.set("id", record).set("name", name).set("displayName", name))
            put("pubKeyCredParams", JsonArray(listOf(emptyBody.set("type", "public-key").set("alg", -7))))
            put("authenticatorSelection", buildJsonObject {
                put("residentKey", "required")
                put("requireResidentKey", true)
                put("userVerification", "required")
            })
            put("extensions", extensions)
        }
        val answer = provider.create(request.toString()).encodeToByteArray().json()
        val id = answer.credentialId()
        val prf = answer.prf()
        if (prf["enabled"] != JsonPrimitive(true)) throw SyncPrfUnavailable()
        val secret = if ("results" in prf) answer.secret() else {
            val assertion = assertion(provider, id)
            require(assertion.value("response").str("userHandle") == record)
            assertion.secret()
        }
        val response = answer.value("response")
        val proof = emptyBody.set("challenge", challenge).set("client_data_json", response.str("clientDataJSON"))
            .set("attestation_object", response.str("attestationObject"))
        return PasskeyResult(id, secret, proof)
    }

    suspend fun open(provider: SyncPasskeys): PasskeyResult {
        val answer = assertion(provider)
        val id = answer.credentialId()
        val response = answer.value("response")
        // Construct the wire proof from the allowlist. Extension results contain the box key material.
        val proof = buildJsonObject {
            put("type", "passkey")
            put("credential_id", id)
            put("client_data_json", response.str("clientDataJSON"))
            put("authenticator_data", response.str("authenticatorData"))
            put("signature", response.str("signature"))
            put("user_handle", response.str("userHandle").also { it.raw(16) })
        }
        return PasskeyResult(id, answer.secret(), proof)
    }
}

suspend fun PhoneSync.addPasskey(provider: SyncPasskeys, name: String) = run {
    store.addPasskey(it, provider, name)
}

suspend fun PhoneSync.openPasskey(provider: SyncPasskeys, selected: Set<SyncAccount>? = null) = run {
    store.restorePasskey(it, provider, selected)
    introduceAccounts(vault.read())
    Unit
}

suspend fun PhoneSync.hasTransferredKey() = store.transferredKey() != null

suspend fun PhoneSync.openTransferredKey(selected: Set<SyncAccount>? = null) = run {
    introduceAccounts(store.restore(it, requireNotNull(store.transferredKey()), null, selected))
    Unit
}
