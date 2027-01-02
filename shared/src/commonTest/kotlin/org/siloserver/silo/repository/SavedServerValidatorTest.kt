package org.siloserver.silo.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.AuthApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.ApiV2Probe
import kotlin.test.Test
import kotlin.test.assertEquals

/** Only an answer that says so may keep someone from a saved server, its profiles and its downloads. */
class SavedServerValidatorTest {
    private val ready = 200 to """{"needs_setup":false}"""
    private val setupPath = "/api/v2/system/setup"
    private val accountPath = "/api/v2/account/me"

    @Test
    fun anUnreachableOrBusyServerDecidesNothing() {
        for (status in listOf(0, 408, 429, 500, 502, 530)) {
            assertUndecided(setupPath to (status to ""))
            assertUndecided(setupPath to ready, accountPath to (status to ""))
        }
        assertUndecided(setupPath to (CANCELLED to ""))
        // The second look at a 404 went unanswered: it could be an old server.
        assertUndecided(setupPath to (404 to ""), "/api/v2/system/info" to (0 to ""))
        // A session that is still saved may only have failed to renew this once.
        assertUndecided(setupPath to ready, accountPath to (401 to "{}"))
    }

    @Test
    fun anAnswerForAServerNoLongerActiveDecidesNothing() =
        assertUndecided(setupPath to (200 to """{"needs_setup":true}"""), switchesAway = true)

    /**
     * Answers by path; status 0 is a connection failure, [CANCELLED] a request
     * that ended itself, and anything missing the old server's plain 404.
     */
    private fun assertUndecided(vararg answers: Pair<String, Pair<Int, String>>, switchesAway: Boolean = false) = runTest {
        val registry = OneServer()
        // On the test clock, as the time limits are.
        val engine = MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                if (switchesAway) registry.activeServerId.value = "other"
                val (status, body) = answers.toMap()[request.url.encodedPath] ?: (404 to "404 page not found\n")
                if (status == 0) throw IOException("offline")
                if (status == CANCELLED) throw CancellationException("Timed out")
                respond(body, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val client = HttpClient(MockEngine(engine)) { install(ContentNegotiation) { json(SiloJson) } }
        val tokens = TokenManagerImpl().apply {
            setServerUrl(SERVER)
            saveTokens("access", "refresh", 3600)
        }
        val repository = AuthRepository(AuthApi(client, ApiV2Gate(registry)), tokens, registry, apiV2Probe = ApiV2Probe(client))
        assertEquals(SavedServerCheck.Undecided, SavedServerValidator(registry, tokens, repository).check(), answers.toList().toString())
        client.close()
    }

    private class OneServer : ServerRegistry {
        override val activeEntry = MutableStateFlow<ServerEntry?>(ServerEntry(id = "home", url = SERVER))
        override val entries = MutableStateFlow(listOfNotNull(activeEntry.value))
        override val activeServerId = MutableStateFlow<String?>("home")
        override suspend fun addOrUpdate(url: String, fetchedName: String?) = error("unused")
        override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
        override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
        override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
        override suspend fun remove(serverId: String) = error("the check must not remove anything")
        override suspend fun signOut(serverId: String) = error("the check must not sign out")
        override suspend fun switchTo(serverId: String) = Unit
        override suspend fun touchActive() = Unit
    }

    private companion object {
        const val SERVER = "https://home.example.test"
        const val CANCELLED = -1
    }
}
