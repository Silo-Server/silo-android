package org.siloserver.silo.network.apiv2

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.subtitles.*
import org.siloserver.silo.network.*
import kotlin.test.*

class SubtitleSyncV2Test {
    private val scope = AuthScopeSnapshot("server", "profile", "https://example.invalid", null, identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = scope }
    private val key = "external-" + "0123456789abcdef".repeat(4)

    private fun state(timing: String = """{"offset_ms":0,"scale":1}""") =
        """{"key":"$key","media_file_id":"1","source":"external","language":"en","format":"srt","label":"a.en.srt","timing":$timing}"""

    private fun client(handler: suspend MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) =
        HttpClient(MockEngine(handler)) { install(ContentNegotiation) { json(SiloJson) } }

    private fun MockRequestHandleScope.reply(body: String, etag: String) =
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.ETag to listOf(etag)))

    @Test
    fun resetSendsTheReadValidator() = runTest {
        var puts = 0
        val c = client { request ->
            when (request.method) {
                HttpMethod.Get -> reply("""{"subtitle":${state(timing = """{"offset_ms":-3010,"scale":1}""")}}""", etag = "\"v1\"")
                HttpMethod.Put -> {
                    puts++
                    assertEquals("/api/v2/subtitles/1/sync/$key/timing", request.url.encodedPath)
                    assertEquals("\"v1\"", request.headers[HttpHeaders.IfMatch])
                    val sent = SiloJson.decodeFromString(SubtitleTiming.serializer(), request.body.toByteArray().decodeToString())
                    assertEquals(SubtitleTiming(), sent)
                    reply("""{"subtitle":${state()}}""", etag = "\"v2\"")
                }
                else -> error("unexpected ${request.method}")
            }
        }
        try {
            val api = SubtitleSyncV2Api(c, tokens, ApiV2Gate.Unrestricted)
            val reset = assertIs<ApiResult.Success<SubtitleSyncState>>(api.setTiming(1, key, SubtitleTiming())).data
            assertTrue(reset.timing.isIdentity)
            assertEquals(1, puts)
        } finally {
            c.close()
        }
    }
}
