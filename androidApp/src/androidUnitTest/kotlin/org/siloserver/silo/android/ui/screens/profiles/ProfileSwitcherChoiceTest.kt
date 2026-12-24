package org.siloserver.silo.android.ui.screens.profiles

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What the switcher hands over to open, which nothing asks a PIN for again. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileSwitcherChoiceTest {
    @BeforeTest fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `a PIN added since the list was read is asked for`() = runTest {
        val listed = Profile(id = "kids", name = "Kids")
        val switcher = ProfileSwitcherViewModel(
            repository(lists = listOf(listOf(listed), listOf(listed.copy(hasPin = true)))),
        )
        advanceUntilIdle()

        switcher.choose(listed)
        advanceUntilIdle()

        assertNull(switcher.uiState.value.choice)
        assertEquals("kids", switcher.uiState.value.pinProfile?.id)
    }

    @Test
    fun `an unreachable server still opens a listed profile without a PIN`() = runTest {
        val listed = Profile(id = "kids", name = "Kids")
        val switcher = ProfileSwitcherViewModel(repository(lists = listOf(listOf(listed), null)))
        advanceUntilIdle()

        switcher.choose(listed)
        advanceUntilIdle()

        assertEquals("kids", switcher.uiState.value.choice?.profile?.id)
    }

    @Test
    fun `a PIN accepted after its prompt was closed opens nothing`() = runTest {
        val locked = Profile(id = "riley", name = "Riley", hasPin = true)
        val answer = CompletableDeferred<Unit>()
        val switcher = ProfileSwitcherViewModel(repository(lists = listOf(listOf(locked)), beforePinAnswer = answer))
        advanceUntilIdle()

        switcher.choose(locked)
        switcher.onPinEntered("1234")
        switcher.closePin()
        answer.complete(Unit)
        advanceUntilIdle()
        assertNull(switcher.uiState.value.choice)

        switcher.choose(locked)
        switcher.onPinEntered("1234")
        advanceUntilIdle()
        assertNotNull(switcher.uiState.value.choice?.token)
    }

    /** A failed account switch can leave another account active under the sheet. */
    @Test
    fun `a profile is not opened under an account it was not listed for`() = runTest {
        val listed = Profile(id = "kids", name = "Kids")
        val tokens = MovableTokens()
        val switcher = ProfileSwitcherViewModel(repository(lists = listOf(listOf(listed), null), tokens = tokens))
        advanceUntilIdle()

        tokens.serverId = "other"
        switcher.choose(listed)
        advanceUntilIdle()

        assertNull(switcher.uiState.value.choice)
    }

    private class MovableTokens(private val tokens: TokenManager = TokenManagerImpl()) : TokenManager by tokens {
        var serverId = "home"

        override suspend fun snapshotCurrentScope() =
            AuthScopeSnapshot(serverId = serverId, profileId = null, serverUrl = "https://$serverId", profileToken = null)
    }

    /** Answers each list read in turn; null is a server that can't be reached. */
    private fun TestScope.repository(
        lists: List<List<Profile>?>,
        beforePinAnswer: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        tokens: TokenManager = TokenManagerImpl(),
    ): ProfileRepository {
        // On the test's scheduler, so advanceUntilIdle also waits for the server's answer.
        val engine = MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                beforePinAnswer.await()
                respond(
                    """{"valid":true,"profile_token":"proof"}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }
        val http = HttpClient(MockEngine(engine)) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
        val answers = ArrayDeque(lists)
        return object : ProfileRepository(ProfileApi(http, ApiV2Gate.Unrestricted), tokens) {
            override suspend fun listProfiles(): ApiResult<List<Profile>> =
                answers.removeFirst()?.let { ApiResult.Success(it) } ?: ApiResult.NetworkError(Exception("offline"))
        }
    }
}
