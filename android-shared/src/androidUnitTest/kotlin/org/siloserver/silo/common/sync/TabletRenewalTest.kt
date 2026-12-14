package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

        fun phone() = PhoneSync(context, registry, tokens, auth, RegistryCompanionPairingServerStore(registry, tokens),
            object : CompanionDeviceLoginApprover {
                override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("unexpected")
                override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("unexpected")
                override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("unexpected")
            }, barrier, object : CleartextOriginConsent {
                override suspend fun isApproved(origin: String) = false
            }, tablet = tablet)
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
