package org.siloserver.silo.repository

import org.siloserver.silo.model.watchtogether.PartyTransition
import org.siloserver.silo.model.watchtogether.WsPartyAction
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
import org.siloserver.silo.network.RoomRealtimeEvent
import org.siloserver.silo.network.RoomTicketRefusedException
import org.siloserver.silo.network.WatchTogetherRealtimeClient
import org.siloserver.silo.network.api.WatchTogetherApi
import org.siloserver.silo.watchtogether.RoomTransportIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchTogetherRepositoryTest {

    // ---- Fakes ---------------------------------------------------------------

    private fun snapshot(
        roomId: String = "room-1",
        revision: Long = 1L,
        generation: Long = 1L,
        phase: RoomPhase = RoomPhase.Lobby,
        attachedSessionId: String? = null,
    ) = RoomSnapshot(
        roomId = roomId,
        selectionRevision = revision,
        generation = generation,
        memberCount = 1,
        code = "ABCD1234",
        phase = phase,
        attachedSessionId = attachedSessionId,
    )

    private class FakeApi(
        var createResponse: ApiResult<RoomResponse> = ApiResult.Success(
            RoomResponse(RoomSnapshot(roomId = "room-1", code = "ABCD1234"), "jwt-room"),
        ),
    ) : WatchTogetherApi {
        val calls = mutableListOf<String>()
        var lastRoomToken: String? = null
        var createResult: CompletableDeferred<ApiResult<RoomResponse>>? = null
        var selectionResult: CompletableDeferred<ApiResult<RoomResponse>>? = null
        var roomReadResult: CompletableDeferred<ApiResult<RoomResponse>>? = null
        var roomReadResponse: ApiResult<RoomResponse>? = null
        var mutationResponse: ApiResult<RoomResponse>? = null
        var listSuggestionsResult: CompletableDeferred<ApiResult<SuggestionsResponse>>? = null

        fun count(name: String) = calls.count { it == name }

        private fun record(name: String, token: String?) {
            calls += name
            lastRoomToken = token
        }

        private fun mutation(): ApiResult<RoomResponse> = mutationResponse ?: createResponse

        override suspend fun capabilities(scope: AuthScopeSnapshot) =
            ApiResult.Success(WatchTogetherCapabilitiesV2())

        override suspend fun createRoom(request: CreateRoomRequest, scope: AuthScopeSnapshot): ApiResult<RoomResponse> {
            record("create", null)
            return createResult?.await() ?: createResponse
        }
        override suspend fun joinRoom(request: JoinRoomRequest, scope: AuthScopeSnapshot): ApiResult<RoomResponse> {
            record("join", null)
            return createResponse
        }
        override suspend fun getRoom(roomId: String, roomToken: String, scope: AuthScopeSnapshot): ApiResult<RoomResponse> {
            record("get", roomToken)
            return roomReadResult?.await() ?: roomReadResponse ?: createResponse
        }
        override suspend fun updatePolicy(roomId: String, request: UpdatePolicyRequest, scope: AuthScopeSnapshot) =
            mutation().also { record("policy", null) }
        override suspend fun stageSelection(roomId: String, request: SetSelectionRequest, scope: AuthScopeSnapshot) =
            mutation().also { record("stage", null) }
        override suspend fun startPlayback(roomId: String, scope: AuthScopeSnapshot) =
            mutation().also { record("start", null) }
        override suspend fun stopPlayback(roomId: String, scope: AuthScopeSnapshot) =
            mutation().also { record("stop", null) }
        override suspend fun setSelectionMode(roomId: String, request: SelectionModeRequest, scope: AuthScopeSnapshot) =
            mutation().also { record("mode", null) }
        override suspend fun setSelection(
            roomId: String,
            request: SetSelectionRequest,
            scope: AuthScopeSnapshot,
        ): ApiResult<RoomResponse> {
            record("select", null)
            return selectionResult?.await() ?: mutation()
        }
        override suspend fun closeRoom(roomId: String, scope: AuthScopeSnapshot): ApiResult<Unit> {
            record("close", null)
            return ApiResult.Success(Unit)
        }
        override suspend fun sourceFallback(
            roomId: String,
            roomToken: String,
            request: SourceFallbackRequest,
            scope: AuthScopeSnapshot,
        ) = mutation().also { record("fallback", roomToken) }
        override suspend fun listSuggestions(
            roomId: String,
            roomToken: String,
            scope: AuthScopeSnapshot,
            cursor: String?,
            limit: Int,
        ): ApiResult<SuggestionsResponse> {
            record("list", roomToken)
            return listSuggestionsResult?.await() ?: ApiResult.Success(SuggestionsResponse())
        }
        override suspend fun addSuggestion(
            roomId: String,
            roomToken: String,
            request: AddSuggestionRequest,
            scope: AuthScopeSnapshot,
        ): ApiResult<SuggestionReceipt> {
            record("suggest", roomToken)
            return ApiResult.Success(SuggestionReceipt(request.suggestionId))
        }
        override suspend fun deleteSuggestion(roomId: String, roomToken: String, suggestionId: String, scope: AuthScopeSnapshot) =
            ApiResult.Success(Unit).also { record("delete", roomToken) }
        override suspend fun vote(roomId: String, roomToken: String, suggestionId: String, scope: AuthScopeSnapshot) =
            ApiResult.Success(Unit).also { record("vote", roomToken) }
        override suspend fun unvote(roomId: String, roomToken: String, suggestionId: String, scope: AuthScopeSnapshot) =
            ApiResult.Success(Unit).also { record("unvote", roomToken) }
        override suspend fun promoteSuggestion(
            roomId: String,
            roomToken: String,
            request: PromoteSuggestionRequest,
            scope: AuthScopeSnapshot,
        ) = mutation().also { record("promote", roomToken) }
        override suspend fun memberState(
            roomId: String,
            roomToken: String,
            request: MemberStateRequest,
            scope: AuthScopeSnapshot,
        ) = ApiResult.Success(MemberStateResponse()).also { record("memberState", roomToken) }
        override suspend fun picker(roomId: String, roomToken: String, scope: AuthScopeSnapshot): ApiResult<PickerResponse> {
            record("picker", roomToken)
            return ApiResult.Success(PickerResponse())
        }
    }

    private class FakeRealtime(
        val events: MutableSharedFlow<RoomRealtimeEvent> = MutableSharedFlow(replay = 0, extraBufferCapacity = 64),
    ) : WatchTogetherRealtimeClient {
        var connectCount = 0
        /** When true, the returned flow throws immediately on collection. */
        var failConnect = false
        var attachCount = 0
        val partyFrames = mutableListOf<WsPartyAction>()
        override suspend fun partyAction(connectionId: Long, frame: WsPartyAction): Boolean {
            if (connectionId != currentConnectionId()) return false
            partyFrames += frame
            return true
        }
        val transportActions = mutableListOf<String>()
        var pings = 0
        var transportResultGate: CompletableDeferred<Boolean>? = null
        var connectBehavior: ((Int) -> Flow<RoomRealtimeEvent>)? = null
        /** Each attempt emits this one event and then throws: a flapping server. */
        var flappingEvent: RoomRealtimeEvent? = null
        val connectedRoomTokens = mutableListOf<String>()
        val connectedAuthScopes = mutableListOf<AuthScopeSnapshot?>()

        override fun connect(
            roomId: String,
            roomToken: String,
            authScope: AuthScopeSnapshot?,
        ): Flow<RoomRealtimeEvent> {
            connectCount++
            connectedRoomTokens += roomToken
            connectedAuthScopes += authScope
            connectBehavior?.let { return it(connectCount) }
            if (failConnect) return flow { throw IllegalStateException("boom") }
            val flapEvent = flappingEvent
            if (flapEvent != null) return flow {
                emit(RoomRealtimeEvent.Opened)
                emit(flapEvent)
                throw IllegalStateException("connection dropped after event")
            }
            return events.asSharedFlow()
        }
        override suspend fun attachSession(sessionId: String): Boolean {
            attachCount++
            return true
        }
        override suspend fun transportRequest(action: String, positionSeconds: Double?, isPaused: Boolean): Boolean {
            transportActions += action
            return true
        }
        override suspend fun currentConnectionId(): Long? = connectCount.toLong().takeIf { it > 0L }
        override suspend fun transportRequestOnConnection(
            connectionId: Long,
            action: String,
            positionSeconds: Double?,
            isPaused: Boolean,
            marker: String?,
        ): Boolean {
            transportResultGate?.let { return it.await() }
            transportActions += action
            return true
        }
        override suspend fun stateReport(
            sessionId: String,
            positionSeconds: Double,
            isPaused: Boolean,
            commandId: String?,
            isReady: Boolean,
        ) = true
        override suspend fun ready(sessionId: String, positionSeconds: Double, isPaused: Boolean, commandId: String?) = true
        override suspend fun buffering(sessionId: String, positionSeconds: Double, isPaused: Boolean) = true
        override suspend fun lobbyReady(ready: Boolean) = true
        override suspend fun ping(clientSentAt: String): Boolean {
            pings++
            return true
        }
    }

    private val scopeA = AuthScopeSnapshot(
        serverId = "server-a",
        profileId = "profile-a",
        serverUrl = "https://a.example",
        profileToken = "profile-token-a",
        identityGeneration = 1L,
    )

    /** Jitter-free, background-work-free timing so tests control every delay. */
    private val testTiming = WatchPartyTiming(backgroundWork = false)
    private object NoJitter : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    private fun TestScope.repo(
        api: FakeApi = FakeApi(),
        realtime: FakeRealtime = FakeRealtime(),
        authScopeProvider: suspend () -> AuthScopeSnapshot? = { scopeA },
        now: () -> Long = { testScheduler.currentTime },
        timing: WatchPartyTiming = testTiming,
        upgrades: Boolean = false,
    ) = WatchTogetherRepository(
        api = api,
        realtimeFactory = { realtime },
        monotonicNowMs = now,
        authScopeProvider = authScopeProvider,
        wallClockMs = { 1_000_000L + testScheduler.currentTime },
        timing = timing,
        random = NoJitter,
        supportsPartyUpgrades = { upgrades },
    )

    private fun create() = CreateRoomRequest(roomId = "room-1")

    private fun room(snapshot: RoomSnapshot, token: String = "jwt-room") = ApiResult.Success(RoomResponse(snapshot, token))

    private val firstBackoff = testTiming.backoffMs.first()

    // ---- create / join / proof ----------------------------------------------

    @Test
    fun `room read renews proof even when its snapshot is stale`() = runTest {
        val api = FakeApi()
        val realtime = FakeRealtime()
        val r = repo(api = api, realtime = realtime)
        r.createRoom(create())
        val job = launch { r.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(snapshot(generation = 5)))
        runCurrent()

        api.roomReadResponse = room(snapshot(generation = 3), token = "jwt-fresh")
        // A frame it cannot read makes the repository read the room.
        realtime.events.emit(RoomRealtimeEvent.Malformed("snapshot"))
        runCurrent()

        assertEquals(5L, r.roomSnapshot.value?.generation)
        r.promoteSuggestion("s-1")
        assertEquals("jwt-fresh", api.lastRoomToken)
        job.cancel()
    }

    @Test
    fun `create response cannot mint a room after the auth identity changes`() = runTest {
        val api = FakeApi()
        val pending = CompletableDeferred<ApiResult<RoomResponse>>()
        api.createResult = pending
        var currentScope = scopeA
        val r = repo(api = api, authScopeProvider = { currentScope })
        val create = launch { r.createRoom(create()) }
        runCurrent()
        currentScope = scopeA.copy(identityGeneration = 2L)

        pending.complete(api.createResponse)
        create.join()

        assertNull(r.roomSnapshot.value)
    }

    // ---- actions: serialization, uncertainty, reconciliation ------------------------

    @Test
    fun `an uncertain start reconciles by reading the room and is never replayed`() = runTest {
        val api = FakeApi()
        val r = repo(api = api)
        r.createRoom(create())
        api.mutationResponse = ApiResult.NetworkError(RuntimeException("reset"))
        api.roomReadResponse = room(snapshot(generation = 4, phase = RoomPhase.Playing))

        assertIs<ApiResult.NetworkError>(r.startPlayback())

        assertEquals(1, api.count("start"))
        assertEquals(1, api.count("get"))
        assertEquals(RoomPhase.Playing, r.roomSnapshot.value?.phase)
    }

    @Test
    fun `a late REST completion cannot publish after leaving`() = runTest {
        val api = FakeApi()
        val r = repo(api = api)
        r.createRoom(create())
        val pending = CompletableDeferred<ApiResult<RoomResponse>>()
        api.selectionResult = pending
        var staleResult: ApiResult<RoomResponse>? = null
        val stale = launch { staleResult = r.setSelection(SetSelectionRequest(contentId = "late-a")) }
        runCurrent()

        r.reset()
        pending.complete(room(RoomSnapshot(roomId = "room-1", selectionRevision = 99, generation = 9)))
        stale.join()

        assertEquals("obsolete_room_request", assertIs<ApiResult.Error>(staleResult).error)
        assertNull(r.roomSnapshot.value)

        api.createResponse = room(RoomSnapshot(roomId = "room-2", code = "EFGH5678"), "jwt-room-2")
        r.createRoom(CreateRoomRequest(roomId = "room-2"))
        assertEquals("room-2", r.roomSnapshot.value?.roomId)
    }

    // ---- snapshot ordering -------------------------------------------------------

    @Test
    fun `an equal-generation HTTP response cannot erase a newer socket attachment`() = runTest {
        val api = FakeApi()
        val realtime = FakeRealtime()
        val r = repo(api = api, realtime = realtime)
        r.createRoom(create())
        val job = launch { r.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(snapshot(generation = 3)))
        runCurrent()

        val gate = CompletableDeferred<ApiResult<RoomResponse>>()
        api.roomReadResult = gate
        realtime.events.emit(RoomRealtimeEvent.Malformed("snapshot"))
        runCurrent()
        assertEquals(1, api.count("get"))
        // The socket confirms the attachment while the read is in flight.
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(snapshot(generation = 3, attachedSessionId = "ps-1")))
        runCurrent()
        gate.complete(room(snapshot(generation = 3)))
        runCurrent()

        assertEquals("ps-1", r.roomSnapshot.value?.attachedSessionId)
        assertEquals("ps-1", r.roomDeliveryEcho.value?.playbackSessionId)
        job.cancel()
    }

    @Test
    fun `late room A socket event cannot overwrite replacement room B`() = runTest {
        val api = FakeApi()
        val realtime = FakeRealtime()
        val r = repo(api = api, realtime = realtime)
        r.createRoom(create())
        val oldConnection = launch { r.connect("room-1") }
        runCurrent()

        api.createResponse = room(RoomSnapshot(roomId = "room-2", code = "EFGH5678"), "jwt-room-2")
        r.createRoom(CreateRoomRequest(roomId = "room-2"))
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(snapshot(roomId = "room-1", revision = 99)))
        advanceUntilIdle()

        assertEquals("room-2", r.roomSnapshot.value?.roomId)
        assertTrue(oldConnection.isCompleted)
        assertTrue(!r.attachSession("session-b"))
        assertEquals(0, realtime.attachCount)
    }

    @Test
    fun `a provisional lobby cannot dismiss a prepared player while reconnecting`() = runTest {
        val countdown = snapshot(phase = RoomPhase.Playing, attachedSessionId = "prepared").copy(
            upNext = PartyTransition("advance", "2032-03-02T12:30:45.000Z"),
        )
        val provisional = Json { ignoreUnknownKeys = true }.decodeFromString(
            RoomSnapshot.serializer(),
            """{"room_id":"room-1","phase":"lobby","preparation_pending":true,"selection_revision":1,"generation":1}""",
        )
        val api = FakeApi(room(countdown))
        val realtime = FakeRealtime()
        val repository = repo(api, realtime, upgrades = true)
        repository.createRoom(create())
        val connection = launch { repository.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(countdown))
        realtime.events.emit(RoomRealtimeEvent.TransportTerminated())
        advanceTimeBy(firstBackoff + 1)
        runCurrent()

        realtime.events.emit(RoomRealtimeEvent.Opened)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(provisional))
        runCurrent()
        assertEquals(2, realtime.partyFrames.count { it.type == "party_features" })
        assertEquals(countdown, repository.roomSnapshot.value)
        assertEquals(1L, repository.roomDeliveryEcho.value?.connectionEpoch)

        api.roomReadResponse = room(provisional, "renewed")
        realtime.events.emit(RoomRealtimeEvent.Malformed("snapshot"))
        runCurrent()
        assertEquals(1, api.count("get"))
        assertEquals(countdown, repository.roomSnapshot.value)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(countdown))
        runCurrent()
        assertEquals(2L, repository.roomDeliveryEcho.value?.connectionEpoch)

        val canceled = snapshot(revision = 2, generation = 2)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(canceled))
        runCurrent()
        assertEquals(canceled, repository.roomSnapshot.value)
        assertNull(repository.roomDeliveryEcho.value)
        connection.cancel()
    }

    // ---- transport leases ----------------------------------------------------------

    @Test
    fun `transport lease cannot send into a replacement room`() = runTest {
        val api = FakeApi()
        val realtime = FakeRealtime()
        val repository = repo(api = api, realtime = realtime)
        repository.createRoom(create())
        val connection = launch { repository.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        runCurrent()
        val authorizationA = requireNotNull(repository.currentTransportAuthorization())

        api.createResponse = room(
            RoomSnapshot(roomId = "room-2", code = "EFGH5678", phase = RoomPhase.Playing, selfCanControlTransport = true),
            "jwt-room-2",
        )
        repository.createRoom(CreateRoomRequest(roomId = "room-2"))

        assertFalse(
            repository.transportRequestForAuthorization(authorizationA, RoomTransportIntent.PlayPause, "pause", 42.0, true),
        )
        assertTrue(realtime.transportActions.isEmpty())
        connection.cancel()
    }

    @Test
    fun `blocked physical send does not hold room replacement or reset mutex`() = runTest {
        val playing = RoomSnapshot(roomId = "room-1", code = "ABCD1234", phase = RoomPhase.Playing, selfCanControlTransport = true)
        val api = FakeApi(room(playing))
        val realtime = FakeRealtime().apply { transportResultGate = CompletableDeferred() }
        val repository = repo(api = api, realtime = realtime)
        repository.createRoom(create())
        val connection = launch { repository.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        runCurrent()
        val authorization = requireNotNull(repository.currentTransportAuthorization())

        val blockedSend = async {
            repository.transportRequestForAuthorization(authorization, RoomTransportIntent.PlayPause, "pause", 42.0, true)
        }
        runCurrent()
        val reset = async { repository.reset() }
        runCurrent()

        assertTrue(reset.isCompleted)
        assertFalse(blockedSend.isCompleted)
        realtime.transportResultGate?.complete(false)
        assertFalse(blockedSend.await())
        connection.cancel()
    }

    // ---- connection lifecycle -----------------------------------------------------

    @Test
    fun `realtime reconnect uses the auth scope and proof captured by the membership`() = runTest {
        val realtime = FakeRealtime().apply {
            connectBehavior = { attempt ->
                if (attempt == 1) flow { throw IllegalStateException("drop") } else events.asSharedFlow()
            }
        }
        var currentScope = scopeA
        val r = repo(realtime = realtime, authScopeProvider = { currentScope })
        r.createRoom(create())
        currentScope = scopeA.copy(serverId = "server-b", serverUrl = "https://b.example", identityGeneration = 2L)
        val connection = launch { r.connect("room-1") }
        runCurrent()
        advanceTimeBy(firstBackoff + 1)
        runCurrent()

        assertEquals(2, realtime.connectCount)
        assertTrue(realtime.connectedAuthScopes.all { it == scopeA })
        assertTrue(realtime.connectedRoomTokens.all { it == "jwt-room" })
        connection.cancel()
    }

    @Test
    fun `only a dropped connection counts as a reconnect`() = runTest {
        val firstSocket = CompletableDeferred<Unit>()
        val drop = CompletableDeferred<Unit>()
        val realtime = FakeRealtime().apply {
            connectBehavior = { attempt ->
                flow {
                    if (attempt > 1) awaitCancellation()
                    firstSocket.await()
                    emit(RoomRealtimeEvent.Opened)
                    drop.await()
                }
            }
        }
        val r = repo(realtime = realtime)
        r.createRoom(create())
        val connection = launch { r.connect("room-1") }
        runCurrent()
        assertFalse(r.connectionState.value.writable)
        assertFalse(r.connectionState.value.everConnected)

        firstSocket.complete(Unit)
        runCurrent()
        assertTrue(r.connectionState.value.writable)

        drop.complete(Unit)
        runCurrent()
        assertFalse(r.connectionState.value.writable)
        assertTrue(r.connectionState.value.everConnected)
        connection.cancel()
    }

    @Test
    fun `connection replaced is terminal for this device and never reclaims`() = runTest {
        val realtime = FakeRealtime()
        val r = repo(realtime = realtime)
        r.createRoom(create())
        val job = launch { r.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(snapshot().copy(selfRole = MemberRole.Guest)))
        runCurrent()

        realtime.events.emit(RoomRealtimeEvent.ConnectionReplaced("This profile joined the Watch Party on another device."))
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        assertEquals(1, realtime.connectCount)
        assertEquals(WatchPartyEndReason.Replaced, r.roomClosedReason.value)
        assertEquals(WatchPartyEnded("room-1", "ABCD1234", WatchPartyEndReason.Replaced, wasHost = false), r.ended.value)
    }

    @Test
    fun `a 403 ticket refusal renews the proof once and reconnects when the room is readable`() = runTest {
        val api = FakeApi()
        val realtime = FakeRealtime().apply {
            connectBehavior = { attempt ->
                if (attempt == 1) {
                    flow { emit(RoomRealtimeEvent.TransportTerminated(RoomTicketRefusedException(403, "permission_denied"))) }
                } else {
                    events.asSharedFlow()
                }
            }
        }
        val r = repo(api = api, realtime = realtime)
        r.createRoom(create())
        api.roomReadResponse = room(snapshot(generation = 2), token = "jwt-renewed")
        val job = launch { r.connect("room-1") }
        runCurrent()

        assertEquals(2, realtime.connectCount)
        assertEquals(listOf("jwt-room", "jwt-renewed"), realtime.connectedRoomTokens)
        assertNull(r.roomClosedReason.value)
        job.cancel()
    }

    @Test
    fun `quick failures keep reconnecting through the host grace before giving up`() = runTest {
        val realtime = FakeRealtime().apply { failConnect = true }
        val r = repo(realtime = realtime)
        r.createRoom(create())
        val job = launch { r.connect("room-1") }

        advanceTimeBy(testTiming.reconnectBudgetMs - 1)
        runCurrent()
        assertTrue(job.isActive, "gave up inside the reconnect budget")
        assertTrue(realtime.connectCount > testTiming.maxReconnectFailures)

        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(WatchPartyEndReason.ConnectionLost, r.roomClosedReason.value)
        assertTrue(testScheduler.currentTime >= testTiming.reconnectBudgetMs)
        assertNull(r.roomSnapshot.value)
    }

    @Test
    fun `a flapping server that emits then drops still exhausts the budget`() = runTest {
        val realtime = FakeRealtime().apply {
            flappingEvent = RoomRealtimeEvent.SnapshotEvent(RoomSnapshot(roomId = "room-1", code = "ABCD1234"))
        }
        val r = repo(realtime = realtime)
        r.createRoom(create())
        val job = launch { r.connect("room-1") }
        advanceTimeBy(testTiming.reconnectBudgetMs + testTiming.backoffMs.last() + 1)
        runCurrent()

        assertTrue(job.isCompleted)
        assertEquals(WatchPartyEndReason.ConnectionLost, r.roomClosedReason.value)
        assertNull(r.roomSnapshot.value)
    }

    /** Answer with a pong at a 200 ms offset and an 80 ms round trip, received now. */
    private fun TestScope.answerPing(realtime: FakeRealtime) {
        val wall = 1_000_000L + testScheduler.currentTime
        realtime.events.tryEmit(
            RoomRealtimeEvent.Pong(
                clientSentAt = org.siloserver.silo.util.formatEpochMillisRfc3339(wall - 81),
                serverReceivedAt = org.siloserver.silo.util.formatEpochMillisRfc3339(wall + 159),
                serverSentAt = org.siloserver.silo.util.formatEpochMillisRfc3339(wall + 160),
                clientReceivedMs = wall,
            ),
        )
        runCurrent()
    }

    @Test
    fun `a clock step drops the estimate and restarts the warm-up`() = runTest {
        var monotonicJumpMs = 0L
        val realtime = FakeRealtime()
        val r = repo(
            realtime = realtime,
            timing = testTiming.copy(backgroundWork = true),
            now = { testScheduler.currentTime + monotonicJumpMs },
        )
        r.createRoom(create())
        val job = launch { r.connect("room-1") }
        runCurrent()
        realtime.events.emit(RoomRealtimeEvent.Opened)
        runCurrent()
        advanceTimeBy(4_001)
        repeat(4) {
            answerPing(realtime)
            advanceTimeBy(2_000)
        }
        assertEquals(6, realtime.pings)
        assertEquals(200L, r.clock.value.offsetMs)
        val generation = r.clock.value.generation

        // The wall clock moved a minute against the monotonic clock. Android's
        // monotonic clock stops in deep sleep, so the step says nothing
        // reliable about the offset: the samples go.
        monotonicJumpMs = 60_000L
        r.checkClockContinuity()
        assertNull(r.clock.value.offsetMs)
        assertTrue(r.clock.value.generation > generation)
        advanceTimeBy(2_100)
        assertEquals(7, realtime.pings, "the warm-up did not restart")
        job.cancel()
    }

    // ---- suggestions -------------------------------------------------------------

    @Test
    fun `slow suggestion hydration does not block socket events`() = runTest {
        val api = FakeApi().apply { listSuggestionsResult = CompletableDeferred() }
        val realtime = FakeRealtime()
        val repository = repo(api = api, realtime = realtime)
        repository.createRoom(create())
        val connection = launch { repository.connect("room-1") }
        runCurrent()

        realtime.events.emit(RoomRealtimeEvent.Opened)
        realtime.events.emit(RoomRealtimeEvent.SnapshotEvent(snapshot(generation = 4, phase = RoomPhase.Playing)))
        realtime.events.emit(RoomRealtimeEvent.Closed("host_left"))
        runCurrent()

        assertEquals(WatchPartyEndReason.HostLeft, repository.roomClosedReason.value)
        connection.cancel()
    }
}
