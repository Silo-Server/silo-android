package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl

@RunWith(RobolectricTestRunner::class)
class TvInstallationReceiptTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("tv-install-receipt", Context.MODE_PRIVATE)
    private val url = "https://media.example.com"
    private var saved = emptyBody
    private var interrupt = true
    private var beforeCommit = false
    private val vault = object : RecordVault {
        override fun read() = saved
        override fun write(doc: JsonObject) {
            val stop = doc.rows("slots").any { slot ->
                if (beforeCommit) "login" in slot.value("installing") else slot.rows("accounts").isNotEmpty()
            }
            if (interrupt && stop) {
                interrupt = false
                throw CancellationException("Interrupted pairing journal write")
            }
            saved = doc
        }
        override fun lockAppKey(item: String) = error("unexpected")
        override fun newWrapKey() = error("unexpected")
        override fun wrapKey(info: JsonObject) = error("unexpected")
    }

    private val http = SyncTransport { request ->
        when (request.url.pathSegments.last()) {
            "identity" -> SyncResponse(emptyBody.set("server_id", "verified"), 200, null)
            "capability" -> SyncResponse(emptyBody.set("state", "available").with("session_binding" to JsonPrimitive(true)), 200, null)
            "poll" -> {
                val user = emptyBody.set("id", "sam").set("username", "Sam").set("email", "sam@example.com").set("role", "user")
                val tokens = emptyBody.set("access_token", "initial").set("refresh_token", "renew")
                    .set("expires_in", 3600).with("user" to user)
                SyncResponse(emptyBody.set("status", "approved").with("tokens" to tokens), 200, null)
            }
            else -> SyncResponse(emptyBody.with("entries" to noItems), 200, null)
        }
    }

    private inner class App {
        private val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val tv = TvSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry), vault, http = http)
        val active get() = requireNotNull(registry.activeAccount.value)
    }

    private val journal get() = saved.rows("slots").single()

    private fun pendingInvitation(): App {
        check(prefs.edit().clear().commit())
        val inbox = emptyBody.set("inboxId", random().b64()).set("inboxKey", random().b64())
            .set("readerToken", random().b64()).set("storeURL", "https://store.example.com")
        val slot = tvSlot("household").with("inbox" to inbox).addSecrets()
        val now = System.currentTimeMillis()
        val offer = emptyBody.set("type", "addServer").set("serverId", "verified").set("accountId", "sam")
            .set("joinId", stamp(now)).set("issuedAt", stamp(now)).set("expiresAt", stamp(now + 300_000))
            .set("serverName", "Media").set("deviceCode", "code").set("fingerprint", slot.rows("secrets").first().str("id"))
            .with("endpoints" to JsonArray(listOf(emptyBody.set("url", url))))
        saved = emptyBody.replaceRow("slots", slot.mail(offer, 1, 1, Instant.now()))
        return App()
    }

    private suspend fun interruptedInstall(): App {
        val app = pendingInvitation()
        withTimeout(10_000) {
            val reader = launch { app.tv.readForeground() }
            app.tv.offerPrompt.filterNotNull().first().answer(true)
            reader.join()
            assertTrue(reader.isCancelled)
        }
        assertFalse(interrupt)
        assertTrue(journal.rows("accounts").isEmpty())
        assertTrue("installing" in journal)
        if (!beforeCommit) assertEquals("initial", app.tokens.getAccessToken())
        return app
    }

    @Test
    fun invitationsRejectTemporaryPlaybackAndRetireCanceledDeviceCodes() = runBlocking {
        val app = pendingInvitation()
        interrupt = false
        var temporary = true
        val receiver = TvSync(context, app.registry, app.tokens, RegistryPairingAuthPort(app.tokens, app.registry),
            vault) { request ->
            when (request.url.pathSegments.last()) {
                "poll" -> {
                    val body = if (temporary) http.execute(request).body.with("temporary" to JsonPrimitive(true))
                        else emptyBody.set("status", "canceled")
                    SyncResponse(body, 200, null)
                }
                "ack" -> SyncResponse(emptyBody, 204, null)
                else -> http.execute(request)
            }
        }
        val reader = launch { receiver.foregroundTv() }
        try {
            val offer = withTimeout(5_000) { receiver.accountInbox.first { it.isNotEmpty() }.single() }
            assertFalse(receiver.respond(offer, true))
            assertNull(app.tokens.getAccessToken())
            assertTrue(journal.rows("received").isEmpty())
            temporary = false
            assertTrue(receiver.respond(offer, true))
            assertTrue(journal.rows("offers").isEmpty())
            assertEquals(1L, journal.number("acked"))
            assertNull(app.tokens.getAccessToken())
        } finally {
            reader.cancelAndJoin()
        }
    }

    @Test
    fun acceptingAnotherAccountKeepsTheViewerAndPairsOnlyTheInstalledLogin() = runBlocking {
        val app = pendingInvitation()
        interrupt = false
        val server = app.registry.addOrUpdate(url)
        app.registry.setVerifiedServerId(server, "verified")
        val viewer = app.tokens.replaceAccountSession(serverId = server, accessToken = "viewer", refreshToken = "old",
            expiresIn = 3600, profileId = "protected", profileToken = "proof", account = AccountSignIn("other", "Other"))
        val generation = requireNotNull(app.tokens.captureAccountSessionExpectation()).generation
        val receiver = TvSync(context, app.registry, app.tokens, RegistryPairingAuthPort(app.tokens, app.registry),
            vault) { request ->
            if (request.url.pathSegments.last() == "ack") SyncResponse(emptyBody, 204, null) else http.execute(request)
        }
        val reader = launch { receiver.foregroundTv() }
        try {
            val item = withTimeout(5_000) { receiver.accountInbox.first { it.isNotEmpty() }.single() }
            assertEquals("Media", item.serverName)
            assertEquals("sam\n$url", item.label)
            assertFalse(receiver.hasLivePairing.value)
            assertEquals(TvInvitationResult.Success, receiver.respondToInvitation(item, true))
            withTimeout(5_000) { receiver.hasLivePairing.first { it } }
            val current = requireNotNull(app.tokens.snapshotCurrentScope())
            assertEquals(viewer, current.accountId)
            assertEquals(generation, current.identityGeneration)
            assertEquals(viewer, App().active.localAccountId)
            assertEquals("protected", current.profileId)
            assertEquals("proof", current.profileToken)
            assertEquals("viewer", app.tokens.getAccessToken())
            assertNull(receiver.inboxSessionChange.value)
            assertEquals(TvInvitationResult.Ended, receiver.respondToInvitation(item, true))
            app.tokens.replaceAccountSession(serverId = server, accessToken = "manual", refreshToken = "manual-refresh",
                expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
            receiver.requestInboxRefresh()
            assertFalse(withTimeout(5_000) { receiver.hasLivePairing.first { !it } })
        } finally {
            reader.cancelAndJoin()
        }
    }

    @Test
    fun quietRetryKeepsCachedInvitationAndDistinguishesAnEndedApproval() = runBlocking {
        val app = pendingInvitation()
        interrupt = false
        val offline = java.util.concurrent.atomic.AtomicBoolean(true)
        val receiver = TvSync(context, app.registry, app.tokens, RegistryPairingAuthPort(app.tokens, app.registry),
            vault) { request ->
            if (offline.get()) throw SyncProblem(503, null, null)
            when (request.url.pathSegments.last()) {
                "poll" -> throw SyncProblem(410, null, null)
                "ack" -> SyncResponse(emptyBody, 204, null)
                else -> http.execute(request)
            }
        }
        val reader = launch { receiver.foregroundTv() }
        try {
            withTimeout(5_000) { receiver.inboxFailed.first { it } }
            val item = receiver.accountInbox.value.single()
            assertEquals(TvInvitationResult.Failed, receiver.respondToInvitation(item, true))
            offline.set(false)
            receiver.requestInboxRefresh()
            withTimeout(5_000) { receiver.inboxFailed.first { !it } }
            assertEquals(item.key, receiver.accountInbox.value.single().key)
            assertEquals(TvInvitationResult.Ended, receiver.respondToInvitation(item, true))
            assertTrue(journal.rows("offers").isEmpty())
            assertNull(app.tokens.getAccessToken())
        } finally {
            reader.cancelAndJoin()
        }
    }

    @Test
    fun failedDeclineDeliveryKeepsTheNoteForRetryWithoutReopeningTheOffer() = runBlocking {
        val app = pendingInvitation()
        interrupt = false
        val offline = java.util.concurrent.atomic.AtomicBoolean(true)
        val receiver = TvSync(context, app.registry, app.tokens, RegistryPairingAuthPort(app.tokens, app.registry),
            vault) { request ->
            when (request.url.pathSegments.last()) {
                "ack" -> if (offline.get()) throw SyncProblem(503, null, null) else SyncResponse(emptyBody, 204, null)
                else -> http.execute(request)
            }
        }
        val reader = launch { receiver.foregroundTv() }
        try {
            val item = withTimeout(5_000) { receiver.accountInbox.first { it.isNotEmpty() }.single() }
            assertEquals(TvInvitationResult.Failed, receiver.respondToInvitation(item, false))
            withTimeout(5_000) { receiver.inboxFailed.first { it } }
            assertTrue(receiver.accountInbox.value.isEmpty())
            assertTrue("pendingNote" in journal)
            offline.set(false)
            receiver.requestInboxRefresh()
            withTimeout(5_000) { receiver.inboxFailed.first { !it } }
            assertFalse("pendingNote" in journal)
            assertEquals(1L, journal.number("acked"))
        } finally {
            reader.cancelAndJoin()
        }
    }

    private fun App.qrReceiver(relay: SyncTransport, approve: CompletableDeferred<Unit>? = null) =
        TvSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry),
            vault, deviceName = { "Office TV" }, devicePlatform = "android-tv") { request ->
            val path = request.url.encodedPath
            if (path.startsWith("/api/v2/auth/device/")) assertEquals("android-tv", request.header("X-Silo-Device-Platform"))
            when {
                path.startsWith("/v1/") -> relay.execute(request)
                path.endsWith("/start") -> {
                    val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readByteArray().json()
                    assertEquals("android-tv", body.str("device_platform"))
                    SyncResponse(emptyBody.set("device_code", "device").set("user_code", "ABCDEFGH")
                        .set("match_code", "legacy").set("interval", 0), 200, null)
                }
                else -> {
                    if (path.endsWith("/poll")) approve?.await()
                    http.execute(request)
                }
            }
        }

    @Test
    fun qrUsesTheNearbyNameAndShowsTheUserCodeOnlyAfterTvConsent() = runBlocking {
        check(prefs.edit().clear().commit())
        interrupt = false
        val app = App()
        val relay = SyncLanTest.Mailboxes()
        val approve = CompletableDeferred<Unit>()
        val receiver = app.qrReceiver(relay, approve)
        withTimeout(10_000) {
            val result = async { receiver.advertise() }
            val code = PairCode.parse(receiver.code.filterNotNull().first())
            val sender = SyncRelay(relay, PairCode(code.id, code.key), receiver = false)
            val hello = sender.select("tv")
            assertEquals("Office TV", hello.str("tvName"))
            assertEquals("android-tv", hello.str("tvPlatform"))
            sender.send("pushServer", emptyBody.set("serverURL", url).set("serverIdentity", "verified")
                .set("accountId", "sam").set("joinId", stamp()).set("accountName", "Sam")
                .set("storeURL", "https://custom-store.example.com"))
            val prompt = receiver.prompt.filterNotNull().first()
            assertEquals("Sam", prompt.account)
            assertEquals("https://custom-store.example.com", prompt.store)
            assertNull(receiver.comparisonCode.value)
            prompt.answer(true)
            val started = sender.receive()
            assertEquals("ABCDEFGH", started.str("userCode"))
            assertEquals(started.str("userCode"), receiver.comparisonCode.value)
            approve.complete(Unit)
            assertEquals("signedIn", sender.receive().str("status"))
            assertNull(receiver.comparisonCode.value)

            sender.send("pushServer", emptyBody.set("serverURL", url).set("serverIdentity", "verified")
                .set("accountId", "alex").set("joinId", stamp()).set("accountName", "Alex"))
            val second = receiver.prompt.filterNotNull().first()
            assertEquals("Alex", second.account)
            assertEquals(prompt.store, second.store)
            assertNull(receiver.comparisonCode.value)
            second.answer(false)
            assertEquals("denied", sender.receive().str("error"))
            assertNull(receiver.comparisonCode.value)
            assertEquals("sam", app.active.serverUserId)
            sender.finish()
            assertEquals(1, result.await().size)
            assertFalse("inbox" in journal)
        }
    }

    @Test
    fun renewalRequiresTheOriginalMembershipAndReusesItsSavedAccountOnANewAddress() = runBlocking {
        val app = interruptedInstall()
        val old = app.tv.reconcileLogin(journal).rows("accounts").single()
        app.tokens.invalidateSession()
        val expired = app.active
        assertTrue(app.tv.requiresPairing(expired))
        val relay = SyncLanTest.Mailboxes()
        val newAddress = "https://new-media.example.com"
        val receiver = app.qrReceiver(relay)
        withTimeout(10_000) {
            val result = async { receiver.advertise(renewal = expired) }
            val code = PairCode.parse(receiver.code.filterNotNull().first())
            val sender = SyncRelay(relay, PairCode(code.id, code.key), receiver = false)
            val hello = sender.select("tv")
            assertEquals("login", hello.str("state"))
            assertEquals("verified", hello.str("serverIdentity"))
            val push = emptyBody.set("serverURL", newAddress).set("serverIdentity", "verified")
                .set("accountId", "sam").set("joinId", old.str("joinId"))
            for (wrong in listOf(push.set("serverIdentity", "other"), push.set("accountId", "other"),
                    push.set("joinId", stamp(0)))) {
                sender.send("pushServer", wrong)
                assertEquals("identity_mismatch", sender.receive().str("error"))
                assertNull(receiver.prompt.value)
            }
            sender.send("pushServer", push)
            receiver.prompt.filterNotNull().first().answer(true)
            assertNotEquals(old.str("binding"), sender.receive().str("binding"))
            assertEquals("signedIn", sender.receive().str("status"))
            val inboxId = random().b64()
            sender.send("tvInbox", emptyBody.set("inboxId", inboxId).set("inboxKey", random().b64())
                .set("readerToken", random().b64()).set("storeURL", receiver.services.store))
            assertEquals(16, sender.receive().stringList("fingerprints").size)
            sender.finish()
            val installed = result.await().single()
            assertEquals(expired.serverId, installed.serverId)
            assertEquals(expired.localAccountId, installed.accountId)
            assertEquals(newAddress, app.registry.entries.value.single().url)
            assertFalse(app.active.needsSignIn)
            val renewed = saved.rows("slots").flatMap { it.rows("accounts") }.single()
            assertEquals(inboxId, saved.member("slots", hello.str("tvDeviceId"))?.value("inbox")?.str("inboxId"))
            assertTrue(renewed.sameJoin(old))
            assertNotEquals(old.str("login"), renewed.str("login"))
            assertTrue(saved.rows("slots").all { it.rows("logouts").isEmpty() })
        }
    }

    @Test
    fun failedReceiptWriteLeavesTheApprovalStagedWithoutInstallingCredentials() = runBlocking {
        beforeCommit = true
        interruptedInstall()
        val restarted = App()
        assertNull(restarted.tokens.getAccessToken())
        val recovered = restarted.tv.reconcileLogin(journal)
        assertTrue(recovered.rows("accounts").isEmpty())
        assertEquals(1, recovered.rows("received").size)
        assertEquals(1, recovered.rows("offers").size)
    }

    @Test
    fun quietTabletReaderAppliesWithdrawalBeforeAccountsOpens() = runBlocking {
        interruptedInstall()
        val restarted = App()
        val withdrawal = journal.value("installing").set("id", "withdrawal")
        saved = saved.replaceRow("slots", journal.replaceRow("withdrawn", withdrawal))
        val reader = launch { restarted.tv.foregroundTv() }
        try {
            val entries = withTimeout(5_000) { restarted.tv.accountInbox.first { it.isNotEmpty() } }
            assertTrue(entries.none { it.invitation })
            assertNull(restarted.tokens.getAccessToken())
            assertNull(restarted.tv.removal.value)
            assertNull(restarted.tv.offerPrompt.value)
            val changed = requireNotNull(restarted.tv.inboxSessionChange.value)
            assertTrue(restarted.tv.consumeInboxSessionChange(changed))
            assertFalse(restarted.tv.consumeInboxSessionChange(changed))
            assertTrue(restarted.tv.respond(entries.single(), false))
            assertTrue(journal.rows("notices").isEmpty())
        } finally {
            reader.cancelAndJoin()
        }
    }

    @Test
    fun rotationBeforeRestartRetainsBindingAndBothLogoutObligations() = runBlocking {
        val app = interruptedInstall()
        val account = app.active
        val login = requireNotNull(app.tokens.savedLoginId(account.serverId, account.localAccountId))
        // A replacement pairing already captured the previous login for logout.
        val previous = emptyBody.set("id", "prior").set("url", url).set("serverId", "verified")
            .set("access", "prior-access").set("refresh", "prior-refresh")
        val pending = journal.value("installing").with("previous" to previous)
        saved = saved.replaceRow("slots", journal.with("installing" to pending))
        app.tokens.saveTokens("rotated", "rotated-renew", 3600)
        val restarted = App()
        val recovered = restarted.tv.reconcileLogin(journal)
        assertEquals(login, restarted.tv.profileOwners().getValue(account.localAccountId).loginId)
        assertEquals(pending.str("binding"), recovered.rows("accounts").single().str("binding"))
        assertTrue(recovered.rows("offers").isEmpty() && recovered.rows("received").isEmpty())
        assertEquals("prior", recovered.rows("logouts").single().str("id"))
        val withdrawn = recovered.replaceRow("withdrawn", pending.set("id", "withdrawal"))
        val removed = restarted.tv.applyRemovals(withdrawn)
        assertNull(App().tokens.getAccessToken())
        assertEquals("rotated", removed.member("logouts", login)?.str("access"))
        assertEquals("rotated-renew", removed.member("logouts", login)?.str("refresh"))
        assertEquals(2, removed.rows("logouts").size)
    }

    @Test
    fun independentLoginCannotInheritTheReceiptEvenWithTheSameAccessValue() = runBlocking {
        val app = interruptedInstall()
        val account = app.active
        val previous = app.tokens.savedLoginId(account.serverId, account.localAccountId)
        val changed = requireNotNull(app.tv.inboxSessionChange.value)
        val pending = journal.value("installing")
        app.tokens.replaceAccountSession(serverId = account.serverId, accessToken = "initial", refreshToken = "manual",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        assertFalse(app.tv.consumeInboxSessionChange(changed))
        val restarted = App()
        assertEquals(account.localAccountId, restarted.active.localAccountId)
        assertNotEquals(previous, restarted.tokens.savedLoginId(account.serverId, account.localAccountId))
        val recovered = restarted.tv.reconcileLogin(journal)
        assertTrue(recovered.rows("accounts").isEmpty())
        restarted.tv.applyRemovals(recovered.replaceRow("withdrawn", pending.set("id", "withdrawal")))
        assertEquals("manual", App().tokens.getRefreshToken())
    }
}
