package org.siloserver.silo.tv.ui.screens.profiles

import org.siloserver.silo.network.apiv2.ApiV2Gate

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.sync.TvProfileFace
import org.siloserver.silo.common.sync.TvProfileList
import org.siloserver.silo.common.sync.TvProfileMember
import org.siloserver.silo.common.sync.TvProfilePicker
import org.siloserver.silo.common.sync.TvProfileResult
import org.siloserver.silo.network.SiloJson
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.ProfileIdentity
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.repository.ProfileRepository
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class TvProfileSelectionGridScopeTest {
    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class Picker(val onRefresh: suspend () -> Unit = {}) : TvProfilePicker {
        val tile = Profile(id = "shared", name = "Shared", syncId = "shared-id")
        var calls = 0
        override suspend fun refresh(): List<TvProfileFace> {
            if (++calls > 1) return emptyList()
            onRefresh()
            val list = TvProfileList("owner", "server-a", "account", "login", "Server", "Sam", listOf(tile), true)
            return listOf(TvProfileFace(tile, listOf(TvProfileMember(list, tile))))
        }

        override suspend fun select(
            expected: AuthScopeSnapshot, face: TvProfileFace, destination: String, pin: String?, current: () -> Boolean,
        ) = TvProfileResult.Offline
    }

    @Test
    fun `profile proof replaced during shared refresh discards the returned faces`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier)
        val picker = Picker { tokens.proof = "new" }
        val repository = TvQueueProfileRepository(tokens, barrier, ArrayDeque(listOf(ApiResult.Success(emptyList()))))
        val model = TvProfileSelectionViewModel(repository, shared = picker)
        advanceUntilIdle()
        assertEquals(2, picker.calls)
        assertEquals(emptyList(), model.uiState.value.faces)
    }

    @Test
    fun `offline shared selection leaves ordinary PIN verification available`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier)
        val picker = Picker()
        val ordinary = Profile(id = "ordinary", name = "Local", hasPin = true)
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requests += request.url.encodedPath
            respond("""{"valid":false}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val repository = TvQueueProfileRepository(tokens, barrier, ArrayDeque(listOf(ApiResult.Success(listOf(ordinary)))),
                client = client)
            val model = TvProfileSelectionViewModel(repository, shared = picker)
            advanceUntilIdle()
            model.onProfileSelected(picker.tile)
            advanceUntilIdle()
            model.onProfileSelected(ordinary)
            model.onPinEntered("1234")
            val state = model.uiState.first { !it.isVerifyingPin }
            assertEquals(listOf("/api/v2/profiles/ordinary/verify-pin"), requests)
            assertEquals(ordinary, state.pinProfile)
            assertNull(state.selectedProfileId)
        } finally {
            client.close()
        }
    }

    @Test
    fun `failed reload under a new scope does not qualify the old grid as new`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier)
        val oldProfile = Profile(id = "old-profile", name = "Old profile")
        val repository = TvQueueProfileRepository(
            tokenManager = tokens,
            barrier = barrier,
            results = ArrayDeque(
                listOf(
                    ApiResult.Success(listOf(oldProfile)),
                    ApiResult.Error(500, "failed", "Reload failed"),
                    ApiResult.Error(500, "failed", "Reload still failed"),
                ),
            ),
        )
        val viewModel = TvProfileSelectionViewModel(repository)
        advanceUntilIdle()

        // Establish the init load before changing identity. Otherwise the
        // Unconfined dispatcher can let the init response observe the switch
        // below and correctly reject what the test intended as its old grid.
        assertEquals(listOf(oldProfile), viewModel.uiState.value.profiles)

        barrier.changing(IdentityTransitionKind.SERVER_SWITCH) {
            tokens.serverId = "server-b"
        }
        viewModel.loadProfiles()
        advanceUntilIdle()

        // A failed reload leaves the previous grid visible, but must not move
        // that grid's scope to server-b.
        assertEquals(listOf(oldProfile), viewModel.uiState.value.profiles)

        viewModel.onProfileSelected(oldProfile)
        advanceUntilIdle()

        // The retained card is still qualified by server-a. Selecting it under
        // server-b therefore fails closed and drops the now-stale grid.
        assertEquals(emptyList(), viewModel.uiState.value.profiles)
        assertEquals(emptyList(), tokens.committedProfiles)
        assertNull(viewModel.uiState.value.selectedProfileId)
    }

    @Test
    fun `selection dispatched after a scope mismatch cannot use the cleared grid`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier)
        val oldProfile = Profile(id = "old-profile", name = "Old profile")
        val repository = TvQueueProfileRepository(
            tokenManager = tokens,
            barrier = barrier,
            results = ArrayDeque(
                listOf(
                    ApiResult.Success(listOf(oldProfile)),
                    ApiResult.Success(emptyList()),
                ),
            ),
            beforeResult = { call ->
                if (call == 2) {
                    barrier.changing(IdentityTransitionKind.SERVER_SWITCH) {
                        tokens.serverId = "server-b"
                    }
                }
            },
        )
        val viewModel = TvProfileSelectionViewModel(repository)

        viewModel.loadProfiles()
        viewModel.onProfileSelected(oldProfile)

        assertEquals(emptyList(), viewModel.uiState.value.profiles)
        assertEquals(emptyList(), tokens.committedProfiles)
    }
}

private class TvQueueProfileRepository(
    tokenManager: TokenManager,
    barrier: DefaultIdentityTransitionBarrier,
    private val results: ArrayDeque<ApiResult<List<Profile>>>,
    private val beforeResult: suspend (Int) -> Unit = {},
    client: HttpClient = HttpClient(MockEngine { respond("{}") }),
) : ProfileRepository(
    profileApi = ProfileApi(client, ApiV2Gate.Unrestricted),
    tokenManager = tokenManager,
    identityTransitions = barrier,
) {
    private var calls = 0

    override suspend fun listProfiles(): ApiResult<List<Profile>> {
        beforeResult(++calls)
        return results.removeFirst()
    }
}

private class TvScopeTokenManager(
    private val barrier: DefaultIdentityTransitionBarrier,
) : TokenManager by TokenManagerImpl(barrier) {
    var serverId: String = "server-a"
    var proof: String? = null
    val committedProfiles = mutableListOf<ProfileIdentity>()

    override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = AuthScopeSnapshot(
        serverId = serverId,
        profileId = null,
        serverUrl = "https://$serverId",
        profileToken = proof,
        identityGeneration = barrier.generation.value,
    )

    override suspend fun getCurrentServerId(): String = serverId

    override suspend fun setProfileIdentity(profileId: String?, profileToken: String?) {
        committedProfiles += ProfileIdentity(profileId, profileToken)
    }
}
