package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okio.Buffer
import java.security.SecureRandom
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.RegistryCompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository

@RunWith(RobolectricTestRunner::class)
class SyncSavedLoginRecoveryTest {
    private val url = "https://media.example.com"
    private val deviceSeed = SyncSigningKey.seed()
    private val device = SyncSigningKey.fromSeed(deviceSeed)
    private val pin = random()
    private val challenge = random()
    private val target = SyncAccount("deployment", "saved", "Media", "Saved")

    private fun enrolled(server: String, account: String, login: String, cancelWrite: Boolean): RecordVault {
        val id = random(16).b64()
        val now = stamp()
        val edit = emptyBody.set("server_id", target.serverId).set("account_id", target.accountId)
            .set("at", now).set("server_name", "Media").set("address", url).set("device_kid", device.kid).set("tls_pin", pin.b64())
        val doc = initialList(id, "Phone", now).applyAccount(edit, id)
        val owner = emptyBody.set("server", server).set("account", account).set("login", login).set("alias", "device").set("join", now)
        val state = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id).with("doc" to doc, "accounts" to emptyBody.with(target.key() to owner))
        return object : RecordVault {
            override fun read() = state
            override fun write(doc: JsonObject) {
                if (cancelWrite) throw CancellationException("deferred write cancelled")
                error("Unexpected vault replacement")
            }
            override fun signingKey(id: String, create: Boolean): SyncSigningKey {
                check(!create && id == "device")
                return SyncSigningKey.fromSeed(deviceSeed)
            }
            override fun lockAppKey(item: String) = error("Unexpected")
            override fun newWrapKey() = error("Unexpected")
            override fun wrapKey(info: JsonObject) = error("Unexpected")
        }
    }

    private fun reply(envelope: JsonObject, person: String? = null): JsonObject {
        check(envelope.str("kid") == (person ?: device.kid))
        val reply = envelope.str("payload").raw().json().str("reply_key").raw(KEM_PUBLIC_KEY_LENGTH)
        val enc = MLKEMGenerator(SecureRandom()).generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, reply))
        val epk = enc.encapsulation
        val key = (enc.secret + epk + reply).derive(challenge, "$SYNC_PROTOCOL_VERSION.reply")
        val user = emptyBody.set("id", "saved").set("username", "Saved").set("email", "s@example.com").set("role", "user")
        val tokens = emptyBody.set("access_token", "fresh").set("refresh_token", "rotated").set("expires_in", 3600).with("user" to user)
        val data = emptyBody.set("status", "signed_in").set("account_id", "saved").with("tokens" to tokens,
            "local_route" to emptyBody.set("spki_sha256", Base64.getEncoder().encodeToString(pin)))
        val body = if (person == null) data else data.set("person_key_id", person)
        val sealed = key.seal(body.toString().encodeToByteArray(), byteArrayOf())
        return emptyBody.set("epk", epk.b64()).set("nonce", sealed.copyOf(12).b64())
            .set("ciphertext", sealed.copyOfRange(12, sealed.size).b64())
    }

    @Test fun enrollingAnotherSavedLoginRotatesOnlyItsOwnCredentials() = enrollment(password = false)
    @Test fun passwordOnlyMembershipUsesTheReviewedLoginWithoutCreatingKeys() = enrollment(password = true)

    private fun enrollment(password: Boolean) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("sync-enrollment", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val server = registry.addOrUpdate(url)
        registry.setVerifiedServerId(server, target.serverId)
        val slot = tokens.replaceAccountSession(serverId = server, accessToken = "saved", refreshToken = "old",
            expiresIn = 3600, account = AccountSignIn("saved", "Saved"))
        val marker = requireNotNull(tokens.savedLoginId(server, slot))
        val viewer = tokens.replaceAccountSession(serverId = server, accessToken = "active", refreshToken = "current",
            expiresIn = 3600, account = AccountSignIn("current", "Current"))
        registry.setAccountProfileId(viewer, "viewer")
        tokens.setProfileIdentity("viewer", "proof")
        val original = enrolled(server, slot, marker, false)
        val vault = object : RecordVault by original {
            var local = emptyBody
            override fun read() = local
            override fun write(doc: JsonObject) { local = doc }
            override fun signingKey(id: String, create: Boolean): SyncSigningKey {
                check(!password && create)
                return SyncSigningKey.fromSeed(deviceSeed)
            }
        }
        var enrollments = 0
        val transport = SyncTransport { request ->
            if (request.url.pathSegments.last() == "options") throw IOException("store unavailable")
            request.header("Authorization")?.let {
                assertEquals(if (request.url.pathSegments.last() == "connections") "Bearer fresh" else "Bearer saved", it)
            }
            val body = when (request.url.pathSegments.last()) {
                "identity" -> emptyBody.set("server_id", target.serverId)
                "capability" -> if (password) emptyBody.set("server_id", target.serverId).set("state", "disabled") else
                    """{"server_id":"deployment","state":"available","protocol":"silo-sync-v2",
                        "signature_suites":["ML-DSA-44-SHA256-KID"],"sealed_reply_suites":["MLKEM768-HKDF-SHA256-AES256GCM"],"enroll":true}"""
                        .encodeToByteArray().json()
                "me" -> emptyBody.set("id", "saved").set("username", "Saved").set("role", "user").also { enrollments++ }
                "session" -> """{"manage":true,"approve":false}""".encodeToByteArray().json()
                "profiles" -> """{"items":[{"id":"main","is_primary":true,"has_pin":false}]}""".encodeToByteArray().json()
                "keys", "connections" -> emptyBody
                "challenge" -> emptyBody.set("server_id", target.serverId).set("challenge", challenge.b64()).set("server_time", 1)
                "enroll" -> {
                    enrollments++
                    val input = Buffer().also { request.body!!.writeTo(it) }.readByteArray().json()
                    reply(input.value("message"), input.str("person_key").raw(SIGNING_COMMITMENT_LENGTH).kid())
                }
                else -> error("Unexpected request")
            }
            SyncResponse(body, 200, null)
        }
        val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            RegistryCompanionPairingServerStore(registry, tokens, barrier), object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, vault = vault, http = transport)
        phone.reload()
        val saved = phone.state.value.savedLogins.single { it.localId == slot }
        val session = phone.prepareEnrollment(SyncPanelRequest(entry = SyncEntry.Enroll, login = saved))
        session.start { IdentityChoice.Cancel }
        assertEquals(MembershipOutcome.Enrolled, session.state.value.results.getValue(slot).membership)
        assertEquals(EnrollmentFailure.Retry, session.state.value.activationFailure)
        session.retryActivation()
        assertEquals(1, enrollments)
        assertEquals(viewer, registry.activeAccountId.value)
        assertEquals("active", tokens.getAccessToken())
        assertEquals("proof", tokens.getProfileToken())
        assertEquals(marker, tokens.savedLoginId(server, slot))
        val scope = AuthScopeSnapshot.profileless(server, url, barrier.generation.value, slot)
        assertEquals(if (password) "saved" else "fresh", tokens.getAccessTokenForScope(scope))
        val listing = requireNotNull(vault.read().book().server(target.serverId))
        assertEquals(if (password) "password" else "key", listing.str("sign_in"))
        assertEquals(!password, "person_key" in requireNotNull(listing.account(target.accountId)))
    }

    @Test fun committedIntroductionSurvivesAStalledStore() = restore(stallBeforeCommit = false)
    @Test fun timeoutBeforeCommitLeavesTheWorkingLoginActive() = restore(stallBeforeCommit = true)

    private fun restore(stallBeforeCommit: Boolean) = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("sync-restore", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val server = registry.addOrUpdate(url)
        registry.setVerifiedServerId(server, target.serverId)
        val viewer = tokens.replaceAccountSession(serverId = server, accessToken = "active", refreshToken = "current",
            expiresIn = 3600, account = AccountSignIn("current", "Current"))
        val original = enrolled(server, "old", "previous", false)
        val vault = object : RecordVault by original {
            var local = original.read().set("record", random(16).b64()).set("version", 1)
                .set("store", "https://store.example.com").set("token", "device")
                .accessStatus(target, AccountAccess.Waiting)
            override fun read() = local
            override fun write(doc: JsonObject) { local = doc }
        }
        val storeStarted = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val transport = SyncTransport { request ->
            if (request.url.host == "store.example.com") {
                storeStarted.complete(Unit)
                finish.await()
                throw IOException("store offline")
            }
            val body = when (request.url.pathSegments.last()) {
                "identity" -> emptyBody.set("server_id", target.serverId)
                "capability" -> """{"server_id":"deployment","state":"available","protocol":"silo-sync-v2",
                    "signature_suites":["ML-DSA-44-SHA256-KID"],"sealed_reply_suites":["MLKEM768-HKDF-SHA256-AES256GCM"],"sign_in":true}""".encodeToByteArray().json()
                "challenge" -> emptyBody.set("server_id", target.serverId).set("challenge", challenge.b64()).set("server_time", 1)
                "sign-in" -> {
                    if (stallBeforeCommit) awaitCancellation()
                    reply(Buffer().also { request.body!!.writeTo(it) }.readByteArray().json())
                }
                "connections" -> emptyBody
                else -> error("Unexpected request")
            }
            SyncResponse(body, 200, null)
        }
        val client = HttpClient(MockEngine { error("Unexpected request") })
        try {
            val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
                RegistryCompanionPairingServerStore(registry, tokens, barrier), object : CompanionDeviceLoginApprover {
                    override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                    override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                    override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                }, barrier, object : CleartextOriginConsent {
                    override suspend fun isApproved(origin: String) = false
                }, accountAuth = AuthRepository(AuthApi(client, ApiV2Gate(registry)), tokens, registry),
                vault = vault, http = transport)
            val result = phone.introduceAccounts(vault.read())
            assertEquals(viewer, registry.activeAccountId.value)
            assertEquals("active", tokens.getAccessToken())
            if (stallBeforeCommit) {
                assertEquals(AccountAccess.Offline, result.access(target))
                assertEquals(1, registry.accounts.value.size)
                assertTrue(!storeStarted.isCompleted)
            } else {
                assertEquals(AccountAccess.Connected, result.access(target))
                val saved = registry.accounts.value.single { it.serverUserId == target.accountId }
                assertEquals(tokens.savedLoginId(server, saved.localAccountId), result.value("accounts").value(target.key()).str("login"))
                assertTrue(result.rows("edits").isNotEmpty())
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    withTimeout(5000) { storeStarted.await() }
                }
            }
        } finally {
            finish.complete(Unit)
            client.close()
        }
    }

    @Test
    fun matchingRechecksThePublishedListAndTheExactSavedLogin() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("sync-device-match", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val server = registry.addOrUpdate(url)
        registry.setVerifiedServerId(server, target.serverId)
        suspend fun login(user: String) = tokens.replaceAccountSession(serverId = server, accessToken = user,
            refreshToken = "refresh", expiresIn = 3600, account = AccountSignIn(user, user))
        val extra = login("extra")
        val viewer = login(target.accountId)
        val original = enrolled(server, viewer, requireNotNull(tokens.savedLoginId(server, viewer)), false)
        val vault = object : RecordVault by original {
            val saved = original.read().set("record", random(16).b64()).set("version", 1)
                .set("store", "https://store.example.com").set("token", "device")
            override fun read() = saved
        }
        var offline = false
        val transport = SyncTransport { request ->
            check(request.url.host == "store.example.com" && request.header("If-None-Match") == "\"1\"")
            if (offline) throw IOException("offline")
            SyncResponse(emptyBody, 304, null)
        }
        val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            RegistryCompanionPairingServerStore(registry, tokens, barrier), object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, vault = vault, http = transport)
        val review = phone.readDeviceMatch()
        assertTrue(review.summary.canRemove)
        assertEquals(extra, review.summary.remove.single().localId)
        val remove: ReviewedSignOut = { sid, slot, login, check ->
            check()
            tokens.signOutAccount(sid, slot, login)
        }
        val switch: suspend (String, String) -> Unit = { _, _ -> error("The viewer should remain active") }
        offline = true
        assertFailsWith<IOException> { phone.removeForMatch(review, switch, remove) }
        offline = false
        assertEquals(extra, login("extra"))
        registry.switchToAccount(server, viewer)
        assertFailsWith<SyncReviewChanged> { phone.removeForMatch(review, switch, remove) }
        assertEquals(2, registry.accounts.value.size)
        phone.removeForMatch(phone.readDeviceMatch(), switch, remove)
        assertEquals(viewer, registry.accounts.value.single().localAccountId)
        assertEquals(viewer, registry.activeAccountId.value)
    }

    @Test fun anExpiredInactiveLoginCanUseItsEnrolledKey() = exercise("recover")
    @Test fun interveningSwitchDropsTheLateRecovery() = exercise("switch")
    @Test fun cancellationReleasesTheOriginalVaultLock() = exercise("cancel")
    @Test fun aDeferredVaultFailurePreservesTheOriginalError() = exercise("failure")
    @Test fun aCancelledDeferredWritePropagatesEvenAfterAnEarlierFailure() = exercise("cancelWrite")

    private fun exercise(scenario: String) = runBlocking {
        val failSignIn = scenario == "failure" || scenario == "cancelWrite"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("sync-key-recovery", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val server = registry.addOrUpdate(url)
        registry.setVerifiedServerId(server, target.serverId)
        val account = tokens.replaceAccountSession(serverId = server, accessToken = "expired", refreshToken = "spent",
            expiresIn = 0, account = AccountSignIn("saved", "Saved"))
        val login = requireNotNull(tokens.savedLoginId(server, account))
        val active = tokens.replaceAccountSession(serverId = server, accessToken = "active", refreshToken = "current",
            expiresIn = 3600, account = AccountSignIn("current", "Current"))
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v2/auth/refresh" -> respond("""{"type":"urn/test/invalid_token","title":"Expired","status":401}""",
                    HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/problem+json"))
                "/api/v2/account/me" -> {
                    check(request.headers[HttpHeaders.Authorization] == "Bearer fresh")
                    respond("""{"id":"saved","username":"Saved","email":"","role":"user"}""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> error("Unexpected request")
            }
        }) {
            install(ContentNegotiation) { json(SiloJson) }
            install(SiloAuthPlugin) { tokenManager = tokens }
        }
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val transport = SyncTransport { request ->
            val body = when (request.url.pathSegments.last()) {
                "identity" -> emptyBody.set("server_id", target.serverId)
                "capability" -> """{"server_id":"deployment","state":"available","protocol":"silo-sync-v2",
                    "signature_suites":["ML-DSA-44-SHA256-KID"],"sealed_reply_suites":["MLKEM768-HKDF-SHA256-AES256GCM"],"sign_in":true}""".encodeToByteArray().json()
                "challenge" -> emptyBody.set("server_id", target.serverId).set("challenge", challenge.b64()).set("server_time", 1)
                "sign-in" -> {
                    started.complete(Unit)
                    finish.await()
                    if (failSignIn) throw SyncProblem(401, "signature_invalid", null)
                    reply(Buffer().also { request.body!!.writeTo(it) }.readByteArray().json())
                }
                else -> error("Unexpected key request")
            }
            SyncResponse(body, 200, null)
        }
        val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            RegistryCompanionPairingServerStore(registry, tokens, barrier), object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("Unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("Unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, accountAuth = AuthRepository(AuthApi(client, ApiV2Gate(registry)), tokens, registry),
            vault = enrolled(server, account, login, cancelWrite = scenario == "cancelWrite"), http = transport)
        tokens.recoverWithKey = phone::recoverExpiredLogin
        try {
            withTimeout(10_000) {
                val lookup = async {
                    if (failSignIn) {
                        val original = IOException("original")
                        suspend fun failOperation(): Nothing = phone.run {
                            assertNull(phone.session(target))
                            throw original
                        }
                        if (scenario == "cancelWrite") {
                            val cancel = assertFailsWith<CancellationException> { failOperation() }
                            assertEquals("deferred write cancelled", cancel.message)
                        } else {
                            val failure = assertFailsWith<IOException> { failOperation() }
                            assertEquals("original", failure.message)
                            // Coroutine stack recovery can wrap the original exception.
                            assertEquals("Unexpected vault replacement", original.suppressed.single().message)
                        }
                        null
                    } else phone.run { phone.session(target) }
                }
                started.await()
                fun scope() = AuthScopeSnapshot.profileless(server, url, barrier.generation.value, account)
                assertFailsWith<IOException> { phone.recoverExpiredLogin(scope()) }
                if (scenario == "switch") {
                    registry.switchToAccount(server, account)
                    registry.switchToAccount(server, active)
                }
                if (scenario == "cancel") lookup.cancelAndJoin()
                finish.complete(Unit)
                when (scenario) {
                    "cancel" -> assertTrue(lookup.isCancelled)
                    "switch", "failure", "cancelWrite" -> assertNull(lookup.await())
                    else -> assertEquals("Bearer fresh", lookup.await()?.second?.get("Authorization"))
                }
                assertEquals(if (scenario == "recover") "rotated" else "spent", tokens.getRefreshTokenForScope(scope()))
                assertEquals(login, tokens.savedLoginId(server, account))
                assertEquals(active, registry.activeAccountId.value)
                assertEquals("active", tokens.getAccessToken())
                phone.run { }
            }
        } finally {
            client.close()
        }
    }
}
