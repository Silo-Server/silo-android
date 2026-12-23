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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** A series page's gaps and season requests against the real transport over a mock server. */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeGapsControllerTest {
    private class Server {
        var capability: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"state":"available"}"""
        /** A series' seasons with no file (`unavailable-seasons`). */
        var seasons: Pair<HttpStatusCode, String> = HttpStatusCode.OK to SEASONS
        /** Series whose unavailable-seasons list answers a minute after it was read. */
        val slowSeasonLists = mutableSetOf<String>()
        /** Series whose unavailable-seasons list answers with no seasons. */
        val emptySeasonLists = mutableSetOf<String>()
        /** Throws instead of answering, as a dropped connection does. */
        var createDrops = false
        /** Saves the request, then drops the connection before answering. */
        var createDropsAfterSaving = false
        /** Seasons whose request-state answer arrives a minute after it was read. */
        val slowSeasons = mutableSetOf<Int>()
        var requestStateFails: HttpStatusCode? = null
        /** Season content ids whose only gap is still to air. */
        val upcomingOnly = mutableSetOf<String>()
        val requested = mutableSetOf<Int>()
        /** Seasons someone else requested; the viewer follows them while [following]. */
        val othersRequested = mutableSetOf<Int>()
        var following = false
        var followFails: HttpStatusCode? = null
        /** Saves the follow change, then answers [followFails]. */
        var followFailsAfterSaving = false
        val calls = mutableListOf<String>()
        val posted = mutableListOf<String>()
        val followSeasonIds = mutableListOf<String?>()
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
                var slow = false
                val (status, body) = when {
                    path == "/api/v2/capabilities/unavailable-episodes" -> server.capability
                    path.endsWith("/unavailable-seasons") -> {
                        val series = path.substringAfter("/items/").substringBefore('/')
                        slow = series in server.slowSeasonLists
                        if (series in server.emptySeasonLists) HttpStatusCode.OK to """{"items":[]}""" else server.seasons
                    }
                    path.endsWith("/request-state") -> {
                        val season = path.substringAfter("season-").substringBefore('/').toInt()
                        slow = season in server.slowSeasons
                        server.requestStateFails?.let { it to PROBLEM } ?: (HttpStatusCode.OK to requestState(season, server))
                    }
                    path.endsWith("/unavailable-episodes") ->
                        HttpStatusCode.OK to if (path.substringAfter("/items/").substringBefore('/') in server.upcomingOnly) UPCOMING else MISSING
                    path == "/api/v2/requests/status" -> HttpStatusCode.OK to
                        """{"requests_enabled":true,"allowed":true,"state":"available","follow_supported":true,"missing_seasons_requestable":true}"""
                    path == "/api/v2/requests/follows/series/456" -> {
                        server.followSeasonIds += request.url.parameters["catalog_season_id"]
                        val saves = server.followFails == null || server.followFailsAfterSaving
                        if (saves) server.following = request.method.value == "PUT"
                        server.followFails?.let { it to PROBLEM } ?: when (request.method.value) {
                            "PUT" -> HttpStatusCode.OK to FOLLOWED
                            else -> HttpStatusCode.NoContent to ""
                        }
                    }
                    path == "/api/v2/requests" -> {
                        val sent = (request.body as io.ktor.http.content.TextContent).text
                        server.posted += sent
                        if (server.createDrops) throw IllegalStateException("connection reset")
                        server.requested += Regex(""""seasons":\[(\d+)]""").find(sent)!!.groupValues[1].toInt()
                        if (server.createDropsAfterSaving) throw IllegalStateException("connection reset")
                        HttpStatusCode.Created to RECORD
                    }
                    else -> error("unexpected $path")
                }
                // The answer was decided when the read reached the server.
                if (slow) delay(1.minutes)
                respond(body, status, if (status.value >= 400) problem else json)
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val requests = RequestsRepository(DefaultRequestsApi(client, ApiV2Gate.Unrestricted))
        val feature = RequestsFeatureStore(requests)
        // Its own job, so the controller's lifelong watch of the requests
        // feature neither keeps the test running nor counts as background work.
        val scope = CoroutineScope(coroutineContext + Job())
        val gaps = EpisodeGapsController(CatalogRepository(CatalogApi(client)), requests, feature, scope, today = { "2026-12-09" })
        return gaps to feature
    }

    private suspend fun TestScope.loaded(server: Server, vararg seasons: String = arrayOf("season-38")): EpisodeGapsController {
        val (gaps, feature) = controller(server)
        feature.refresh()
        seasons.forEach { gaps.load(it) }
        advanceUntilIdle()
        return gaps
    }

    @Test
    fun aRequestsProbeResetAfterThePageOpenedIsAskedAgain() = runTest {
        // Home composes under a cold link and resets the feature after the
        // page opened; its own probe is then cancelled when Home goes away.
        val server = Server()
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
        feature.reset()
        advanceUntilIdle()

        assertTrue(feature.isResolved.value)
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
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
    fun theChipComesFromTheSeasonsRequestStateAndSendsItsBody() = runTest {
        val server = Server()
        val gaps = loaded(server)
        assertTrue("GET /api/v2/catalog/items/season-38/request-state" in server.calls)
        assertTrue(server.calls.none { "/requests/detail/" in it })
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))

        gaps.request(38)
        advanceUntilIdle()
        assertEquals(listOf(SiloJson.parseToJsonElement(requestBody(38))), server.posted.map { SiloJson.parseToJsonElement(it) })
        assertEquals(2, server.calls.count { it == "GET /api/v2/catalog/items/season-38/request-state" })
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
    }

    @Test
    fun anUncertainRequestWhoseReReadFailsStaysHeldUntilASeasonIsShownAgain() = runTest {
        val server = Server().apply { createDrops = true }
        val gaps = loaded(server, "season-37", "season-38")
        server.requestStateFails = HttpStatusCode.ServiceUnavailable

        gaps.request(38)
        advanceUntilIdle()
        advanceTimeBy(10.minutes)
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(37))
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(38))

        // A season with no aired gap asks nothing, even while the title is held.
        server.upcomingOnly += "season-39"
        gaps.load("season-39")
        advanceUntilIdle()
        assertTrue(server.calls.none { it.endsWith("/season-39/request-state") })
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(37))

        server.requestStateFails = null
        val season38Reads = server.calls.count { it.endsWith("/season-38/request-state") }
        gaps.load("season-37")
        advanceUntilIdle()
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        // A visit retries only the season shown: 38 waits for its own.
        assertEquals(season38Reads, server.calls.count { it.endsWith("/season-38/request-state") })
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(38))
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
        // Never sent again on its own.
        assertEquals(1, server.posted.size)
    }

    @Test
    fun aReadThatStartedBeforeARequestCannotOfferRequestAfterIt() = runTest {
        for (dropsAfterSaving in listOf(false, true)) {
            val server = Server().apply { createDropsAfterSaving = dropsAfterSaving }
            val gaps = loaded(server, "season-37")
            // Season 38's first read leaves before the request and answers after it.
            server.slowSeasons += 38
            gaps.load("season-38")
            runCurrent()
            server.slowSeasons.clear()

            gaps.request(37)
            advanceUntilIdle()
            assertEquals(GapRequestState.None, gaps.state.value.requestState(38), "drops after saving: $dropsAfterSaving")
            assertEquals(1, server.posted.size)
        }
    }

    @Test
    fun aRetryWaitsForEveryImmediateSeasonRead() = runTest {
        val server = Server().apply { createDrops = true }
        val gaps = loaded(server, "season-37", "season-38")
        server.slowSeasons += 37

        gaps.request(38)
        runCurrent()
        // 38 already answered, but 37's read of the same title is still in flight.
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(38))
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(37))
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(1, server.posted.size)
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))

        server.createDrops = false
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
        assertNull(gaps.state.value.requestError)
    }

    @Test
    fun notifyMeFollowsTheTitleAndNotifyingStopsItReadingEveryLoadedSeasonAgain() = runTest {
        val server = Server().apply { othersRequested += setOf(37, 38) }
        val gaps = loaded(server, "season-37", "season-38")

        gaps.toggleFollow(38)
        advanceUntilIdle()
        assertEquals(listOf("PUT /api/v2/requests/follows/series/456"), server.calls.filter { "/follows/" in it })
        assertEquals(GapRequestState.Notifying, gaps.state.value.requestState(38))
        assertEquals(GapRequestState.Notifying, gaps.state.value.requestState(37))
        assertEquals(2, server.calls.count { it == "GET /api/v2/catalog/items/season-37/request-state" })

        gaps.toggleFollow(37)
        advanceUntilIdle()
        assertEquals("DELETE /api/v2/requests/follows/series/456", server.calls.last { "/follows/" in it })
        assertEquals(listOf<String?>("season-38", "season-37"), server.followSeasonIds)
        assertEquals(GapRequestState.NotifyMe, gaps.state.value.requestState(38))
        assertEquals(GapRequestState.NotifyMe, gaps.state.value.requestState(37))
        assertEquals(3, server.calls.count { it == "GET /api/v2/catalog/items/season-38/request-state" })
    }

    @Test
    fun aFollowSavedBeforeItsAnswerFailedShowsWhatTheReReadFinds() = runTest {
        val server = Server().apply {
            othersRequested += 38; followFails = HttpStatusCode.ServiceUnavailable; followFailsAfterSaving = true
        }
        val gaps = loaded(server)
        gaps.toggleFollow(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.Notifying, gaps.state.value.requestState(38))
        assertNull(gaps.state.value.requestError)
    }

    @Test
    fun theSeasonListSettlesOnceItAnswersOrFails() = runTest {
        // The page reconciles its selection only once this read has answered.
        for (seasons in listOf(HttpStatusCode.OK to null, HttpStatusCode.InternalServerError to PROBLEM)) {
            val server = Server().apply {
                capability = HttpStatusCode.OK to SEASONS_CAPABILITY
                seasons.second?.let { this.seasons = seasons.first to it }
                slowSeasonLists += "series-1"
            }
            val (gaps, _) = controller(server)
            assertFalse(gaps.state.value.unavailableSeasonsSettled)
            gaps.loadSeasons("series-1")
            // Still reading: not settled.
            advanceTimeBy(30_000)
            assertFalse(gaps.state.value.unavailableSeasonsSettled, seasons.first.toString())
            advanceUntilIdle()
            assertTrue(gaps.state.value.unavailableSeasonsSettled, seasons.first.toString())
        }
        // A server without the list settles with none.
        val (none, _) = controller(Server().apply { capability = HttpStatusCode.NotFound to PROBLEM })
        none.loadSeasons("series-1")
        advanceUntilIdle()
        assertTrue(none.state.value.unavailableSeasonsSettled)
    }

    @Test
    fun aLateSeasonListForAnEarlierSeriesDoesNotReplaceTheCurrentOnes() = runTest {
        val server = Server().apply {
            capability = HttpStatusCode.OK to SEASONS_CAPABILITY
            slowSeasonLists += "series-1"
            emptySeasonLists += "series-2"
        }
        val (gaps, _) = controller(server)
        gaps.loadSeasons("series-1")
        runCurrent()
        gaps.loadSeasons("series-2")
        advanceUntilIdle()

        assertEquals(2, server.calls.count { it.endsWith("/unavailable-seasons") })
        assertEquals(emptyList(), gaps.state.value.unavailableSeasons)
    }

    private companion object {
        const val SEASONS_CAPABILITY = """{"state":"available","unavailable_seasons":true}"""
        const val SEASONS = """{"items":[""" +
            """{"content_id":"season-2","season_number":2,"title":"Season 2","state":"missing","first_air_date":"2026-01-08",""" +
            """"last_air_date":"2026-04-16","aired_episode_count":15,"upcoming_episode_count":0},""" +
            """{"content_id":"season-3","season_number":3,"title":"Season 3","state":"upcoming","first_air_date":"2027-01-07",""" +
            """"last_air_date":"2027-04-15","aired_episode_count":0,"upcoming_episode_count":15}]}"""
        const val FOLLOWED = """{"status":"pending","requestable":false,"reason":"already_requested",""" +
            """"following":true,"requested_by_viewer":false,"state":"pending"}"""
        /** An aired fileless episode, so the season has a missing card. */
        const val MISSING = """{"items":[{"content_id":"e9","season_number":38,"episode_number":9,"air_date":"2026-01-01"}]}"""
        const val UPCOMING = """{"items":[{"content_id":"e9","season_number":38,"episode_number":9,"air_date":"2027-01-01"}]}"""
        const val PROBLEM = """{"type":"about:blank","title":"Server error","status":500,"detail":"boom"}"""
        const val RECORD = """{"id":"1","media_type":"series","tmdb_id":456,"title":"The Show","status":"approved",""" +
            """"outcome":"pending","created_at":"2026-12-09T00:00:00Z","updated_at":"2026-12-09T00:00:00Z"}"""

        fun requestBody(season: Int) =
            """{"media_type":"series","tmdb_id":456,"tvdb_id":71663,"imdb_id":"tt0096697","title":"The Show",""" +
                """"year":1989,"overview":"A family.","seasons":[$season],"catalog_season_id":"season-$season"}"""

        fun requestState(season: Int, server: Server) = when (season) {
            // The server leaves `request` out when the season can't be requested now.
            in server.requested -> """{"state":"requested","season_number":$season,"requested_by_viewer":true,"following":true,"tmdb_id":456}"""
            in server.othersRequested -> """{"state":"requested","season_number":$season,"requested_by_viewer":false,""" +
                """"following":${server.following},"tmdb_id":456}"""
            // Another season of the title has an active request.
            else -> if (server.requested.isNotEmpty() || server.othersRequested.isNotEmpty()) """{"state":"none","season_number":$season}"""
            else """{"state":"requestable","season_number":$season,"request":${requestBody(season)}}"""
        }
    }
}
