package org.siloserver.silo.playback

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.CatalogRepository
import kotlin.test.*

/** Both player ViewModels feed these repository reads into nextEpisodeAfter. */
class NextEpisodeV2ReadsTest {
    @Test fun failedOrPartialCurrentSeasonIsAnErrorNotAnEmptySuccessfulSeason() = runTest {
        for ((body, status) in listOf(
            """{"type":"https://siloserver.org/problems/not_found","title":"Not found","status":404}""" to HttpStatusCode.NotFound,
            """{"items":[],"page":{"has_more":true,"next_cursor":"unrepresentable"}}""" to HttpStatusCode.OK,
            """{"episodes":[]}""" to HttpStatusCode.OK,
        )) {
            val client = HttpClient(MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) })
            try {
                // Both players require Success here before requesting any next season.
                val result = CatalogRepository(CatalogApi(client)).getEpisodes("show", 1)
                assertFalse(result is ApiResult.Success)
            } finally { client.close() }
        }
    }
}
