package org.siloserver.silo.viewmodel

import org.siloserver.silo.common.i18n.english
import org.siloserver.silo.model.watchtogether.AddSuggestionRequest
import org.siloserver.silo.model.watchtogether.CreateRoomRequest
import org.siloserver.silo.model.watchtogether.JoinRoomRequest
import org.siloserver.silo.model.watchtogether.MemberRole
import org.siloserver.silo.model.watchtogether.MemberStateRequest
import org.siloserver.silo.model.watchtogether.MemberStateResponse
import org.siloserver.silo.model.watchtogether.PickerResponse
import org.siloserver.silo.model.watchtogether.PromoteSuggestionRequest
import org.siloserver.silo.model.watchtogether.RoomPhase
import org.siloserver.silo.model.watchtogether.RoomResponse
import org.siloserver.silo.model.watchtogether.RoomSelectionMode
import org.siloserver.silo.model.watchtogether.RoomSnapshot
import org.siloserver.silo.model.watchtogether.SelectionModeRequest
import org.siloserver.silo.model.watchtogether.SetSelectionRequest
import org.siloserver.silo.model.watchtogether.SourceFallbackRequest
import org.siloserver.silo.model.watchtogether.SuggestionReceipt
import org.siloserver.silo.model.watchtogether.SuggestionsResponse
import org.siloserver.silo.model.watchtogether.UpdatePolicyRequest
import org.siloserver.silo.model.watchtogether.WatchTogetherCapabilitiesV2
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.api.WatchTogetherApi
import org.siloserver.silo.network.apiv2.PlaybackCapabilitiesV2
import org.siloserver.silo.repository.WatchPartyTiming
import org.siloserver.silo.repository.WatchTogetherRepository
import org.siloserver.silo.watchtogether.RecentPartyOwner
import org.siloserver.silo.watchtogether.RecentWatchParties
import org.siloserver.silo.watchtogether.RecentWatchPartyStorage
import org.siloserver.silo.watchtogether.RoomSession
import org.siloserver.silo.watchtogether.WatchPartyAvailabilityRepository
import org.siloserver.silo.watchtogether.WatchPartyInvite
import org.siloserver.silo.watchtogether.WatchPartyPlaybackFeatures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WatchPartyViewModelsTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val scope = AuthScopeSnapshot("server", "profile", "https://silo.example", profileToken = null, identityGeneration = 1)

    private class Api : WatchTogetherApi {
        val creates = mutableListOf<CreateRoomRequest>()
        val joins = mutableListOf<JoinRoomRequest>()
        val calls = mutableListOf<String>()
        var createResults = ArrayDeque<ApiResult<RoomResponse>>()
        private val room = RoomSnapshot(roomId = "room-1", code = "K7PQ2M4X", phase = RoomPhase.Lobby, selectionMode = RoomSelectionMode.HostPick, selfRole = MemberRole.Host, selfCanManageRoom = true)
        var pickerResponse = PickerResponse()
        var pickerGate: CompletableDeferred<Unit>? = null

        private fun ok(snapshot: RoomSnapshot = room) = ApiResult.Success(RoomResponse(snapshot, "proof"))

        override suspend fun capabilities(scope: AuthScopeSnapshot) = ApiResult.Success(WatchTogetherCapabilitiesV2())
        override suspend fun createRoom(request: CreateRoomRequest, scope: AuthScopeSnapshot): ApiResult<RoomResponse> {
            creates += request
            return createResults.removeFirstOrNull() ?: ok(room.copy(roomId = request.roomId))
        }
        override suspend fun joinRoom(request: JoinRoomRequest, scope: AuthScopeSnapshot): ApiResult<RoomResponse> {
            joins += request
            return ok(room.copy(selfRole = MemberRole.Guest, selfCanManageRoom = false))
        }
        override suspend fun getRoom(roomId: String, roomToken: String, scope: AuthScopeSnapshot) = ok()
        override suspend fun updatePolicy(roomId: String, request: UpdatePolicyRequest, scope: AuthScopeSnapshot) = ok()
        override suspend fun stageSelection(roomId: String, request: SetSelectionRequest, scope: AuthScopeSnapshot) =
            ok(room.copy(roomId = roomId, selectedContentId = request.contentId, generation = room.generation + 1))
        override suspend fun startPlayback(roomId: String, scope: AuthScopeSnapshot) = ok()
        override suspend fun stopPlayback(roomId: String, scope: AuthScopeSnapshot) = ok()
        override suspend fun setSelectionMode(roomId: String, request: SelectionModeRequest, scope: AuthScopeSnapshot) = ok()
        override suspend fun setSelection(roomId: String, request: SetSelectionRequest, scope: AuthScopeSnapshot) = ok()
        override suspend fun closeRoom(roomId: String, scope: AuthScopeSnapshot) = ApiResult.Success(Unit)
        override suspend fun sourceFallback(roomId: String, roomToken: String, request: SourceFallbackRequest, scope: AuthScopeSnapshot) = ok()
        override suspend fun listSuggestions(roomId: String, roomToken: String, scope: AuthScopeSnapshot, cursor: String?, limit: Int) =
            ApiResult.Success(SuggestionsResponse())
        override suspend fun addSuggestion(roomId: String, roomToken: String, request: AddSuggestionRequest, scope: AuthScopeSnapshot) =
            ApiResult.Success(SuggestionReceipt(request.suggestionId))
        override suspend fun deleteSuggestion(roomId: String, roomToken: String, suggestionId: String, scope: AuthScopeSnapshot) = ApiResult.Success(Unit)
        override suspend fun vote(roomId: String, roomToken: String, suggestionId: String, scope: AuthScopeSnapshot) = ApiResult.Success(Unit)
        override suspend fun unvote(roomId: String, roomToken: String, suggestionId: String, scope: AuthScopeSnapshot) = ApiResult.Success(Unit)
        override suspend fun promoteSuggestion(roomId: String, roomToken: String, request: PromoteSuggestionRequest, scope: AuthScopeSnapshot) = ok()
        override suspend fun memberState(roomId: String, roomToken: String, request: MemberStateRequest, scope: AuthScopeSnapshot) =
            ApiResult.Success(MemberStateResponse())
        override suspend fun picker(roomId: String, roomToken: String, scope: AuthScopeSnapshot): ApiResult<PickerResponse> {
            calls += "picker"
            val response = pickerResponse
            pickerGate?.await()
            return ApiResult.Success(response)
        }
    }

    private class Storage : RecentWatchPartyStorage {
        var value: String? = null
        override fun read() = value
        override fun write(value: String?) { this.value = value }
    }

    private inner class Fixture(testScope: TestScope) {
        val api = Api()
        val repository = WatchTogetherRepository(
            api = api,
            authScopeProvider = { scope },
            timing = WatchPartyTiming(backgroundWork = false),
        )
        val session = RoomSession(repository, testScope.backgroundScope, DefaultIdentityTransitionBarrier())
        val availability = WatchPartyAvailabilityRepository(
            roomCapabilities = {
                ApiResult.Success(
                    WatchTogetherCapabilitiesV2(
                        state = "available", allowed = true, stagedSelection = true, connectionReplaced = true,
                        socketProtocol = "silo.room.v2", stopPlayback = true, selectionModeSwitch = true,
                        voteHostOverride = true, picker = true,
                    ),
                )
            },
            playbackCapabilities = {
                ApiResult.Success(
                    PlaybackCapabilitiesV2(
                        state = "available", allowed = true, protocolVersions = listOf(3),
                        features = listOf(WatchPartyPlaybackFeatures.Coordinator, WatchPartyPlaybackFeatures.FixedMediaFile),
                    ),
                )
            },
            authScopeProvider = { scope },
        )
        val recents = RecentWatchParties(Storage(), owner = { RecentPartyOwner("server", "login", "profile") }, nowEpochMs = { 1L })

        fun hub() = WatchPartyHubViewModel(repository, session, availability, recents) { it == "https://silo.example" }
    }

    @Test
    fun `an uncertain create is retried with the same room identity`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.api.createResults.addLast(ApiResult.NetworkError(RuntimeException("reset")))
        val hub = f.hub()
        runCurrent()

        hub.host()
        runCurrent()
        assertTrue(hub.uiState.value.createRetryable)
        hub.retryCreate()
        runCurrent()

        assertEquals(2, f.api.creates.size)
        assertEquals(f.api.creates[0].roomId, f.api.creates[1].roomId)
        assertNotNull(hub.uiState.value.destination)
    }

    @Test
    fun `codes are normalized and foreign-server links never send the token`() = runTest(dispatcher) {
        val f = Fixture(this)
        val hub = f.hub()
        runCurrent()

        hub.join("k7pq-2m4x")
        runCurrent()
        assertEquals(JoinRoomRequest(code = "K7PQ2M4X"), f.api.joins.single())

        f.repository.reset()
        hub.joinInvite(WatchPartyInvite.Link("https://other.example", "secret-token"))
        runCurrent()
        assertEquals(1, f.api.joins.size)
        assertTrue(hub.uiState.value.error!!.english().contains("different Silo server"))
    }

    @Test
    fun `a late picker response cannot replace the new membership or leave the picker loading`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.repository.createRoom(CreateRoomRequest(roomId = "room-1"))
        val gate = CompletableDeferred<Unit>()
        f.api.pickerGate = gate
        f.api.pickerResponse = PickerResponse(hiddenPersonal = listOf("old"))
        val picker = WatchPartyPickerViewModel(f.repository, f.availability) { ApiResult.Success(emptyList()) }
        picker.loadRows()
        runCurrent()
        f.api.pickerGate = null
        f.api.pickerResponse = PickerResponse(hiddenPersonal = listOf("new"))
        f.repository.createRoom(CreateRoomRequest(roomId = "room-2"))
        runCurrent()
        assertFalse(picker.state.value.rowsLoading)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("new"), picker.state.value.rows?.hiddenPersonal)
        assertNull(picker.state.value.error)
        f.repository.reset()
        runCurrent()
        assertFalse(picker.state.value.rowsLoading)
        assertNull(picker.state.value.rows)
    }

    @Test
    fun `Home finishes empty without authority and discards responses after a profile or room change`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.repository.createRoom(CreateRoomRequest(roomId = "room-1"))
        val picker = WatchPartyPickerViewModel(f.repository, f.availability) { ApiResult.Success(emptyList()) }
        picker.loadRows()
        val owner = assertNotNull(picker.state.value.membership)
        val empty = emptyList<String>()
        assertEquals(empty, picker.loadHome(owner, null, { true }, empty) { error("No authority") })
        assertEquals(empty, picker.loadHome(owner, scope, { false }, empty) { listOf("old profile") })
        assertEquals(empty, picker.loadHome(owner, scope, { true }, empty) {
            f.repository.createRoom(CreateRoomRequest(roomId = "room-2"))
            listOf("old membership")
        })
        runCurrent()
        val replacement = assertNotNull(picker.state.value.membership)
        assertEquals(listOf("current"), picker.loadHome(replacement, scope, { true }, empty) { listOf("current") })
        picker.closePicker()
        val requests = f.api.calls.count { it == "picker" }
        f.repository.createRoom(CreateRoomRequest(roomId = "room-3"))
        runCurrent()
        assertEquals(requests, f.api.calls.count { it == "picker" })
        assertNull(picker.state.value.membership)
    }
}
