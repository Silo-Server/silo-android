package org.siloserver.silo.tv.ui.screens.profiles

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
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
import org.siloserver.silo.model.server.ServerContract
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

    private class Picker(
        hasPin: Boolean = false,
        val onSelect: suspend (() -> Boolean) -> TvProfileResult = { TvProfileResult.Offline },
        val onRefresh: suspend () -> Unit = {},
    ) : TvProfilePicker {
        val tile = Profile(id = "shared", name = "Shared", syncId = "shared-id", hasPin = hasPin)
        val destinations = mutableListOf<String>()
        var calls = 0
        override suspend fun refresh(): List<TvProfileFace> {
            if (++calls > 1) return emptyList()
            onRefresh()
            val list = TvProfileList("owner", "server-a", "account", "login", "Server", "Sam", listOf(tile), true)
            return listOf(TvProfileFace(tile, listOf(TvProfileMember(list, tile))))
        }

        override suspend fun select(
            expected: AuthScopeSnapshot, face: TvProfileFace, destination: String, pin: String?, current: () -> Boolean,
        ): TvProfileResult {
            destinations += destination
            return onSelect(current)
        }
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
    fun `reload invalidates a pending shared PIN result before showing the replacement grid`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier).apply { accountId = "account" }
        val resume = CompletableDeferred<Unit>()
        val currentAtReply = CompletableDeferred<Boolean>()
        val picker = Picker(hasPin = true, onSelect = { current ->
            resume.await()
            currentAtReply.complete(current())
            TvProfileResult.Locked
        })
        val replacement = Profile(id = "local", name = "Local", hasPin = true)
        val repository = TvQueueProfileRepository(
            tokens, barrier,
            ArrayDeque(listOf(ApiResult.Success(listOf(picker.tile)), ApiResult.Success(listOf(replacement)))),
        )
        val model = TvProfileSelectionViewModel(repository, shared = picker)
        advanceUntilIdle()
        model.onProfileSelected(picker.tile)
        model.onPinEntered("1234")
        advanceUntilIdle()
        assertEquals(listOf("account"), picker.destinations)

        model.loadProfiles()
        advanceUntilIdle()
        assertNull(model.uiState.value.pinProfile)
        model.onProfileSelected(replacement)
        resume.complete(Unit)
        advanceUntilIdle()
        assertEquals(false, currentAtReply.await())
        assertEquals(replacement, model.uiState.value.pinProfile)
        assertNull(model.uiState.value.pinError)
        assertNull(model.uiState.value.selectedProfileId)
    }

    @Test
    fun `offline shared selection leaves ordinary PIN verification available`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier).apply { accountId = "account" }
        val picker = Picker()
        val ordinary = Profile(id = "ordinary", name = "Local", hasPin = true)
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requests += request.url.encodedPath
            respond("""{"valid":false}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val repository = TvQueueProfileRepository(tokens, barrier, ArrayDeque(listOf(ApiResult.Success(listOf(picker.tile, ordinary)))),
                client = client)
            val model = TvProfileSelectionViewModel(repository, shared = picker)
            advanceUntilIdle()
            model.onProfileSelected(picker.tile)
            advanceUntilIdle()
            assertEquals(listOf("account"), picker.destinations)
            assertEquals(UiText.Res(CommonR.string.pin_error_network), model.uiState.value.error)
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
    fun `a detached local profile replaces the shared face and its focus key`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier).apply { accountId = "account" }
        val picker = Picker()
        val local = picker.tile.copy(name = "Local", syncId = null)
        val repository = TvQueueProfileRepository(tokens, barrier, ArrayDeque(listOf(ApiResult.Success(listOf(local)))))
        val model = TvProfileSelectionViewModel(repository, shared = picker, consumeSkipsSingleProfile = { false })
        advanceUntilIdle()
        assertEquals(listOf(local), model.uiState.value.tiles)
        assertEquals(emptyList(), model.uiState.value.faces)
        model.onProfileSelected(picker.tile)
        assertEquals(emptyList(), picker.destinations)
    }

    @Test
    fun `a pending deletion follows the latest local profile and stops for missing primary or shared profiles`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val primary = Profile(id = "main", name = "Sam", isPrimary = true)
        val local = Profile(id = "guest", name = "Guest")
        val initial = listOf(primary, local)
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requests += "${request.method.value} ${request.url.encodedPath}"
            respond("", HttpStatusCode.NoContent)
        })
        try {
            val renamed = local.copy(name = "Renamed")
            val cases = listOf(
                listOf(primary) to null,
                listOf(local.copy(isPrimary = true)) to null,
                listOf(primary, local.copy(syncId = "new-pairing")) to null,
                listOf(primary, renamed) to renamed,
            )
            for ((latest, eligible) in cases) {
                val barrier = DefaultIdentityTransitionBarrier()
                val repo = TvQueueProfileRepository(TvScopeTokenManager(barrier), barrier,
                    ArrayDeque(listOf(ApiResult.Success(initial), ApiResult.Success(latest), ApiResult.Success(listOf(primary)))),
                    client = client)
                val model = TvProfileSelectionViewModel(repo, consumeSkipsSingleProfile = { false })
                advanceUntilIdle()
                model.toggleManageMode()
                model.requestDelete(local)
                assertEquals(local, model.uiState.value.deleteCandidate)
                model.loadProfiles()
                advanceUntilIdle()
                assertEquals(eligible, model.uiState.value.deleteCandidate)
                model.confirmDelete()
                model.uiState.first { !it.isDeleting }
                if (eligible == null) assertEquals(emptyList(), requests)
            }
            assertEquals(listOf("DELETE /api/v2/profiles/guest"), requests)
        } finally {
            client.close()
        }
    }

    @Test
    fun accountChangeDuringListingReloadsTheOpenAccount() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val barrier = DefaultIdentityTransitionBarrier()
        val tokens = TvScopeTokenManager(barrier)
        val registry = MutableContractRegistry(ServerContract.V2)
        registry.activeAccountId.value = "old"
        val current = Profile(id = "new-profile", name = "New profile")
        val repository = TvQueueProfileRepository(
            tokens, barrier,
            ArrayDeque(
                listOf(
                    ApiResult.Success(listOf(Profile(id = "old-profile", name = "Old profile"))),
                    ApiResult.Success(listOf(current)),
                ),
            ),
        ) { call ->
            if (call == 1) {
                barrier.changing(IdentityTransitionKind.SERVER_SWITCH) {
                    registry.activeAccountId.value = "new"
                }
            }
        }
        val picker = TvProfileSelectionViewModel(repository, serverRegistry = registry)
        advanceUntilIdle()
        assertEquals(listOf(current), picker.uiState.value.profiles)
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
    client: HttpClient = HttpClient(MockEngine { respond("{}") }),
    private val beforeResult: suspend (Int) -> Unit = {},
) : ProfileRepository(
    profileApi = ProfileApi(client, ApiV2Gate.Unrestricted, tokenManager),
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
    var accountId: String? = null
    var proof: String? = null
    val committedProfiles = mutableListOf<ProfileIdentity>()

    override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = AuthScopeSnapshot(
        serverId = serverId,
        accountId = accountId,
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
