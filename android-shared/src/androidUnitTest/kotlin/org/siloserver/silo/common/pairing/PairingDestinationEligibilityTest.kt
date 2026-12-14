package org.siloserver.silo.common.pairing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.R
import org.siloserver.silo.common.sync.PhoneSync
import org.siloserver.silo.network.AccountSignIn
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingReceiverState

@RunWith(RobolectricTestRunner::class)
class PairingDestinationEligibilityTest {
    @Test
    fun nearbyAndScannedSetupRequireAnIdentifiedLoginOnlyOnV2() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("pairing-eligibility", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val barrier = DefaultIdentityTransitionBarrier()
        val registry = AndroidServerRegistry(prefs, barrier)
        val tokens = EncryptedTokenManagerImpl(prefs, registry, barrier)
        val store = RegistryCompanionPairingServerStore(registry, tokens, barrier)
        val server = registry.addOrUpdate("https://saved.example", "Saved")
        tokens.replaceAccountSession(serverId = server, accessToken = "legacy", refreshToken = "old", expiresIn = 3600)
        val legacy = CompanionPairingServer("legacy", "https://legacy.example", "Legacy")
        val source = object : CompanionPairingServerStore {
            override suspend fun snapshot() = store.snapshot().let { it.copy(servers = it.servers + legacy) }
        }
        val approver = object : CompanionDeviceLoginApprover {
            override suspend fun lookup(destination: CompanionPairingDestination, code: String) = error("unexpected lookup")
            override suspend fun approve(destination: CompanionPairingDestination, code: String) = error("unexpected approval")
            override suspend fun deny(destination: CompanionPairingDestination, code: String) = error("unexpected denial")
        }
        val phone = PhoneSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry), source, approver,
            barrier, object : CleartextOriginConsent { override suspend fun isApproved(origin: String) = false })
        suspend fun choose(versions: List<Int>, inspect: (CompanionAccountChoice) -> Unit): CompanionPairingResult {
            val coordinator = CompanionPairingCoordinator(source, approver, {
                object : PairingTransport {
                    override val incoming = flow {
                        emit(PairingMessage.Hello("TV", "tv", PairingReceiverState.Setup, versions))
                        awaitCancellation()
                    }
                    override suspend fun send(message: PairingMessage) = error("unexpected push")
                    override fun close() = Unit
                }
            }, sync = phone)
            return coordinator.pair(CompanionPairingTarget("tv", "TV", "127.0.0.1", 9999),
                chooseAccounts = { inspect(it); emptySet() })
        }
        val failure = choose(listOf(1, 2)) { error("No identified login") }
        assertEquals(R.string.pairing_error_signInAgain,
            assertIs<CompanionPairingText.Message>(assertIs<CompanionPairingResult.Failed>(failure).text).id)
        assertTrue(phone.tvAccounts().isEmpty())
        var legacyCount = 0
        choose(listOf(1)) { legacyCount = it.destinations.count { row -> row.account.canApprove } }
        assertEquals(2, legacyCount)
        val account = tokens.replaceAccountSession(serverId = server, accessToken = "new", refreshToken = "fresh",
            expiresIn = 3600, account = AccountSignIn("known", "Sam"))
        val eligible = phone.tvAccounts().single()
        assertEquals(account, eligible.account.id)
        var checked = false
        choose(listOf(1, 2)) { choice ->
            assertEquals(listOf(eligible.key), choice.resolve(choice.destinations.map { it.key }.toSet()).map { it.key })
            for (row in choice.destinations.filter { it.key != eligible.key }) {
                assertTrue(row.account.needsSignIn)
                assertFalse(choice.isEnabled(emptySet(), row.key))
            }
            checked = true
        }
        assertTrue(checked)
    }
}
