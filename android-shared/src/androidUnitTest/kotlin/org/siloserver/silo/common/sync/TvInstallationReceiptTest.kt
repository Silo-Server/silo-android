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
            val slot = doc.rows("slots").single()
            val stop = if (beforeCommit) "login" in slot.value("installing") else slot.rows("accounts").isNotEmpty()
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

    private suspend fun interruptedInstall(): App {
        check(prefs.edit().clear().commit())
        val app = App()
        val inbox = emptyBody.set("inboxId", random().b64()).set("inboxKey", random().b64())
            .set("readerToken", random().b64()).set("storeURL", "https://store.example.com")
        val slot = tvSlot("household").with("inbox" to inbox).addSecrets()
        val now = System.currentTimeMillis()
        val offer = emptyBody.set("type", "addServer").set("serverId", "verified").set("accountId", "sam")
            .set("joinId", stamp(now)).set("issuedAt", stamp(now)).set("expiresAt", stamp(now + 300_000))
            .set("deviceCode", "code").set("fingerprint", slot.rows("secrets").first().str("id"))
            .with("endpoints" to JsonArray(listOf(emptyBody.set("url", url))))
        saved = emptyBody.replaceRow("slots", slot.mail(offer, 1, 1, Instant.now()))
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
    fun qrUsesTheNearbyNameAndShowsTheUserCodeOnlyAfterTvConsent() = runBlocking {
        check(prefs.edit().clear().commit())
        interrupt = false
        val app = App()
        val relay = SyncLanTest.Mailboxes()
        val approve = CompletableDeferred<Unit>()
        val receiver = TvSync(context, app.registry, app.tokens, RegistryPairingAuthPort(app.tokens, app.registry),
            vault, deviceName = { "Office TV" }) { request ->
            when {
                request.url.encodedPath.startsWith("/v1/") -> relay.execute(request)
                request.url.encodedPath.endsWith("/start") -> SyncResponse(
                    emptyBody.set("device_code", "device").set("user_code", "ABCDEFGH")
                        .set("match_code", "legacy").set("interval", 0), 200, null)
                else -> {
                    if (request.url.encodedPath.endsWith("/poll")) approve.await()
                    http.execute(request)
                }
            }
        }
        withTimeout(10_000) {
            val result = async { receiver.advertise() }
            val code = PairCode.parse(receiver.code.filterNotNull().first())
            val sender = SyncRelay(relay, PairCode(code.id, code.key), receiver = false)
            assertEquals("Office TV", sender.select("tv").str("tvName"))
            sender.send("pushServer", emptyBody.set("serverURL", url).set("serverIdentity", "verified")
                .set("accountId", "sam").set("joinId", stamp()).set("accountName", "Sam"))
            val prompt = receiver.prompt.filterNotNull().first()
            assertEquals("Sam", prompt.account)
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
        val pending = journal.value("installing")
        app.tokens.replaceAccountSession(serverId = account.serverId, accessToken = "initial", refreshToken = "manual",
            expiresIn = 3600, account = AccountSignIn("sam", "Sam"))
        val restarted = App()
        assertEquals(account.localAccountId, restarted.active.localAccountId)
        assertNotEquals(previous, restarted.tokens.savedLoginId(account.serverId, account.localAccountId))
        val recovered = restarted.tv.reconcileLogin(journal)
        assertTrue(recovered.rows("accounts").isEmpty())
        restarted.tv.applyRemovals(recovered.replaceRow("withdrawn", pending.set("id", "withdrawal")))
        assertEquals("manual", App().tokens.getRefreshToken())
    }
}
