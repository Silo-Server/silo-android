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
import kotlinx.coroutines.test.runTest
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
    fun renewalSurvivesRestartAndExcludesPersonalEnrollment() = runTest {
        val app = expiredPairing()
        val expired = app.active
        val prior = slot.rows("accounts").single()
        app.login(expired.serverId, "renewed")
        assertTrue(app.tablet.tabletSignIn(expired, app.active, "renewed"))
        val restarted = App()
        val owner = restarted.tablet.profileOwners().getValue(expired.localAccountId)
        assertEquals("household", owner.owner)
        assertNotEquals(prior.str("login"), owner.loginId)
        assertEquals(prior.set("login", owner.loginId), slot.rows("accounts").single())
        assertFailsWith<IllegalArgumentException> { restarted.phone().enrollmentLogin() }
        withdraw()
        restarted.tablet.applyRemovals(slot)
        assertNull(restarted.tokens.getAccessToken())
        assertEquals(owner.loginId, slot.rows("notices").single().str("id"))
    }

    @Test
    fun staleTokenOrChangedServerCannotMoveThePairing() = runTest {
        val app = expiredPairing()
        val expired = app.active
        val original = slot
        app.login(expired.serverId, "current")
        assertFalse(app.tablet.tabletSignIn(expired, app.active, "stale"))
        assertEquals(original, slot)
        app.registry.setVerifiedServerId(expired.serverId, "another")
        app.tablet.tabletSignIn(expired, app.active, "current")
        assertEquals(original, slot)
        assertTrue(app.tablet.profileOwners().isEmpty())
    }

    @Test
    fun pendingRemovalSignsOutOnlyTheRenewedLoginAndJournalsTheNotice() = runTest {
        val app = expiredPairing()
        val expired = app.active
        withdraw()
        app.tablet.applyRemovals(slot)
        app.login(expired.serverId, "renewed")
        assertFalse(app.tablet.tabletSignIn(expired, app.active, "renewed"))
        assertNull(App().tokens.getAccessToken())
        assertTrue(slot.rows("accounts").isEmpty())
        assertEquals("Sam\nhttps://media.example.com", slot.rows("notices").single().str("label"))
        assertEquals("renewed", slot.rows("logouts").single().str("access"))
    }

    @Test
    fun manualLoginCanReuseTheAccountWithoutInheritingTheOldJoin() = runTest {
        val app = expiredPairing()
        val expired = app.active
        withdraw()
        app.registry.switchToAccount(expired.serverId, null)
        app.login(expired.serverId, "manual")
        assertEquals(expired.localAccountId, app.active.localAccountId)
        assertTrue(app.tablet.tabletSignIn(null, app.active, "manual"))
        assertEquals("manual", app.tokens.getAccessToken())
        assertTrue(slot.rows("logouts").isEmpty())
        assertTrue(slot.rows("accounts").isEmpty())
        assertEquals(expired.localAccountId, App().phone().enrollmentLogin().account)
    }
}
