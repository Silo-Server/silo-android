package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.*
import kotlin.test.*

internal fun shuffleJson(
    id: String = "sh1",
    current: String = """{"content_id":"ep-1","type":"episode","title":"Pilot","series_title":"Show","season_number":1,"episode_number":1}""",
    next: String = """{"content_id":"mv-2","type":"movie","title":"Film","backdrop_url":"/art/mv-2.jpg"}""",
    scope: String = """{"kind":"season","id":"show-S1","title":"Season 1","parent_title":"Show"}""",
) = """{"id":"$id","scope":$scope,"current":$current,"next":$next,"created_at":"2026-10-05T10:00:00.000Z","updated_at":"2026-10-05T10:00:00.000Z"}"""

class ShufflesV2Test {
    private var owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
    }

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }

    private fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    @Test fun advanceSkipReadAndDeleteNameTheShuffleAndItsItem() = runTest {
        val seen = mutableListOf<String>()
        val c = client {
            val body = (it.body as? TextContent)?.text.orEmpty()
            seen += "${it.method.value} ${it.url.encodedPath} $body".trim()
            if (it.method != HttpMethod.Get) assertTrue(it.attributes[SingleAttemptAttributeKey])
            if (it.method == HttpMethod.Delete) respond("", HttpStatusCode.NoContent) else json(shuffleJson(id = "a/b"))
        }
        try {
            val api = ShufflesV2Api(c, tokens, ApiV2Gate.Unrestricted)
            assertIs<ApiResult.Success<*>>(api.get("a/b"))
            assertIs<ApiResult.Success<*>>(api.advance("a/b", "ep-1"))
            assertIs<ApiResult.Success<*>>(api.skip("a/b", "mv-2"))
            assertIs<ApiResult.Success<Unit>>(api.delete("a/b"))
            assertEquals(
                listOf(
                    "GET /api/v2/shuffles/a%2Fb",
                    """POST /api/v2/shuffles/a%2Fb/advance {"from_content_id":"ep-1"}""",
                    """POST /api/v2/shuffles/a%2Fb/skip {"next_content_id":"mv-2"}""",
                    "DELETE /api/v2/shuffles/a%2Fb",
                ),
                seen,
            )
        } finally {
            c.close()
        }
    }
}
