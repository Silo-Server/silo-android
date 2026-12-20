package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer

class SyncPasskeysTest {
    private val challenge = random(74).b64()
    private val record = random(16).b64()
    private val id = random().b64()
    private val output = random().b64()
    private val options = emptyBody.set("challenge", challenge).set("rp_id", SyncDefaults.page.substringAfter("://"))

    private inner class Provider(var enabled: Boolean, var selected: String = id) : SyncPasskeys {
        private fun answer(credential: String, extension: JsonObject, response: JsonObject) =
            emptyBody.set("type", "public-key").set("id", credential).set("rawId", credential)
                .with("clientExtensionResults" to emptyBody.with("prf" to extension), "response" to response).toString()

        override suspend fun create(request: String): String {
            val data = request.encodeToByteArray().json()
            assertEquals(record, data.value("user").str("id"))
            assertEquals(JsonPrimitive(-7), data.objects("pubKeyCredParams").single()["alg"])
            assertEquals("required", data.value("authenticatorSelection").str("userVerification"))
            return answer(id, emptyBody.with("enabled" to JsonPrimitive(enabled)),
                emptyBody.set("clientDataJSON", "client").set("attestationObject", "attestation"))
        }

        override suspend fun get(request: String): String {
            val data = request.encodeToByteArray().json()
            assertEquals("silo-sync-v1.prf", data.value("extensions").value("prf").value("eval").str("first").raw().decodeToString())
            if (data.str("challenge") == challenge) assertFalse("allowCredentials" in data)
            else assertEquals(id, data.objects("allowCredentials").single().str("id"))
            return answer(selected, emptyBody.with("results" to emptyBody.set("first", output)),
                emptyBody.set("clientDataJSON", "client").set("authenticatorData", "data")
                    .set("signature", "sig").set("userHandle", record))
        }
    }

    @Test
    fun registrationRequiresPrfForTheSelectedCredentialAndNeverExportsIt() = runBlocking {
        assertFailsWith<IllegalArgumentException> { PasskeyRequest(options.set("rp_id", "wrong.invalid")) }
        val request = PasskeyRequest(options)
        val provider = Provider(false)
        assertFailsWith<SyncPrfUnavailable> { request.register(provider, record, "Silo servers") }
        provider.enabled = true
        provider.selected = random().b64()
        assertFailsWith<IllegalArgumentException> { request.register(provider, record, "Silo servers") }
        provider.selected = id
        val tokenHash = random().b64()
        val registered = request.register(provider, record, "Silo servers")
        val opened = request.open(provider, tokenHash)
        assertEquals(output, registered.withSecret { it.b64() })
        assertEquals(output, opened.withSecret { it.b64() })
        registered.clear()
        opened.clear()
        assertEquals(record, opened.proof.str("user_handle"))
        val pqKey = registered.proof.str("pq_key").raw(SIGNING_COMMITMENT_LENGTH)
        val pqSig = opened.proof.str("pq_sig").raw(SIGNING_SIGNATURE_LENGTH)
        val input = SyncSigningKey.passkeyProofInput(challenge, record, id, tokenHash).encodeToByteArray()
        assertTrue(SyncSigningKey.verify(pqKey, input, pqSig))
        for (proof in listOf(registered.proof, opened.proof)) {
            assertFalse(output in proof.toString())
            assertFalse("clientExtensionResults" in proof)
        }
    }

    private class Vault : RecordVault {
        var state = emptyBody
        override fun write(doc: JsonObject) { state = doc }
        override fun lockAppKey(item: String) = "locked"
        override fun newWrapKey() = emptyBody.set("seed", SyncKemKey.seed().b64())
        override fun wrapKey(info: JsonObject) = SyncKemKey.fromSeed(info.str("seed").raw(KEM_SEED_LENGTH))
    }

    private class Platform : SyncPlatform {
        var saved: String? = null
        val hashes = mutableListOf<String>()
        override suspend fun integrityToken(requestHash: String): String {
            hashes.add(requestHash)
            return "synthetic token"
        }
        override suspend fun backup(item: String) { saved = item }
        override suspend fun transferredItem() = saved
        override suspend fun clearBackup() { saved = null }
    }

    private fun local(): JsonObject {
        val device = random(16).b64()
        return emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", device).with("doc" to initialList(device, "Test", stamp()))
    }

