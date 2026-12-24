package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.companion.RecapRequest
import org.siloserver.silo.model.companion.RecapState
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class WatchCompanionV2Test {
    private val scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", null, identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = scope }

    private suspend fun <T> exchange(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        call: suspend (WatchCompanionV2Api) -> T,
    ): Pair<HttpRequestData, T> {
        lateinit var sent: HttpRequestData
        val client = HttpClient(
            MockEngine { request ->
                sent = request
                respond(body, status, headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.RetryAfter to listOf("4")))
            },
        ) { install(ContentNegotiation) { json(SiloJson) } }
        return client.use { val answer = call(WatchCompanionV2Api(it, tokens, ApiV2Gate.Unrestricted)); sent to answer }
    }

    @Test
    fun aPlayersReadNamesItsPointAndATitlePagesDoesNot() = runTest {
        val body = """{"chip_hidden":false,"earlier_available":true,
            "previously":{"state":"ready","language":"en","bullets":[{"text":"A.","episode":{"id":"e","season":1,"number":2}}]},
            "last_season":{"state":"empty","reason":"not_a_premiere"},
            "so_far":{"state":"preparing","up_to_seconds":720,"exact":false,"events":[{"text":"B.","line":{"text":"L","start_seconds":1.5}}]}}"""
        val (player, answer) = exchange(body) { it.read(scope, CompanionReadQuery("episode:a/b", 7, at = 766.25, appLanguage = "de")) }
        assertEquals("/api/v2/watch/episode:a%2Fb/companion", player.url.encodedPath)
        assertEquals("file_id=7&at=766.25&app_language=de", player.url.encodedQuery)
        val read = assertIs<ApiResult.Success<org.siloserver.silo.model.companion.WatchCompanionRead>>(answer.result).data
        assertEquals(RecapState.Preparing, read.soFar?.status)
        assertEquals("B.", read.soFar?.events?.single()?.text)

        val (page, _) = exchange(body) { it.read(scope, CompanionReadQuery("m", 7, titlePage = true, appLanguage = "en")) }
        assertEquals("file_id=7&title_page=true&app_language=en", page.url.encodedQuery)
    }

    @Test
    fun aRequestLeavesOutWhatItDoesNotName() = runTest {
        val (sent, answer) = exchange("""{"state":"preparing"}""", HttpStatusCode.Accepted) {
            it.requestRecap(scope, "m", RecapRequest(fileId = "7", kind = "previously", appLanguage = "en"))
        }
        assertEquals("""{"file_id":"7","kind":"previously","app_language":"en"}""", sent.body.toByteArray().decodeToString())
        assertEquals(4, answer.retryAfterSeconds)
    }

    @Test
    fun secondsNeverCarryAnExponent() {
        assertEquals(listOf("0", "12000000", "766.05", "1.5"), listOf(-1.0, 1.2e7, 766.0504, 1.5).map(::wireSeconds))
    }
}
