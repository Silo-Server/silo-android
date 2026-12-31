package org.siloserver.silo.repository

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.model.server.ServerContract
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Fixtures
import org.siloserver.silo.network.apiv2.ApiV2Probe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The contract verdict is (re)established on every connect, launch restore,
 * and server switch. A stale UPDATE_REQUIRED gates every v2 call, so a late
 * answer must still correct it, and never for a server no longer active.
 */
class AuthRepositoryContractTest {
    private val infoBody = ApiV2Fixtures.body("get_system_info_ok")

    @Test
    fun `switchToServer re-probes in the background when the bounded probe times out`() = runTest {
        // A stale UPDATE_REQUIRED on a since-upgraded server that answers
        // after the bound must still be corrected for this session.
        val registry = ContractRegistry()
        registry.setContract("b", ServerContract.UPDATE_REQUIRED)
        val answerGate = CompletableDeferred<Unit>()
        val client = client {
            answerGate.await()
            respond(infoBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val background = CoroutineScope(StandardTestDispatcher(testScheduler))
        val repository = repository(registry, client, backgroundScope = background)

        // Virtual clock: the bound elapses without the engine answering.
        repository.switchToServer("b")

        // Returned at the bound with the verdict untouched.
        assertEquals("b", registry.activeServerId.value)
        assertEquals(mapOf("b" to ServerContract.UPDATE_REQUIRED), registry.contracts)

        answerGate.complete(Unit)
        background.joinChildren()
        assertEquals(mapOf("b" to ServerContract.V2), registry.contracts)
    }

    @Test
    fun `activation survives the caller being cancelled during the registry switch`() = runTest {
        // The user presses Back while the server list's viewModelScope is
        // still inside the registry switch itself. The activation must not
        // die with the caller: the token switch, the probe, and its V2
        // record all still land, so the entry never stays UNKNOWN or stale
        // UPDATE_REQUIRED with the server already persisted as active.
        val registry = ContractRegistry()
        registry.setContract("b", ServerContract.UPDATE_REQUIRED)
        val switchGate = CompletableDeferred<Unit>()
        registry.switchGate = switchGate
        val tokens = SwitchRecordingTokenManager()
        // Real clock on both sides: the activation runs on the background
        // scope, and a virtual-clock background would let runTest skip the
        // bound while the caller waits out the real one.
        val background = CoroutineScope(Dispatchers.Default)
        val repository = repository(
            registry,
            respondWith(HttpStatusCode.OK, infoBody, "application/json"),
            tokenManager = tokens,
            backgroundScope = background,
        )

        val caller = CoroutineScope(Dispatchers.Default)
        val call = caller.launch { repository.switchToServer("b") }
        registry.switchEntered.await()
        caller.cancel()
        call.join()
        // Nothing has been activated yet; the switch is still gated.
        assertEquals("a", registry.activeServerId.value)
        assertEquals(emptyList<String?>(), tokens.switchedTo)
        assertEquals(mapOf("b" to ServerContract.UPDATE_REQUIRED), registry.contracts)

        switchGate.complete(Unit)
        background.joinChildren()
        assertEquals("b", registry.activeServerId.value)
        assertEquals(listOf<String?>("b"), tokens.switchedTo)
        assertEquals(mapOf("b" to ServerContract.V2), registry.contracts)
    }

    @Test
    fun `background re-probe result is dropped when the active server changed meanwhile`() = runTest {
        val registry = ContractRegistry()
        registry.setContract("b", ServerContract.UPDATE_REQUIRED)
        val answerGate = CompletableDeferred<Unit>()
        val client = client {
            answerGate.await()
            // The user switches away while the replacement probe is in flight.
            registry.switchTo("a")
            respond(infoBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val background = CoroutineScope(StandardTestDispatcher(testScheduler))
        val repository = repository(registry, client, backgroundScope = background)

        repository.switchToServer("b")
        assertEquals(mapOf("b" to ServerContract.UPDATE_REQUIRED), registry.contracts)

        answerGate.complete(Unit)
        background.joinChildren()
        assertEquals("a", registry.activeServerId.value)
        assertEquals(mapOf("b" to ServerContract.UPDATE_REQUIRED), registry.contracts)
    }

    @Test
    fun `awaitContractRefreshIfUnsettled replaces a stale UPDATE_REQUIRED verdict`() = runTest {
        val registry = ContractRegistry(initialContract = ServerContract.UPDATE_REQUIRED)
        // Real clock: under the test scheduler the probe's suspension on the
        // engine dispatcher lets virtual time skip straight past the timeout.
        val verdict = withContext(Dispatchers.Default) {
            repository(registry, respondWith(HttpStatusCode.OK, infoBody, "application/json"))
                .awaitContractRefreshIfUnsettled()
        }

        assertEquals(ServerContract.V2, verdict)
        assertEquals(mapOf("a" to ServerContract.V2), registry.contracts)
    }

    private val loginBody =
        """{"access_token":"at","refresh_token":"rt","expires_in":3600,"user":{"id":"1","username":"u","email":"u@example","role":"user"}}"""

    @Test
    fun `login re-probes a stale UPDATE_REQUIRED without waiting on the probe`() = runTest {
        // The server was upgraded while the login screen stayed open: the v1
        // login succeeds and the stored verdict must be corrected for this
        // session, but sign-in must not wait on the probe.
        val registry = ContractRegistry(initialContract = ServerContract.UPDATE_REQUIRED)
        registry.setContract("a", ServerContract.UPDATE_REQUIRED)
        val answerGate = CompletableDeferred<Unit>()
        var probeRequests = 0
        val client = client { request ->
            if (request.url.encodedPath.endsWith("/auth/login")) {
                respond(loginBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else if (request.url.encodedPath.endsWith("/second-factor/capability")) {
                respond("", HttpStatusCode.NotFound)
            } else {
                probeRequests++
                answerGate.await()
                respond(infoBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val background = CoroutineScope(StandardTestDispatcher(testScheduler))
        val repository = repository(registry, client, backgroundScope = background)

        val result = repository.login("u", "p")

        // Returned while the probe is still gated: the verdict is untouched.
        assertIs<ApiResult.Success<*>>(result)
        assertEquals(mapOf("a" to ServerContract.UPDATE_REQUIRED), registry.contracts)

        answerGate.complete(Unit)
        background.joinChildren()
        // One request when the gated reply lands inside the bound, two when
        // the virtual clock ran the bound out first and the pinned fallback
        // re-probed; either way the stale verdict is corrected.
        assertTrue(probeRequests in 1..2, "probe requests: $probeRequests")
        assertEquals(mapOf("a" to ServerContract.V2), registry.contracts)
    }

    private fun respondWith(status: HttpStatusCode, body: String, contentType: String) = client {
        respond(body, status, headersOf(HttpHeaders.ContentType, contentType))
    }

    private fun client(
        handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData,
    ) = HttpClient(MockEngine { request -> handler(request) }) {
        install(ContentNegotiation) { json(SiloJson) }
    }

    /**
     * Waits for the fire-and-forget work launched on a background scope. The
     * mock engine answers on its own thread, so `advanceUntilIdle` alone can
     * return before the reply has been posted back to the test scheduler.
     */
    private suspend fun CoroutineScope.joinChildren() = coroutineContext.job.children.forEach { it.join() }

    private fun repository(
        registry: ContractRegistry,
        client: HttpClient,
        tokenManager: TokenManager = SwitchRecordingTokenManager(),
        backgroundScope: CoroutineScope? = null,
    ) = AuthRepository(
        authApi = AuthApi(client, ApiV2Gate.Unrestricted),
        tokenManager = tokenManager,
        serverRegistry = registry,
        apiV2Probe = ApiV2Probe(client),
        backgroundScope = backgroundScope,
    )
}

private class ContractRegistry(initialContract: ServerContract = ServerContract.UNKNOWN) : ServerRegistry {
    private val activeId = MutableStateFlow<String?>("a")
    val contracts = mutableMapOf<String, ServerContract>()

    override val entries: StateFlow<List<ServerEntry>> = MutableStateFlow(
        listOf(
            ServerEntry(id = "a", url = "https://a.example", contract = initialContract),
            ServerEntry(id = "b", url = "https://b.example"),
        ),
    )
    override val activeServerId: StateFlow<String?> = activeId
    override val activeEntry: StateFlow<ServerEntry?> = MutableStateFlow(entries.value.first())

    override suspend fun addOrUpdate(url: String, fetchedName: String?): String = "a"
    override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
    override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
    override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
    override suspend fun setContract(serverId: String, contract: ServerContract) {
        contracts[serverId] = contract
    }
    override suspend fun remove(serverId: String) = Unit
    override suspend fun signOut(serverId: String) = Unit
    /** When set, [switchTo] signals [switchEntered] and suspends on this until released. */
    var switchGate: CompletableDeferred<Unit>? = null
    val switchEntered = CompletableDeferred<Unit>()

    override suspend fun switchTo(serverId: String) {
        switchGate?.let {
            switchEntered.complete(Unit)
            it.await()
        }
        activeId.value = serverId
    }
    override suspend fun touchActive() = Unit
}

private class SwitchRecordingTokenManager : TokenManager {
    private var accountGeneration = 0L
    override suspend fun captureAccountSessionExpectation() = org.siloserver.silo.network.AccountSessionExpectation(accountGeneration, getCurrentServerId(), getServerUrl())
    override suspend fun replaceAccountSession(serverId: String?, serverUrl: String?, accessToken: String, refreshToken: String,
        expiresIn: Long, profileId: String?, profileToken: String?, expectedIdentity: org.siloserver.silo.network.AccountSessionExpectation?) {
        check(expectedIdentity == null || expectedIdentity.generation == accountGeneration)
        accountGeneration++
        if (serverId != null) switchActiveServer(serverId)
        if (serverUrl != null) setServerUrl(serverUrl)
        saveTokens(accessToken, refreshToken, expiresIn)
    }

    val switchedTo = mutableListOf<String?>()
    override suspend fun getAccessToken(): String? = null
    override suspend fun getRefreshToken(): String? = null
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) = Unit
    override suspend fun clearTokens() = Unit
    override suspend fun invalidateSession() = Unit
    override suspend fun getProfileId(): String? = null
    override suspend fun setProfileId(profileId: String?) = Unit
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) = Unit
    override suspend fun getServerUrl(): String = "https://a.example"
    override suspend fun setServerUrl(url: String) = Unit
    override suspend fun getCurrentServerId(): String? = "a"
    override suspend fun switchActiveServer(serverId: String?) {
        switchedTo += serverId
    }
    override suspend fun signOutCurrentServer() = Unit
    override val sessionExpired: SharedFlow<Unit> = MutableSharedFlow()
}
