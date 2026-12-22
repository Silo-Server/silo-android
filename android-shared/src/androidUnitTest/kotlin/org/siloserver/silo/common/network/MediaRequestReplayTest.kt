package org.siloserver.silo.common.network

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.siloserver.silo.di.networkModule
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.PendingRequestSettings
import org.siloserver.silo.model.request.RequestMutationFailure
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.RequestsApi

/**
 * The server acts on a create, settings save, cancel or removal once and
 * refuses a copy, so a resend turns an action that worked into an error. This
 * pins what the app's own wiring puts on the wire when a reply is lost.
 */
class MediaRequestReplayTest {
    private val writes: Map<String, suspend (RequestsApi) -> ApiResult<*>> = mapOf(
        "POST /api/v2/requests" to { it.create(CreateMediaRequest("movie", 1, title = "Film")) },
        "POST /api/v2/requests/r1/options" to { it.updateOptions("r1", PendingRequestSettings("offer", emptyMap())) },
        "POST /api/v2/requests/r1/cancel" to { it.cancel("r1") },
        "POST /api/v2/requests/selections/r1/cancel" to { it.cancelSelection("r1") },
        "DELETE /api/v2/requests/r1" to { it.removeFailed("r1") },
    )

    @Test
    fun `a write whose reply is lost is sent once and reported as uncertain`() {
        for (loss in listOf(SocketPolicy.DISCONNECT_AFTER_REQUEST, SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)) {
            for ((call, write) in writes) withServer(call, first = json(RECORD).setSocketPolicy(loss)) { api, seen ->
                val result = write(api)
                assertEquals(1, seen.count { it.call == call }, "$call was sent again after $loss")
                // A removal has no body to lose once its success has arrived.
                if (!(call.startsWith("DELETE") && loss == SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)) {
                    assertTrue(RequestMutationFailure.isUncertain(result), "$call after $loss: $result")
                }
            }
        }
    }

    @Test
    fun `reads and follows still recover from a dropped connection`() {
        val repeatable: Map<String, suspend (RequestsApi) -> ApiResult<*>> = mapOf(
            "GET /api/v2/requests/r1" to { it.get("r1") },
            "PUT /api/v2/requests/selections/r1/follow" to { it.selectionFollow("r1", true) },
            "DELETE /api/v2/requests/selections/r1/follow" to { it.selectionFollow("r1", false) },
        )
        for ((call, action) in repeatable) {
            withServer(call, first = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) { api, seen ->
                assertIs<ApiResult.Success<*>>(action(api), call)
                assertEquals(2, seen.count { it.call == call }, call)
            }
        }
    }

    @Test
    fun `a write with a lapsed token is sent again with the new one, for the same profile`() {
        for ((call, write) in writes) withServer(call, first = json("{}").setResponseCode(401)) { api, seen ->
            assertIs<ApiResult.Success<*>>(write(api), call)
            val sent = seen.filter { it.call == call }
            assertEquals(listOf("Bearer old", "Bearer new"), sent.map { it.token }, call)
            assertEquals(listOf<String?>("p1", "p1"), sent.map { it.profile }, call)
        }
    }

    private class Sent(val call: String, val token: String?, val profile: String?)

    /** Runs [test] on a kept-alive connection, where the engine takes a drop for a stale connection. [first] answers the first [call]. */
    private fun withServer(call: String, first: MockResponse, test: suspend (RequestsApi, List<Sent>) -> Unit) = runBlocking {
        val seen = CopyOnWriteArrayList<Sent>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val sent = Sent("${request.method} ${request.path}", request.getHeader("Authorization"), request.getHeader("X-Profile-Id"))
                seen += sent
                return when {
                    sent.call == call && seen.count { it.call == call } == 1 -> first
                    request.path == "/api/v2/auth/refresh" -> json("""{"access_token":"new","refresh_token":"new-refresh","expires_in":3600}""")
                    request.path == "/api/v2/requests/status" -> json("""{"requests_enabled":true,"allowed":true,"state":"available"}""")
                    else -> json(RECORD)
                }
            }
        }
        server.start()
        val address = server.url("/").toString().trimEnd('/')
        val tokens = TokenManagerImpl().apply {
            setServerUrl(address)
            saveTokens("old", "old-refresh", 3_600)
            setProfileId("p1")
        }
        val app = koinApplication(createEagerInstances = false) {
            modules(
                networkModule,
                module {
                    single<TokenManager> { tokens }
                    single<CleartextOriginConsent> {
                        object : CleartextOriginConsent {
                            override suspend fun isApproved(origin: String) = origin == address
                        }
                    }
                },
            )
        }
        try {
            val api = app.koin.get<RequestsApi>()
            assertIs<ApiResult.Success<*>>(api.status())
            test(api, seen)
        } finally {
            app.close()
            server.shutdown()
        }
    }

    private companion object {
        const val RECORD = """{"id":"r1","media_type":"movie","tmdb_id":1,"title":"Film","status":"pending","outcome":"active","created_at":"2026-12-01T00:00:00Z","updated_at":"2026-12-01T00:00:00Z"}"""

        fun json(body: String): MockResponse = MockResponse().addHeader("Content-Type", "application/json").setBody(body)
    }
}
