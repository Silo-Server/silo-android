package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.InetAddress
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.network.TestCertificate
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.RegistryCompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl

@RunWith(RobolectricTestRunner::class)
class SyncInvitationRouteTest {
    private val target = SyncAccount("home", "saved", "Media", "Saved")
    private val tv = random(16).b64()
    private val fingerprint = random().b64()

    private suspend fun phone(base: String, pin: String, transport: SyncTransport): PhoneSync {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("sync-tv-invite", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val server = registry.addOrUpdate(base)
        registry.setVerifiedServerId(server, target.serverId)
        val account = tokens.replaceAccountSession(serverId = server, accessToken = "active", refreshToken = "current",
            expiresIn = 3600, account = AccountSignIn(target.accountId, target.name))
        val login = requireNotNull(tokens.savedLoginId(server, account))
        val id = random(16).b64()
        val now = stamp()
        val edit = emptyBody.set("server_id", target.serverId).set("account_id", target.accountId)
            .set("at", now).set("server_name", target.server).set("address", base).set("tls_pin", pin)
            .set("device_kid", SyncSigningKey.fromSeed(SyncSigningKey.seed()).kid)
        val inbox = emptyBody.set("id", random().b64()).set("key", random().b64()).set("last_entry", 0)
            .set("last_note", 0).with("fingerprints" to listOf(fingerprint).asStrings(), "used_fingerprints" to noItems)
        val device = emptyBody.set("id", tv).set("kind", "tv").set("name", "TV").with("inbox" to inbox, "servers" to noItems)
        val doc = initialList(id, "Phone", now).applyAccount(edit, id).replaceRow("devices", device)
        val owner = emptyBody.set("server", server).set("account", account).set("login", login).set("join", now)
        val vault = object : RecordVault {
            var state = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id).set("store", "https://store.test").set("token", "device")
                .with("doc" to doc, "accounts" to emptyBody.with(target.key() to owner))
            override fun read() = state
            override fun write(doc: JsonObject) { state = doc }
            override fun signingKey(id: String, create: Boolean) = error("Unexpected")
            override fun lockAppKey(item: String) = error("Unexpected")
            override fun newWrapKey() = error("Unexpected")
            override fun wrapKey(info: JsonObject) = error("Unexpected")
        }
        return PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            RegistryCompanionPairingServerStore(registry, tokens, barrier), object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, vault = vault, http = transport)
    }

    @Test
    fun throttledStoreLeavesSendsQueuedButStillWithdrawsServerApprovals() = runBlocking {
        for (throttle in listOf("status", "entries")) {
            val storeCalls = mutableListOf<String>()
            var withdrawals = 0
            val phone = phone("https://media.test", random().b64(), SyncTransport { request ->
                when (val path = request.url.pathSegments.last()) {
                    "status", "entries" -> {
                        storeCalls += path
                        if (path == throttle) throw SyncProblem(429, "rate_limited", 120)
                        SyncResponse(emptyBody.set("last_entry", 0), 200, null)
                    }
                    "identity" -> SyncResponse(emptyBody.set("server_id", target.serverId), 200, null)
                    "preapprovals" -> {
                        withdrawals++
                        SyncResponse(emptyBody.with("items" to noItems), 200, null)
                    }
                    else -> error("Unexpected request")
                }
            })
            val state = phone.vault.read()
            val join = requireNotNull(state.book().server(target.serverId)?.account(target.accountId)).joinAt()
            val inbox = state.book().publicDevice(tv).value("inbox").str("id")
            val job = emptyBody.set("server_id", target.serverId).set("account_id", target.accountId)
                .set("tv", tv).set("inbox", inbox).set("join_id", join).set("binding", fingerprint)
            val queued = state.replaceRow("invitations", job.set("id", "first"))
                .replaceRow("invitations", job.set("id", "second").set("binding", random().b64()))
                .replaceRow("invitations", job.set("id", "cancel").set("binding", random().b64()).set("withdraw", stamp()))
            phone.vault.write(queued)
            val saved = phone.reconcileInvitations(queued)
            assertEquals(if (throttle == "status") listOf("status") else listOf("status", "entries"), storeCalls)
            assertEquals(1, withdrawals)
            assertEquals(setOf("first", "second"), saved.rows("invitations").map { it.str("id") }.toSet())
            assertEquals(saved, phone.vault.read())
        }
    }

    @Test
    fun upgradedRouteRequiresOrdinaryTrustAndIdentityBeforeReservation() = runBlocking {
        val certificate = TestCertificate("home")
        MockWebServer().use { listener ->
            listener.useHttps(certificate.serverSocketFactory(), false)
            listener.start(InetAddress.getByName("127.0.0.1"), 0)
            val base = "http://127.0.0.1:${listener.port}/prefix"
            val secure = base.replace("http:", "https:")
            val identity = """{"server_id":"home"}"""
            var probe: SyncTransport = SyncHttp()
            val phone = phone(base, certificate.pin.routePin(), SyncTransport { request ->
                when (request.url.pathSegments.last()) {
                    "status" -> SyncResponse(emptyBody.set("last_entry", 0), 200, null)
                    "entries" -> SyncResponse(emptyBody.set("position", 1), 201, null)
                    else -> {
                        assertEquals("$secure/api/v2/system/identity", request.url.toString())
                        assertEquals("GET", request.method)
                        assertTrue(request.headers.names().isEmpty())
                        probe.execute(request)
                    }
                }
            })
            val original = phone.vault.read()
            fun reply(body: String) = listener.enqueue(MockResponse().setBody(body))
            reply(identity)
            assertFailsWith<IOException> { phone.inviteTv(original, tv, target) }
            assertEquals(original, phone.vault.read())
            assertEquals(1, listener.requestCount)
            for ((server, status) in listOf("other" to 200, "home" to 302)) {
                reply(identity)
                probe = SyncTransport { SyncResponse(emptyBody.set("server_id", server), status, null) }
                assertFailsWith<IllegalArgumentException> { phone.inviteTv(original, tv, target) }
                assertEquals(original, phone.vault.read())
            }
            assertEquals(3, listener.requestCount)
            probe = SyncTransport { SyncResponse(emptyBody.set("server_id", "home"), 200, null) }
            reply(identity)
            reply("""{"state":"available","preapprove":true}""")
            reply("""{"items":[{"id":"main","is_primary":true,"has_pin":false}]}""")
            reply("""{"id":"${UUID.randomUUID()}","device_code":"code","expires_at":"${Instant.now().plusSeconds(300)}"}""")
            reply(identity)
            reply("""{"items":[]}""")
            val result = phone.inviteTv(original, tv, target)
            val invitation = result.rows("invitations").single()
            assertTrue("sent" in invitation)
            assertEquals(secure, invitation.value("message").objects("endpoints").single().str("url"))
            assertEquals(listOf(fingerprint), result.book().publicDevice(tv).value("inbox").stringList("used_fingerprints"))
            val approval = List(listener.requestCount) { listener.takeRequest() }.single { it.method == "POST" }
            assertEquals("/prefix/api/v2/auth/device/preapprove", approval.path)
            assertEquals("Bearer active", approval.getHeader("Authorization"))
        }
    }

    @Test
    fun protectedInvitationsReserveOnlyAfterVerificationAndDoNotRepeatForTheSameMembership() = runBlocking {
        val proxyKey = random().b64()
        var verifications = 0
        var approvals = 0
        val phone = phone("https://proxy.test", random().b64(), SyncTransport { request ->
            val response = when (request.url.pathSegments.last()) {
                "status" -> return@SyncTransport SyncResponse(emptyBody.set("last_entry", 0), 200, null)
                "entries" -> return@SyncTransport SyncResponse(emptyBody.set("position", 1), 201, null)
                "identity" -> """{"server_id":"home"}"""
                "capability" -> """{"state":"available","preapprove":true}"""
                "profiles" -> """{"items":[{"id":"main","is_primary":true,"has_pin":true}]}"""
                "session" -> """{"manage":true,"approve":false}"""
                "verify-pin" -> if (++verifications == 1) """{"valid":false}"""
                    else """{"valid":true,"profile_token":"verified"}"""
                "preapprove" -> {
                    approvals++
                    assertEquals("main", request.header("X-Profile-Id"))
                    assertEquals("verified", request.header("X-Profile-Token"))
                    """{"id":"${UUID.randomUUID()}","device_code":"code","expires_at":"${Instant.now().plusSeconds(300)}"}"""
                }
                "preapprovals" -> """{"items":[]}"""
                else -> error("Unexpected request")
            }
            SyncResponse(response.encodeToByteArray().json(), 200, null, proxyKey)
        })
        val original = phone.vault.read()
        val challenge = assertFailsWith<EnrollmentPinRequired> { phone.inviteTv(original, tv, target) }
        assertEquals("main", challenge.profile)
        assertFailsWith<EnrollmentPinRequired> { phone.inviteTv(original, tv, target, "other", "1234") }
        assertEquals(0, verifications)
        assertTrue(assertFailsWith<EnrollmentPinRequired> {
            phone.inviteTv(original, tv, target, challenge.profile, "0000")
        }.wrong)
        assertEquals(original, phone.vault.read())
        val sent = phone.inviteTv(original, tv, target, challenge.profile, "1234")
        val offer = sent.invitations().single()
        assertTrue(offer.sent)
        assertTrue(offer.matches(target.copy(name = "Renamed")))
        assertFalse(offer.matches(target.copy(accountId = "other")))
        assertFalse(offer.matches(target.copy(serverId = "other")))
        assertEquals(sent, phone.inviteTv(sent, tv, target))
        assertEquals(1, approvals)

        val job = sent.rows("invitations").single()
        fun offerFor(row: JsonObject) = sent.replaceRow("invitations", row).invitations().single()
        val queued = offerFor(JsonObject(job - "sent"))
        assertTrue(queued.matches(target))
        assertFalse(queued.sent)
        assertFalse(offerFor(job.set("withdraw", stamp())).matches(target))
        assertFalse(offerFor(job.set("join_id", EARLIEST)).matches(target))
        assertFalse(offerFor(job.set("inbox", random().b64())).matches(target))
        assertFalse(offerFor(job.set("tv", random(16).b64())).matches(target))
        assertFalse(offerFor(job.with("message" to job.value("message").set("expiresAt", EARLIEST))).matches(target))
    }

    @Test
    fun publicProxyKeepsTheValidatedAddressWhenTheDeploymentPinDiffers() = runBlocking {
        val base = "https://proxy.test/prefix"
        val proxyKey = random().b64()
        val calls = mutableListOf<String>()
        val phone = phone(base, random().b64(), SyncTransport { request ->
            val action = request.url.pathSegments.last()
            if (request.url.host == "store.test") {
                return@SyncTransport if (action == "status") SyncResponse(emptyBody.set("last_entry", 0), 200, null)
                else SyncResponse(emptyBody.set("position", 1), 201, null)
            }
            calls += action
            assertTrue(request.url.toString().startsWith("$base/api/v2/"))
            val response = when (action) {
                "identity" -> """{"server_id":"home"}"""
                "capability" -> """{"state":"available","preapprove":true}"""
                "profiles" -> """{"items":[{"id":"main","is_primary":true,"has_pin":false}]}"""
                "preapprove" -> """{"id":"${UUID.randomUUID()}","device_code":"code","expires_at":"${Instant.now().plusSeconds(300)}"}"""
                "preapprovals" -> """{"items":[]}"""
                else -> error("Unexpected request")
            }
            SyncResponse(response.encodeToByteArray().json(), 200, null, proxyKey)
        })
        val result = phone.inviteTv(phone.vault.read(), tv, target)
        assertEquals(listOf("identity", "capability", "profiles"), calls.take(3))
        val message = result.rows("invitations").single().value("message")
        assertEquals(base, message.objects("endpoints").single().str("url"))
    }
}
