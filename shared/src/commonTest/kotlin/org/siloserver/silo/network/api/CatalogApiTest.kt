package org.siloserver.silo.network.api

import org.siloserver.silo.network.SiloJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogApiTest {

    private class Captured {
        var path: String = ""
    }

    private fun api(responseBody: String): Pair<CatalogApi, Captured> {
        val captured = Captured()
        val client = HttpClient(
            MockEngine { request ->
                captured.path = request.url.encodedPath
                respond(
                    content = responseBody,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        return CatalogApi(client) to captured
    }

    @Test
    fun `opaque content ids are encoded as one path segment`() = runTest {
        val (api, captured) = api(responseBody = """{"content_id":"movie:a/b","type":"movie","title":"A","cast":[],"crew":[],"versions":[],"subtitles":[]}""")

        api.getItemDetail("movie:a/b")

        assertEquals("/api/v2/catalog/items/movie:a%2Fb", captured.path)
    }
}
