package org.siloserver.silo.common.sync

import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import okio.Buffer
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.signers.MLDSASigner

/**
 * Synthetic vectors/v2 from silo-sync 373b834. The fixture keeps the introduce, enroll, redeem,
 * sign-in and profile-set with edits_seen cases, all eight
 * record-open cases from list.json, and the persistent key case from recovery.json.
 */
class SyncDeviceInteropTest {
    private val vectors = GZIPInputStream(checkNotNull(javaClass.getResourceAsStream("/silo-sync/v2/android-interop.json.gz")))
        .use { it.readBytes().json() }

    @Test
    fun signaturesBindTheTransmittedPayloadToThePublishedSigningKeys() {
        val cases = vectors.objects("messages")
        assertEquals(setOf("introduce", "enroll", "redeem", "sign-in", "profile-set"), cases.map { it.str("purpose") }.toSet())
        for (v in cases) {
            val purpose = v.str("purpose")
            val expected = v.value("envelope")
            val payload = v.str("payload_json").encodeToByteArray().json()
            val challenge = emptyBody.set("server_id", v.str("server_id")).set("server_time", payload.number("iat"))
                .set("challenge", payload.str("challenge"))
            val fields = JsonObject(payload - setOf("purpose", "server_id", "iat", "exp", "challenge"))
            val signer = SyncSigningKey.fromSeed(v.str("signer_private_key").raw(32))
            val device = v.optional("device_private_key")?.let { SyncSigningKey.fromSeed(it.raw(32)) }
            val actual = try {
                signSyncEnvelope(purpose, challenge, fields, signer, device)
            } finally {
                signer.destroy()
                device?.destroy()
            }
            assertEquals(expected.keys, actual.keys, purpose)
            assertEquals(expected.str("kid"), actual.str("kid"), purpose)
            assertEquals(payload, actual.str("payload").raw().json(), purpose)
            // The client can reorder JSON fields and must use fresh signing randomness.
            val message = "silo-sync-v2.$purpose.${actual.str("payload")}".encodeToByteArray()
            fun checkSignature(field: String) {
                val publishedKey = expected.str(field).raw(3732).copyOf(1312)
                val signature = actual.str(field).raw(3732)
                assertContentEquals(publishedKey, signature.copyOf(1312), purpose)
                val verifier = MLDSASigner()
                verifier.init(false, MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_44, publishedKey))
                verifier.update(message, 0, message.size)
                assertTrue(verifier.verifySignature(signature.copyOfRange(1312, 3732)), "$purpose $field")
            }
            checkSignature("sig")
            if (device != null) checkSignature("device_sig")
        }
    }

    // Record vectors give the plaintext, nonce and digest instead of repeating the 64 KiB ciphertext.
    private fun record(v: JsonObject): JsonObject {
        val record = v.value("record")
        val construction = v.value("sealed_list")
        val text = construction.str("list_json").encodeToByteArray()
        val padded = ByteBuffer.allocate(65_508).putInt(text.size).put(text).array()
        val context = aad("silo-sync-v1.list", record.str("record_id").raw(16), record.number("key_epoch"))
        val bytes = construction.str("list_key").raw(32).seal(padded, context, construction.str("nonce").raw(12))
        assertEquals(construction.str("sha256"), bytes.hash().b64(), v.str("name"))
        return record.set("sealed_list", bytes.b64())
    }

    @Test
    fun passkeyAndRecoveryOpenersMustMatchTheAuthenticatedList() {
        val cases = vectors.objects("records").filter { "opener" in it }
        assertEquals(5, cases.size)
        for (v in cases) {
            val response = record(v)
            val opener = v.value("opener")
            val secret = opener.str("secret").raw(32)
            fun open() = OpenedList.open(response, response.str("record_id"), opener.str("type"), opener.str("id"), secret)
            if (v["valid"] == JsonPrimitive(false)) {
                when (v.str("error")) {
                    "opener_not_in_list" -> assertFailsWith<NoSuchElementException>(v.str("name")) { open() }
                    "opener_key_differs", "wrap_secret_differs" -> assertFailsWith<IllegalArgumentException>(v.str("name")) { open() }
                    else -> error(v.str("name"))
                }
                continue
            }
            val opened = open()
            val expected = v.value("out")
            assertEquals(expected.str("list_key"), opened.listKey.b64())
            assertEquals(expected.number("key_epoch"), opened.epoch)
            assertEquals(expected.str("wrap_secret"), opened.wrapSecret.b64())
            assertEquals(expected.number("list_version"), opened.doc.number("version"))
            assertEquals(v.value("sealed_list").str("list_json"), opened.doc.canonical())
        }
    }

    private class Vault : RecordVault {
        var saved: JsonObject? = null
        override fun read() = saved ?: emptyBody
        override fun write(doc: JsonObject) { saved = doc }
        override fun wrapKey(info: JsonObject) = SyncKemKey.fromSeed(info.str("wrapping_private_key").raw(64))
    }

    private val stale get() = vectors.objects("records").single { it.value("out").optional("status") == "stale" }

    private fun deviceState(v: JsonObject): JsonObject {
        val response = v.value("record")
        val device = v.value("device")
        val doc = v.value("sealed_list").str("list_json").encodeToByteArray().json()
        // The vector generator uses bytesFor("record engine phone token", 32).
        val token = "silo-sync vectors record engine phone token 0".encodeToByteArray().hash()
        assertEquals(doc.publicDevice("phone").str("token_hash"), token.hash().b64())
        return emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", "phone")
            .set("token", token.b64()).set("store", "https://store.example.org")
            .set("record", response.str("record_id")).set("version", response.number("version") - 1)
            .set("epoch", device.number("highest_epoch")).set("key", v.value("sealed_list").str("list_key"))
            .with("doc" to doc.set("version", device.number("highest_version")), "wrap" to device)
    }

    private fun JsonObject.response() = SyncResponse(this, 200, "\"${number("version")}\"")
    private fun Request.jsonBody() = Buffer().apply { checkNotNull(body).writeTo(this) }.readByteArray().json()
    private fun JsonObject.decrypted(state: JsonObject) = SyncRecord.open(str("sealed_list"), state.str("key").raw(32),
        state.str("record").raw(16), state.number("epoch"))

    @Test
    fun deviceRefreshOpensThePublishedWrapRepairsStaleAndRefusesOlderEpochs() = runBlocking {
        val cases = vectors.objects("records").filter { "device" in it }
        assertEquals(3, cases.size)
        for (v in cases) {
            val response = record(v)
            val local = deviceState(v)
            val repair = v.value("out").optional("status") == "stale"
            val vault = Vault()
            val methods = mutableListOf<String>()
            val store = SyncStore(vault, SyncTransport { request ->
                methods += request.method
                assertTrue(local.str("token") == request.header("Sync-Device-Token"))
                if (request.method == "GET") response.response() else {
                    assertTrue(repair)
                    assertEquals("\"30\"", request.header("If-Match"))
                    assertEquals(null, vault.saved)
                    val uploaded = request.jsonBody().decrypted(local)
                    assertEquals(13L, uploaded.number("version"))
                    assertEquals(local.book(), uploaded)
                    emptyBody.set("version", 31).response()
                }
            }, "Phone")
            if (v.optional("error") == "epoch_lower") {
                assertFailsWith<IllegalArgumentException> { store.refresh(local) }
                assertEquals(null, vault.saved)
            } else {
                val saved = store.refresh(local)
                assertEquals(v.value("out").str("list_key"), saved.str("key"))
                assertEquals(local.book(), saved.book())
                assertEquals(if (repair) 31L else 30L, saved.number("version"))
                assertEquals(saved, vault.saved)
            }
            assertEquals(if (repair) listOf("GET", "PUT") else listOf("GET"), methods)
        }
    }

    @Test
    fun interruptedRegistrationWithAnExplicitNullCopyCanStartOver() = runBlocking {
        val record = record(stale).with("device_wrapped" to JsonNull)
        val vault = Vault()
        val clean = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", "phone")
            .with("doc" to initialList("phone", "Phone", stamp()))
        val store = SyncStore(vault, SyncTransport { request ->
            assertEquals("GET", request.method)
            record.response()
        }, "Phone")
        val recovered = store.refresh(clean.with("creating" to deviceState(stale)))
        assertEquals(clean, recovered)
        assertEquals(clean, vault.saved)
    }

    @Test
    fun mergePreservesLocalChangesAcrossEqualVersionsAndNewKeyEpochs() = runBlocking {
        val remote = record(stale)
        val local = deviceState(stale)
        val incoming = remote.decrypted(local)
        for (sameEpoch in listOf(true, false)) {
            val mine = local.book().set("local_field", "preserved")
            val prior = if (sameEpoch) {
                local.with("doc" to mine.set("version", incoming.number("version")))
            } else {
                local.set("epoch", local.number("epoch") - 1).set("key", random().b64()).with("doc" to mine)
            }
            val methods = mutableListOf<String>()
            val store = SyncStore(Vault(), SyncTransport { request ->
                methods += request.method
                if (request.method == "GET") remote.response() else {
                    assertEquals("preserved", request.jsonBody().decrypted(local).str("local_field"))
                    emptyBody.set("version", 31).response()
                }
            }, "Phone")
            val refreshed = store.refresh(prior)
            assertEquals("preserved", refreshed.book().str("local_field"))
            assertEquals(local.number("epoch"), refreshed.number("epoch"))
            assertEquals(listOf("GET", "PUT"), methods)
        }
    }

    @Test
    fun staleRepairMergesAgainAfterConflictAndRetainsQueuedEdits() = runBlocking {
        val remote = record(stale)
        val state = deviceState(stale)
        val tv = emptyBody.set("kind", "tv").set("id", "queued")
        val mine = state.book().dropRow("devices", "tv").replaceRow("devices", tv.set("id", "local"))
        val local = state.with("doc" to mine).queue(emptyBody.set("type", "tv").with("device" to tv))
        val peer = remote.decrypted(local).replaceRow("devices", tv.set("id", "peer")).set("version", 15)
        val newer = remote.set("version", 31).set("sealed_list",
            SyncRecord.seal(peer, local.str("key").raw(32), local.str("record").raw(16), 2))
        val vault = Vault()
        val methods = mutableListOf<String>()
        val store = SyncStore(vault, SyncTransport { request ->
            methods += request.method
            assertEquals(null, vault.saved)
            when (methods.size) {
                1 -> remote.response()
                2 -> {
                    assertEquals("\"30\"", request.header("If-Match"))
                    throw SyncProblem(412, "version_mismatch", null)
                }
                3 -> {
                    assertEquals(null, request.header("If-None-Match"))
                    newer.response()
                }
                4 -> {
                    assertEquals("\"31\"", request.header("If-Match"))
                    val doc = request.jsonBody().decrypted(local)
                    assertEquals(setOf("phone", "tv", "local", "queued", "peer"), doc.objects("devices").map { it.str("id") }.toSet())
                    assertTrue(doc.number("version") > 15)
                    emptyBody.set("version", 32).response()
                }
                else -> error("Unexpected request")
            }
        }, "Phone")
        val saved = store.refresh(local)
        assertEquals(listOf("GET", "PUT", "GET", "PUT"), methods)
        assertEquals(saved, vault.saved)
        assertEquals(32L, saved.number("version"))
        assertTrue(saved.rows("edits").isEmpty())
    }

    @Test
    fun staleRepairRekeysBeforePublishingAnOpenerRemoval() = runBlocking {
        val remote = record(stale)
        val base = deviceState(stale)
        val doc = base.book()
        val opener = doc.objects("openers").single { it.str("type") == "passkey" }
        val removed = emptyBody.set("id", opener.openerKey()).set("at", opener.str("added_at"))
        val job = emptyBody.set("id", "tv").set("join", doc.publicDevice("tv").str("added_at")).set("at", stamp())
        val local = base.with("doc" to doc.dropRow("openers", opener.str("id"))
            .with("removed" to doc.value("removed").replaceRow("openers", removed))).replaceRow("device_removals", job)
        val vault = Vault()
        val methods = mutableListOf<String>()
        var upload = emptyBody
        val store = SyncStore(vault, SyncTransport { request ->
            methods += request.method
            if (request.method == "GET") remote.response() else {
                assertEquals("/v1/records/${local.str("record")}/rekey", request.url.encodedPath)
                assertEquals("\"30\"", request.header("If-Match"))
                upload = request.jsonBody()
                assertEquals(3L, upload.number("key_epoch"))
                assertEquals(listOf("recovery"), upload.objects("openers").map { it.str("type") })
                emptyBody.set("version", 31).set("key_epoch", 3).response()
            }
        }, "Phone")
        val saved = store.refresh(local)
        assertEquals(listOf("GET", "POST"), methods)
        assertTrue(saved.str("key") != local.str("key"))
        assertEquals(3L, saved.number("epoch"))
        val uploaded = upload.decrypted(saved)
        assertEquals(removed, uploaded.value("removed").member("openers", opener.openerKey()))
        assertEquals(null, uploaded.member("devices", "tv"))
        assertTrue(uploaded.value("removed").member("devices", "tv") != null)
        assertTrue(saved.rows("device_removals").isEmpty())
        assertEquals(saved, vault.saved)
    }

    @Test
    fun staleRepairRequiresTheOriginalDeviceAndListKey() = runBlocking {
        val remote = record(stale)
        val local = deviceState(stale)
        val withoutPhone = remote.decrypted(local).dropRow("devices", "phone")
        val revoked = remote.set("sealed_list",
            SyncRecord.seal(withoutPhone, local.str("key").raw(32), local.str("record").raw(16), 2))
        for ((state, response) in listOf(local to revoked, local.set("token", random().b64()) to remote,
            local.set("key", random().b64()) to remote)) {
            val vault = Vault()
            val store = SyncStore(vault, SyncTransport { request ->
                assertEquals("GET", request.method)
                response.response()
            }, "Phone")
            assertFailsWith<IllegalArgumentException> { store.refresh(state) }
            assertEquals(null, vault.saved)
        }
    }

    @Test
    fun missingRecordStopsRepairEvenAfterConflict() = runBlocking {
        val remote = record(stale)
        val local = deviceState(stale)
        for (expected in listOf(listOf("GET"), listOf("GET", "PUT"), listOf("GET", "PUT", "GET"))) {
            val vault = Vault()
            val methods = mutableListOf<String>()
            val store = SyncStore(vault, SyncTransport { request ->
                methods += request.method
                when {
                    methods.size == expected.size -> throw SyncProblem(404, "not_found", null)
                    methods.size == 1 -> remote.response()
                    methods.size == 2 -> throw SyncProblem(412, "version_mismatch", null)
                    else -> error("Unexpected replay")
                }
            }, "Phone")
            assertEquals(404, assertFailsWith<SyncProblem> { store.refresh(local) }.status)
            assertEquals(expected, methods)
            assertEquals(local.set("unavailable", 1), vault.saved)
        }
    }

    @Test
    fun interruptedRecoveryCanRetryWithTheSameKit() = runBlocking {
        val v = vectors.value("recovery")
        val kit = SyncKit.parseRecovery(v.str("item"))
        val local = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", "phone")
            .with("doc" to initialList("phone", "Phone", stamp()))
        val vault = Vault()
        var calls = 0
        val store = SyncStore(vault, SyncTransport { request ->
            calls++
            assertTrue(request.header("Sync-Recovery-Token") == v.str("recovery_token"), "Unexpected token at attempt $calls")
            throw IOException("Offline")
        }, "Phone", kit.store)
        repeat(2) { assertFailsWith<IOException> { store.restore(local, kit, null) } }
        assertEquals(2, calls)
        assertEquals(null, vault.saved)
    }
}
