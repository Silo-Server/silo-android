package org.siloserver.silo.common.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

class SyncBackupRestoreTest {
    private val store = "https://store.example.org"
    private val record = random(16).b64()
    private val id = random().b64()
    private val options = emptyBody.set("challenge", random().b64()).set("rp_id", SyncDefaults.page.substringAfter("://"))

    @Test
    fun onlyRecoveryKitsCanBeScannedOrPasted() {
        for (protected in listOf(false, true)) {
            val item = SyncKit.create(store, record, protected = protected).item
            assertTrue(isSyncRecoveryKit("  $item\n"))
            val parsed = SyncKit.parseRecovery(item)
            assertEquals(store, parsed.store)
            assertEquals(record, parsed.record)
            assertFailsWith<IllegalArgumentException> { parsed.secret(if (protected) null else "unexpected") }
            assertFalse(isSyncRecoveryKit(item.replace(record, "bad")))
        }
        val transfer = SyncKit.create(store, record, app = true).item
        assertEquals("app-key", SyncKit.parse(transfer).type)
        assertFalse(isSyncRecoveryKit(transfer))
        assertFailsWith<IllegalArgumentException> { SyncKit.parseRecovery(transfer) }
    }

    private inner class Provider(val handle: String, val supportsPrf: Boolean) : SyncPasskeys {
        private val credential = emptyBody.set("type", "public-key").set("id", id).set("rawId", id)

        override suspend fun create(request: String) = credential.with(
            "clientExtensionResults" to emptyBody.with("prf" to emptyBody.with("enabled" to JsonPrimitive(true))),
            "response" to emptyBody.set("clientDataJSON", "client").set("attestationObject", "attestation"),
        ).toString()

        override suspend fun get(request: String): String {
            val answer = credential.with("response" to emptyBody.set("userHandle", handle)
                .set("clientDataJSON", "client").set("signature", "signature").set("authenticatorData", "auth"))
            if (!supportsPrf) return answer.toString()
            val prf = emptyBody.with("results" to emptyBody.set("first", random().b64()))
            return answer.with("clientExtensionResults" to emptyBody.with("prf" to prf)).toString()
        }
    }

    @Test
    fun followUpAssertionMustMatchTheRecordBeforeOfferingFallback() = runBlocking {
        val request = PasskeyRequest(options)
        for (supportsPrf in listOf(false, true)) {
            assertFailsWith<IllegalArgumentException> {
                request.register(Provider(random(16).b64(), supportsPrf), record, "Sync")
            }
        }
        val unsupported = Provider(record, false)
        assertFailsWith<SyncPrfUnavailable> { request.register(unsupported, record, "Sync") }
        assertFailsWith<SyncPrfUnavailable> { request.open(unsupported, random(32).b64()) }
        assertFailsWith<IllegalArgumentException> { request.open(Provider(random(15).b64(), false), random(32).b64()) }
        assertFailsWith<SyncPasskeyServiceMismatch> { PasskeyRequest(options.set("rp_id", "wrong.example.org")) }
        Unit
    }
}
