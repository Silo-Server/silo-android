package org.siloserver.silo.android.ui.screens.pin

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.pairing.CompanionPairingAccount
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.common.pairing.CompanionPairingTarget
import org.siloserver.silo.common.pairing.RegistryCompanionServerIdentitySource
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.api.PinRequestSummary
import org.siloserver.silo.network.api.ServerConnections
import org.siloserver.silo.network.api.ServerIdentityApi
import org.siloserver.silo.network.api.ServerIdentityProbe
import org.siloserver.silo.repository.ServerIdentityRepository
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** One server saved under two addresses, each with its own account. */
class PhonePinSavedAddressesTest {
    private val saved = MutableStateFlow(
        listOf(
            ServerEntry("home", "https://home.example", verifiedServerId = "S-home"),
            ServerEntry("lan", "https://lan.example"),
        ),
    )
    private val servers = saved.value.map {
        CompanionPairingServer(it.id, it.url, it.id, accounts = listOf(CompanionPairingAccount("${it.id}-user", it.id)))
    }
    private val probed = mutableListOf<String>()
    private var lanAnswer: suspend () -> ServerIdentityProbe = { ServerIdentityProbe.Unreachable }

    private val registry = object : ServerRegistry by unused() {
        override val entries = saved
        override suspend fun setVerifiedServerId(serverId: String, verifiedServerId: String?) =
            saved.update { all -> all.map { if (it.id == serverId) it.copy(verifiedServerId = verifiedServerId) else it } }
    }
    private val identityApi = object : ServerIdentityApi {
        override suspend fun probeIdentity(serverUrl: String): ServerIdentityProbe {
            probed += serverUrl
            return lanAnswer()
        }
        override suspend fun connections(scope: AuthScopeSnapshot): ServerConnections? = null
    }
    private val barrier = DefaultIdentityTransitionBarrier()
    private val api = FakePinSummaryApi()
    private val requests = PhonePinRequests(
        api,
        RegistryCompanionServerIdentitySource(registry, ServerIdentityRepository(registry, identityApi), identityApi, barrier),
        barrier,
    ) { null }

    private val pending = ApiResult.Success(PinRequestSummary("pending", "Alice", "Living Room"))

    private suspend fun check(server: String = "S-home") = requests.check(
        CompanionPairingTarget("tv", "TV", "192.168.1.9", 1, state = "pin", serverIdentity = server, requestId = "0b0f6a52-6f0e-4d0c-9d53-2f6f3c1d7a10"),
        servers,
    )

    @Test
    fun theAccountUnderTheAddressNotYetIdentifiedIsTriedToo() = runTest {
        api.answers["lan/lan-user"] = pending
        assertIs<PhonePinCheck.Unknown>(check(), "an address that didn't answer may still hold the account")
        lanAnswer = { ServerIdentityProbe.Identity("S-home") }
        assertIs<PhonePinCheck.Offer>(check())
    }

    @Test
    fun anAddressThatHangsDoesNotHoldUpTheOneThatAnswers() = runTest {
        api.answers["home/home-user"] = pending
        lanAnswer = { awaitCancellation() }
        assertIs<PhonePinCheck.Offer>(check())
    }

    @Test
    fun aServerWithoutAnIdentityIsAskedOncePerDiscovery() = runTest {
        lanAnswer = { ServerIdentityProbe.UnsupportedServer }
        repeat(3) { assertIs<PhonePinCheck.Refused>(check("S-neighbour")) }
        assertEquals(listOf("https://lan.example"), probed)
        requests.startOver()
        check("S-neighbour")
        assertEquals(2, probed.size)
    }

    @Test
    fun aServerThatDidNotAnswerIsAskedAgain() = runTest {
        repeat(2) { assertIs<PhonePinCheck.Unknown>(check("S-neighbour")) }
        assertEquals(2, probed.size)
        lanAnswer = { ServerIdentityProbe.Identity("S-lan") }
        assertIs<PhonePinCheck.Refused>(check("S-neighbour"))
        assertIs<PhonePinCheck.Refused>(check("S-neighbour"))
        assertEquals(3, probed.size)
    }

    private fun unused(): ServerRegistry =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, _ -> error("unused: ${method.name}") } as ServerRegistry
}
