package org.siloserver.silo.common.pairing

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.api.ServerConnections
import org.siloserver.silo.network.api.ServerIdentityApi
import org.siloserver.silo.network.api.ServerIdentityProbe
import org.siloserver.silo.repository.ServerIdentityRepository
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RegistryCompanionServerIdentitySourceTest {
    private val saved = MutableStateFlow(listOf(ServerEntry("home", "https://home.example"), ServerEntry("cabin", "https://cabin.example")))
    private val answers = mutableMapOf<String, ServerIdentityProbe>()

    private val registry = object : ServerRegistry by unused() {
        override val entries = saved
        override suspend fun setVerifiedServerId(serverId: String, verifiedServerId: String?) =
            saved.update { all -> all.map { if (it.id == serverId) it.copy(verifiedServerId = verifiedServerId) else it } }
    }
    private val api = object : ServerIdentityApi {
        override suspend fun probeIdentity(serverUrl: String) = answers[serverUrl] ?: ServerIdentityProbe.Unreachable
        override suspend fun connections(scope: AuthScopeSnapshot): ServerConnections? = null
    }
    private val source =
        RegistryCompanionServerIdentitySource(registry, ServerIdentityRepository(registry, api), api, DefaultIdentityTransitionBarrier())

    private suspend fun withIdentity(id: String) =
        source.serversWithIdentity(saved.value.map { CompanionPairingServer(it.id, it.url, it.id) }, id)?.map { it.id }

    /** A server that is down now may still be the one a TV names. */
    @Test
    fun aServerThatCouldNotBeAskedIsNotAMismatch() = runTest {
        answers["https://home.example"] = ServerIdentityProbe.Identity("S-home")
        assertNull(withIdentity("S-cabin"))
        assertEquals(listOf("home"), withIdentity("S-home"), "the silent one doesn't hide a match")

        answers["https://cabin.example"] = ServerIdentityProbe.Identity("S-cabin")
        assertEquals(listOf("cabin"), withIdentity("S-cabin"))
        assertEquals(emptyList(), withIdentity("S-neighbour"))
    }

    private fun unused(): ServerRegistry =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, _ -> error("unused: ${method.name}") } as ServerRegistry
}
