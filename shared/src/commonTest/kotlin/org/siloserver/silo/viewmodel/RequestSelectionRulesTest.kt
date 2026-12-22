package org.siloserver.silo.viewmodel

import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.di.repositoryModule
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.api.RequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.RequestDetailCache
import org.siloserver.silo.repository.RequestsRepository

/** A title with several requests: what an unanswered action holds, what settles it, and what cards show. */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestSelectionRulesTest {
    private val viewModels = ViewModelStore()

    @AfterTest
    fun tearDown() {
        viewModels.clear()
        Dispatchers.resetMain()
    }

    private class Server(var selections: Boolean = true) {
        var title = title()
        var mine = ""
        var offer = """{"offer":"auto","options":[],"versions":[$UHD,$STANDARD]}"""
        var edit = """{"offer":"edit","options":$QUALITY}"""
        var post: Pair<HttpStatusCode, String> = HttpStatusCode.GatewayTimeout to "{}"
        var titleFails = false
        var mineFails = false
        var titleGate: CompletableDeferred<Unit>? = null
        val calls = mutableListOf<String>()
        fun count(call: String) = calls.count { it == call }
    }

    private class Parts(val repository: RequestsRepository, val store: RequestsFeatureStore)

    private suspend fun TestScope.connect(server: Server, profile: String? = "p1"): Parts {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath.removePrefix("/api/v2/requests")
                server.calls += "${request.method.value} $path"
                when {
                    path == "/status" -> respond(
                        """{"requests_enabled":true,"allowed":true,"state":"available","request_options_supported":${server.selections},""" +
                            """"request_versions_supported":${server.selections},"request_selections_supported":${server.selections}}""",
                        headers = json,
                    )
                    path == "/mine" -> if (server.mineFails) respond("{}", HttpStatusCode.InternalServerError, json) else
                        respond("""{"items":[${server.mine}],"page":{"has_more":false}}""", headers = json)
                    path == "/search" -> respond("""{"page":1,"total_pages":1,"total_results":1,"results":[${server.title}]}""", headers = json)
                    path.startsWith("/detail/") -> {
                        val body = server.title
                        val fails = server.titleFails
                        server.titleGate?.await()
                        if (fails) respond("{}", HttpStatusCode.InternalServerError, json) else respond(body, headers = json)
                    }
                    request.method == HttpMethod.Get -> respond(if (path.startsWith("/options/")) server.offer else server.edit, headers = json)
                    else -> respond(server.post.second, server.post.first, json)
                }
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        // The app's own wiring: the session names the profile, and no full profile was ever loaded (as on TV).
        val tokens = TokenManagerImpl().also { it.setProfileId(profile) }
        val overrides = module {
            single<RequestsApi> { DefaultRequestsApi(client, ApiV2Gate.Unrestricted) }
            single<TokenManager> { tokens }
        }
        val app = koinApplication(createEagerInstances = false) { modules(repositoryModule, overrides) }
        val repository = app.koin.get<RequestsRepository>()
        // The module keeps its singletons across containers; closing drops them for the next test.
        app.close()
        val store = RequestsFeatureStore(repository)
        store.refresh()
        return Parts(repository, store)
    }

    private fun TestScope.open(parts: Parts): RequestDetailViewModel =
        RequestDetailViewModel(parts.repository, "movie", 7, featureStore = parts.store)
            .also { viewModels.put("detail", it); runCurrent() }

    private fun TestScope.hub(parts: Parts): RequestsViewModel =
        RequestsViewModel(parts.repository, loadOnInit = false).also {
            viewModels.put("hub", it)
            it.onQueryChanged("film")
            it.submitSearch()
            runCurrent()
        }

    private fun TestScope.timeOutCreate(vm: RequestDetailViewModel, version: String? = "uhd") {
        vm.openOptions()
        runCurrent()
        if (version != null) vm.chooseVersion(version)
        vm.confirmOptions()
        runCurrent()
    }

    private fun TestScope.timeOutSave(vm: RequestDetailViewModel) {
        vm.openOptions()
        runCurrent()
        vm.editOptions("r1")
        runCurrent()
        vm.pickOption("p", "fast")
        vm.confirmOptions()
        runCurrent()
    }

    private val notice = RequestActionMessage.UnconfirmedSubmit

    // Finding 1
    @Test
    fun theProfileThatReadTheListMayCancelItsRequests() = runTest(timeout = 10.seconds) {
        val parts = connect(Server().apply { mine = record("r1") + "," + record("r2", profile = "p2") })
        val mine = MyRequestsViewModel(parts.repository, featureStore = parts.store).also { viewModels.put("mine", it) }
        runCurrent()
        val byId = mine.uiState.value.requests.associateBy { it.id }
        assertTrue(mine.uiState.value.canCancel(byId.getValue("r1")))
        assertFalse(mine.uiState.value.canCancel(byId.getValue("r2")))
    }

    // Finding 2
    @Test
    fun withoutSelectionSupportTheHouseholdMayCancel() = runTest(timeout = 10.seconds) {
        val parts = connect(Server(selections = false).apply { mine = record("r2", profile = "p2") })
        val mine = MyRequestsViewModel(parts.repository, featureStore = parts.store).also { viewModels.put("mine", it) }
        runCurrent()
        assertTrue(mine.uiState.value.canCancel(mine.uiState.value.requests.single()))
    }

    // Finding 4
    @Test
    fun cancellingTheLastOwnRequestKeepsSomeoneElsesOnCards() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title("""{"requestable":false,"status":"pending","request_id":"r1"}"""); mine = record("r1", profile = "") }
        val parts = connect(server)
        val hub = hub(parts)
        val mine = MyRequestsViewModel(parts.repository, featureStore = parts.store).also { viewModels.put("mine", it) }
        runCurrent()
        server.post = HttpStatusCode.OK to record("r1", profile = "", outcome = "cancelled")
        server.title = title("""{"requestable":false,"status":"queued","reason":"already_requested"}""")
        mine.cancel(mine.uiState.value.requests.single())
        runCurrent()
        val card = hub.uiState.value.searchResults.single().request
        assertFalse(card.requestable)
        assertEquals("queued", card.status)
    }

    @Test
    fun whenTheTitleCannotBeReadAfterACancelCardsShowNoState() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title("""{"requestable":false,"status":"pending","request_id":"r1"}"""); mine = record("r1", profile = "") }
        val parts = connect(server)
        val hub = hub(parts)
        val mine = MyRequestsViewModel(parts.repository, featureStore = parts.store).also { viewModels.put("mine", it) }
        runCurrent()
        server.post = HttpStatusCode.OK to record("r1", profile = "", outcome = "cancelled")
        server.titleFails = true
        mine.cancel(mine.uiState.value.requests.single())
        runCurrent()
        val card = hub.uiState.value.searchResults.single()
        assertFalse(card.request.requestable)
        assertNull(RequestProgress.of(card.availability, card.request))
    }

    @Test
    fun anOlderTitleReadDoesNotOverwriteANewerOne() = runTest(timeout = 10.seconds) {
        val server = Server()
        val parts = connect(server)
        val gate = CompletableDeferred<Unit>()
        server.titleGate = gate
        launch { parts.repository.detail("movie", 7) }
        runCurrent()
        server.titleGate = null
        server.title = title("""{"requestable":false,"status":"queued"}""")
        parts.repository.detail("movie", 7)
        gate.complete(Unit)
        runCurrent()
        assertEquals("queued", parts.repository.cache.detail(RequestDetailCache.Key("movie", 7))?.request?.status)
    }

    // Finding 5
    @Test
    fun anOldRequestDoesNotConfirmACreateWhenTheEarlierListReadFailed() = runTest(timeout = 10.seconds) {
        val server = Server().apply { mineFails = true }
        val vm = open(connect(server))
        server.mineFails = false
        server.mine = record("old", version = "uhd")
        timeOutCreate(vm)
        assertEquals(notice, vm.uiState.value.actionErrorMessage)
    }

    @Test
    fun aSiblingProfilesRequestDoesNotConfirmACreate() = runTest(timeout = 10.seconds) {
        val server = Server()
        val vm = open(connect(server))
        server.mine = record("theirs", version = "uhd", profile = "p2")
        timeOutCreate(vm)
        assertEquals(notice, vm.uiState.value.actionErrorMessage)
    }

    // Finding 6
    @Test
    fun anUnconfirmedCreateHoldsOnlyItsOwnSelection() = runTest(timeout = 10.seconds) {
        val server = Server()
        val vm = open(connect(server))
        timeOutCreate(vm)
        vm.openOptions()
        runCurrent()
        assertTrue(vm.uiState.value.optionsOpen)
        assertEquals(notice, vm.uiState.value.actionErrorMessage)
        vm.chooseVersion("uhd")
        assertFalse(vm.uiState.value.canConfirmOptions)
        vm.chooseVersion("standard")
        assertTrue(vm.uiState.value.canConfirmOptions)

        // After the hold the selection can be sent again; the notice waits for an answer.
        advanceTimeBy(61_000)
        runCurrent()
        vm.chooseVersion("uhd")
        assertTrue(vm.uiState.value.canConfirmOptions)
        assertEquals(notice, vm.uiState.value.actionErrorMessage)
        assertEquals(1, server.count("POST "))
    }

    @Test
    fun reopeningOptionsKeepsTheNoticeOfAnUnconfirmedSave() = runTest(timeout = 10.seconds) {
        val server = Server().apply { mine = record("r1"); offer = SELECTION }
        val vm = open(connect(server))
        timeOutSave(vm)
        advanceTimeBy(61_000)
        runCurrent()
        vm.openOptions()
        runCurrent()
        assertEquals(notice, vm.uiState.value.actionErrorMessage)
    }

    @Test
    fun anUnconfirmedSaveIsDroppedOnceItsRequestCannotBeEdited() = runTest(timeout = 10.seconds) {
        for (after in listOf("", record("r1", status = "queued"))) {
            val server = Server().apply { mine = record("r1"); offer = SELECTION }
            val vm = open(connect(server))
            timeOutSave(vm)
            assertEquals(notice, vm.uiState.value.actionErrorMessage)
            server.mine = after
            advanceTimeBy(61_000)
            runCurrent()
            assertNull(vm.uiState.value.actionErrorMessage, after)
            viewModels.clear()
        }
    }

    // Finding 7
    @Test
    fun anAutomaticRequestWithSettingsIsNotConfirmedByTheTitleAlone() = runTest(timeout = 10.seconds) {
        val server = Server().apply { offer = """{"offer":"auto","options":$QUALITY}""" }
        val vm = open(connect(server))
        server.title = title("""{"requestable":false,"status":"pending"}""")
        timeOutCreate(vm, version = null)
        assertEquals(notice, vm.uiState.value.actionErrorMessage)
        server.mine = record("r1", version = null)
        advanceTimeBy(61_000)
        runCurrent()
        assertNull(vm.uiState.value.actionErrorMessage)
    }

    // Finding 8
    @Test
    fun aTimedOutCancelIsReadAtOnceAndTheOpenOfferFollows() = runTest(timeout = 10.seconds) {
        val server = Server().apply { mine = record("r1"); offer = SELECTION }
        val vm = open(connect(server))
        vm.openOptions()
        runCurrent()
        server.mine = record("r1", outcome = "cancelled", updated = "later")
        server.offer = """{"offer":"auto","options":[]}"""
        vm.cancelSelection("r1")
        runCurrent()
        assertTrue(vm.uiState.value.optionsOpen)
        assertEquals(emptyList(), vm.uiState.value.draft?.titleOffer?.selections)
        assertNull(vm.uiState.value.actionErrorMessage)
    }

    // Finding 10
    @Test
    fun aFailedUpgradeShowsOverAnOlderCompletedRequest() = runTest(timeout = 10.seconds) {
        val server = Server().apply {
            title = """{"media_type":"movie","tmdb_id":7,"title":"Film","availability":"available","library_content_id":"lib","request":{"requestable":false}}"""
            mine = record("done", version = "standard", status = "completed", created = "2026-12-01T00:00:00Z") + "," +
                record("up", status = "failed", outcome = "failed", created = "2026-12-02T00:00:00Z")
        }
        val vm = open(connect(server))
        assertEquals("up", vm.uiState.value.endedRequest?.id)
        assertTrue(vm.uiState.value.showsStatus)
    }

    private companion object {
        const val UHD = """{"version":"uhd","offer":"uhd-offer","options":[]}"""
        const val STANDARD = """{"version":"standard","offer":"standard-offer","options":[]}"""
        const val QUALITY =
            """[{"label":"Quality profile","key":"p","default":"slow","choices":[{"label":"Slow","value":"slow"},{"label":"Fast","value":"fast"}]}]"""
        const val SELECTION =
            """{"upgrade":true,"offer":"","options":[],"selections":[{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true,"can_cancel":true}]}"""

        fun title(request: String = """{"requestable":true}""") =
            """{"media_type":"movie","tmdb_id":7,"title":"Film","request":$request}"""

        fun record(
            id: String, version: String? = "uhd", profile: String = "p1", status: String = "pending", outcome: String = "active",
            created: String = "2026-12-01T00:00:00Z", updated: String = created,
        ) = """{"id":"$id","media_type":"movie","tmdb_id":7,"title":"Film","status":"$status","outcome":"$outcome",""" +
            (version?.let { """"requested_version":"$it",""" } ?: "") +
            """"requested_by_profile_id":"$profile","options":[{"label":"Quality profile","value_label":"Slow"}],""" +
            """"created_at":"$created","updated_at":"$updated"}"""
    }
}
