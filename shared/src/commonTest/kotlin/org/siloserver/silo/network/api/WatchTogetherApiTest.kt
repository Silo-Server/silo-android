package org.siloserver.silo.network.api

import org.siloserver.silo.model.watchtogether.CreateRoomRequest
import org.siloserver.silo.model.watchtogether.MemberStateRequest
import org.siloserver.silo.model.watchtogether.PromoteSuggestionRequest
import org.siloserver.silo.model.watchtogether.SelectionModeRequest
import org.siloserver.silo.model.watchtogether.SetSelectionRequest
import org.siloserver.silo.model.watchtogether.UpdatePolicyRequest
import org.siloserver.silo.model.watchtogether.readWatchPartyFixture
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.SingleAttemptAttributeKey
import org.siloserver.silo.network.apiv2.ApiV2Gate
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchTogetherApiTest {
    private val scope = AuthScopeSnapshot(
        serverId = "server-1",
        profileId = "profile-1",
        serverUrl = "https://silo.example",
        profileToken = "profile-token",
    )
    private val roomId = "9f3c1a52-3c4e-4f7b-9a0e-6b2d8c1e7a10"
    private val roomBody = readWatchPartyFixture("room_http.json")

    private data class Call(
        val method: HttpMethod,
        val path: String,
        val query: Map<String, String?>,
        val roomToken: String?,
        val singleAttempt: Boolean,
        val pinnedScope: AuthScopeSnapshot?,
        val body: String,
    )

    private class Server(var status: HttpStatusCode = HttpStatusCode.OK, var body: String = "{}") {
        val calls = mutableListOf<Call>()
        val last: Call get() = calls.last()
    }

    private fun api(server: Server): WatchTogetherApi {
        val client = HttpClient(
            MockEngine { request ->
                server.calls += Call(
                    method = request.method,
                    path = request.url.encodedPath,
                    query = request.url.parameters.names().associateWith { request.url.parameters[it] },
                    roomToken = request.headers["X-Room-Token"],
                    singleAttempt = request.attributes.getOrNull(SingleAttemptAttributeKey) == true,
                    pinnedScope = request.attributes.getOrNull(AuthScopeAttributeKey),
                    body = request.body.toByteArray().decodeToString(),
                )
                respond(server.body, server.status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        return DefaultWatchTogetherApi(client, ApiV2Gate.Unrestricted)
    }

    private fun sent(call: Call) = SiloJson.parseToJsonElement(call.body).jsonObject

    private fun assertInvalidResponse(result: ApiResult<*>) {
        assertIs<ApiResult.Error>(result)
        assertEquals("invalid_response", result.error)
    }

    // ---- create / join / read --------------------------------------------------

    @Test
    fun `create sends the caller room identity and requires 201`() = runTest {
        val server = Server(HttpStatusCode.Created, roomBody)
        val result = api(server).createRoom(CreateRoomRequest(roomId = roomId, selectionMode = "vote"), scope)

        assertIs<ApiResult.Success<*>>(result)
        assertEquals(HttpMethod.Post, server.last.method)
        assertEquals("/api/v2/watch-together/rooms", server.last.path)
        assertEquals(setOf("room_id", "selection_mode"), sent(server.last).keys)
        assertEquals(roomId, sent(server.last).getValue("room_id").jsonPrimitive.content)
        assertEquals(scope, server.last.pinnedScope)
        assertNull(server.last.roomToken)
        assertFalse(server.last.singleAttempt)
    }

    @Test
    fun `room read sends the proof and rejects another room`() = runTest {
        val server = Server(body = roomBody)
        assertIs<ApiResult.Success<*>>(api(server).getRoom(roomId, "proof-1", scope))
        assertEquals("proof-1", server.last.roomToken)
        assertEquals("/api/v2/watch-together/rooms/$roomId", server.last.path)

        assertInvalidResponse(api(server).getRoom("another-room", "proof-1", scope))
    }

    // ---- host operations --------------------------------------------------------

    @Test
    fun `host operations authorize by identity and send no proof`() = runTest {
        val server = Server(body = roomBody)
        val api = api(server)
        api.updatePolicy(roomId, UpdatePolicyRequest("guest_play_pause"), scope)
        api.stageSelection(roomId, SetSelectionRequest("movie:heat-1995", fileId = 42, libraryId = 7), scope)
        api.startPlayback(roomId, scope)
        api.stopPlayback(roomId, scope)
        api.setSelectionMode(roomId, SelectionModeRequest("vote"), scope)
        api.setSelection(roomId, SetSelectionRequest("movie:heat-1995"), scope)

        assertEquals(
            listOf(
                HttpMethod.Patch to "/policy",
                HttpMethod.Put to "/staged-selection",
                HttpMethod.Post to "/playback/start",
                HttpMethod.Post to "/playback/stop",
                HttpMethod.Patch to "/selection-mode",
                HttpMethod.Put to "/selection",
            ),
            server.calls.map { it.method to it.path.removePrefix("/api/v2/watch-together/rooms/$roomId") },
        )
        assertTrue(server.calls.all { it.roomToken == null && it.pinnedScope == scope })
    }

    @Test
    fun `only non-retryable operations skip the authentication replay`() = runTest {
        val server = Server(body = roomBody)
        val api = api(server)
        api.startPlayback(roomId, scope)
        api.setSelection(roomId, SetSelectionRequest("movie:heat-1995"), scope)
        api.promoteSuggestion(roomId, "proof-1", PromoteSuggestionRequest("b2a1"), scope)
        api.stopPlayback(roomId, scope)
        api.stageSelection(roomId, SetSelectionRequest("movie:heat-1995"), scope)
        api.getRoom(roomId, "proof-1", scope)

        assertEquals(listOf(true, true, true, false, false, false), server.calls.map { it.singleAttempt })
    }

    // ---- suggestions -------------------------------------------------------------

    @Test
    fun `suggestion page passes limit and cursor and decodes page metadata`() = runTest {
        val server = Server(body = readWatchPartyFixture("suggestions_page.json"))
        val result = api(server).listSuggestions(roomId, "proof-1", scope, cursor = "abc")

        assertIs<ApiResult.Success<org.siloserver.silo.model.watchtogether.SuggestionsResponse>>(result)
        assertEquals(mapOf("limit" to "50", "cursor" to "abc"), server.last.query)
        assertEquals("proof-1", server.last.roomToken)
        assertEquals(true, result.data.page?.hasMore)
        assertEquals("c2VlZDoy", result.data.page?.nextCursor)
        assertTrue(result.data.suggestions.single().votedByMe)
    }

    // ---- shared browsing ---------------------------------------------------------

    @Test
    fun `member state decodes and rejects unrequested items`() = runTest {
        val server = Server(body = readWatchPartyFixture("member_state.json"))
        val result = api(server).memberState(roomId, "proof-1", MemberStateRequest(listOf("movie:heat-1995")), scope)
        assertIs<ApiResult.Success<org.siloserver.silo.model.watchtogether.MemberStateResponse>>(result)
        assertEquals("in_progress", result.data.items.single().members.single().state)

        assertInvalidResponse(api(server).memberState(roomId, "proof-1", MemberStateRequest(listOf("movie:other")), scope))
    }

    @Test
    fun `picker decodes shared rows with next up`() = runTest {
        val server = Server(body = readWatchPartyFixture("picker.json"))
        val result = api(server).picker(roomId, "proof-1", scope)
        assertIs<ApiResult.Success<org.siloserver.silo.model.watchtogether.PickerResponse>>(result)
        assertTrue(result.data.continueTogether.isEmpty())
        val row = result.data.watchlistUnion.single()
        assertEquals("series:the-bear", row.item.contentId)
        assertEquals("episode:the-bear-s02e06", row.nextUp?.contentId)
        assertEquals("proof-1", server.last.roomToken)
    }
}
