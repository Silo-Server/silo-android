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
import java.io.EOFException
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.pairing.CompanionDeviceLoginApprover
import org.siloserver.silo.common.pairing.CompanionPairingAccount
import org.siloserver.silo.common.pairing.CompanionPairingDestination
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.common.pairing.RegistryCompanionPairingServerStore
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.model.auth.DeviceLoginDecisionResponse
import org.siloserver.silo.model.auth.DeviceLoginLookupResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloAuthPlugin
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl

@RunWith(RobolectricTestRunner::class)
class TabletRenewalTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("tablet-renewal", Context.MODE_PRIVATE)
    private var state = emptyBody
    private val vault = object : RecordVault {
        override fun read() = state
        override fun write(doc: JsonObject) { state = doc }
        override fun lockAppKey(item: String) = error("unexpected")
        override fun newWrapKey() = error("unexpected")
        override fun wrapKey(info: JsonObject) = error("unexpected")
    }

    private inner class App {
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val auth = RegistryPairingAuthPort(tokens, registry)
        val tablet = TvSync(context, registry, tokens, auth, vault)
        val active get() = requireNotNull(registry.activeAccount.value)
        suspend fun login(server: String, access: String) {
            tokens.replaceAccountSession(serverId = server, accessToken = access, refreshToken = "refresh-$access",
                expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        }

        fun phone(accountAuth: AuthRepository? = null) = PhoneSync(context, registry, tokens, auth, RegistryCompanionPairingServerStore(registry, tokens),
            object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, tablet = tablet, accountAuth = accountAuth)
    }

    @Test
    fun cancellingSyncLoginRestoresTheViewerAndPreservesBothAccounts() = runBlocking {
        prefs.edit().clear().commit()
        val app = App()
        val saved = app.registry.addOrUpdate("https://studio.example.com")
        app.login(saved, "other")
        val other = app.active.localAccountId
        val otherLogin = app.tokens.savedLoginId(saved, other)
        val home = app.registry.addOrUpdate("https://home.example.com")
        app.login(home, "watching")
        val viewer = app.active.localAccountId
        app.registry.setAccountProfileId(viewer, "primary")
        app.tokens.setProfileIdentity("primary", "proof")
        val phone = app.phone()
        val target = phone.enrollmentLogin(other)
        val sender = launch { phone.renewEnrollment(target, enableSync = true) }
        val visit = withTimeout(5000) { phone.enrollmentRenewals.first() }
        sender.join()
        assertEquals(other, app.active.localAccountId)
        assertTrue(visit.target.enableSync)
        app.registry.setFetchedName(saved, "Studio")
        assertEquals(viewer, AndroidServerRegistry(prefs).activeAccountId.value)
        visit.cancel()
        assertEquals(viewer, app.active.localAccountId)
        assertEquals("primary", app.active.profileId)
        assertEquals("watching", app.tokens.getAccessToken())
        assertEquals("primary", app.tokens.getProfileId())
        assertEquals("proof", app.tokens.getProfileToken())
        assertEquals(otherLogin, app.tokens.savedLoginId(saved, other))
        assertEquals(viewer, AndroidServerRegistry(prefs).activeAccountId.value)

        val cancelRepair = app.registry.selectForSignIn(saved, null)
        assertNull(app.registry.activeAccountId.value)
        cancelRepair()
        assertEquals(viewer, app.active.localAccountId)
        assertEquals("proof", app.tokens.getProfileToken())
    }

    @Test
    fun cancellingAnOlderVisitDoesNotUndoACommittedLoginOrANewerChoice() = runBlocking {
        prefs.edit().clear().commit()
        val app = App()
        val studio = app.registry.addOrUpdate("https://studio.example.com")
        val home = app.registry.addOrUpdate("https://home.example.com")
        app.login(home, "watching")
        val cancel = app.registry.selectForSignIn(studio, null)
        app.login(studio, "confirmed")
        cancel()
        assertEquals("confirmed", app.tokens.getAccessToken())
        val stale = app.registry.selectForSignIn(home, null)
        app.registry.switchToAccount(studio, null)
        app.registry.switchToAccount(home, null)
        stale()
        assertEquals(home, app.registry.activeServerId.value)
        assertNull(app.registry.activeAccountId.value)
    }

    @Test
    fun syncRenewsOnlyTheExpiredSavedLoginAndRejectsChangesDuringRefresh() = runBlocking {
        for (scenario in listOf("success", "unavailable", "wrong-user", "replacement", "changed-server")) {
            prefs.edit().clear().commit()
            val app = App()
            val url = "https://media.example.com"
            val server = app.registry.addOrUpdate(url)
            app.registry.setVerifiedServerId(server, "verified")
            val saved = app.tokens.replaceAccountSession(serverId = server, accessToken = "expired",
                refreshToken = "renew", expiresIn = 0, account = AccountSignIn("saved", "Saved"))
            val login = requireNotNull(app.tokens.savedLoginId(server, saved))
            app.login(server, "active")
            app.tokens.setProfileIdentity("watching", "active-proof")
            val active = app.active.localAccountId
            val calls = mutableListOf<String>()
            val client = HttpClient(MockEngine { request ->
                val path = request.url.encodedPath
                calls.add(path)
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                when (path) {
                    "/api/v2/auth/refresh" -> {
                        if (scenario == "replacement") {
                            app.tokens.replaceAccountSession(serverId = server, accessToken = "replacement",
                                refreshToken = "replacement-refresh", expiresIn = 3600,
                                account = AccountSignIn("saved", "Saved", reauthAccountId = saved))
                            app.registry.switchToAccount(server, active)
                        }
                        if (scenario == "unavailable") respond("{}", HttpStatusCode.ServiceUnavailable, json)
                        else respond("""{"access_token":"fresh","refresh_token":"rotated","expires_in":3600}""",
                            HttpStatusCode.OK, json)
                    }
                    "/api/v2/account/me" -> {
                        if (scenario == "changed-server") app.registry.setVerifiedServerId(server, "changed")
                        val user = if (scenario == "wrong-user") "other" else "saved"
                        respond("""{"id":"$user","username":"Saved","email":"","role":"user"}""", HttpStatusCode.OK, json)
                    }
                    else -> error("Unexpected request")
                }
            }) {
                install(ContentNegotiation) { json(SiloJson) }
                install(SiloAuthPlugin) { tokenManager = app.tokens }
            }
            try {
                val phone = app.phone(AuthRepository(AuthApi(client, ApiV2Gate(app.registry)), app.tokens, app.registry))
                val target = SyncAccount("verified", "saved", "Media", "Saved")
                val session = phone.session(target)
                val scope = AuthScopeSnapshot.profileless(server, url, app.barrier.generation.value, saved)
                if (scenario == "success") {
                    assertEquals(url to mapOf("Authorization" to "Bearer fresh"), session)
                    assertEquals(session, phone.session(target))
                    assertEquals(listOf("/api/v2/auth/refresh", "/api/v2/account/me"), calls)
                    assertEquals("rotated", app.tokens.getRefreshTokenForScope(scope))
                    assertEquals(login, app.tokens.savedLoginId(server, saved))
                    assertEquals("active-proof", phone.session(target.copy(accountId = "sam"))?.second?.get("X-Profile-Token"))
                } else {
                    assertNull(session, scenario)
                    assertEquals("/api/v2/auth/refresh", calls.first())
                }
                if (scenario == "replacement") {
                    assertNotEquals(login, app.tokens.savedLoginId(server, saved))
                    assertEquals("replacement", app.tokens.getAccessTokenForScope(scope))
                }
                assertEquals(active, app.registry.activeAccountId.value)
                assertEquals("active", app.tokens.getAccessToken())
                assertEquals("active-proof", app.tokens.getProfileToken())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun settingsVisitWakesAnIdleInboxWithoutRestartingTheReceiver() = runBlocking {
        val app = App()
        val ready = CompletableDeferred<Unit>()
        val reader = launch { app.tablet.foreground { ready.complete(Unit) } }
        try {
            withTimeout(5_000) {
                ready.await()
                val notice = emptyBody.set("id", "notice").set("label", "Sam")
                state = state.replaceRow("slots", tvSlot("shared").replaceRow("notices", notice))
                app.tablet.requestInboxRefresh()
                assertEquals("Sam", app.tablet.removal.filterNotNull().first())
            }
        } finally {
            reader.cancelAndJoin()
        }
    }

    private fun pendingSlot(): JsonObject {
        val now = System.currentTimeMillis()
        val reader = emptyBody.set("inboxId", random().b64()).set("inboxKey", random().b64())
            .set("readerToken", random().b64()).set("storeURL", "https://store.example.com")
        val initial = tvSlot("shared").with("inbox" to reader).addSecrets()
        val add = emptyBody.set("type", "addServer").set("serverId", "verified").set("accountId", "invitee")
            .set("joinId", stamp(now)).set("issuedAt", stamp(now)).set("expiresAt", stamp(now + 300_000))
            .set("deviceCode", "code").set("fingerprint", initial.rows("secrets").first().str("id"))
            .with("endpoints" to JsonArray(listOf(emptyBody.set("url", "https://media.example.com"))))
        return initial.mail(add, 1, 1, Instant.now())
    }

    @Test
    fun restoredInvitationsDeclineAmbiguousRoutesAndPollOnlyTheLaterSingleEndpoint() = runTest {
        prefs.edit().clear().commit()
        val app = App()
        val pending = pendingSlot()
        val prints = pending.rows("secrets").map { it.str("id") }
        val original = pending.rows("offers").single()
        val extra = emptyBody.set("url", "https://other.example.com")
        val ambiguous = original.with("endpoints" to JsonArray(original.rows("endpoints") + extra))
        val mismatch = original.set("accountId", "wrong").set("url", extra.str("url"))
            .set("fingerprint", prints[1]).set("position", 2)
        // The first Android reader saved the original endpoints and URL without an account name.
        val legacy = JsonObject(original - "accountName").set("accountId", "later")
            .set("fingerprint", prints[2]).set("position", 3)
        state = state.replaceRow("slots", pending.set("cursor", 3).set("entry", 3)
            .with("offers" to JsonArray(listOf(ambiguous, mismatch, legacy))))
        val finished = CompletableDeferred<Unit>()
        val polls = mutableListOf<String>()
        val receiver = TvSync(context, app.registry, app.tokens, app.auth, vault) { request ->
            when (request.url.pathSegments.last()) {
                "identity" -> SyncResponse(emptyBody.set("server_id", "verified"), 200, null)
                "capability" -> SyncResponse(emptyBody.set("state", "available").with("session_binding" to JsonPrimitive(true)), 200, null)
                "poll" -> {
                    polls.add(request.url.host)
                    SyncResponse(emptyBody.set("status", "denied"), 200, null)
                }
                "ack" -> {
                    if (polls.isNotEmpty()) finished.complete(Unit)
                    SyncResponse(emptyBody, 204, null)
                }
                else -> SyncResponse(emptyBody.with("entries" to noItems), 200, null)
            }
        }
        val reader = launch { receiver.readForeground() }
        try {
            val prompt = withTimeout(5_000) { receiver.offerPrompt.filterNotNull().first() }
            assertEquals("later", prompt.account)
            assertEquals("https://media.example.com", prompt.server)
            assertEquals(prints.take(2), slot.stringList("declined"))
            assertEquals(2L, slot.number("acked"))
            prompt.answer(true)
            withTimeout(5_000) { finished.await() }
            assertEquals(listOf("media.example.com"), polls)
            assertEquals(3L, slot.number("acked"))
            assertTrue(slot.rows("offers").isEmpty())
        } finally {
            reader.cancelAndJoin()
        }
    }

    @Test
    fun tvAccountsKeepsOffersAndNoticesQuietAndBindsDecisionsToTheReviewedEntry() = runBlocking {
        val app = App()
        val notice = emptyBody.set("id", "old").set("label", "Removed")
        state = state.replaceRow("slots", pendingSlot().replaceRow("notices", notice))
        var offline = true
        val receiver = TvSync(context, app.registry, app.tokens, app.auth, vault) { request ->
            if (offline) throw EOFException()
            when (request.url.pathSegments.last()) {
                "poll" -> error("A deferred or declined invitation cannot install a session")
                "ack" -> SyncResponse(emptyBody, 204, null)
                else -> SyncResponse(emptyBody.with("entries" to noItems), 200, null)
            }
        }
        withTimeout(10_000) {
            val first = launch { receiver.foregroundTv() }
            val rows = receiver.accountInbox.first { it.size == 2 }
            assertNull(receiver.offerPrompt.value)
            assertNull(receiver.removal.value)
            val invite = rows.single { it.invitation }
            assertEquals("invitee\nhttps://media.example.com", invite.label)
            assertFalse(receiver.respond(invite, true))
            assertTrue(slot.rows("offers").isNotEmpty())
            first.cancelAndJoin()
            assertTrue(receiver.accountInbox.value.isEmpty())
            assertTrue(slot.stringList("declined").isEmpty())

            offline = false
            val second = launch { receiver.foregroundTv() }
            val restored = receiver.accountInbox.first { it.size == 2 }
            assertEquals(invite.key, restored.single { it.invitation }.key)
            assertTrue(receiver.respond(restored.single { !it.invitation }, false))
            receiver.accountInbox.first { it.size == 1 }
            assertTrue(slot.rows("notices").isEmpty())
            assertTrue(receiver.respond(invite, false))
            receiver.accountInbox.first { it.isEmpty() }
            assertEquals(1, slot.stringList("declined").size)
            assertFalse(receiver.respond(invite, true))
            second.cancelAndJoin()
        }
    }

    @Test
    fun unansweredNoticeYieldsToAnOfferAndSurvivesUntilDismissal() = runTest {
        val app = App()
        val notice = emptyBody.set("id", "old").set("label", "Removed")
        state = state.replaceRow("slots", pendingSlot().replaceRow("notices", notice))
        val receiver = TvSync(context, app.registry, app.tokens, app.auth, vault) {
            SyncResponse(emptyBody.with("entries" to noItems), 200, null)
        }
        val reader = launch { receiver.readForeground() }
        assertEquals("Removed", receiver.removal.filterNotNull().first())
        withTimeout(61_000) { assertEquals("invitee", receiver.offerPrompt.filterNotNull().first().account) }
        assertNull(receiver.removal.value)
        assertEquals(notice, slot.rows("notices").single())
        receiver.requestInboxRefresh()
        receiver.offerPrompt.filterNotNull().first().dismiss()
        withTimeout(1_000) { assertEquals("Removed", receiver.removal.filterNotNull().first()) }
        assertEquals(notice, slot.rows("notices").single())
        receiver.dismissRemoval()
        receiver.offerPrompt.filterNotNull().first()
        assertTrue(slot.rows("notices").isEmpty())
        reader.cancelAndJoin()
    }

    @Test
    // The token manager follows registry changes on Dispatchers.Default.
    // Use a real timeout so the test clock cannot outrun its mutex release.
    fun cancellationBetweenPollCallbackAndDispatchSavesTheApprovalWithoutInstallingIt() = runBlocking {
        prefs.edit().clear().commit()
        val app = App()
        state = state.replaceRow("slots", pendingSlot())
        val callback = CompletableDeferred<CancellableContinuation<SyncResponse>>()
        var polls = 0
        val acked = CompletableDeferred<Unit>()
        val http = SyncTransport { request ->
            when (request.url.pathSegments.last()) {
                "identity" -> SyncResponse(emptyBody.set("server_id", "verified"), 200, null)
                "capability" -> SyncResponse(emptyBody.set("state", "available").with("session_binding" to JsonPrimitive(true)), 200, null)
                "poll" -> {
                    polls++
                    suspendCancellableCoroutine { callback.complete(it) }
                }
                "ack" -> {
                    acked.complete(Unit)
                    SyncResponse(emptyBody, 204, null)
                }
                else -> SyncResponse(emptyBody.with("entries" to noItems), 200, null)
            }
        }
        fun App.reader() = TvSync(context, registry, tokens, auth, vault, http = http)
        val first = app.reader()
        val before = launch { first.readForeground() }
        first.offerPrompt.filterNotNull().first().answer(true)
        val user = emptyBody.set("id", "invitee").set("username", "Jo").set("email", "jo@example.com").set("role", "user")
        val tokens = emptyBody.set("access_token", "issued").set("refresh_token", "renew")
            .set("expires_in", 3600).with("user" to user)
        callback.await().resume(SyncResponse(emptyBody.set("status", "approved").with("tokens" to tokens), 200, null))
        assertTrue(slot.rows("received").isEmpty())
        before.cancelAndJoin()
        assertEquals("issued", slot.rows("received").single().value("tokens").str("access_token"))
        assertFalse(acked.isCompleted)
        assertNull(app.tokens.getAccessToken())
        val restarted = App()
        val second = restarted.reader()
        val retry = launch { second.readForeground() }
        second.offerPrompt.filterNotNull().first().answer(true)
        withTimeout(10_000) { acked.await() }
        retry.cancelAndJoin()
        assertEquals(1, polls)
        assertEquals("issued", restarted.tokens.getAccessToken())
        assertTrue(slot.rows("received").isEmpty())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun retirementWakesAtCapacityExpiryWithoutPollingIdleReaders() = runTest {
        val app = App()
        val start = System.currentTimeMillis()
        val due = start + 180_000
        val retired = List(64) { emptyBody.set("id", random().b64()).set("until", stamp(due)) }
        val waiting = tvSlot("waiting").with("inbox" to pendingSlot().value("inbox"),
            "retiredSecrets" to JsonArray(retired)).addSecrets()
        val spent = waiting.rows("secrets").first().str("id")
        val idle = tvSlot("idle").with("inbox" to pendingSlot().value("inbox")).addSecrets()
        state = state.replaceRow("slots", waiting.with("refresh" to listOf(spent).asStrings())).replaceRow("slots", idle)
        val reads = mutableListOf<String>()
        var notes = 0
        val receiver = TvSync(context, app.registry, app.tokens, app.auth, vault,
            clock = { Instant.ofEpochMilli(start + testScheduler.currentTime) }) { request ->
            if (request.method == "GET") {
                reads.add(request.url.pathSegments.last())
                SyncResponse(emptyBody.with("entries" to noItems), 200, null)
            } else {
                notes++
                SyncResponse(emptyBody, 204, null)
            }
        }
        val reader = launch { receiver.readForeground() }
        testScheduler.advanceTimeBy(180_000)
        assertEquals(2, reads.size)
        assertEquals(0, notes)
        testScheduler.runCurrent()
        val saved = requireNotNull(state.member("slots", "waiting"))
        assertEquals(waiting.value("inbox").str("inboxId"), reads.last())
        assertTrue(saved.member("retiredSecrets", spent) != null)
        assertNull(saved.member("secrets", spent))
        assertEquals(16, saved.rows("secrets").size)
        assertTrue(saved.stringList("refresh").isEmpty())
        testScheduler.advanceTimeBy(180_000)
        assertEquals(3, reads.size)
        assertEquals(1, notes)
        reader.cancelAndJoin()
    }

    @Test
    // This restart also waits for the token manager on Dispatchers.Default.
    fun changedIdentityAfterPollRetainsApprovalUntilTheViewerRetriesOnRestart() = runBlocking {
        prefs.edit().clear().commit()
        state = state.replaceRow("slots", pendingSlot())
        val app = App()
        val server = app.registry.addOrUpdate("https://media.example.com")
        app.registry.setVerifiedServerId(server, "verified")
        app.login(server, "before")
        val rejected = CompletableDeferred<Unit>()
        val acked = CompletableDeferred<Unit>()
        var polls = 0
        val http = SyncTransport { request ->
            when (request.url.pathSegments.last()) {
                "identity" -> SyncResponse(emptyBody.set("server_id", "verified"), 200, null)
                "capability" -> SyncResponse(emptyBody.set("state", "available").with("session_binding" to JsonPrimitive(true)), 200, null)
                "poll" -> {
                    polls++
                    app.login(server, "intervening")
                    val user = emptyBody.set("id", "invitee").set("username", "Jo").set("email", "jo@example.com").set("role", "user")
                    val tokens = emptyBody.set("access_token", "issued").set("refresh_token", "renew")
                        .set("expires_in", 3600).with("user" to user)
                    SyncResponse(emptyBody.set("status", "approved").with("tokens" to tokens), 200, null)
                }
                "ack" -> {
                    acked.complete(Unit)
                    SyncResponse(emptyBody, 204, null)
                }
                else -> {
                    if (slot.rows("received").isNotEmpty()) rejected.complete(Unit)
                    SyncResponse(emptyBody.with("entries" to noItems), 200, null)
                }
            }
        }
        fun App.reader() = TvSync(context, registry, tokens, auth, vault, http = http)
        val first = app.reader()
        val before = launch { first.readForeground() }
        first.offerPrompt.filterNotNull().first().answer(true)
        withTimeout(10_000) { rejected.await() }
        before.cancelAndJoin()
        assertFalse(acked.isCompleted)
        assertEquals("intervening", app.tokens.getAccessToken())
        assertEquals(0, slot.ackThrough())
        val declined = slot.retireOffer(slot.rows("offers").single(), declined = true)
        assertEquals("issued", declined.rows("logouts").single().str("access"))
        assertTrue(declined.rows("received").isEmpty())
        val restarted = App()
        val second = restarted.reader()
        val retry = launch { second.readForeground() }
        second.offerPrompt.filterNotNull().first().answer(true)
        withTimeout(10_000) { acked.await() }
        retry.cancelAndJoin()
        assertEquals(1, polls)
        assertEquals("issued", restarted.tokens.getAccessToken())
        assertEquals("invitee", slot.rows("accounts").single().str("accountId"))
        assertTrue(slot.rows("received").isEmpty() && slot.rows("logouts").isEmpty() && slot.rows("offers").isEmpty())
        assertEquals(1, slot.number("acked"))
    }

    @Test
    fun laterAccountFailureFinishesTheInboxForTheSuccessfulAccount() = runTest {
        for (failure in listOf("lookup", "decline", "cancel", "unavailable", "denyFailed", "eof")) {
            prefs.edit().clear().commit()
            val app = App()
            val url = "https://media.example.com"
            val server = app.registry.addOrUpdate(url)
            app.registry.setVerifiedServerId(server, "verified")
            val choices = listOf("a", "b", "c").map { name ->
                app.tokens.replaceAccountSession(serverId = server, accessToken = name, refreshToken = "refresh-$name",
                    expiresIn = 3600, account = AccountSignIn(name, name))
                CompanionPairingDestination(CompanionPairingServer(server, url, "Media"),
                    CompanionPairingAccount(app.active.localAccountId, name))
            }
            val id = random(16).b64()
            val member = emptyBody.set("server_id", "verified").set("account_id", "a").set("at", stamp())
                .set("server_name", "Media").set("address", url).set("tls_pin", random().b64()).set("device_kid", random(16).b64())
            val local = emptyBody.set("id", id).set("record", random(16).b64()).set("token", random().b64())
                .set("store", "https://store.example.com").with("doc" to initialList(id, "Phone", stamp()).applyAccount(member, id))
            val http = SyncTransport { request ->
                if (request.method == "POST") SyncResponse(emptyBody.set("inbox_id", random().b64()), 201, null)
                else if (request.url.pathSegments.last() == "capability") {
                    SyncResponse(emptyBody.set("state", "available").with("session_binding" to JsonPrimitive(true)), 200, null)
                } else SyncResponse(emptyBody.set("server_id", "verified"), 200, null)
            }
            val first = random().b64()
            val second = random().b64()
            val answers = Channel<JsonObject>(Channel.UNLIMITED)
            var confirming = false
            var cancelledPrompt = false
            var reading = false
            val sent = mutableListOf<String>()
            val relay = object : SyncChannel {
                override suspend fun send(type: String, fields: JsonObject) {
                    sent += type
                    if (type == "pushServer") {
                        val code = fields.str("accountId")
                        answers.send(emptyBody.set("type", "deviceStarted").set("serverURL", url).set("userCode", code)
                            .set("matchCode", "match").set("binding", if (code == "a") first else second))
                    } else {
                        assertFalse(reading)
                        answers.send(emptyBody.set("type", "tvFingerprints").with("fingerprints" to listOf(random().b64()).asStrings()))
                    }
                }
                override suspend fun receive(): JsonObject {
                    check(!reading)
                    reading = true
                    return try {
                        answers.receive()
                    } finally {
                        reading = false
                    }
                }
                override suspend fun finish() { sent += "done" }
            }
            var failures = 0
            val approver = object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) =
                    if (code == "b" && (failure == "unavailable" || (failure == "lookup" && failures == 0))) {
                        failures++
                        ApiResult.Error(503, "unreachable", "unreachable")
                    } else ApiResult.Success(DeviceLoginLookupResponse(status = "pending", userCode = code,
                        matchCode = "match", binding = if (code == "a") first else second))
                override suspend fun approve(destination: CompanionPairingDestination, code: String): ApiResult<DeviceLoginDecisionResponse> {
                    assertEquals("a", code)
                    answers.send(emptyBody.set("type", "serverResult").set("serverURL", url).set("status", "signedIn"))
                    return ApiResult.Success(DeviceLoginDecisionResponse("approved"))
                }
                override suspend fun deny(destination: CompanionPairingDestination, code: String): ApiResult<DeviceLoginDecisionResponse> {
                    assertEquals("b", code)
                    if (failure == "denyFailed" || failure == "eof") return ApiResult.Error(503, "unreachable", "unreachable")
                    answers.send(emptyBody.set("type", "serverResult").set("serverURL", url).set("status", "failed"))
                    return ApiResult.Success(DeviceLoginDecisionResponse("denied"))
                }
            }
            val request = TvPairingRequest(relay, emptyBody.set("tvName", "TV").set("tvDeviceId", "tv"))
            val outcomes = mutableListOf<Boolean>()
            var saved = emptyBody
            suspend fun send() {
                SyncTvSender(http, app.registry, approver).send(local, request, choices, {
                    vault.write(local.queueTvCheckpoint(it, request))
                    saved = it.value("device")
                },
                    { choice, _ ->
                        if (choice == choices[1] && failure == "eof") {
                            confirming = true
                            answers.close(EOFException("TV disconnected"))
                            try {
                                awaitCancellation()
                            } finally {
                                cancelledPrompt = true
                            }
                        }
                        if (choice == choices[1] && failure == "cancel") throw CancellationException("cancelled")
                        choice == choices.first()
                    }) { _, error -> outcomes.add(error == TvOutcome.SignedIn) }
            }
            if (failure == "eof") {
                withTimeout(1_000) { assertFailsWith<EOFException> { send() } }
                assertTrue(confirming && cancelledPrompt)
            } else {
                val result = assertFailsWith<Exception> { send() }
                if (failure == "cancel") assertTrue(result is CancellationException)
            }
            assertFalse(reading)
            assertEquals(listOf(true, false, false), outcomes)
            val restored = vault.read().toString().encodeToByteArray().json()
            if (failure in setOf("unavailable", "denyFailed", "eof")) {
                if (failure == "unavailable") assertEquals(2, failures)
                assertEquals(listOf("pushServer", "pushServer"), sent)
                val device = restored.book().publicDevice(saved.str("id"))
                assertEquals(first, device.rows("tv_bindings").single().str("binding"))
                assertEquals(listOf("a · Media"), restored.tvRecoveryLabels(device))
                assertEquals(setOf(choices.first().key), request.awaitingInbox.keys)
                assertFalse("pending_tv_inboxes" in restored.book())
                continue
            }
            assertTrue(request.awaitingInbox.isEmpty())
            assertTrue(restored.rows("pending_tv_inboxes").isEmpty())
            assertEquals(listOf("pushServer", "pushServer", "tvInbox", "done"), sent)
            assertEquals(1, saved.value("inbox").stringList("fingerprints").size)
            assertEquals(saved.str("added_at"), saved.value("changed").str("inbox"))
        }
    }

    private suspend fun expiredPairing(): App {
        prefs.edit().clear().commit()
        val app = App()
        val server = app.registry.addOrUpdate("https://media.example.com")
        app.registry.setVerifiedServerId(server, "verified")
        app.login(server, "original")
        val id = app.active.localAccountId
        val row = emptyBody.set("id", "binding").set("localServer", server).set("localAccount", id)
            .set("accountId", "sam").set("serverId", "verified").set("joinId", "join").set("name", "Sam")
            .set("login", requireNotNull(app.tokens.savedLoginId(server, id)))
        state = emptyBody.replaceRow("slots", tvSlot("household").replaceRow("accounts", row))
        app.tokens.invalidateSession()
        assertTrue(app.active.needsSignIn)
        return app
    }

    private val slot get() = state.rows("slots").single()
    private fun withdraw() {
        state = state.replaceRow("slots", slot.replaceRow("withdrawn", slot.rows("accounts").single()))
    }

    @Test
    fun canceledRenewalAndPendingRemovalStillRequirePairingAfterRestart() = runTest {
        val app = expiredPairing()
        val expired = app.active
        val prior = slot
        assertTrue(app.tablet.requiresPairing(expired))
        assertFalse(app.tablet.requiresPairing(expired.copy(localAccountId = "other")))
        assertFalse(app.tablet.requiresPairing(expired.copy(serverUserId = "other")))
        assertEquals(prior, slot)
        withdraw()
        val restarted = App()
        restarted.tablet.applyRemovals(slot)
        assertTrue(restarted.tablet.requiresPairing(restarted.active))
        assertEquals(prior.rows("accounts"), slot.rows("accounts"))
        assertNull(restarted.tokens.getAccessToken())
        assertTrue(slot.rows("logouts").isEmpty())
    }

    @Test
    fun freshPairingRecoversOnlyItsBoundLoginAndOldRemovalCannotSignItOut() = runTest {
        val app = expiredPairing()
        val expired = app.active
        withdraw()
        val old = slot
        val pending = emptyBody.set("serverId", "verified").set("accountId", "sam").set("joinId", "new-join")
            .set("name", "Sam").set("binding", "fresh-binding").set("accessHash", "fresh".encodeToByteArray().hash().b64())
        val staged = tvSlot("fresh-device").with("installing" to pending)
        state = state.replaceRow("slots", staged)
        app.login(expired.serverId, "fresh")
        val restarted = App()
        val recovered = restarted.tablet.reconcileLogin(staged)
        restarted.tablet.applyRemovals(old)
        val owner = restarted.tablet.profileOwners().getValue(expired.localAccountId)
        assertEquals("fresh-device", owner.owner)
        assertNotEquals(old.rows("accounts").single().str("login"), owner.loginId)
        assertEquals("fresh-binding", recovered.rows("accounts").single().str("binding"))
        assertEquals("fresh", restarted.tokens.getAccessToken())
        assertFailsWith<IllegalArgumentException> { restarted.phone().enrollmentLogin() }
        val removed = recovered.replaceRow("withdrawn", pending.set("id", "new-removal"))
        val result = restarted.tablet.applyRemovals(removed)
        assertNull(App().tokens.getAccessToken())
        assertEquals(owner.loginId, result.rows("notices").single().str("id"))
        assertEquals("fresh", result.rows("logouts").single().str("access"))
    }

    @Test
    fun staleCompletionCannotDisownAPairingOrAttachItsBindingToManualTokens() = runTest {
        val app = expiredPairing()
        val original = slot
        app.login(app.active.serverId, "current")
        assertFalse(app.tablet.manualSignIn(app.active, "stale"))
        assertEquals(original, slot)
        assertTrue(App().tablet.profileOwners().isEmpty())
        app.registry.setVerifiedServerId(app.active.serverId, "another")
        assertTrue(app.tablet.manualSignIn(app.active, "current"))
        assertEquals(original, slot)
        app.tokens.invalidateSession()
        assertFalse(app.tablet.requiresPairing(app.active))
    }

    @Test
    fun manualLoginCanReuseTheAccountWithoutInheritingTheOldJoin() = runTest {
        val app = expiredPairing()
        val expired = app.active
        withdraw()
        app.registry.switchToAccount(expired.serverId, null)
        app.login(expired.serverId, "manual")
        assertEquals(expired.localAccountId, app.active.localAccountId)
        assertTrue(app.tablet.manualSignIn(app.active, "manual"))
        assertEquals("manual", app.tokens.getAccessToken())
        assertTrue(slot.rows("logouts").isEmpty())
        assertTrue(slot.rows("accounts").isEmpty())
        assertEquals(expired.localAccountId, App().phone().enrollmentLogin().account)
        app.tokens.invalidateSession()
        assertFalse(App().tablet.requiresPairing(app.active))
    }
}
