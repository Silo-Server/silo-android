package org.siloserver.silo.viewmodel

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A series page's gaps and season requests against the real transport over a mock server. */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeGapsControllerTest {
    private class Server {
        var capability: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"state":"available"}"""
        var list: Pair<HttpStatusCode, String> = HttpStatusCode.OK to
            """{"items":[{"content_id":"e9","season_number":38,"episode_number":9,"air_date":"2026-01-01"}]}"""
        var create: Pair<HttpStatusCode, String> = HttpStatusCode.Created to RECORD
        var requested = false
        val calls = mutableListOf<String>()
    }

    private fun TestScope.controller(server: Server): Pair<EpisodeGapsController, RequestsFeatureStore> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val problem = headersOf(HttpHeaders.ContentType, "application/problem+json")
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                server.calls += "${request.method.value} $path"
                val (status, body) = when {
                    path == "/api/v2/capabilities/unavailable-episodes" -> server.capability
                    path.endsWith("/unavailable-episodes") -> server.list
                    path == "/api/v2/requests/status" -> HttpStatusCode.OK to
                        """{"requests_enabled":true,"allowed":true,"state":"available","missing_seasons_requestable":true}"""
                    path.startsWith("/api/v2/requests/detail/") -> HttpStatusCode.OK to detail(server.requested)
                    path == "/api/v2/requests" -> server.create.also { if (it.first.value < 300) server.requested = true }
                    else -> error("unexpected $path")
                }
                respond(body, status, if (status.value >= 400) problem else json)
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val requests = RequestsRepository(DefaultRequestsApi(client, ApiV2Gate.Unrestricted))
        val feature = RequestsFeatureStore(requests)
        val gaps = EpisodeGapsController(CatalogRepository(CatalogApi(client)), requests, feature, this)
        return gaps to feature
    }

    private suspend fun TestScope.loaded(server: Server): EpisodeGapsController {
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-38", seriesTmdbId = 456)
        advanceUntilIdle()
        return gaps
    }

    @Test
    fun aFailedRequestSaysWhyAndCanBeTriedAgain() = runTest {
        val server = Server().apply { create = HttpStatusCode.InternalServerError to PROBLEM }
        val gaps = loaded(server)
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))

        gaps.request(38)
        advanceUntilIdle()
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))

        server.create = HttpStatusCode.Created to RECORD
        gaps.request(38)
        advanceUntilIdle()
        assertNull(gaps.state.value.requestError)
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
    }

    @Test
    fun aDoubleTapSendsOneRequest() = runTest {
        val server = Server()
        val gaps = loaded(server)
        gaps.request(38)
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(1, server.calls.count { it == "POST /api/v2/requests" })
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
    }

    @Test
    fun noCapabilityMeansNoListCallAndNoGaps() = runTest {
        val server = Server().apply { capability = HttpStatusCode.NotFound to PROBLEM }
        val gaps = loaded(server)
        assertTrue(server.calls.none { it.endsWith("/catalog/items/season-38/unavailable-episodes") })
        assertTrue(gaps.state.value.unavailable.isEmpty())
    }

    @Test
    fun aCapabilityReadThatFailsIsTriedAgainOnTheNextSeason() = runTest {
        val server = Server().apply { capability = HttpStatusCode.ServiceUnavailable to PROBLEM }
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-37", seriesTmdbId = 456)
        advanceUntilIdle()
        assertTrue(gaps.state.value.unavailable.isEmpty())

        server.capability = HttpStatusCode.OK to """{"state":"available"}"""
        gaps.load("season-38", seriesTmdbId = 456)
        advanceUntilIdle()
        assertEquals(1, gaps.state.value.unavailable["season-38"]?.size)
    }

    @Test
    fun aServerWithoutTheCapabilityIsAskedOnce() = runTest {
        val server = Server().apply { capability = HttpStatusCode.NotFound to PROBLEM }
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-37", seriesTmdbId = 456)
        advanceUntilIdle()
        gaps.load("season-38", seriesTmdbId = 456)
        advanceUntilIdle()
        assertEquals(1, server.calls.count { it.endsWith("/capabilities/unavailable-episodes") })
    }

    @Test
    fun aFailedListAddsNoGaps() = runTest {
        val server = Server().apply { list = HttpStatusCode.InternalServerError to PROBLEM }
        val gaps = loaded(server)
        assertTrue(server.calls.any { it.endsWith("/catalog/items/season-38/unavailable-episodes") })
        assertTrue(gaps.state.value.unavailable.isEmpty())
    }

    private companion object {
        const val PROBLEM = """{"type":"about:blank","title":"Server error","status":500,"detail":"boom"}"""
        const val RECORD = """{"id":"1","media_type":"series","tmdb_id":456,"title":"The Show","status":"approved",""" +
            """"outcome":"pending","created_at":"2026-12-09T00:00:00Z","updated_at":"2026-12-09T00:00:00Z"}"""

        fun detail(requested: Boolean) =
            """{"media_type":"series","tmdb_id":456,"title":"The Show","availability":"partial",""" +
                """"request":{"status":"${if (requested) "approved" else "none"}","requestable":${!requested}},""" +
                """"seasons":[{"season_number":38,"availability":"partial","requested":$requested}]}"""
    }
}
