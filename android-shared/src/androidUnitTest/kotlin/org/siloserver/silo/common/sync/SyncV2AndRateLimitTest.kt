package org.siloserver.silo.common.sync

import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Buffer
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.signers.MLDSASigner

class SyncV2AndRateLimitTest {
    private val fixtures = checkNotNull(javaClass.getResourceAsStream("/silo-sync/fixtures.json")).use { it.readBytes().json() }

    private fun deterministicMldsa(seed: ByteArray, message: ByteArray): ByteArray {
        val params = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_44, seed)
        val vk = params.publicKey
        val signer = MLDSASigner()
        signer.init(true, params)
        signer.update(message, 0, message.size)
        return vk + signer.generateSignature()
    }

    private fun adminRecordDoc(
        deviceId: String,
        serverId: String,
        accountId: String,
        personSeed: ByteArray,
        credId: String,
        role: String = "admin",
        serverAddedAt: String = "2026-11-25T03:50:00.000Z",
        accountAddedAt: String = "2026-11-25T03:50:00.000Z",
    ): JsonObject {
        val kemPub = SyncKemKey.fromSeed(SyncKemKey.seed()).publicKey.b64()
        val personPub = SyncSigningKey.fromSeed(personSeed).publicKey.b64()
        val account = emptyBody.set("account_id", accountId).set("name", "admin").set("role", role)
            .set("added_at", accountAddedAt).set("person_key", personSeed.b64())
            .set("person_public_key", personPub)
        val server = emptyBody.set("server_id", serverId).set("name", "Silo").set("sign_in", "key")
            .set("added_at", serverAddedAt)
            .with(
                "addresses" to JsonArray(listOf(emptyBody.set("url", "https://media.example.com").set("seen_at", serverAddedAt))),
                "accounts" to JsonArray(listOf(account)),
            )
        val opener = emptyBody.set("type", "passkey").set("id", credId)
            .set("public_key", kemPub).set("added_at", serverAddedAt)
        return initialList(deviceId, "Phone", serverAddedAt).with(
            "servers" to JsonArray(listOf(server)),
            "openers" to JsonArray(listOf(opener)),
        )
    }

    @Test
    fun destroyingTemporarySignerPreservesEnrollmentSeed() {
        val seed = SyncSigningKey.seed()
        val original = seed.copyOf()
        val temporary = SyncSigningKey.fromSeed(seed)
        val kid = try { temporary.kid } finally { temporary.destroy() }

        assertTrue(seed.contentEquals(original), "Temporary signer cleared the enrollment seed")
        val enrolled = SyncSigningKey.fromSeed(seed)
        try {
            assertEquals(kid, enrolled.kid)
        } finally {
            enrolled.destroy()
            seed.fill(0)
            original.fill(0)
        }
    }

    @Test
    fun keysAndStoreProofVectorsMatchPublishedV2Spec() {
        for (v in fixtures.objects("keys")) {
            when (v.str("type")) {
                "key" -> {
                    val key = SyncSigningKey.fromSeed(v.str("private_key").raw(SIGNING_SEED_LENGTH))
                    try {
                        assertEquals(v.str("public_key"), key.publicKey.b64())
                        assertEquals(v.str("kid"), key.kid)
                        val msg = "hedged-check-${v.str("name")}".encodeToByteArray()
                        val sig = key.sign(msg)
                        assertEquals(SIGNING_SIGNATURE_LENGTH, sig.size)
                        assertTrue(SyncSigningKey.verify(key.publicKey, msg, sig))
                    } finally {
                        key.destroy()
                    }
                }
                "token-hash" -> assertEquals(v.str("token_hash"), v.str("token").raw(32).hash().b64())
                "public-key" -> assertFails(v.str("name")) { v.str("public_key").raw(SIGNING_COMMITMENT_LENGTH) }
            }
        }

        for (v in fixtures.objects("store_proofs")) {
            when (v.str("type")) {
                "store-proof" -> {
                    val appKey = SyncSigningKey.appKey(v.str("app_secret").raw(32))
                    try {
                        assertEquals(v.str("public_key"), appKey.publicKey.b64())
                        assertEquals(v.str("kid"), appKey.kid)
                        val input = v.str("signing_input").encodeToByteArray()
                        val det = deterministicMldsa(v.str("seed").raw(SIGNING_SEED_LENGTH), input)
                        assertEquals(v.str("sig"), det.b64())
                        assertTrue(SyncSigningKey.verify(appKey.publicKey, input, v.str("sig").raw(SIGNING_SIGNATURE_LENGTH)))
                        assertTrue(SyncSigningKey.verify(appKey.publicKey, input, appKey.sign(input)))
                    } finally {
                        appKey.destroy()
                    }
                }
                "passkey-proof" -> {
                    val prf = v.str("prf").raw(32)
                    val recordId = v.str("record_id")
                    val pqKey = SyncSigningKey.passkeyCommitment(prf, recordId.raw(16))
                    assertEquals(v.str("pq_key"), pqKey)
                    val input = SyncSigningKey.passkeyProofInput(
                        v.str("challenge"), recordId, v.str("credential_id"), v.str("token_hash"),
                    )
                    assertEquals(v.str("signing_input"), input)
                    val pqSig = SyncSigningKey.signPasskeyOpen(
                        prf, v.str("challenge"), recordId, v.str("credential_id"), v.str("token_hash"),
                    )
                    assertTrue(SyncSigningKey.verify(pqKey.raw(SIGNING_COMMITMENT_LENGTH), input.encodeToByteArray(), pqSig.raw(SIGNING_SIGNATURE_LENGTH)))
                    assertTrue(SyncSigningKey.verify(pqKey.raw(SIGNING_COMMITMENT_LENGTH), input.encodeToByteArray(), v.str("pq_sig").raw(SIGNING_SIGNATURE_LENGTH)))
                }
            }
        }
    }

    @Test
    fun passkeyApprovalVectorsMembershipScopingAndMonotonicDeadlineMatchV2Spec() {
        val personSeed = fixtures.objects("keys").first().str("private_key").raw(SIGNING_SEED_LENGTH)
        for (v in fixtures.objects("passkey_approval")) {
            val serverId = v.str("server_id")
            val accountId = v.str("account_id")
            val personKeyId = v.str("person_key_id")
            val credId = v.str("credential_id")
            val prf = v.str("prf").raw(32)
            val recordId = v.str("record_id").raw(16)
            assertEquals(v.str("tag"), passkeyApprovalTag(serverId, accountId, personKeyId, credId))
            val binding = passkeyApprovalBinding(serverId, accountId, personKeyId, credId, prf, recordId)
            assertEquals(v.str("key"), binding.str("key"))
            assertEquals(v.str("tag"), binding.str("tag"))
            val input = passkeyApprovalInput(
                v.str("purpose"), serverId, accountId, personKeyId,
                v.str("device_key"), v.str("challenge"), v.str("reply_key"),
            )
            assertEquals(v.str("input"), input)
            val valid = v.getValue("valid").jsonPrimitive.boolean
            val sigBytes = v.str("sig").raw(SIGNING_SIGNATURE_LENGTH)
            assertEquals(valid, SyncSigningKey.verify(v.str("key").raw(SIGNING_COMMITMENT_LENGTH), input.encodeToByteArray(), sigBytes))
            if (valid) {
                val det = deterministicMldsa(v.str("seed").raw(SIGNING_SEED_LENGTH), input.encodeToByteArray())
                assertEquals(v.str("sig"), det.b64())

                val devId = random(16).b64()
                val openedDoc = adminRecordDoc(devId, serverId, accountId, personSeed, credId)
                val liveState = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", devId)
                    .set("record", recordId.b64()).with("doc" to openedDoc)
                val verified = captureVerifiedAdmins(openedDoc)
                var nowNanos = 1_000L
                val deadline = nowNanos + 300_000_000_000L
                val session = PasskeyApprovalSession(recordId, credId, prf, verified, { nowNanos }, deadline, scheduleTimer = false)
                assertTrue(session.canApprove(liveState, serverId, accountId, personKeyId))
                val signed = session.approve(
                    liveState, v.str("purpose"), serverId, accountId, personKeyId,
                    v.str("device_key"), v.str("challenge"), v.str("reply_key"),
                )
                assertEquals(v.str("tag"), signed.str("tag"))
                assertTrue(SyncSigningKey.verify(v.str("key").raw(SIGNING_COMMITMENT_LENGTH), input.encodeToByteArray(), signed.str("sig").raw(SIGNING_SIGNATURE_LENGTH)))

                // Reject accounts not in the verified passkey-opened record (e.g. locally imported admin),
                // non-admin role, changed join timestamp, changed person commitment, removed opener, or wrong record.
                assertFalse(session.canApprove(liveState, "other-server", accountId, personKeyId))
                val demotedDoc = adminRecordDoc(devId, serverId, accountId, personSeed, credId, role = "user")
                assertFalse(session.canApprove(liveState.with("doc" to demotedDoc), serverId, accountId, personKeyId))
                val rejoinedDoc = adminRecordDoc(devId, serverId, accountId, personSeed, credId, accountAddedAt = "2026-11-26T00:00:00.000Z")
                assertFalse(session.canApprove(liveState.with("doc" to rejoinedDoc), serverId, accountId, personKeyId))
                val serverRejoinedDoc = adminRecordDoc(devId, serverId, accountId, personSeed, credId, serverAddedAt = "2026-11-26T00:00:00.000Z")
                assertFalse(session.canApprove(liveState.with("doc" to serverRejoinedDoc), serverId, accountId, personKeyId))
                val rotatedSeed = SyncSigningKey.seed()
                val rotatedDoc = adminRecordDoc(devId, serverId, accountId, rotatedSeed, credId)
                assertFalse(session.canApprove(liveState.with("doc" to rotatedDoc), serverId, accountId, personKeyId))
                val noOpenerDoc = openedDoc.with("openers" to noItems)
                assertFalse(session.canApprove(liveState.with("doc" to noOpenerDoc), serverId, accountId, personKeyId))
                assertFalse(session.canApprove(liveState.set("record", random(16).b64()), serverId, accountId, personKeyId))

                // Monotonic five-minute deadline enforced strictly from PRF receipt.
                nowNanos = deadline
                assertFalse(session.isActive())
                assertFailsWith<IllegalStateException> { session.bind(liveState, serverId, accountId, personKeyId) }
            }
        }
    }

    @Test
    fun mainProfileHeadersSupportsVerifiedPinMainProfileAndRejectsUnverifiedOrNonMain() = runBlocking {
        val base = "https://media.example.com"
        val auth = "Bearer tok"
        var hasPin = true
        var sessionReply: JsonObject = emptyBody.with("manage" to JsonPrimitive(true), "approve" to JsonPrimitive(true))
        var sessionFail403 = false
        val seenSessionHeaders = mutableListOf<Pair<String?, String?>>()
        val transport = SyncTransport { req ->
            when (req.url.encodedPath) {
                "/api/v2/profiles" -> SyncResponse(
                    emptyBody.with(
                        "items" to JsonArray(
                            listOf(
                                emptyBody.set("id", "main_1").with("is_primary" to JsonPrimitive(true), "has_pin" to JsonPrimitive(hasPin)),
                                emptyBody.set("id", "kid_2").with("is_primary" to JsonPrimitive(false), "has_pin" to JsonPrimitive(false)),
                            ),
                        ),
                    ),
                    200,
                    null,
                )
                "/api/v2/auth/keys/session" -> {
                    seenSessionHeaders += (req.header("X-Profile-Id") to req.header("X-Profile-Token"))
                    if (sessionFail403) throw SyncProblem(403, "profile_verification_required", null)
                    SyncResponse(sessionReply, 200, null)
                }
                else -> error("Unexpected ${req.url}")
            }
        }
        val route = SyncRoute(base, "srv", true, null, transport)

        // PIN-protected main profile succeeds when PhoneSync supplies matching verified X-Profile-Id + X-Profile-Token.
        val ok = mainProfileHeaders(route, mapOf("Authorization" to auth, "X-Profile-Id" to "main_1", "X-Profile-Token" to "proof-ok"))
        assertEquals(mapOf("Authorization" to auth, "X-Profile-Id" to "main_1", "X-Profile-Token" to "proof-ok"), ok)

        // Missing token or non-main profile ID returns null (keeps retirement pending / skips binding).
        assertNull(mainProfileHeaders(route, mapOf("Authorization" to auth)))
        assertNull(mainProfileHeaders(route, mapOf("Authorization" to auth, "X-Profile-Id" to "kid_2", "X-Profile-Token" to "other")))

        // Stale/rejected token (403 profile_verification_required) returns null.
        sessionFail403 = true
        assertNull(mainProfileHeaders(route, mapOf("Authorization" to auth, "X-Profile-Id" to "main_1", "X-Profile-Token" to "stale")))
        sessionFail403 = false

        // Non-manage session returns null even with token.
        sessionReply = emptyBody.with("manage" to JsonPrimitive(false), "approve" to JsonPrimitive(false))
        assertNull(mainProfileHeaders(route, mapOf("Authorization" to auth, "X-Profile-Id" to "main_1", "X-Profile-Token" to "proof-ok")))

        // PIN-less main profile strips any non-main profile token and sets main X-Profile-Id.
        hasPin = false
        sessionReply = emptyBody.with("manage" to JsonPrimitive(true), "approve" to JsonPrimitive(true))
        val pinless = mainProfileHeaders(route, mapOf("Authorization" to auth, "X-Profile-Id" to "kid_2", "X-Profile-Token" to "kid-tok"))
        assertEquals(mapOf("Authorization" to auth, "X-Profile-Id" to "main_1"), pinless)
        assertEquals("main_1" to null, seenSessionHeaders.last())
    }

    @Test
    fun openerBoxAndKemWrapVectorsMatchV2Spec() {
        val boxAad = "silo-sync-v1.opener-key".encodeToByteArray()
        for (v in fixtures.objects("openers")) {
            val record = v.str("record_id").raw(16)
            val secret = v.str("secret").raw(32)
            val type = v.str("opener_type")
            val w = secret.derive(record, "$SYNC_PROTOCOL_VERSION.opener.$type")
            assertEquals(v.str("w"), w.b64())
            val box = v.str("box").raw(OPENER_BOX_LENGTH)
            val plain = w.open(box, boxAad)
            val seed = plain.copyOf(KEM_SEED_LENGTH)
            val pub = plain.copyOfRange(KEM_SEED_LENGTH, KEM_SEED_LENGTH + KEM_PUBLIC_KEY_LENGTH)
            val wrapSecret = plain.copyOfRange(KEM_SEED_LENGTH + KEM_PUBLIC_KEY_LENGTH, plain.size)
            assertEquals(v.str("wrapping_private_key"), seed.b64())
            assertEquals(v.str("wrapping_public_key"), pub.b64())
            assertEquals(v.str("wrap_secret"), wrapSecret.b64())
            assertTrue(SyncKemKey.isValidPublicKey(pub))

            val kem = SyncKemKey.fromSeed(seed)
            try {
                assertContentEquals(pub, kem.publicKey)
                val enc = MLKEMGenerator(SecureRandom()).internalGenerateEncapsulated(
                    MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, pub),
                    v.str("wrap_coins").raw(32),
                )
                assertEquals(v.str("wrap_kem_ciphertext"), enc.encapsulation.b64())
                assertEquals(v.str("wrap_z"), enc.secret.b64())
                val unwrapped = kem.unwrap(record, v.number("key_epoch"), wrapSecret, v.str("wrapped").raw(WRAPPED_LIST_KEY_LENGTH))
                assertEquals(v.str("list_key"), unwrapped.b64())
            } finally {
                kem.destroy()
            }
        }
        val badPub = ByteArray(KEM_PUBLIC_KEY_LENGTH)
        badPub[0] = 0xff.toByte()
        badPub[1] = 0x0f.toByte()
        assertFalse(SyncKemKey.isValidPublicKey(badPub))
    }

    @Test
    fun noPasswordRecoverySecretDoesNotAliasSyncKitKey() {
        val kit = SyncKit.create("https://store.example.org", random(16).b64())
        val first = kit.secret(null)
        val expected = first.copyOf()
        first.fill(0)
        assertContentEquals(expected, kit.secret(null))
    }

    @Test
    fun emptyLegacyStubUpgradesPreservingIdAndWrapSecretWhileValuableV1AndFutureVaultsFailClosed() = runBlocking {
        // 1. Demonstrably empty legacy stub (generated id + empty initial list only) upgrades safely.
        val stubId = random(16).b64()
        val stubDoc = initialList(stubId, "Phone", stamp())
        val stubWrapSecret = stubDoc.str("wrap_secret")
        val legacyStub = emptyBody.set("id", stubId).with("doc" to stubDoc)
        assertTrue(legacyStub.isEmptyLegacyPhoneStub())
        val upgraded = legacyStub.requireSupportedPhoneVault()
        assertEquals(PHONE_VAULT_VERSION, upgraded.number("vault_version"))
        assertEquals(stubId, upgraded.str("id"))
        assertEquals(stubWrapSecret, upgraded.value("doc").str("wrap_secret"))

        // 2. Non-empty or extra-field legacy vaults and unknown future versions fail closed without writes or network calls.
        val v1Synced = emptyBody.set("id", stubId).set("record", random(16).b64())
            .with("doc" to stubDoc, "wrap" to emptyBody.set("alias", random(16).b64()))
        val v1ExtraKey = legacyStub.set("extra", "unknown")
        val v1BumpedDoc = emptyBody.set("id", stubId).with("doc" to stubDoc.bump())
        val v1Explicit = legacyStub.set("vault_version", 1)
        val futureVault = legacyStub.set("vault_version", 3)
        val v1OfflineOpener = emptyBody.set("id", stubId).with("doc" to stubDoc.with(
            "openers" to JsonArray(listOf(emptyBody.set("type", "recovery").set("id", "r1")
                .set("public_key", ByteArray(65).b64()).set("added_at", stamp()))),
        ))

        for (bad in listOf(v1Synced, v1ExtraKey, v1BumpedDoc, v1Explicit, futureVault, v1OfflineOpener)) {
            assertFalse(bad.isEmptyLegacyPhoneStub())
            assertFailsWith<UnsupportedVaultFormat> { bad.requireSupportedPhoneVault() }
        }
        for (bad in listOf(v1Synced, v1Explicit, futureVault, v1OfflineOpener)) {
            assertFailsWith<UnsupportedVaultFormat> { bad.checkPhoneVaultState() }
            var writes = 0
            var requests = 0
            val vault = object : RecordVault {
                override fun read() = bad
                override fun write(doc: JsonObject) { writes++ }
                override fun wrapKey(info: JsonObject) = error("must not open key")
            }
            val store = SyncStore(vault, SyncTransport {
                requests++
                error("must not call store")
            }, "Test", "https://store.example.org")
            assertFailsWith<UnsupportedVaultFormat> { store.refresh(bad) }
            assertFailsWith<UnsupportedVaultFormat> { store.commitList(bad, bad.value("doc")) }
            assertEquals(0, writes)
            assertEquals(0, requests)
        }
    }

    @Test
    fun pendingPasskeyRetirementsBlockDetachAndDeleteAndRetainScope() = runBlocking {
        val devId = random(16).b64()
        val credId = random().b64()
        val personSeed = SyncSigningKey.seed()
        val personPub = SyncSigningKey.fromSeed(personSeed).publicKey.b64()
        val doc = adminRecordDoc(devId, "srv1", "admin1", personSeed, credId)
        val record = random(16).b64()
        val state = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", devId)
            .set("store", "https://store.example.org").set("record", record)
            .set("token", random().b64()).set("key", random().b64()).set("epoch", 1).set("version", 1)
            .with("doc" to doc)

        // Queueing retirement from passkey tombstone scopes task to original membership, person key and tag.
        val removedDoc = doc.with(
            "openers" to noItems,
            "removed" to doc.value("removed").replaceRow("openers", emptyBody.set("id", "passkey/$credId").set("at", stamp())),
        )
        val queued = state.with("doc" to removedDoc).queuePasskeyRetirements(doc, removedDoc)
        val task = queued.rows("passkey_retirements").single()
        assertEquals("srv1", task.str("server_id"))
        assertEquals("admin1", task.str("account_id"))
        assertEquals(personPub, task.str("person_public_key"))
        assertEquals(personPub.raw(SIGNING_COMMITMENT_LENGTH).kid(), task.str("person_key_id"))
        assertEquals(passkeyApprovalTag("srv1", "admin1", task.str("person_key_id"), credId), task.str("tag"))

        // Pending retirement blocks detached() and surfaces in Sync page pending view.
        assertFailsWith<SyncExitPending> { queued.detached() }
        val pagePending = removedDoc.pagePending(emptyList(), passkeyRetirements = queued.rows("passkey_retirements"))
        assertEquals(1, pagePending.size)
        // Forced local exit on unavailable record retains passkey_retirements instead of dropping authority.
        val forced = queued.set("unavailable", 1).detached()
        assertEquals(1, forced.rows("passkey_retirements").size)

        // SyncStore.delete blocks with SyncExitPending when live passkey retirement remains unsettled, without calling DELETE.
        var deleteCalled = false
        val vault = object : RecordVault {
            var saved = state
            override fun read() = saved
            override fun write(doc: JsonObject) { saved = doc }
            override fun wrapKey(info: JsonObject) = error("unused")
        }
        var settlingPrior = false
        val store = SyncStore(vault, SyncTransport { req ->
            when (req.method) {
                "GET" -> {
                    if (settlingPrior) throw SyncProblem(429, "rate_limited", 120)
                    SyncResponse(emptyBody, 304, null)
                }
                "DELETE" -> {
                    deleteCalled = true
                    SyncResponse(emptyBody, 204, null)
                }
                else -> error("Unexpected ${req.method}")
            }
        }, "Test", "https://store.example.org", settlePasskeys = { current ->
            if (current.rows("passkey_retirements").single().str("credential") == credId) current
            else {
                settlingPrior = true
                current.with("passkey_retirements" to noItems).also(vault::write)
            }
        })
        // A pending app revocation prevents local exit. No live approval may be retired.
        val app = emptyBody.set("id", "sample").with("revocations" to JsonArray(listOf(emptyBody)))
        val blocked = state.with("doc" to doc.with("removed" to doc.value("removed").replaceRow("apps", app)))
        vault.write(blocked)
        assertFailsWith<SyncExitPending> { store.delete(blocked, expectedVersion = 1, keepKeys = false) }
        assertTrue(vault.saved.rows("passkey_retirements").isEmpty())

        vault.write(state)
        assertFailsWith<SyncExitPending> { store.delete(state, expectedVersion = 1) }
        assertFalse(deleteCalled)
        assertEquals(1, vault.saved.rows("passkey_retirements").size)

        // A failed freshness check after older work settles must leave the live passkey alone.
        val earlier = state.queueRetirementsForPasskeys(listOf(random().b64()), doc)
        vault.write(earlier)
        assertEquals(429, assertFailsWith<SyncProblem> { store.delete(earlier, expectedVersion = 1) }.status)
        assertTrue(vault.saved.rows("passkey_retirements").isEmpty())
        assertFalse(deleteCalled)
    }

    @Test
    fun forcedExitKeepsRetirementAuthorityThroughPairingAndRestore() {
        val device = random(16).b64()
        val credential = random().b64()
        val doc = adminRecordDoc(device, "original-server", "original-account", SyncSigningKey.seed(), credential)
        val removed = doc.with(
            "openers" to noItems,
            "removed" to doc.value("removed").replaceRow("openers", emptyBody.set("id", "passkey/$credential").set("at", stamp())),
        )
        val queued = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", device)
            .set("record", random(16).b64()).set("unavailable", 1)
            .with("doc" to removed, "local_passkeys" to listOf(credential).asStrings())
            .queuePasskeyRetirements(doc)
        val job = queued.rows("passkey_retirements").single()
            .set("address", "https://media.example.com").set("auth", "Bearer synthetic").set("refresh", "synthetic-refresh")
        val unavailable = queued.replaceRow("passkey_retirements", job)
            .rememberApprovalServer(job.str("server_id"), job.str("account_id"), job.str("person_key_id"))
        assertEquals(1, removed.pageView(device, passkeyRetirements = listOf(job)).rows("pending").size)
        for (keepKeys in listOf(true, false)) for (sameList in listOf(true, false)) {
            val detached = unavailable.detached(keepKeys = keepKeys)
            val id = random(16).b64()
            val other = initialList(id, "Other", stamp())
            val incoming = if (sameList) other.set("wrap_secret", detached.book().str("wrap_secret")) else other
            val adopted = detached.adopt(emptyBody.set("id", id).with("doc" to incoming), emptySet())
            val restored = adopted.toString().encodeToByteArray().json()
            assertEquals(listOf(job), restored.rows("passkey_retirements"))
            assertEquals(detached["approval_servers"], restored["approval_servers"])
            assertFailsWith<SyncExitPending> { restored.detached() }
            assertFalse("synthetic" in restored.book().toString())
            val view = restored.book().pageView(id, passkeyRetirements = restored.rows("passkey_retirements"))
            assertFalse("synthetic" in view.toString())
            if (!sameList || !keepKeys) assertFalse("original-server" in view.toString())
            for (field in listOf("local_passkeys", "passkey_retirement_seen")) {
                if (sameList) assertEquals(detached[field], restored[field]) else assertFalse(field in restored)
            }
        }
    }

    @Test
    fun verifyExistingPasskeyReverifiesWaitingDeviceWithoutEnrollingDuplicate() = runBlocking {
        val devId = random(16).b64()
        val record = random(16).b64()
        val credId = random().b64()
        val prf = random()
        val personSeed = SyncSigningKey.seed()
        val personPub = SyncSigningKey.fromSeed(personSeed).publicKey.b64()
        val listKey = random()
        val doc = adminRecordDoc(devId, "srv1", "admin1", personSeed, credId)
        val openedList = OpenedList(doc, listKey, record.raw(16), 1)
        val passkeyResult = PasskeyResult(credId, prf.copyOf(), emptyBody, System.nanoTime() + 60_000_000_000L)
        val opener = openedList.opener("passkey", prf, null, null, passkeyResult)
        val withOpener = doc.replaceRow("openers", opener.row) { it.openerKey() }
        val sealed = OpenedList(withOpener, listKey, record.raw(16), 1).seal()

        val state = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", devId)
            .set("store", "https://store.example.org").set("record", record)
            .set("token", random().b64()).set("key", listKey.b64()).set("epoch", 1).set("version", 2)
            .with("doc" to withOpener)
        var writes = 0
        val paths = mutableListOf<String>()
        val vault = object : RecordVault {
            override fun read() = state
            override fun write(doc: JsonObject) { writes++ }
            override fun wrapKey(info: JsonObject) = error("unused")
        }
        val challenge = random(32).b64()
        val store = SyncStore(vault, SyncTransport { req ->
            paths += "${req.method} ${req.url.encodedPath}"
            when (req.url.encodedPath) {
                "/v1/open/options" -> SyncResponse(
                    emptyBody.set("challenge", challenge).set("rp_id", SyncDefaults.page.substringAfter("://")),
                    200,
                    null,
                )
                "/v1/open" -> SyncResponse(
                    emptyBody.set("record_id", record).set("version", 2).set("key_epoch", 1)
                        .set("sealed_list", sealed).with("openers" to JsonArray(listOf(opener.upload))),
                    200,
                    "\"2\"",
                )
                else -> error("Must not write or re-enroll: ${req.method} ${req.url.encodedPath}")
            }
        }, "Test", "https://store.example.org")

        val provider = object : SyncPasskeys {
            override suspend fun create(request: String) = error("unused")
            override suspend fun get(request: String) = emptyBody.set("type", "public-key")
                .set("id", credId).set("rawId", credId)
                .with(
                    "clientExtensionResults" to emptyBody.with("prf" to emptyBody.with("results" to emptyBody.set("first", prf.b64()))),
                    "response" to emptyBody.set("clientDataJSON", "c").set("authenticatorData", "a")
                        .set("signature", "s").set("userHandle", record),
                ).toString()
        }

        store.restorePasskey(state, provider).use { session ->
            assertNotNull(session)
            assertTrue(session.canApprove(state, "srv1", "admin1", personPub.raw(SIGNING_COMMITMENT_LENGTH).kid()))
            assertFalse(session.canApprove(state, "other", "admin1", personPub.raw(SIGNING_COMMITMENT_LENGTH).kid()))
        }
        assertEquals(0, writes)
        assertEquals(listOf("POST /v1/open/options", "POST /v1/open"), paths)
    }

    @Test
    fun v1ServersAreRejectedAsUnsupportedWithoutDowngrade() = runBlocking {
        val v1Cap = """{"server_id":"srv","state":"available","protocol":"silo-sync-v1",
            "signature_suites":["ES256"],"sealed_reply_suites":["P256-HKDF-SHA256-AES256GCM"],
            "enroll":true,"introduce":true,"sign_in":true,"app_codes":true}""".encodeToByteArray().json()
        var challengeCalls = 0
        val signIn = SyncSignIn(SyncTransport { req ->
            if (req.url.pathSegments.last() == "challenge") challengeCalls++
            SyncResponse(v1Cap, 200, null)
        }, "Phone")
        val refusal = assertFailsWith<EnrollmentRefused> { signIn.enrollmentCapability("https://media.example.com", "srv") }
        assertTrue(refusal.passwordOnly)
        val device = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        val person = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        try {
            assertFailsWith<IllegalArgumentException> {
                signIn.authenticate("https://media.example.com", "srv", device, person)
            }
        } finally {
            device.destroy()
            person.destroy()
        }
        assertEquals(0, challengeCalls)
        assertFalse(v1Cap.supportsV2Keys())
    }

    @Test
    fun createPathHonorsExactCreateRouteOnlyAndPreservesOrigin() = runBlocking {
        for ((advertised, expectedPath) in listOf(
            "/v1/records/create" to "/v1/records/create",
            null to "/v1/records",
            "https://evil.example/v1/records/create" to "/v1/records",
            "/v1/other" to "/v1/records",
        )) {
            val record = random(16).b64()
            val paths = mutableListOf<String>()
            val vault = object : RecordVault {
                var state = emptyBody
                override fun read() = state
                override fun write(doc: JsonObject) { state = doc }
                override fun lockAppKey(item: String) = item
                override fun newWrapKey() = emptyBody.set("seed", SyncKemKey.seed().b64())
                override fun wrapKey(info: JsonObject) = SyncKemKey.fromSeed(info.str("seed").raw(KEM_SEED_LENGTH))
            }
            val store = SyncStore(vault, SyncTransport { req ->
                paths += req.url.encodedPath
                assertEquals("store.example.org", req.url.host)
                if (req.url.encodedPath == "/v1/records/options") {
                    val body = buildJsonObject {
                        put("record_id", record)
                        put("challenge", random().b64())
                        if (advertised != null) put("create_path", advertised)
                    }
                    SyncResponse(body, 200, null)
                } else {
                    SyncResponse(emptyBody.set("record_id", record).set("version", 1).set("key_epoch", 1), 201, null)
                }
            }, "Test", "https://store.example.org")
            val id = random(16).b64()
            val local = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id)
                .with("doc" to initialList(id, "Phone", stamp()))
            val created = store.create(local)
            assertEquals(record, created.str("record"))
            assertEquals(listOf("/v1/records/options", expectedPath), paths)
        }
    }

    @Test
    fun multiFrameGrantsChunkOver8KiBAndEnforceReturnLinkCap() {
        val personSeed = SyncSigningKey.seed()
        val personPub = SyncSigningKey.fromSeed(personSeed).publicKey.b64()
        val accounts = (1..6).map { idx ->
            emptyBody.set("account_id", "$idx").set("name", "u$idx").set("role", "user")
                .set("person_key", personSeed.b64()).set("person_public_key", personPub)
        }
        val server = emptyBody.set("server_id", "s1").set("name", "Silo").set("sign_in", "key").with(
            "addresses" to JsonArray(listOf(emptyBody.set("url", "https://media.example.com"))),
            "accounts" to JsonArray(accounts),
        )
        val doc = initialList("phone", "Phone", stamp()).with("servers" to JsonArray(listOf(server)))
        val keys = List(6) { SyncSigningKey.fromSeed(SyncSigningKey.seed()).publicKey.b64() }
        val player = PagePlayer("Player", keys)
        val targets = doc.pageTargets()

        val two = doc.prepareGrants(player, targets.take(2), 123_000, viaRelay = true)
        val frames = grantFrames(two.reply, id = "g1")
        assertTrue(frames.size >= 2)
        assertTrue(frames.all { it.str("id") == "g1" && it.number("count") == frames.size.toLong() })
        val reassembled = frames.fold(ByteArray(0)) { acc, frame -> acc + frame.str("data").raw() }
        assertEquals(two.reply, reassembled.json())

        assertFailsWith<IllegalArgumentException> { doc.prepareGrants(player, targets, 123_000, viaRelay = false) }
        val sixRelay = doc.prepareGrants(player, targets, 123_000, viaRelay = true)
        assertTrue(grantFrames(sixRelay.reply, id = "g2").size in 4..GRANT_MAX_CHUNKS)
    }

    @Test
    fun retryAfterParsingAnd429HandlingPreserveState() = runBlocking {
        val now = 1_700_000_000_000L
        assertEquals(45L, parseRetryAfterSeconds("45", now))
        assertEquals(0L, parseRetryAfterSeconds("0", now))
        assertEquals(120L, parseRetryAfterSeconds(" 120 ", now))
        assertEquals(60L, parseRetryAfterSeconds("00000060", now))
        assertEquals(10_000_000L, parseRetryAfterSeconds("10000000", now))
        assertEquals(Long.MAX_VALUE, parseRetryAfterSeconds("9".repeat(30), now))
        assertNull(parseRetryAfterSeconds("-5", now))
        assertNull(parseRetryAfterSeconds("not-a-date", now))
        assertEquals(60L, parseRetryAfterSeconds("Tue, 14 Nov 2023 22:14:20 GMT", now))
        assertEquals(0L, parseRetryAfterSeconds("Tue, 14 Nov 2023 22:10:00 GMT", now))

        var attempts = 0
        assertFalse(finishSessionWork {
            attempts++
            throw SyncProblem(429, "limit_reached", 1)
        })
        assertEquals(1, attempts)

        val vault = object : RecordVault {
            var state = emptyBody
            override fun read() = state
            override fun write(doc: JsonObject) { state = doc }
            override fun lockAppKey(item: String) = item
            override fun newWrapKey() = emptyBody.set("seed", SyncKemKey.seed().b64())
            override fun wrapKey(info: JsonObject) = SyncKemKey.fromSeed(info.str("seed").raw(KEM_SEED_LENGTH))
        }
        val requests = mutableListOf<String>()
        val store = SyncStore(vault, SyncTransport { req ->
            requests += "${req.method} ${req.url.encodedPath}"
            if (req.url.encodedPath == "/v1/records/options") {
                SyncResponse(emptyBody.set("record_id", random(16).b64()).set("challenge", random().b64()), 200, null)
            } else {
                throw SyncProblem(429, "rate_limited", 120)
            }
        }, "Test", "https://store.example.org")
        val id = random(16).b64()
        val local = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id)
            .with("doc" to initialList(id, "Phone", stamp()))
        val err = assertFailsWith<SyncProblem> { store.create(local) }
        assertTrue(err.isRateLimited && !err.isLimitReached)
        assertEquals(120L, err.retrySeconds)
        assertEquals(listOf("POST /v1/records/options", "POST /v1/records"), requests)
        assertEquals(local, vault.read())
    }

    @Test
    fun passkeyRetirementSettlesOnlyOn204OrConfirmedReplacementAndStrictExemption() = runBlocking {
        val deviceId = random(16).b64()
        val credId = random().b64()
        val personSeed = SyncSigningKey.seed()
        val personPub = SyncSigningKey.fromSeed(personSeed).publicKey.b64()
        val personKid = personPub.raw(SIGNING_COMMITMENT_LENGTH).kid()
        val newPersonSeed = SyncSigningKey.seed()
        val newPersonPub = SyncSigningKey.fromSeed(newPersonSeed).publicKey.b64()
        val newPersonKid = newPersonPub.raw(SIGNING_COMMITMENT_LENGTH).kid()

        val initialDoc = adminRecordDoc(deviceId, "srv1", "admin1", personSeed, credId)
        val removedDoc = initialDoc.with(
            "openers" to noItems,
            "removed" to initialDoc.value("removed").replaceRow("openers", emptyBody.set("id", "passkey/$credId").set("at", stamp())),
        )
        val baseState = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", deviceId)
            .set("record", random(16).b64()).set("store", "https://store.example.org")
            .with("local_passkeys" to JsonArray(listOf(JsonPrimitive(credId))))
            .with("doc" to removedDoc)
            .queuePasskeyRetirements(initialDoc, removedDoc)
        val task = baseState.rows("passkey_retirements").single()

        var capBody = """{"server_id":"srv1","state":"available","protocol":"$SYNC_PROTOCOL_VERSION",
            "signature_suites":["$SYNC_SIGNATURE_SUITE","$SYNC_PASSKEY_APPROVAL_SUITE"],
            "sealed_reply_suites":["$SYNC_SEALED_REPLY_SUITE"],"enroll":true,"introduce":true,"sign_in":true,"app_codes":true}""".encodeToByteArray().json()
        var putStatus = 204
        var serverPersonKey: JsonObject? = emptyBody.set("kid", personKid)
        var hasPin = true
        var headers = mapOf("Authorization" to "Bearer tok", "X-Profile-Id" to "main_1", "X-Profile-Token" to "proof-ok")

        val route = SyncRoute("https://media.example.com", "srv1", true, null, SyncTransport { req ->
            when {
                req.url.encodedPath.endsWith("/auth/keys/capability") -> SyncResponse(capBody, 200, null)
                req.url.encodedPath.endsWith("/account/me") -> SyncResponse(emptyBody.set("id", "admin1").set("role", "admin"), 200, null)
                req.url.encodedPath.endsWith("/profiles") -> SyncResponse(
                    emptyBody.with("items" to JsonArray(listOf(
                        buildJsonObject {
                            put("id", "main_1")
                            put("is_primary", true)
                            put("has_pin", hasPin)
                        },
                    ))),
                    200,
                    null,
                )
                req.url.encodedPath.endsWith("/auth/keys/session") -> {
                    if (hasPin && req.header("X-Profile-Token") != "proof-ok") {
                        throw SyncProblem(403, "profile_verification_required", null)
                    }
                    SyncResponse(buildJsonObject { put("manage", true); put("approve", true) }, 200, null)
                }
                req.url.encodedPath.endsWith("/auth/keys/passkey-approval") -> {
                    if (putStatus == 204) SyncResponse(emptyBody, 204, null)
                    else throw SyncProblem(putStatus, "conflict", null)
                }
                req.url.encodedPath.endsWith("/auth/keys") -> SyncResponse(
                    buildJsonObject {
                        put("person_key", serverPersonKey ?: JsonNull)
                    },
                    200,
                    null,
                )
                else -> error("Unexpected ${req.url}")
            }
        })

        // 1. 204 with verified PIN-protected main profile settles.
        assertTrue(settlePasskeyRetirementTask(baseState, task, route, { it(headers) }, { it(headers) }))

        // 2. PIN-protected main profile without proof stays pending (false).
        headers = mapOf("Authorization" to "Bearer tok")
        assertFalse(settlePasskeyRetirementTask(baseState, task, route, { it(headers) }, { it(headers) }))

        // 3. Generic 409 where GET /auth/keys still shows the original person_key.kid MUST stay pending!
        headers = mapOf("Authorization" to "Bearer tok", "X-Profile-Id" to "main_1", "X-Profile-Token" to "proof-ok")
        putStatus = 409
        serverPersonKey = emptyBody.set("kid", personKid)
        assertFalse(settlePasskeyRetirementTask(baseState, task, route, { it(headers) }, { it(headers) }))

        serverPersonKey = null
        assertFalse(settlePasskeyRetirementTask(baseState, task, route, { it(headers) }, { it(headers) }))
        val departed = baseState.with("doc" to removedDoc.with("servers" to noItems))
        serverPersonKey = emptyBody.set("kid", "truncated")
        assertFalse(settlePasskeyRetirementTask(departed, task, route, { it(headers) }, { it(headers) }))
        serverPersonKey = emptyBody.set("kid", newPersonKid)
        assertTrue(settlePasskeyRetirementTask(departed, task, route, { it(headers) }, { it(headers) }))

        // 4. 409 where GET /auth/keys independently proves the original person key was replaced settles.
        val replacedDoc = removedDoc.mapRows("servers", { it.str("server_id") }) { srv ->
            srv.mapRows("accounts", { it.str("account_id") }) { acc ->
                acc.set("person_public_key", newPersonPub).with("retired_person_key_ids" to JsonArray(listOf(JsonPrimitive(personKid))))
            }
        }
        val replacedState = baseState.with("doc" to replacedDoc)
        serverPersonKey = emptyBody.set("kid", newPersonKid)
        assertTrue(settlePasskeyRetirementTask(replacedState, task, route, { it(headers) }, { it(headers) }))

        // 5. Strict legacy-server exemption: settles ONLY when all 5 conditions hold.
        capBody = """{"server_id":"srv1","state":"available","protocol":"$SYNC_PROTOCOL_VERSION",
            "signature_suites":["$SYNC_SIGNATURE_SUITE"],"sealed_reply_suites":["$SYNC_SEALED_REPLY_SUITE"],
            "enroll":true,"introduce":true,"sign_in":true,"app_codes":true}""".encodeToByteArray().json()
        assertTrue(settlePasskeyRetirementTask(baseState, task, route, { it(headers) }, { it(headers) }))

        // Fails closed if server previously advertised approval suite.
        val previouslySupported = baseState.rememberApprovalServer("srv1", "admin1", personKid)
        assertFalse(settlePasskeyRetirementTask(previouslySupported, task, route, { it(headers) }, { it(headers) }))

        // Fails closed if another device exists in the list.
        val multiDeviceDoc = removedDoc.replaceRow("devices", newDevice(random(16).b64(), "Tablet", stamp()))
        assertFalse(settlePasskeyRetirementTask(baseState.with("doc" to multiDeviceDoc), task, route, { it(headers) }, { it(headers) }))

        // Fails closed if capability state is "unsupported".
        capBody = capBody.set("state", "unsupported")
        assertFalse(settlePasskeyRetirementTask(baseState, task, route, { it(headers) }, { it(headers) }))
    }

    @Test
    fun signInAttachesPasskeyApprovalOnlyForPendingKeysAndTracksPendingTargets() = runBlocking {
        val recordBytes = random(16)
        val record = recordBytes.b64()
        val deviceId = random(16).b64()
        val credId = random().b64()
        val prf = random(32)
        val personSeed = SyncSigningKey.seed()
        val personPub = SyncSigningKey.fromSeed(personSeed).publicKey.b64()
        val personKid = personPub.raw(SIGNING_COMMITMENT_LENGTH).kid()
        val doc = adminRecordDoc(deviceId, "srv1", "admin1", personSeed, credId)
        val account = SyncAccount("srv1", "admin1", "Home", "Alice")
        val liveState = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", deviceId)
            .set("record", record).with("doc" to doc).accessStatus(account, AccountAccess.Approval)

        val session = PasskeyApprovalSession(recordBytes, credId, prf, captureVerifiedAdmins(doc), scheduleTimer = false)
        assertTrue(session.hasPendingTargets(liveState))
        assertFalse(session.hasPendingTargets(liveState.accessStatus(account, AccountAccess.Connected)))

        val cap = """{"server_id":"srv1","state":"available","protocol":"$SYNC_PROTOCOL_VERSION",
            "signature_suites":["$SYNC_SIGNATURE_SUITE","$SYNC_PASSKEY_APPROVAL_SUITE"],
            "sealed_reply_suites":["$SYNC_SEALED_REPLY_SUITE"],"enroll":true,"introduce":true,"sign_in":true,"app_codes":true}""".encodeToByteArray().json()
        val challenge = random(32).b64()
        var sawApproval: Boolean? = null

        val transport = SyncTransport { req ->
            when {
                req.url.encodedPath.endsWith("/keys/capability") -> SyncResponse(cap, 200, null)
                req.url.encodedPath.endsWith("/keys/challenge") -> SyncResponse(
                    buildJsonObject {
                        put("server_id", "srv1")
                        put("challenge", challenge)
                        put("server_time", 1_700_000_000L)
                    },
                    200,
                    null,
                )
                req.url.encodedPath.endsWith("/keys/sign-in") -> {
                    val sent = Buffer().apply { req.body!!.writeTo(this) }.readByteArray().json()
                    val payload = sent.str("payload").raw().json()
                    sawApproval = "passkey_approval" in payload
                    val replyKey = payload.str("reply_key").raw(KEM_PUBLIC_KEY_LENGTH)
                    val reply = sealV2Reply(replyKey, challenge.raw(32), buildJsonObject {
                        put("status", "approval_required")
                        put("account_id", "admin1")
                    })
                    SyncResponse(reply, 200, null)
                }
                else -> error("Unexpected ${req.url}")
            }
        }

        val device = SyncSigningKey.fromSeed(SyncSigningKey.seed())
        suspend fun checkApproval(address: String, pending: Boolean, expected: Boolean) {
            sawApproval = null
            val route = SyncRoute(address, "srv1", true, null, transport)
            SyncSignIn(route, "Phone").authenticate(
                address = address,
                serverId = "srv1",
                device = device,
                person = null,
                expectedAccount = "admin1",
                passkeyApproval = session,
                personKeyId = personKid,
                liveState = liveState,
                pendingKey = pending,
            )
            assertEquals(expected, sawApproval)
        }
        try {
            checkApproval("https://media.example.com", pending = false, expected = false)
            checkApproval("http://media.example.com", pending = true, expected = false)
            checkApproval("https://media.example.com", pending = true, expected = true)
        } finally {
            device.destroy()
            session.close()
        }
        assertFalse(session.hasPendingTargets(liveState))
    }

    private fun sealV2Reply(replyPublicKey: ByteArray, challenge: ByteArray, plaintext: JsonObject): JsonObject {
        val generator = MLKEMGenerator(SecureRandom())
        val encap = generator.generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, replyPublicKey))
        val epk = encap.encapsulation
        val key = (encap.secret + epk + replyPublicKey).derive(challenge, "$SYNC_PROTOCOL_VERSION.reply")
        val nonce = random(12)
        val sealed = key.seal(plaintext.toString().encodeToByteArray(), byteArrayOf(), nonce)
        return buildJsonObject {
            put("epk", epk.b64())
            put("nonce", nonce.b64())
            put("ciphertext", sealed.copyOfRange(12, sealed.size).b64())
        }
    }
}
