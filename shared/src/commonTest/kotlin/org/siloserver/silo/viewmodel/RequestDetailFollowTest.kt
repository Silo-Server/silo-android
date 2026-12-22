package org.siloserver.silo.viewmodel

import org.siloserver.silo.common.i18n.english
import androidx.lifecycle.ViewModelStore
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestAvailability
import org.siloserver.silo.model.request.RequestMediaDetail
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.RequestOutcome
import org.siloserver.silo.model.request.RequestReason
import org.siloserver.silo.model.request.RequestState
import org.siloserver.silo.model.request.RequestStatus
import org.siloserver.silo.model.request.applying
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.repository.applyingRequestEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Notify me when available" on a title someone else requested (Silo 1.0
 * Requests AC1), against the real transport over a mock server.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestDetailFollowTest {

    private val viewModels = ViewModelStore()

    @AfterTest
    fun tearDown() {
        viewModels.clear()
        Dispatchers.resetMain()
    }

    private fun titleJson(following: Boolean, requestedByViewer: Boolean = false) =
        """{"media_type":"series","tmdb_id":1399,"title":"Thrones","availability":"missing",""" +
            """"request":{"status":"approved","state":"approved","requestable":false,"reason":"already_requested",""" +
            """"following":$following,"requested_by_viewer":$requestedByViewer}}"""

    /** One mock server; [respondTo] answers each follow call, everything else is a fixed read. */
    private class Server(
        var followSupported: Boolean = true,
        var detail: String,
        val plans: Boolean = false,
        val versions: Boolean = plans,
        val type: String = RequestMediaType.Series,
        var mine: String = "",
        var respondTo: suspend (HttpRequestData) -> Pair<HttpStatusCode, String>,
    ) {
        val calls = mutableListOf<String>()
        /** When set, detail reads wait for it, so a read can be held out across a follow. */
        var detailGate: CompletableDeferred<Unit>? = null
        var titleReadsFail = false
        var listReadsFail = false
    }

    private fun TestScope.harness(server: Server): Triple<RequestsRepository, RequestsFeatureStore, RequestDetailViewModel> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val problem = headersOf(HttpHeaders.ContentType, "application/problem+json")
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                server.calls += "${request.method.value} $path"
                when {
                    path == "/api/v2/requests/status" -> respond(
                        """{"requests_enabled":${server.followSupported},"allowed":true,"state":"available","follow_supported":${server.followSupported},"request_options_supported":${server.plans},"request_versions_supported":${server.versions},"request_selections_supported":${server.plans},"season_requests_supported":${server.plans}}""",
                        headers = json,
                    )
                    server.listReadsFail && path == "/api/v2/requests/mine" ||
                        server.titleReadsFail && path.startsWith("/api/v2/requests/detail/") ->
                        respond("{}", HttpStatusCode.ServiceUnavailable, problem)
                    path == "/api/v2/requests/mine" -> respond("""{"items":[${server.mine}],"page":{"has_more":false}}""", headers = json)
                    path == "/api/v2/requests/search" -> respond(
                        """{"page":1,"total_pages":1,"total_results":1,"results":[${titleJson(following = false)}]}""",
                        headers = json,
                    )
                    path.startsWith("/api/v2/requests/detail/") -> {
                        val body = server.detail
                        server.detailGate?.await()
                        respond(body, headers = json)
                    }
                    path.startsWith("/api/v2/requests/follows/") || server.plans -> {
                        val (status, body) = server.respondTo(request)
                        respond(body, status, if (status.value >= 400) problem else json)
                    }
                    else -> error("unexpected $path")
                }
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val repository = RequestsRepository(DefaultRequestsApi(client, ApiV2Gate.Unrestricted))
        val store = RequestsFeatureStore(repository)
        return Triple(repository, store, RequestDetailViewModel(repository, server.type, 1399, featureStore = store).also { viewModels.put("detail", it) })
    }

    private suspend fun TestScope.ready(server: Server): Triple<RequestsRepository, RequestsFeatureStore, RequestDetailViewModel> {
        val parts = harness(server)
        parts.second.refresh()
        advanceUntilIdle()
        return parts
    }

    private val movie = """{"media_type":"movie","tmdb_id":1399,"title":"Film","request":{"requestable":true}}"""
    private val accepted = """{"id":"r1","media_type":"movie","tmdb_id":1399,"title":"Film","status":"pending","outcome":"active","created_at":"now","updated_at":"now"}"""

    @Test
    fun timedOutUpgradeStaysHeldUntilTheNewVersionAppears() = runTest {
        val playable = """{"media_type":"movie","tmdb_id":1399,"title":"Film","availability":"available","library_content_id":"lib","request":{"requestable":false}}"""
        val server = Server(detail = playable, plans = true, type = "movie", mine = accepted) { request ->
            if (request.method == HttpMethod.Get) {
                HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"versions":[{"version":"uhd","offer":"exact","options":[]}]}"""
            } else {
                HttpStatusCode.GatewayTimeout to "{}"
            }
        }
        val (repository, _, vm) = ready(server)
        vm.openOptions()
        runCurrent()
        vm.chooseVersion("uhd")
        vm.confirmOptions()
        runCurrent()
        assertTrue(vm.uiState.value.isSubmissionUnconfirmed)
        assertEquals(RequestActionMessage.UnconfirmedSubmit, vm.uiState.value.actionErrorMessage)
        vm.openOptions()
        runCurrent()
        assertFalse(vm.uiState.value.optionsOpen)

        // An unrelated Standard request for this movie is not confirmation.
        server.mine += "," + accepted.replace("r1", "r2").replaceFirst("{", """{"requested_version":"standard",""")
        repository.refreshMine()
        vm.load()
        runCurrent()
        assertTrue(vm.uiState.value.isSubmissionUnconfirmed)

        server.mine += "," + accepted.replace("r1", "r3").replaceFirst("{", """{"requested_version":"uhd",""")
        repository.refreshMine()
        vm.load()
        runCurrent()
        assertFalse(vm.uiState.value.isSubmissionUnconfirmed)
        assertNull(vm.uiState.value.actionErrorMessage)
        assertEquals(1, server.calls.count { it.startsWith("POST") })
    }

    private fun saved(id: String, version: String, quality: String = "", outcome: String = "active", created: String = "2026-12-01T00:00:00Z") =
        """{"id":"$id","media_type":"movie","tmdb_id":1399,"title":"Film","requested_version":"$version","status":"pending","outcome":"$outcome",""" +
            """"options":[${if (quality.isEmpty()) "" else """{"label":"Quality profile","value_label":"$quality","by_admin":false}"""}],""" +
            """"created_at":"$created","updated_at":"$created"}"""

    private val qualityField =
        """[{"label":"Quality profile","key":"p","default":"slow","choices":[{"label":"Slow","value":"slow"},{"label":"Fast","value":"fast"}]}]"""

    @Test
    fun anExplicitVersionIsNotConfirmedByOtherRequestsForAMissingTitle() = runTest {
        val server = Server(detail = movie, plans = true, type = "movie") { request ->
            if (request.method == HttpMethod.Get) {
                HttpStatusCode.OK to """{"offer":"auto","options":[],"versions":[{"version":"uhd","offer":"exact","options":$qualityField}]}"""
            } else {
                HttpStatusCode.GatewayTimeout to "{}"
            }
        }
        val (repository, _, vm) = ready(server)
        vm.openOptions()
        runCurrent()
        vm.chooseVersion("uhd")
        vm.pickOption("p", "fast")
        vm.confirmOptions()
        runCurrent()
        assertTrue(vm.uiState.value.isSubmissionUnconfirmed)

        // Another device's Standard request, then its UHD request with other settings.
        server.detail = movie.replace(""""requestable":true""", """"requestable":false,"status":"pending","reason":"already_requested"""")
        for (other in listOf(saved("r1", "standard", "Fast"), saved("r2", "uhd", "Slow"))) {
            server.mine = other
            repository.refreshMine()
            vm.load()
            runCurrent()
            assertTrue(vm.uiState.value.isSubmissionUnconfirmed, other)
        }

        server.mine = saved("r3", "uhd", "Fast")
        repository.refreshMine()
        vm.load()
        runCurrent()
        assertFalse(vm.uiState.value.isSubmissionUnconfirmed)
    }

    @Test
    fun aTimedOutSettingsSaveStaysUncertainUntilTheSettingsAreStored() = runTest {
        val server = Server(detail = movie, plans = true, type = "movie", mine = saved("r1", "uhd", "Slow")) { request ->
            when {
                request.method == HttpMethod.Post -> HttpStatusCode.GatewayTimeout to "{}"
                request.url.encodedPath.endsWith("/r1/options") -> HttpStatusCode.OK to """{"offer":"edit","options":$qualityField}"""
                else -> HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"selections":[{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true}]}"""
            }
        }
        val (repository, _, vm) = ready(server)
        vm.openOptions()
        runCurrent()
        vm.editOptions("r1")
        runCurrent()
        vm.pickOption("p", "fast")
        vm.confirmOptions()
        runCurrent()
        // The request still exists, unchanged: that says nothing about the save.
        assertTrue(vm.uiState.value.isSubmissionUnconfirmed)
        assertEquals(RequestActionMessage.UnconfirmedSubmit, vm.uiState.value.actionErrorMessage)

        server.listReadsFail = true
        repository.refreshMine()
        vm.load()
        runCurrent()
        assertTrue(vm.uiState.value.isSubmissionUnconfirmed)

        // The hold lapses so the settings can be opened again, still unconfirmed.
        server.listReadsFail = false
        advanceUntilIdle()
        assertFalse(vm.uiState.value.isSubmissionUnconfirmed)
        assertEquals(RequestActionMessage.UnconfirmedSubmit, vm.uiState.value.actionErrorMessage)

        server.mine = saved("r1", "uhd", "Fast")
        repository.refreshMine()
        vm.load()
        runCurrent()
        assertNull(vm.uiState.value.actionErrorMessage)
    }

    @Test
    fun refreshingAFailedSettingsEditKeepsEditingThatRequest() = runTest {
        var optionsFail = false
        val server = Server(detail = movie, plans = true, type = "movie", mine = saved("r1", "uhd", "Slow")) { request ->
            when {
                request.method == HttpMethod.Post || optionsFail -> HttpStatusCode.Forbidden to """{"title":"No","status":403,"detail":"No"}"""
                request.url.encodedPath.endsWith("/r1/options") -> HttpStatusCode.OK to """{"offer":"edit","options":$qualityField}"""
                else -> HttpStatusCode.OK to """{"offer":"new","options":[],"selections":[{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true}]}"""
            }
        }
        val (_, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        vm.editOptions("r1")
        advanceUntilIdle()
        vm.confirmOptions()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.actionErrorMessage is RequestActionMessage.Failed)

        for (fails in listOf(true, false)) {
            optionsFail = fails
            vm.refreshOptions()
            advanceUntilIdle()
            assertEquals("r1", vm.uiState.value.draft?.editingId)
            assertEquals("edit", vm.uiState.value.draft?.offer?.offer)
        }
        assertNull(vm.uiState.value.actionErrorMessage)
    }

    @Test
    fun cancellingOneSelectionKeepsTheOtherWhenTheReadsAfterItFail() = runTest {
        val older = saved("r1", "standard", created = "2026-12-01T00:00:00Z")
        val newer = saved("r2", "uhd", created = "2026-12-02T00:00:00Z")
        val requested = movie.replace(""""requestable":true""", """"requestable":false,"status":"pending","reason":"already_requested","request_id":"r2"""")
        val server = Server(detail = requested, plans = true, type = "movie", mine = "$older,$newer") { request ->
            if (request.method == HttpMethod.Post) {
                HttpStatusCode.OK to newer.replace(""""outcome":"active"""", """"outcome":"cancelled"""")
            } else {
                HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"selections":[{"id":"r2","version":"uhd","status":"pending","requested_by_viewer":true,"can_cancel":true}]}"""
            }
        }
        val (repository, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        server.titleReadsFail = true
        server.listReadsFail = true
        vm.cancelSelection("r2")
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals("r1", state.record?.id)
        assertEquals("r1", state.detail?.request?.requestId)
        assertFalse(state.detail!!.request.requestable)
        // The next page's first frame agrees.
        val key = RequestDetailCache.Key("movie", 1399)
        assertEquals("r1", repository.cache.ownRecord(key)?.id)
        assertEquals("r1", repository.cache.firstFrameDetail(key)?.request?.requestId)
        // So do cards on other screens.
        val card = RequestMediaResult(mediaType = "movie", tmdbId = 1399, title = "Film", request = RequestState(requestId = "r2"))
        assertEquals("r1", listOf(card).applyingRequestEvent(repository.lastUpdate.value!!).single().request.requestId)
    }

    @Test
    fun cancellingTheViewersSelectionLeavesSomeoneElsesStateOnTheTitle() {
        val other = RequestState(status = "pending", requestable = false, requestId = "other")
        val cancelled = SiloJson.decodeFromString<MediaRequest>(saved("r1", "uhd", outcome = "cancelled"))
        assertEquals(other, other.applying(cancelled, current = null))
        assertTrue(other.copy(requestId = "r1").applying(cancelled, current = null).requestable)
    }

    @Test
    fun aNewRequestsSettingsOpenEvenWhenTheReadsAfterItFail() = runTest {
        var created = false
        val server = Server(detail = movie, plans = true, type = "movie") { request ->
            if (request.method == HttpMethod.Post) {
                created = true
                HttpStatusCode.OK to saved("r1", "uhd")
            } else {
                val selections = if (created) """{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true}""" else ""
                HttpStatusCode.OK to """{"offer":"auto","options":[],"selections":[$selections],"versions":[{"version":"uhd","offer":"exact","options":[]}]}"""
            }
        }
        val (_, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        server.titleReadsFail = true
        server.listReadsFail = true
        vm.chooseVersion("uhd")
        vm.confirmOptions()
        advanceUntilIdle()
        vm.openOptions()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canEdit("r1"))
    }

    @Test
    fun seriesUpgradeRequiresAnExplicitVersionAndNamedSeasonEvenWhenSettingsAreEmpty() = runTest {
        val detail = """{"media_type":"series","tmdb_id":1399,"title":"Show","availability":"available","library_content_id":"lib","request":{"requestable":true},"seasons":[{"season_number":1}]}"""
        val server = Server(detail = detail, plans = true) {
            HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"versions":[{"version":"uhd","offer":"exact","options":[],"available_seasons":[1]}]}"""
        }
        val (_, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canConfirmOptions)
        vm.chooseVersion("uhd")
        assertFalse(vm.uiState.value.canConfirmOptions)
        vm.toggleSeason(1)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canConfirmOptions)
        vm.toggleSeason(1)
        assertFalse(vm.uiState.value.canConfirmOptions)
    }

    @Test
    fun newSeriesCanUseAutomaticSeasonsAndClearingNamedSeasonsRestoresTheTitleOffer() = runTest {
        val detail = """{"media_type":"series","tmdb_id":1399,"title":"Show","request":{"requestable":true},"seasons":[{"season_number":1},{"season_number":2}]}"""
        val bodies = mutableListOf<String>()
        val server = Server(detail = detail, plans = true) { request ->
            if (request.method == HttpMethod.Get) {
                val token = request.url.parameters["seasons"] ?: "unscoped"
                HttpStatusCode.OK to """{"offer":"scope-$token","options":[]}"""
            } else {
                bodies += request.body.toByteArray().decodeToString()
                HttpStatusCode.Created to accepted
            }
        }
        val (_, _, vm) = ready(server)
        vm.submitRequest()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canConfirmOptions)
        vm.toggleSeason(1)
        advanceUntilIdle()
        vm.toggleSeason(1)
        vm.confirmOptions()
        advanceUntilIdle()
        assertFalse(bodies.single().contains("seasons"))
        assertTrue(bodies.single().contains(""""options_offer":"scope-unscoped""""))
    }

    @Test
    fun myRequestsCancelsAnAccountRequestByIdEvenWhenSelectionsAreAvailable() = runTest {
        val server = Server(detail = movie, plans = true, type = "movie", mine = accepted) { request ->
            if (request.url.encodedPath == "/api/v2/requests/r1/cancel") {
                HttpStatusCode.OK to accepted.replace("active", "cancelled")
            } else {
                HttpStatusCode.Forbidden to "{}"
            }
        }
        val (repository, store, _) = ready(server)
        val mine = MyRequestsViewModel(repository, featureStore = store).also { viewModels.put("mine", it) }
        advanceUntilIdle()
        val record = mine.uiState.value.requests.single()
        assertTrue(mine.uiState.value.canCancel(record))
        mine.cancel(record)
        advanceUntilIdle()
        assertNull(mine.uiState.value.actionErrorMessage)
        assertEquals(listOf("POST /api/v2/requests/r1/cancel"), server.calls.filter { it.startsWith("POST") })
    }

    @Test
    fun playableSeriesOffersMissingSeasonsWithoutExplicitVersionPermission() = runTest {
        val detail = """{"media_type":"series","tmdb_id":1399,"title":"Show","availability":"available","library_content_id":"lib","request":{"requestable":true},"seasons":[{"season_number":1,"availability":"available"},{"season_number":2,"availability":"missing"}]}"""
        val bodies = mutableListOf<String>()
        val scopes = mutableListOf<String?>()
        val server = Server(detail = detail, plans = true, versions = false) { request ->
            if (request.method == HttpMethod.Get) {
                scopes += request.url.parameters["seasons"]
                HttpStatusCode.OK to """{"offer":"","options":[]}"""
            } else {
                bodies += request.body.toByteArray().decodeToString()
                HttpStatusCode.Created to accepted
            }
        }
        val (_, _, vm) = ready(server)
        assertEquals(RequestPrimaryAction.OpenInLibrary("lib"), vm.uiState.value.primaryAction)
        vm.openOptions()
        advanceUntilIdle()
        assertEquals(listOf(2), vm.uiState.value.draft?.availableSeasons)
        vm.toggleSeason(2)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canConfirmOptions)
        vm.confirmOptions()
        advanceUntilIdle()
        assertEquals(listOf(null, "2"), scopes)
        assertTrue(bodies.single().contains(""""seasons":[2]"""))
        assertFalse(bodies.single().contains("intent"))
    }

    @Test
    fun anEmptyOfferOnAPlayableTitleDoesNotAuthorizeAutomaticCreation() = runTest {
        val detail = """{"media_type":"movie","tmdb_id":1399,"title":"Film","availability":"available","library_content_id":"lib","request":{"requestable":false}}"""
        val server = Server(detail = detail, plans = true, type = "movie") {
            HttpStatusCode.OK to """{"offer":"","options":[]}"""
        }
        val (_, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canConfirmOptions)
    }

    @Test
    fun expiredExplicitMovieCannotFallBackToAutomaticWithoutReselection() = runTest {
        var submissions = 0
        val server = Server(detail = movie, plans = true, type = "movie") { request ->
            if (request.method == HttpMethod.Get) {
                HttpStatusCode.OK to """{"offer":"auto","options":[],"versions":[{"version":"uhd","offer":"exact","options":[]}]}"""
            } else {
                submissions++
                HttpStatusCode.UnprocessableEntity to """{"type":"https://siloserver.org/docs/api/v2/problems/validation_failed","title":"Expired","status":422,"detail":"Expired"}"""
            }
        }
        val (_, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        vm.chooseVersion("uhd")
        vm.confirmOptions()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canConfirmOptions)
        vm.confirmOptions()
        advanceUntilIdle()
        assertEquals(1, submissions)
    }

    @Test
    fun playableTitleKeepsPlaybackAndNeverSubmitsAnUpgradeAutomatically() = runTest {
        val detail = """{"media_type":"movie","tmdb_id":1399,"title":"Film","availability":"available","library_content_id":"lib","request":{"state":"approved","requestable":false}}"""
        val server = Server(detail = detail, plans = true, type = "movie") {
            HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"versions":[{"version":"uhd","offer":"4K","options":[]}]}"""
        }
        val (_, _, vm) = ready(server)
        assertEquals(RequestPrimaryAction.OpenInLibrary("lib"), vm.uiState.value.primaryAction)
        vm.openOptions()
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canConfirmOptions)
        vm.chooseVersion("uhd")
        assertTrue(vm.uiState.value.canConfirmOptions)
        vm.dismissOptions()
        assertFalse(vm.uiState.value.canConfirmOptions)
        assertTrue(server.calls.all { it.startsWith("GET") })
    }

    @Test
    fun onlyTheOriginalProfileCanEditPendingSettingsAndItDoesNotResubmitTheTitle() = runTest {
        val bodies = mutableListOf<String>()
        val server = Server(detail = movie, plans = true, type = "movie", mine = accepted) { request ->
            when (request.url.encodedPath) {
                "/api/v2/requests/r1/options" -> if (request.method == HttpMethod.Get) {
                    HttpStatusCode.OK to """{"offer":"edit","options":[{"label":"Profile","key":"p","choices":[{"label":"Fast","value":"fast"}]}]}"""
                } else {
                    bodies += request.body.toByteArray().decodeToString()
                    HttpStatusCode.OK to accepted
                }
                else -> HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"selections":[{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true},{"id":"r2","version":"standard","status":"pending","requested_by_viewer":false}]}"""
            }
        }
        val (_, _, vm) = ready(server)
        vm.openOptions()
        advanceUntilIdle()
        vm.editOptions("r2")
        vm.editOptions("r1")
        advanceUntilIdle()
        vm.pickOption("p", "fast")
        vm.confirmOptions()
        advanceUntilIdle()
        assertFalse(server.calls.any { "/r2/" in it })
        assertEquals(listOf("POST /api/v2/requests/r1/options"), server.calls.filter { it.startsWith("POST") })
        assertEquals("""{"options_offer":"edit","options":{"p":"fast"}}""", bodies.single())
    }

    @Test
    fun selectionActionsUseTheIndividualGrantsAndRefreshAfterEachChange() = runTest {
        var following = false
        val server = Server(detail = titleJson(false), plans = true) { request ->
            when (request.method) {
                HttpMethod.Get -> HttpStatusCode.OK to """{"upgrade":true,"offer":"","options":[],"selections":[{"id":"mine","version":"uhd","status":"queued","requested_by_viewer":true,"can_cancel":true},{"id":"other","version":"standard","status":"pending","following":$following}]}"""
                HttpMethod.Post -> HttpStatusCode.OK to accepted
                else -> {
                    following = request.method == HttpMethod.Put
                    HttpStatusCode.NoContent to ""
                }
            }
        }
        val (_, _, vm) = ready(server)
        assertFalse(vm.uiState.value.canFollow)
        vm.openOptions()
        advanceUntilIdle()
        vm.cancelSelection("other")
        vm.toggleSelectionFollow("mine")
        vm.toggleSelectionFollow("other")
        advanceUntilIdle()
        vm.toggleSelectionFollow("other")
        advanceUntilIdle()
        vm.cancelSelection("mine")
        advanceUntilIdle()
        assertEquals(
            listOf(
                "PUT /api/v2/requests/selections/other/follow",
                "DELETE /api/v2/requests/selections/other/follow",
                "POST /api/v2/requests/selections/mine/cancel",
            ),
            server.calls.filterNot { it.startsWith("GET") },
        )
    }

    @Test
    fun seriesSubmitsOnlyScopedVersionChoicesAndRequiresFreshConfirmationAfterExpiry() = runTest {
        val bodies = mutableListOf<String>()
        val detail = """{"media_type":"series","tmdb_id":1399,"title":"Show","request":{"requestable":true},"seasons":[{"season_number":1},{"season_number":2}]}"""
        val server = Server(detail = detail, plans = true) { request ->
            if (request.method == HttpMethod.Get) {
                val token = request.url.parameters["seasons"] ?: "unscoped"
                HttpStatusCode.OK to """{"automatic_unavailable":true,"offer":"","options":[],"versions":[{"version":"both","available_seasons":[1,2],"offer":"scope-$token","options":[{"key":"a","version":"standard","label":"A","choices":[{"label":"A","value":"1"}],"default":"1"},{"key":"b","version":"uhd","label":"B","choices":[{"label":"B","value":"2"}]}]}]}"""
            } else {
                bodies += request.body.toByteArray().decodeToString()
                HttpStatusCode.UnprocessableEntity to """{"type":"https://siloserver.org/docs/api/v2/problems/validation_failed","title":"Expired","status":422,"detail":"Expired"}"""
            }
        }
        val (_, _, vm) = ready(server)
        vm.submitRequest()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.optionsOpen)
        vm.chooseVersion("both")
        vm.toggleSeason(2)
        vm.confirmOptions()
        advanceUntilIdle()
        vm.confirmOptions()
        assertTrue(bodies.isEmpty())
        vm.pickOption("b", "2")
        vm.confirmOptions()
        advanceUntilIdle()
        val body = bodies.single()
        assertTrue(body.contains(""""seasons":[2]"""), body)
        assertTrue(body.contains(""""options_offer":"scope-2""""), body)
        assertTrue(body.contains(""""selection":"both""""), body)
        assertTrue(body.contains(""""offer":"scope-2""""), body)
        assertTrue(body.contains(""""options":{"a":"1","b":"2"}"""), body)
        assertTrue(vm.uiState.value.optionsOpen)
        vm.confirmOptions()
        advanceUntilIdle()
        assertEquals(1, bodies.size)
    }


    @Test
    fun oneTapMovieUsesTheAutomaticOfferAndItsValidDefaults() = runTest {
        val bodies = mutableListOf<String>()
        val server = Server(detail = movie, plans = true, type = "movie") { request ->
            if (request.method == HttpMethod.Get) {
                HttpStatusCode.OK to """{"offer":"auto","options":[{"key":"a","label":"Quality","default":"normal","choices":[{"label":"Default","value":"normal"}]}],"versions":[{"version":"uhd","offer":"other","options":[]}]}"""
            } else {
                bodies += request.body.toByteArray().decodeToString()
                HttpStatusCode.Created to accepted
            }
        }
        val (_, _, vm) = ready(server)
        vm.submitRequest()
        vm.submitRequest()
        advanceUntilIdle()
        val body = bodies.single()
        assertTrue(body.contains(""""options_offer":"auto""""), body)
        assertTrue(body.contains(""""options":{"a":"normal"}"""), body)
        assertFalse(body.contains("intent"), body)
    }

    @Test
    fun followingFlipsTheActionAndConfirms() = runTest {
        val server = Server(detail = titleJson(following = false)) { request ->
            assertEquals(HttpMethod.Put, request.method)
            HttpStatusCode.OK to """{"status":"approved","state":"approved","requestable":false,"reason":"already_requested","following":true,"requested_by_viewer":false}"""
        }
        val (repository, _, viewModel) = ready(server)
        val search = RequestSearchViewModel(repository).also { viewModels.put("search", it) }
        search.onQueryChanged("Thrones")
        search.search()
        advanceUntilIdle()

        val before = viewModel.uiState.value
        assertTrue(before.canFollow)
        assertFalse(before.isFollowing)
        assertEquals("Notify me when available", before.followActionTitle.english())

        viewModel.toggleFollow()
        assertTrue(viewModel.uiState.value.isFollowPending)
        advanceUntilIdle()

        val after = viewModel.uiState.value
        assertFalse(after.isFollowPending)
        assertTrue(after.isFollowing)
        assertTrue(after.canFollow)
        assertEquals("Stop notifying me", after.followActionTitle.english())
        assertEquals(RequestActionMessage.Followed, after.shownFollowNotice)
        assertNull(after.actionErrorMessage)
        assertTrue("PUT /api/v2/requests/follows/series/1399" in server.calls)
        // Other surfaces showing the title agree.
        assertTrue(search.uiState.value.results.single().request.following)
        assertEquals(true, repository.cache.detail(RequestDetailCache.Key(RequestMediaType.Series, 1399))?.request?.following)
    }

    @Test
    fun unfollowingClearsTheFlagFromANoContentAnswer() = runTest {
        val server = Server(detail = titleJson(following = true)) { request ->
            assertEquals(HttpMethod.Delete, request.method)
            HttpStatusCode.NoContent to ""
        }
        val (_, _, viewModel) = ready(server)
        assertTrue(viewModel.uiState.value.isFollowing)

        viewModel.toggleFollow()
        advanceUntilIdle()

        val after = viewModel.uiState.value
        assertFalse(after.isFollowing)
        assertTrue(after.canFollow)
        assertEquals("Notify me when available", after.followActionTitle.english())
        assertEquals(RequestActionMessage.Unfollowed, after.shownFollowNotice)
        assertTrue("DELETE /api/v2/requests/follows/series/1399" in server.calls)
    }

    @Test
    fun aFailureSaysSoAndLeavesTheStateAlone() = runTest {
        val server = Server(detail = titleJson(following = false)) {
            HttpStatusCode.InternalServerError to
                """{"type":"https://siloserver.org/docs/api/v2/problems/internal_error","title":"Internal","status":500,"detail":"An unexpected error occurred."}"""
        }
        val (_, _, viewModel) = ready(server)

        viewModel.toggleFollow()
        advanceUntilIdle()

        val after = viewModel.uiState.value
        assertFalse(after.isFollowPending)
        assertFalse(after.isFollowing)
        assertTrue(after.canFollow)
        assertEquals("An unexpected error occurred.", after.actionErrorMessage?.text?.english())
        assertNull(after.shownFollowNotice)
    }

    @Test
    fun aDisabledFeatureRereadsTheStatusAndHidesTheAction() = runTest {
        val server = Server(detail = titleJson(following = false)) { HttpStatusCode.OK to "{}" }
        server.respondTo = {
            // The admin turned requests off since the page loaded.
            server.followSupported = false
            HttpStatusCode.Conflict to
                """{"type":"https://siloserver.org/docs/api/v2/problems/capability_disabled","title":"Disabled","status":409,"detail":"The requests capability is disabled by an administrator."}"""
        }
        val (_, store, viewModel) = ready(server)
        assertTrue(store.followSupported.value)
        val statusReads = server.calls.count { it.endsWith("/requests/status") }

        viewModel.toggleFollow()
        advanceUntilIdle()

        assertEquals(statusReads + 1, server.calls.count { it.endsWith("/requests/status") })
        assertFalse(store.followSupported.value)
        val after = viewModel.uiState.value
        assertEquals("Requests are turned off", after.actionErrorMessage?.text?.english())
        assertFalse(after.canFollow)
        assertFalse(after.isFollowing)
    }

    @Test
    fun aReadSentBeforeAFollowDoesNotUndoIt() = runTest {
        val server = Server(detail = titleJson(following = false)) {
            HttpStatusCode.OK to """{"status":"approved","state":"approved","requestable":false,"reason":"already_requested","following":true,"requested_by_viewer":false}"""
        }
        val (repository, _, viewModel) = ready(server)
        // A re-read leaves before the follow and answers after it, with the old state.
        val gate = CompletableDeferred<Unit>()
        server.detailGate = gate
        viewModel.load()
        advanceUntilIdle()
        viewModel.toggleFollow()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isFollowing)

        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.isFollowing)
        assertEquals("Stop notifying me", viewModel.uiState.value.followActionTitle.english())
        assertEquals(true, repository.cache.detail(RequestDetailCache.Key(RequestMediaType.Series, 1399))?.request?.following)
    }

    @Test
    fun theRequesterAndAServerWithoutFollowsAreNotOfferedIt() {
        val othersRequest = RequestMediaDetail(
            mediaType = RequestMediaType.Movie,
            tmdbId = 7,
            title = "Film",
            availability = RequestAvailability.Missing,
            request = RequestState(
                status = RequestStatus.Pending,
                requestable = false,
                reason = RequestReason.AlreadyRequested,
            ),
        )
        assertTrue(RequestDetailUiState(detail = othersRequest, followSupported = true).canFollow)
        // The server doesn't take follows.
        assertFalse(RequestDetailUiState(detail = othersRequest, followSupported = false).canFollow)
        // The viewer's own request: nothing to follow.
        val own = othersRequest.copy(request = othersRequest.request.copy(requestedByViewer = true, following = true))
        assertFalse(RequestDetailUiState(detail = own, followSupported = true).canFollow)
        // The first frame built from the viewer's own record, before the read lands.
        val record = MediaRequest(
            id = "r1",
            mediaType = RequestMediaType.Movie,
            tmdbId = 7,
            title = "Film",
            status = RequestStatus.Pending,
            outcome = RequestOutcome.Active,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
        )
        assertFalse(RequestDetailUiState(detail = RequestDetailCache.provisionalDetail(record), record = record, followSupported = true).canFollow)
        // A title anyone can request: Request, not Notify me.
        val requestable = othersRequest.copy(request = RequestState(requestable = true))
        assertFalse(RequestDetailUiState(detail = requestable, followSupported = true).canFollow)
        // Already in the library.
        val available = othersRequest.copy(
            availability = RequestAvailability.Available,
            request = RequestState(requestable = false, reason = RequestReason.AlreadyAvailable),
        )
        assertFalse(RequestDetailUiState(detail = available, followSupported = true).canFollow)
    }
}