    @Test
    fun lostRegistrationKeepsOnlyLocalProvenanceUntilANewerRecordConfirmsIt() = runBlocking {
        val vault = Vault()
        var uploaded: JsonObject? = null
        val store = SyncStore(vault, SyncTransport { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/options") -> SyncResponse(options.set("record_id", record), 200, null)
                path == "/v1/records" -> SyncResponse(
                    emptyBody.set("record_id", record).set("version", 1).set("key_epoch", 1), 201, null)
                request.method == "GET" -> SyncResponse(emptyBody, 304, null)
                request.method == "PUT" -> {
                    val body = Buffer().apply { request.body!!.writeTo(this) }.readByteArray().json()
                    assertFalse("passkey_attempts" in body)
                    assertEquals(1L, vault.state.value("passkey_attempts").number(id))
                    assertFalse(output in vault.state.toString())
                    uploaded = SyncRecord.open(body.str("sealed_list"), vault.state.str("key").raw(32), record.raw(16), 1)
                    throw java.io.IOException()
                }
                else -> error("Unexpected request")
            }
        }, "Test")
        val created = store.create(local())
        assertFailsWith<java.io.IOException> { store.addPasskey(created, Provider(true), "Test") }
        val unchanged = store.refresh(vault.state)
        assertTrue("passkey_attempts" in unchanged)
        assertFalse("local_passkeys" in unchanged)
        val refused = unchanged.set("version", 2).reconcileWrites()
        assertFalse("passkey_attempts" in refused)
        assertFalse("local_passkeys" in refused)
        val confirmed = unchanged.with("doc" to requireNotNull(uploaded)).set("version", 2).reconcileWrites()
        assertFalse("passkey_attempts" in confirmed)
        assertEquals(listOf(id), confirmed.stringList("local_passkeys"))
    }

    @Test
    fun appTransferRetiresTheOldOpenerEvenAfterAnInterruptedRekey() = runBlocking {
        val platform = Platform()
        val vault = Vault()
        var response = emptyBody.set("record_id", record).set("version", 1).set("key_epoch", 1)
        var interrupt = true
        val transport = SyncTransport { request ->
            val body = request.body?.let { Buffer().apply { it.writeTo(this) }.readByteArray().json() } ?: emptyBody
            val path = request.url.encodedPath
            assertFalse(output in body.toString())
            when {
                path.endsWith("/options") -> SyncResponse(options.set("record_id", record), 200, null)
                path == "/v1/records" -> {
                    assertEquals("synthetic token", body.value("app_check").str("token"))
                    assertEquals("android", body.value("app_check").str("platform"))
                    response = response.set("sealed_list", body.str("sealed_list")).with(
                        "openers" to JsonArray(listOf(body.value("opener"))))
                    SyncResponse(response, 201, null)
                }
                path.endsWith("/open") -> SyncResponse(response, 200, "\"${response.number("version")}\"")
                request.method == "GET" -> SyncResponse(emptyBody, 304, null)
                request.method == "PUT" -> {
                    val version = response.number("version") + 1
                    response = response.set("version", version).set("sealed_list", body.str("sealed_list")).with(
                        "openers" to JsonArray(response.objects("openers") + body.objects("add_openers")))
                    SyncResponse(response, 200, "\"$version\"")
                }
                path.endsWith("/rekey") -> {
                    if (interrupt) throw java.io.IOException()
                    assertEquals(2, body.objects("openers").count { it.str("type") == "app-key" })
                    val epoch = body.number("key_epoch")
                    val skipped = if (epoch == 2L) listOf(emptyBody.set("type", "passkey").set("id", id)) else emptyList()
                    assertEquals(skipped.size, body.objects("openers").count { it.str("type") == "passkey" })
                    val version = response.number("version") + 1
                    response = response.set("version", version).set("key_epoch", epoch)
                        .with("skipped_openers" to JsonArray(skipped))
                    SyncResponse(response, 200, "\"$version\"")
                }
                else -> error("Unexpected request")
            }
        }
        val store = SyncStore(vault, transport, "Test", platform = platform)
        val created = store.create(local())
        val original = requireNotNull(store.transferredKey())
        assertEquals(record, original.record)
        assertEquals("app-key", original.type)
        store.addPasskey(created, Provider(true), "Silo servers")
        store.restorePasskey(local(), Provider(true))
        assertFailsWith<java.io.IOException> { store.restore(local(), original, null) }
        assertTrue("retire_openers" in vault.state)
        interrupt = false
        val restored = store.refresh(vault.state)
        assertFalse("retire_openers" in restored)
        assertEquals(3L, restored.number("epoch"))
        assertTrue("opener_lost" in restored)
        assertTrue(restored.book().objects("openers").none { it.str("type") == "passkey" })
        assertTrue(restored.book().objects("openers").none { it.str("id") == SyncSigningKey.appKey(original.secret(null)).kid })
        assertTrue(platform.saved != original.item)
        assertEquals(listOf(challenge.raw().hash().b64()), platform.hashes)
        store.clearBackup()
        assertEquals(null, platform.saved)
    }
}
