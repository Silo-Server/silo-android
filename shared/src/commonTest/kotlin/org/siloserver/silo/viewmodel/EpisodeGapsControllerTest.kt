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
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.SeasonRequestOffer
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.RequestsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A series page's gaps and season requests against the real transport over a mock server. */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeGapsControllerTest {
    private class Server {
        var capability: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"state":"available"}"""
        /** A series' seasons with no file (`unavailable-seasons`). */
        var seasons: Pair<HttpStatusCode, String> = HttpStatusCode.OK to SEASONS
        /** The `today` each unavailable-seasons read sent. */
        val seasonsToday = mutableListOf<String?>()
        /** Series whose unavailable-seasons list answers a minute after it was read. */
        val slowSeasonLists = mutableSetOf<String>()
        /** Series whose unavailable-seasons list answers with no seasons. */
        val emptySeasonLists = mutableSetOf<String>()
        /** Aired fileless episodes per season, so each season has a missing card. */
        var list: Pair<HttpStatusCode, String> = HttpStatusCode.OK to
            """{"items":[{"content_id":"e9","season_number":38,"episode_number":9,"air_date":"2026-01-01"}]}"""
        var create: Pair<HttpStatusCode, String> = HttpStatusCode.Created to RECORD
        /** Throws instead of answering, as a dropped connection does. */
        var createDrops = false
        /** Saves the request, then drops the connection before answering. */
        var createDropsAfterSaving = false
        /** The request's answer arrives a minute after it was sent. */
        var createSlow = false
        /** Seasons whose request-state answer arrives a minute after it was read. */
        val slowSeasons = mutableSetOf<Int>()
        var requestStateFails: HttpStatusCode? = null
        /** Seasons whose request-state read fails while the others answer. */
        val failingSeasons = mutableSetOf<Int>()
        /** Season content ids whose only gap is still to air. */
        val upcomingOnly = mutableSetOf<String>()
        var missingSeasonsRequestable = true
        var followSupported = true
        val requested = mutableSetOf<Int>()
        /** Seasons someone else requested; the viewer follows them while [following]. */
        val othersRequested = mutableSetOf<Int>()
        var following = false
        /** Seasons still requestable while another season of the title has an active request. */
        val requestableSeasons = mutableSetOf<Int>()
        /** Answers `requested` without the follow fields, as servers before them did. */
        var oldServer = false
        /** Replaces the follow fields of an [othersRequested] season's answer. */
        var othersFields: String? = null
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
                        server.seasonsToday += request.url.parameters["today"]
                        val series = path.substringAfter("/items/").substringBefore('/')
                        slow = series in server.slowSeasonLists
                        if (series in server.emptySeasonLists) HttpStatusCode.OK to """{"items":[]}""" else server.seasons
                    }
                    path.endsWith("/request-state") -> {
                        val season = path.substringAfter("season-").substringBefore('/').toInt()
                        slow = season in server.slowSeasons
                        (server.requestStateFails ?: HttpStatusCode.ServiceUnavailable.takeIf { season in server.failingSeasons })
                            ?.let { it to PROBLEM } ?: (HttpStatusCode.OK to requestState(season, server))
                    }
                    path.endsWith("/unavailable-episodes") ->
                        if (path.substringAfter("/items/").substringBefore('/') in server.upcomingOnly) HttpStatusCode.OK to UPCOMING
                        else server.list
                    path == "/api/v2/requests/status" -> HttpStatusCode.OK to
                        """{"requests_enabled":true,"allowed":true,"state":"available","follow_supported":${server.followSupported},"missing_seasons_requestable":${server.missingSeasonsRequestable}}"""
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
                        slow = server.createSlow
                        if (server.createDrops) throw IllegalStateException("connection reset")
                        server.create.also {
                            if (it.first.value < 300) server.requested += Regex(""""seasons":\[(\d+)]""").find(sent)!!.groupValues[1].toInt()
                            if (server.createDropsAfterSaving) throw IllegalStateException("connection reset")
                        }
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
    fun aPageOpenedBeforeTheRequestsProbeAnsweredStillOffersRequest() = runTest {
        // A cold launch into a title: Home's probe was reset and cancelled, so
        // the requests feature is unresolved and nothing else will ask again.
        val server = Server()
        val (gaps, feature) = controller(server)
        gaps.load("season-38")
        advanceUntilIdle()

        assertTrue(feature.isResolved.value)
        assertTrue("GET /api/v2/catalog/items/season-38/request-state" in server.calls)
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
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
    fun aSeasonTheServerRefusesIsNotOfferedAgain() = runTest {
        val server = Server().apply { create = HttpStatusCode.UnprocessableEntity to REFUSED }
        val gaps = loaded(server)
        gaps.request(38)
        advanceUntilIdle()
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
        // The re-read still says requestable; the refusal won't change by asking again.
        assertEquals(GapRequestState.None, gaps.state.value.requestState(38))
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(1, server.posted.size)
    }

    @Test
    fun onlyAFinalClientErrorHidesTheSeason() = runTest {
        // A fresh offer can restore a temporary denial. Only 422 below
        // depends on a provider check that the season read cannot repeat.
        val hides = mapOf(
            HttpStatusCode.UnprocessableEntity to true,
            HttpStatusCode.Forbidden to false,
            HttpStatusCode.Unauthorized to false,
            HttpStatusCode.Conflict to false,
            HttpStatusCode.RequestTimeout to false,
            HttpStatusCode.TooManyRequests to false,
        )
        for ((status, hidden) in hides) {
            val server = Server().apply { create = status to REFUSED }
            val gaps = loaded(server)
            gaps.request(38)
            advanceUntilIdle()
            assertNotNull(gaps.state.value.requestError, "$status")
            val expected = if (hidden) GapRequestState.None else GapRequestState.Requestable
            assertEquals(expected, gaps.state.value.requestState(38), "$status")
        }
    }

    @Test
    fun aRequestUpdatesTheTitlesOtherSeasons() = runTest {
        val server = Server()
        val gaps = loaded(server, "season-37", "season-38")
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
        assertEquals(GapRequestState.None, gaps.state.value.requestState(37))
    }

    @Test
    fun aSeasonRequestReadsItsTitleEvenWhenTheReplyWasLost() = runTest {
        for (lost in listOf(false, true)) {
            val server = Server().apply { createDropsAfterSaving = lost }
            val gaps = loaded(server)
            gaps.request(38)
            advanceUntilIdle()
            assertTrue("GET /api/v2/requests/detail/series/456" in server.calls, "reply lost: $lost")
        }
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
    fun aDeniedCapabilityMeansNoListCallAndNoGaps() = runTest {
        val server = Server().apply { capability = HttpStatusCode.OK to """{"state":"available","allowed":false}""" }
        val gaps = loaded(server)
        assertTrue(server.calls.none { it.contains("/catalog/items/") && (it.endsWith("/unavailable-episodes") || it.endsWith("/request-state")) })
        assertTrue(gaps.state.value.unavailable.isEmpty())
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
        gaps.load("season-37")
        advanceUntilIdle()
        assertTrue(gaps.state.value.unavailable.isEmpty())

        server.capability = HttpStatusCode.OK to """{"state":"available"}"""
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(1, gaps.state.value.unavailable["season-38"]?.size)
    }

    @Test
    fun aServerWithoutTheCapabilityIsAskedOnce() = runTest {
        val server = Server().apply { capability = HttpStatusCode.NotFound to PROBLEM }
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-37")
        advanceUntilIdle()
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(1, server.calls.count { it.endsWith("/capabilities/unavailable-episodes") })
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
    fun aSeasonWithOnlyUpcomingEpisodesAsksNothingAboutRequests() = runTest {
        val server = Server().apply { upcomingOnly += "season-38" }
        val gaps = loaded(server)
        assertEquals(1, gaps.state.value.unavailable["season-38"]?.size)
        assertTrue(server.calls.none { it.endsWith("/request-state") })
    }

    @Test
    fun aRequestStateThatCannotBeReadOffersNothing() = runTest {
        for (status in listOf(HttpStatusCode.NotFound, HttpStatusCode.InternalServerError)) {
            val gaps = loaded(Server().apply { requestStateFails = status })
            assertEquals(GapRequestState.None, gaps.state.value.requestState(38), "$status")
        }
    }

    @Test
    fun aRequestInFlightHoldsEverySeasonOfTheTitleUntilTheReReadAnswers() = runTest {
        val server = Server().apply { createDrops = true }
        val gaps = loaded(server, "season-37", "season-38")
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))

        gaps.request(38)
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(37))
        gaps.request(37)
        runCurrent()
        assertEquals(1, server.posted.size)
        assertEquals(RequestActionMessage.UnconfirmedSubmit, gaps.state.value.requestError)
        // The re-read answered, so it settles the unknown outcome at once: no timed hold.
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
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
    fun aFollowsReReadCannotPutItsErrorOverARequestStartedMeanwhile() = runTest {
        val server = Server().apply { othersRequested += 38; requestableSeasons += 37; followFails = HttpStatusCode.ServiceUnavailable }
        val gaps = loaded(server, "season-37", "season-38")
        server.slowSeasons += 37

        gaps.toggleFollow(38)
        runCurrent()
        advanceTimeBy(30.seconds)
        gaps.request(37)
        runCurrent()
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(37))

        // The follow's re-read of 37 answers while the request's still reads.
        advanceTimeBy(31.seconds)
        runCurrent()
        assertFalse(gaps.state.value.followPending)
        assertNull(gaps.state.value.requestError)
    }

    @Test
    fun aRefusalStillSaysWhyWhenAnotherSeasonIsFollowedDuringItsReRead() = runTest {
        val server = Server().apply { othersRequested += 38; requestableSeasons += 37; create = HttpStatusCode.UnprocessableEntity to REFUSED }
        val gaps = loaded(server, "season-37", "season-38")
        server.slowSeasons += 38

        gaps.request(37)
        runCurrent()
        // The refusal hides 37's chip; the toast is the only word on why.
        assertEquals(GapRequestState.None, gaps.state.value.requestState(37))
        advanceTimeBy(30.seconds)
        gaps.toggleFollow(38)
        runCurrent()

        // The request's re-read of 38 answers while the follow's still reads.
        advanceTimeBy(31.seconds)
        runCurrent()
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
        // The follow succeeding says nothing about the refusal.
        advanceUntilIdle()
        assertEquals(GapRequestState.Notifying, gaps.state.value.requestState(38))
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
    }

    @Test
    fun aFollowStillSaysWhyWhenAnEarlierRequestSettlesDuringItsReRead() = runTest {
        val server = Server().apply {
            othersRequested += 38; requestableSeasons += 37; createSlow = true; followFails = HttpStatusCode.ServiceUnavailable
        }
        val gaps = loaded(server, "season-37", "season-38")
        server.slowSeasons += 38

        gaps.request(37)
        runCurrent()
        advanceTimeBy(1.seconds)
        gaps.toggleFollow(38)
        runCurrent()

        // The request's answer arrives while the follow's re-read of 38 is still out.
        advanceTimeBy(61.seconds)
        runCurrent()
        assertFalse(gaps.state.value.followPending)
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
        advanceUntilIdle()
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(37))
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
    }

    @Test
    fun seasonsLoadedTogetherAskForTheCapabilityOnce() = runTest {
        val server = Server()
        loaded(server, "season-37", "season-38", "season-39")
        assertEquals(1, server.calls.count { it.endsWith("/capabilities/unavailable-episodes") })
    }

    @Test
    fun aRequestedSeasonWhoseReReadFailsStaysHeldWhileAnotherSeasonAnswers() = runTest {
        val server = Server().apply { createDrops = true }
        val gaps = loaded(server, "season-37", "season-38")
        server.failingSeasons += 38

        gaps.request(38)
        advanceUntilIdle()
        // Season 37 answered, so the title is released; 38's own outcome is still unknown.
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(38))
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(1, server.posted.size)

        server.failingSeasons.clear()
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
        assertEquals(1, server.posted.size)
    }

    @Test
    fun anotherSeasonWhoseReReadFailsIsNotOfferedUntilItIsShownAgain() = runTest {
        val server = Server()
        val gaps = loaded(server, "season-37", "season-38")
        server.failingSeasons += 37

        gaps.request(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
        // Its cached answer predates the request: not offered until read again.
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(37))

        server.failingSeasons.clear()
        gaps.load("season-37")
        advanceUntilIdle()
        assertEquals(3, server.calls.count { it == "GET /api/v2/catalog/items/season-37/request-state" })
        assertEquals(GapRequestState.None, gaps.state.value.requestState(37))
    }

    @Test
    fun aFreshSeasonShownAgainIsNotReadAgain() = runTest {
        val server = Server()
        val gaps = loaded(server)
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(1, server.calls.count { it.endsWith("/request-state") })
    }

    @Test
    fun requestStateIsReadOnlyWhileRequestsAreOffered() = runTest {
        val server = Server().apply { missingSeasonsRequestable = false }
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-38")
        advanceUntilIdle()
        assertTrue(server.calls.none { it.endsWith("/request-state") })

        server.missingSeasonsRequestable = true
        feature.refresh()
        advanceUntilIdle()
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))
    }

    @Test
    fun turningMissingSeasonRequestsOffHidesTheChips() = runTest {
        val server = Server()
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(38))

        server.missingSeasonsRequestable = false
        feature.refresh()
        advanceUntilIdle()
        assertEquals(GapRequestState.None, gaps.state.value.requestState(38))
    }

    @Test
    fun aFailedListAddsNoGaps() = runTest {
        val server = Server().apply { list = HttpStatusCode.InternalServerError to PROBLEM }
        val gaps = loaded(server)
        assertTrue(server.calls.any { it.endsWith("/catalog/items/season-38/unavailable-episodes") })
        assertTrue(gaps.state.value.unavailable.isEmpty())
    }

    @Test
    fun someoneElsesRequestOffersNotifyMeAndAFollowedOneNotifying() = runTest {
        val server = Server().apply { othersRequested += 38 }
        assertEquals(GapRequestState.NotifyMe, loaded(server).state.value.requestState(38))
        server.following = true
        assertEquals(GapRequestState.Notifying, loaded(server).state.value.requestState(38))
    }

    @Test
    fun disablingFollowLeavesTheRequestVisibleWithoutAnAction() = runTest {
        val server = Server().apply { othersRequested += 38 }
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.NotifyMe, gaps.state.value.requestState(38))

        server.followSupported = false
        feature.refresh()
        advanceUntilIdle()
        assertEquals(GapRequestState.Requested, gaps.state.value.requestState(38))
        gaps.toggleFollow(38)
        advanceUntilIdle()
        assertTrue(server.followSeasonIds.isEmpty())
    }

    @Test
    fun aServerWithoutTheFollowFieldsShowsPlainRequested() = runTest {
        val server = Server().apply { othersRequested += 38; oldServer = true }
        assertEquals(GapRequestState.Requested, loaded(server).state.value.requestState(38))
        // Either field missing, or no usable TMDB id, reads as the viewer's own request.
        server.oldServer = false
        for (
            fields in listOf(
                """"following":false,"tmdb_id":456""",
                """"requested_by_viewer":false,"following":false""",
                """"requested_by_viewer":false,"following":false,"tmdb_id":0""",
            )
        ) {
            server.othersFields = fields
            assertEquals(GapRequestState.Requested, loaded(server).state.value.requestState(38), fields)
        }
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
    fun aDoubleTapSendsOneFollowAndTheChipWaitsMeanwhile() = runTest {
        val server = Server().apply { othersRequested += 38 }
        val gaps = loaded(server)
        gaps.toggleFollow(38)
        gaps.toggleFollow(38)
        assertTrue(gaps.state.value.followPending)
        advanceUntilIdle()
        assertEquals(1, server.calls.count { "/follows/" in it })
        assertEquals(GapRequestState.Notifying, gaps.state.value.requestState(38))
        assertFalse(gaps.state.value.followPending)
    }

    @Test
    fun anotherViewersRequestCannotConfirmMySubmission() = runTest {
        val server = Server().apply { create = HttpStatusCode.Conflict to PROBLEM }
        val gaps = loaded(server)
        server.othersRequested += 38
        gaps.request(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.NotifyMe, gaps.state.value.requestState(38))
        assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
    }

    @Test
    fun aFailedFollowOrUnfollowSaysWhyAndReadsTheTitleAgain() = runTest {
        for (following in listOf(false, true)) {
            val server = Server().apply { othersRequested += 38; this.following = following; followFails = HttpStatusCode.ServiceUnavailable }
            val gaps = loaded(server)
            val before = gaps.state.value.requestState(38)
            gaps.toggleFollow(38)
            advanceUntilIdle()
            assertEquals(before, gaps.state.value.requestState(38), "following: $following")
            assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError, "following: $following")
            assertFalse(gaps.state.value.followPending)
            assertEquals(2, server.calls.count { it.endsWith("/request-state") }, "following: $following")
        }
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
    fun aFailedFollowKeepsAnotherSeasonsFirstRead() = runTest {
        val server = Server().apply { othersRequested += setOf(37, 38); followFails = HttpStatusCode.ServiceUnavailable }
        val gaps = loaded(server)
        server.slowSeasons += 37
        gaps.load("season-37")
        runCurrent()
        assertTrue(server.calls.any { it == "GET /api/v2/catalog/items/season-37/request-state" })
        gaps.toggleFollow(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.NotifyMe, gaps.state.value.requestState(37))
    }

    @Test
    fun aReplacementTitleCannotConfirmARejectedToggle() = runTest {
        for (following in listOf(false, true)) {
            val server = Server().apply { othersRequested += 38; this.following = following }
            val gaps = loaded(server)
            server.followFails = HttpStatusCode.Conflict
            server.othersFields = """"requested_by_viewer":false,"following":${!following},"tmdb_id":789"""
            gaps.toggleFollow(38)
            advanceUntilIdle()

            assertEquals(SeasonRequestOffer.Follow(789, !following), gaps.state.value.seasonRequests[38]?.follow)
            assertIs<RequestActionMessage.Failed>(gaps.state.value.requestError)
        }
    }

    @Test
    fun aRejectedFollowTargetWaitsForAFreshSeasonRead() = runTest {
        val server = Server().apply { othersRequested += 38 }
        val gaps = loaded(server)
        server.followFails = HttpStatusCode.Conflict
        server.requestStateFails = HttpStatusCode.ServiceUnavailable
        gaps.toggleFollow(38)
        advanceUntilIdle()
        assertEquals(GapRequestState.None, gaps.state.value.requestState(38))

        server.requestStateFails = null
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.NotifyMe, gaps.state.value.requestState(38))
    }

    @Test
    fun aFollowWhoseReReadAlsoFailsLeavesAnotherSeasonRequestable() = runTest {
        val server = Server().apply { othersRequested += 38; requestableSeasons += 37 }
        val gaps = loaded(server, "season-37", "season-38")
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        // The server saves the follow, but both the reply and the next read are lost.
        server.followFailsAfterSaving = true
        server.followFails = HttpStatusCode.ServiceUnavailable
        server.requestStateFails = HttpStatusCode.ServiceUnavailable
        gaps.toggleFollow(38)
        advanceUntilIdle()
        // A follow can't change what another season offers, so it isn't held as if requesting.
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(37))
        assertEquals(GapRequestState.Pending, gaps.state.value.requestState(38))
        server.requestStateFails = null
        gaps.load("season-38")
        advanceUntilIdle()
        assertEquals(GapRequestState.Notifying, gaps.state.value.requestState(38))
        assertEquals(1, server.followSeasonIds.size)
    }

    @Test
    fun listsTheSeriesMissingAndUpcomingSeasonsAsOfTheViewersDate() = runTest {
        val server = Server().apply { capability = HttpStatusCode.OK to SEASONS_CAPABILITY }
        val (gaps, _) = controller(server)
        gaps.loadSeasons("series-1")
        advanceUntilIdle()

        assertEquals(listOf(2 to "missing", 3 to "upcoming"), gaps.state.value.unavailableSeasons.map { it.seasonNumber to it.state })
        assertEquals(listOf<String?>("2026-12-09"), server.seasonsToday)
        assertTrue("GET /api/v2/catalog/items/series-1/unavailable-seasons" in server.calls)
    }

    @Test
    fun aServerWithoutTheSeasonListOrAFailingListAddsNoSeasons() = runTest {
        // The capability predates the list (no field), says no, or the read fails.
        for (capability in listOf("""{"state":"available"}""", """{"state":"available","unavailable_seasons":false}""")) {
            val server = Server().apply { this.capability = HttpStatusCode.OK to capability }
            val (gaps, _) = controller(server)
            gaps.loadSeasons("series-1")
            advanceUntilIdle()
            assertEquals(emptyList(), gaps.state.value.unavailableSeasons, capability)
            assertTrue(server.calls.none { it.endsWith("/unavailable-seasons") }, capability)
        }
        val failing = Server().apply {
            capability = HttpStatusCode.OK to SEASONS_CAPABILITY
            seasons = HttpStatusCode.InternalServerError to PROBLEM
        }
        val (gaps, _) = controller(failing)
        gaps.loadSeasons("series-1")
        advanceUntilIdle()
        assertEquals(emptyList(), gaps.state.value.unavailableSeasons)
        val unavailable = Server().apply { capability = HttpStatusCode.NotFound to PROBLEM }
        val (none, _) = controller(unavailable)
        none.loadSeasons("series-1")
        advanceUntilIdle()
        assertEquals(emptyList(), none.state.value.unavailableSeasons)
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
    fun selectingAMissingSeasonReadsItsGapsAndRequestState() = runTest {
        val server = Server().apply { capability = HttpStatusCode.OK to SEASONS_CAPABILITY }
        val (gaps, feature) = controller(server)
        feature.refresh()
        gaps.loadSeasons("series-1")
        advanceUntilIdle()
        val missing = gaps.state.value.unavailableSeasons.first { !it.isUpcoming }

        gaps.load(missing.contentId)
        advanceUntilIdle()

        assertTrue("GET /api/v2/catalog/items/season-2/unavailable-episodes" in server.calls)
        assertEquals(GapRequestState.Requestable, gaps.state.value.requestState(2))
        // The capability was read once for the page.
        assertEquals(1, server.calls.count { it.endsWith("/capabilities/unavailable-episodes") })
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

    @Test
    fun aSeasonsGapsCountAsAnsweredOnceReadOrFailed() = runTest {
        val server = Server().apply { list = HttpStatusCode.InternalServerError to PROBLEM }
        val (gaps, _) = controller(server)
        assertFalse(gaps.state.value.gapsAnswered("season-2"))

        gaps.load("season-2")
        advanceUntilIdle()
        // A failed read stops the page waiting for it.
        assertTrue(gaps.state.value.gapsAnswered("season-2"))
        assertNull(gaps.state.value.unavailable["season-2"])

        server.list = HttpStatusCode.OK to """{"items":[]}"""
        gaps.load("season-2")
        advanceUntilIdle()
        assertTrue(gaps.state.value.gapsAnswered("season-2"))
        assertFalse("season-2" in gaps.state.value.gapReadFailures)
        assertEquals(emptyList(), gaps.state.value.unavailable["season-2"])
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
        const val REFUSED = """{"type":"about:blank","title":"Validation failed","status":422,"detail":"TMDB lists no season 38"}"""
        const val UPCOMING = """{"items":[{"content_id":"e9","season_number":38,"episode_number":9,"air_date":"2027-01-01"}]}"""
        const val PROBLEM = """{"type":"about:blank","title":"Server error","status":500,"detail":"boom"}"""
        const val RECORD = """{"id":"1","media_type":"series","tmdb_id":456,"title":"The Show","status":"approved",""" +
            """"outcome":"pending","created_at":"2026-12-09T00:00:00Z","updated_at":"2026-12-09T00:00:00Z"}"""

        fun requestBody(season: Int) =
            """{"media_type":"series","tmdb_id":456,"tvdb_id":71663,"imdb_id":"tt0096697","title":"The Show",""" +
                """"year":1989,"overview":"A family.","seasons":[$season],"catalog_season_id":"season-$season"}"""

        fun requestState(season: Int, server: Server) = when (season) {
            // The server leaves `request` out when the season can't be requested now.
            in server.requested -> if (server.oldServer) """{"state":"requested","season_number":$season}"""
            else """{"state":"requested","season_number":$season,"requested_by_viewer":true,"following":true,"tmdb_id":456}"""
            in server.othersRequested -> if (server.oldServer) """{"state":"requested","season_number":$season}"""
            else if (server.othersFields != null) """{"state":"requested","season_number":$season,${server.othersFields}}"""
            else """{"state":"requested","season_number":$season,"requested_by_viewer":false,""" +
                """"following":${server.following},"tmdb_id":456}"""
            in server.requestableSeasons -> """{"state":"requestable","season_number":$season,"request":${requestBody(season)}}"""
            // Another season of the title has an active request.
            else -> if (server.requested.isNotEmpty() || server.othersRequested.isNotEmpty()) """{"state":"none","season_number":$season}"""
            else """{"state":"requestable","season_number":$season,"request":${requestBody(season)}}"""
        }
    }
}
