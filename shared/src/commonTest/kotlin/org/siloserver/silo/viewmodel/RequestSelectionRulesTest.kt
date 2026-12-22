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
import io.ktor.http.content.TextContent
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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.request.CreateMediaRequest
import org.siloserver.silo.model.request.RequestActionMessage
import org.siloserver.silo.model.request.RequestMediaResult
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
        var mineGate: CompletableDeferred<Unit>? = null
        var discoverGate: CompletableDeferred<Unit>? = null
        var offerFails = false
        var editGate: CompletableDeferred<Unit>? = null
        var editFails = false
        /** Holds an options read for the whole title. */
        var offerGate: CompletableDeferred<Unit>? = null
        var searchGate: CompletableDeferred<Unit>? = null
        var postGate: CompletableDeferred<Unit>? = null
        /** Holds an options read for named seasons. */
        var seasonGate: CompletableDeferred<Unit>? = null
        var seasonsFail = false
        val calls = mutableListOf<String>()
        /** The `seasons` each options read for named seasons sent. */
        val seasonReads = mutableListOf<String>()
        val posted = mutableListOf<String>()
        fun count(call: String) = calls.count { it == call }
    }

    private class Parts(val repository: RequestsRepository, val store: RequestsFeatureStore)

    /** [immediate] resumes on the main thread at once, as `Main.immediate` does in the apps. */
    private suspend fun TestScope.connect(server: Server, profile: String? = "p1", immediate: Boolean = false): Parts {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(if (immediate) UnconfinedTestDispatcher(testScheduler) else dispatcher)
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            this.dispatcher = dispatcher
            addHandler { request ->
                val path = request.url.encodedPath.removePrefix("/api/v2/requests")
                server.calls += "${request.method.value} $path"
                when {
                    path == "/status" -> respond(
                        """{"requests_enabled":true,"allowed":true,"state":"available","request_options_supported":${server.selections},"season_requests_supported":true,""" +
                            """"request_versions_supported":${server.selections},"request_selections_supported":${server.selections}}""",
                        headers = json,
                    )
                    path == "/mine" -> {
                        server.mineGate?.await()
                        if (server.mineFails) respond("{}", HttpStatusCode.InternalServerError, json) else
                            respond("""{"items":[${server.mine}],"page":{"has_more":false}}""", headers = json)
                    }
                    path == "/search" -> {
                        val body = server.title
                        server.searchGate?.await()
                        respond("""{"page":1,"total_pages":1,"total_results":1,"results":[$body]}""", headers = json)
                    }
                    path == "/discover" -> {
                        server.discoverGate?.await()
                        respond("""{"items":[{"key":"row","title":"Row","results":[${server.title}]}],"row_order":[{"key":"row"}]}""", headers = json)
                    }
                    path.startsWith("/detail/") -> {
                        val body = server.title
                        val fails = server.titleFails
                        server.titleGate?.await()
                        if (fails) respond("{}", HttpStatusCode.InternalServerError, json) else respond(body, headers = json)
                    }
                    request.method == HttpMethod.Get && request.url.parameters["seasons"] != null -> {
                        server.seasonReads += request.url.parameters["seasons"]!!
                        server.seasonGate?.await()
                        if (server.seasonsFail) respond("{}", HttpStatusCode.InternalServerError, json)
                        else respond(server.offer.replace(""""offer":"auto"""", """"offer":"scoped""""), headers = json)
                    }
                    request.method == HttpMethod.Get && path.startsWith("/options/") -> {
                        server.offerGate?.await()
                        if (server.offerFails) respond("{}", HttpStatusCode.InternalServerError, json) else respond(server.offer, headers = json)
                    }
                    request.method == HttpMethod.Get -> {
                        server.editGate?.await()
                        if (server.editFails) respond("{}", HttpStatusCode.InternalServerError, json) else respond(server.edit, headers = json)
                    }
                    else -> {
                        (request.body as? TextContent)?.let { server.posted += it.text }
                        server.postGate?.await()
                        respond(server.post.second, server.post.first, json)
                    }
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

    private fun TestScope.open(parts: Parts, type: String = "movie"): RequestDetailViewModel =
        RequestDetailViewModel(parts.repository, type, 7, featureStore = parts.store)
            .also { viewModels.put("detail", it); runCurrent() }

    private fun TestScope.hub(parts: Parts): RequestsViewModel =
        RequestsViewModel(parts.repository, loadOnInit = false).also {
            viewModels.put("hub", it)
            it.onQueryChanged("film")
            it.submitSearch()
            runCurrent()
        }

    private fun TestScope.myRequests(parts: Parts): MyRequestsViewModel =
        MyRequestsViewModel(parts.repository, featureStore = parts.store).also { viewModels.put("mine", it); runCurrent() }

    private fun RequestsViewModel.card() = uiState.value.searchResults.single()

    private fun RequestMediaResult.showsNothing() = !request.requestable && RequestProgress.of(availability, request) == null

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

    // Round 2, finding 1
    @Test
    fun aLostCancelWithholdsTheCardsWhenTheTitleCannotBeRead() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(PENDING); mine = record("r1", profile = "") }
        val parts = connect(server)
        val hub = hub(parts)
        val mine = myRequests(parts)
        server.titleFails = true
        mine.cancel(mine.uiState.value.requests.single())
        runCurrent()
        assertEquals(RequestActionMessage.UnconfirmedCancel, mine.uiState.value.actionErrorMessage)
        assertTrue(hub.card().showsNothing())
    }

    @Test
    fun aLostCreateWithholdsTheCardsAndThePageWhenTheTitleCannotBeRead() = runTest(timeout = 10.seconds) {
        val server = Server()
        val parts = connect(server)
        val hub = hub(parts)
        val vm = open(parts)
        server.titleFails = true
        timeOutCreate(vm)
        assertTrue(hub.card().showsNothing())
        assertFalse(vm.uiState.value.detail!!.request.requestable)
    }

    @Test
    fun leavingBeforeACreateAnswersWithholdsTheCards() = runTest(timeout = 10.seconds) {
        val server = Server()
        val parts = connect(server)
        val hub = hub(parts)
        val pages = ViewModelStore()
        val vm = RequestDetailViewModel(parts.repository, "movie", 7, featureStore = parts.store).also { pages.put("detail", it) }
        runCurrent()
        server.postGate = CompletableDeferred()
        timeOutCreate(vm)
        pages.clear()
        runCurrent()
        assertTrue(hub.card().showsNothing())
    }

    @Test
    fun anOlderFailedReadDoesNotClearANewerState() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(PENDING); mine = record("r1", profile = "") }
        val parts = connect(server)
        val hub = hub(parts)
        val mine = myRequests(parts)
        val gate = CompletableDeferred<Unit>()
        server.titleGate = gate
        server.titleFails = true
        mine.cancel(mine.uiState.value.requests.single())
        runCurrent()
        server.titleGate = null
        server.titleFails = false
        server.title = title("""{"requestable":false,"status":"queued"}""")
        parts.repository.detail("movie", 7)
        gate.complete(Unit)
        runCurrent()
        assertEquals("queued", hub.card().request.status)
    }

    // Round 2, finding 2
    @Test
    fun aLostCancelThatLandsAfterTheTitleReadReachesPageAndCards() = runTest(timeout = 10.seconds) {
        for (rereadFails in listOf(false, true)) {
            val server = Server().apply { title = title(PENDING); mine = record("r1"); offer = SELECTION }
            val parts = connect(server)
            val hub = hub(parts)
            val vm = open(parts)
            vm.openOptions()
            runCurrent()
            val list = CompletableDeferred<Unit>()
            server.mineGate = list
            vm.cancelSelection("r1")
            runCurrent()
            server.title = title()
            server.titleFails = rereadFails
            server.mine = record("r1", outcome = "cancelled", updated = "later")
            list.complete(Unit)
            runCurrent()
            assertNull(vm.uiState.value.actionErrorMessage)
            assertEquals(!rereadFails, vm.uiState.value.detail!!.request.requestable)
            assertEquals(!rereadFails, hub.card().request.requestable)
            assertEquals(rereadFails, hub.card().showsNothing())
            viewModels.clear()
        }
    }

    // Round 2, finding 3
    @Test
    fun aSeasonRequestNeverSpeaksForItsTitle() = runTest(timeout = 10.seconds) {
        val server = Server()
        val parts = connect(server)
        val hub = hub(parts)
        parts.repository.detail("movie", 7)
        server.post = HttpStatusCode.OK to record("r1")
        parts.repository.create(CreateMediaRequest(mediaType = "movie", tmdbId = 7, title = "Film", seasons = listOf(1)))
        runCurrent()
        assertNull(hub.card().request.requestId)
    }

    // Round 2, finding 4
    @Test
    fun theFirstLoadWaitsForBothReadsAndDiscoverKeepsWhatChangedMeanwhile() = runTest(timeout = 10.seconds) {
        val server = Server().apply { mine = record("r1") }
        val parts = connect(server)
        val list = CompletableDeferred<Unit>()
        server.mineGate = list
        val hub = RequestsViewModel(parts.repository).also { viewModels.put("hub", it) }
        runCurrent()
        fun card() = hub.uiState.value.sections.singleOrNull()?.results?.singleOrNull()
        // Stored early, so changes patch it, but not shown until the list is there too.
        assertEquals(true, card()?.request?.requestable)
        assertTrue(hub.uiState.value.isLoading)
        hub.load()
        runCurrent()
        assertTrue(hub.uiState.value.isLoading)
        server.title = title("""{"requestable":false,"status":"queued"}""")
        parts.repository.detail("movie", 7)
        list.complete(Unit)
        runCurrent()
        assertEquals("queued", card()?.request?.status)
        assertEquals(1, hub.uiState.value.myRequests.size)
        assertFalse(hub.uiState.value.isLoading)

        server.mineGate = CompletableDeferred()
        hub.refresh()
        runCurrent()
        assertFalse(hub.uiState.value.isLoading)
        assertEquals("queued", card()?.request?.status)
    }

    @Test
    fun theFirstLoadWaitsForDiscoverWhenTheListAnswersFirst() = runTest(timeout = 10.seconds) {
        val server = Server().apply { mine = record("r1"); discoverGate = CompletableDeferred() }
        val hub = RequestsViewModel(connect(server).repository).also { viewModels.put("hub", it) }
        runCurrent()
        assertEquals(1, hub.uiState.value.myRequests.size)
        assertTrue(hub.uiState.value.isLoading)
        server.discoverGate?.complete(Unit)
        runCurrent()
        assertFalse(hub.uiState.value.isLoading)
    }

    @Test
    fun aFailedOfferRefreshSaysSoOnlyWhereItStillApplies() = runTest(timeout = 10.seconds) {
        val server = Server().apply {
            title = title(type = "series", seasons = """{"season_number":1},{"season_number":2}""")
            mine = record("r1", type = "series")
            offer = """{"offer":"auto","options":[],"selections":[""" +
                """{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true,"can_cancel":true},""" +
                """{"id":"r2","version":"standard","status":"pending"}]}"""
            post = HttpStatusCode.NoContent to ""
        }
        val vm = open(connect(server), type = "series")

        /** Follows a listed request, does [meanwhile] while the offer is read again, then fails that read. */
        fun refreshFailsAfter(meanwhile: () -> Unit) {
            vm.dismissOptions()
            server.offerFails = false
            server.offerGate = null
            vm.openOptions()
            runCurrent()
            val read = CompletableDeferred<Unit>()
            server.offerFails = true
            server.offerGate = read
            vm.toggleSelectionFollow("r2")
            runCurrent()
            assertFalse(vm.uiState.value.busy)
            meanwhile()
            runCurrent()
            read.complete(Unit)
            runCurrent()
        }

        refreshFailsAfter {}
        assertEquals(
            RequestActionMessage.Failed(UiText.Key(SharedString.RequestDetailLoadFailed)),
            vm.uiState.value.failure,
        )

        refreshFailsAfter { vm.dismissOptions() }
        // Reopening clears the earlier failure, so this one could only be new.
        assertNull(vm.uiState.value.failure)

        val scoped = CompletableDeferred<Unit>()
        server.seasonGate = scoped
        refreshFailsAfter { vm.toggleSeason(2) }
        assertNull(vm.uiState.value.failure)
        assertTrue(vm.uiState.value.optionsLoading)
        scoped.complete(Unit)
        runCurrent()
        assertFalse(vm.uiState.value.optionsLoading)
        assertEquals("scoped", vm.uiState.value.draft?.offer?.offer)

        val settings = CompletableDeferred<Unit>()
        server.editGate = settings
        refreshFailsAfter { vm.editOptions("r1") }
        assertNull(vm.uiState.value.failure)
        assertTrue(vm.uiState.value.optionsLoading)
        settings.complete(Unit)
        runCurrent()
        assertEquals("r1", vm.uiState.value.draft?.editingId)
    }

    @Test
    fun theListSettlesALostCancelWhileTheTitleCannotBeRead() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(PENDING); mine = record("r1"); offer = SELECTION }
        val vm = open(connect(server))
        vm.openOptions()
        runCurrent()
        server.titleFails = true
        server.mine = record("r1", outcome = "cancelled", updated = "later")
        vm.cancelSelection("r1")
        runCurrent()
        assertNull(vm.uiState.value.actionErrorMessage)
        assertFalse(vm.uiState.value.isCancelHeld("r1"))
    }

    @Test
    fun aTitleReadThatEndsWithTheSessionOrIsCancelledReadsNoList() = runTest(timeout = 10.seconds) {
        val server = Server().apply { mine = record("r1") }
        val parts = connect(server)
        val vm = open(parts)
        val title = CompletableDeferred<Unit>()
        server.titleGate = title
        vm.load()
        runCurrent()
        val before = server.count("GET /mine")
        parts.repository.reset()
        title.complete(Unit)
        runCurrent()
        assertEquals(before, server.count("GET /mine"))

        server.titleGate = CompletableDeferred()
        vm.load()
        runCurrent()
        viewModels.clear()
        runCurrent()
        assertEquals(before, server.count("GET /mine"))
    }

    @Test
    fun aLostCancelOffersNothingForThatRequestUntilTheListAnswers() = runTest(timeout = 10.seconds) {
        val server = Server().apply {
            mine = record("r1") + "," + record("r2", version = "standard")
            offer = """{"upgrade":true,"offer":"","options":[],"selections":[""" +
                """{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true,"can_cancel":true},""" +
                """{"id":"r2","version":"standard","status":"pending","requested_by_viewer":true,"can_cancel":true}]}"""
        }
        val vm = open(connect(server))
        vm.openOptions()
        runCurrent()
        assertTrue(vm.uiState.value.canEdit("r1"))
        val list = CompletableDeferred<Unit>()
        server.mineGate = list
        vm.cancelSelection("r1")
        runCurrent()
        assertFalse(vm.uiState.value.busy)
        assertTrue(vm.uiState.value.isCancelHeld("r1"))
        assertFalse(vm.uiState.value.canEdit("r1"))
        assertFalse(vm.uiState.value.isCancelHeld("r2"))
        assertTrue(vm.uiState.value.canEdit("r2"))
        server.mine = record("r1", updated = "later") + "," + record("r2", version = "standard")
        list.complete(Unit)
        runCurrent()
        assertTrue(vm.uiState.value.canEdit("r1"))
    }

    // Round 2, finding 5
    @Test
    fun aCreateWithoutNamedSeasonsIsConfirmedOnlyByTheSeasonsTheServerPicks() = runTest(timeout = 10.seconds) {
        fun show(vararg seasons: String) = title(type = "series", seasons = seasons.joinToString(","))
        val aired = """{"season_number":1,"episode_count":8,"air_date":"2001-01-01"}"""
        val complete = """{"season_number":2,"episode_count":8,"air_date":"2002-01-01","availability":"available"}"""
        val upcoming = """{"season_number":3,"episode_count":8,"air_date":"2999-01-01"}"""
        val undated = """{"season_number":4}"""
        for ((seasons, landed, confirmed) in listOf(
            Triple(show(aired, complete, upcoming), "1", true),
            Triple(show(aired, complete, upcoming), "3", false),
            Triple(show(aired, undated), "1", false),
        )) {
            val server = Server().apply { title = seasons; offer = """{"offer":"auto","options":[]}""" }
            val vm = open(connect(server), type = "series")
            server.mine = record("r1", version = null, type = "series", seasons = landed)
            timeOutCreate(vm, version = null)
            assertEquals(1, server.count("POST "))
            assertEquals(if (confirmed) null else notice, vm.uiState.value.actionErrorMessage, "$seasons $landed")
            viewModels.clear()
        }
    }

    // Round 2, finding 6
    @Test
    fun aRequestThatChangesLeavesTheChoiceInProgress() = runTest(timeout = 10.seconds) {
        val choices = """"offer":"auto","options":[],"versions":[{"version":"uhd","offer":"uhd-offer","options":$QUALITY}]"""
        val server = Server().apply {
            mine = record("r1", version = "standard")
            offer = """{$choices,"selections":[{"id":"r1","version":"standard","status":"pending","requested_by_viewer":true,"can_cancel":true}]}"""
        }
        val vm = open(connect(server))
        for (reply in listOf(HttpStatusCode.GatewayTimeout to "{}", HttpStatusCode.OK to record("r1", version = "standard", outcome = "cancelled"))) {
            server.mine = record("r1", version = "standard")
            vm.openOptions()
            runCurrent()
            vm.chooseVersion("uhd")
            vm.pickOption("p", "fast")
            server.post = reply
            server.mine = record("r1", version = "standard", outcome = "cancelled", updated = "later")
            val before = server.offer
            server.offer = """{$choices}"""
            vm.cancelSelection("r1")
            runCurrent()
            val draft = vm.uiState.value.draft
            assertEquals(emptyList(), draft?.titleOffer?.selections)
            assertEquals("uhd", draft?.version)
            assertEquals(mapOf("p" to "fast"), draft?.picks)
            assertTrue(vm.uiState.value.canConfirmOptions)
            vm.dismissOptions()
            server.offer = before
        }
    }

    @Test
    fun seasonsStillLoadWhenAListedRequestChangesMeanwhile() = runTest(timeout = 10.seconds) {
        val server = Server().apply {
            title = title(type = "series", seasons = """{"season_number":1},{"season_number":2}""")
            mine = record("r1", type = "series")
            offer = """{"offer":"auto","options":[],"selections":[{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true,"can_cancel":true}]}"""
        }
        val vm = open(connect(server), type = "series")
        vm.openOptions()
        runCurrent()
        val list = CompletableDeferred<Unit>()
        server.mineGate = list
        vm.cancelSelection("r1")
        runCurrent()
        val scoped = CompletableDeferred<Unit>()
        server.seasonGate = scoped
        vm.toggleSeason(2)
        server.mine = record("r1", type = "series", outcome = "cancelled", updated = "later")
        server.offer = """{"offer":"auto","options":[]}"""
        list.complete(Unit)
        runCurrent()
        scoped.complete(Unit)
        runCurrent()
        val draft = vm.uiState.value.draft
        assertEquals(listOf(2), draft?.seasons)
        assertEquals("scoped", draft?.offer?.offer)
        assertEquals(emptyList(), draft?.titleOffer?.selections)
        assertFalse(vm.uiState.value.optionsLoading)
    }

    @Test
    fun changingTheVersionKeepsThePickedSeasonsItOffers() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(type = "series", seasons = """{"season_number":1},{"season_number":2}""") }
        val vm = open(connect(server), type = "series")
        vm.openOptions()
        runCurrent()
        vm.toggleSeason(1)
        runCurrent()
        vm.chooseVersion("uhd")
        // The offer for the season isn't known yet.
        assertFalse(vm.uiState.value.canConfirmOptions)
        runCurrent()
        assertEquals(listOf(1), vm.uiState.value.draft?.seasons)
        assertEquals(listOf("1", "1"), server.seasonReads)
        vm.confirmOptions()
        runCurrent()
        assertTrue(""""seasons":[1]""" in server.posted.single(), server.posted.single())
    }

    @Test
    fun aVersionWithoutThePickedSeasonsNeedsANewChoice() = runTest(timeout = 10.seconds) {
        fun version(name: String, vararg seasons: Int) =
            """{"version":"$name","offer":"$name-offer","options":[],"available_seasons":[${seasons.joinToString(",")}]}"""
        for (kind in listOf(""""upgrade":true""", """"upgrade":false""")) {
            val server = Server().apply {
                title = title(type = "series", seasons = """{"season_number":1},{"season_number":2},{"season_number":3}""")
                offer = """{$kind,"offer":"auto","options":[],"versions":[${version("standard", 1, 2)},${version("uhd", 2, 3)},${version("both", 3)}]}"""
            }
            val vm = open(connect(server), type = "series")
            vm.openOptions()
            runCurrent()
            vm.chooseVersion("standard")
            vm.toggleSeason(1)
            vm.toggleSeason(2)
            runCurrent()

            vm.chooseVersion("uhd")
            runCurrent()
            assertEquals(listOf(2), vm.uiState.value.draft?.seasons, kind)
            assertTrue(vm.uiState.value.canConfirmOptions, kind)

            // Neither this version nor going back turns the dropped seasons into all of them.
            for (version in listOf("both", "uhd")) {
                vm.chooseVersion(version)
                runCurrent()
                assertEquals(emptyList(), vm.uiState.value.draft?.seasons, kind)
                assertFalse(vm.uiState.value.canConfirmOptions, "$kind $version")
            }
            vm.toggleSeason(3)
            runCurrent()
            assertTrue(vm.uiState.value.canConfirmOptions, kind)
            viewModels.clear()
        }
    }

    @Test
    fun askingForMissingSeasonsNamesNone() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(type = "series", seasons = """{"season_number":1},{"season_number":2}""") }
        val vm = open(connect(server), type = "series")
        for (clear in listOf<() -> Unit>({ vm.toggleSeason(1) }, vm::clearSeasons)) {
            vm.openOptions()
            runCurrent()
            vm.chooseVersion("uhd")
            vm.toggleSeason(1)
            runCurrent()
            clear()
            runCurrent()
            assertEquals("uhd", vm.uiState.value.draft?.version)
            assertEquals(emptyList(), vm.uiState.value.draft?.seasons)
            assertTrue(vm.uiState.value.canConfirmOptions)
        }
    }

    @Test
    fun choosingWhatIsAlreadyChosenKeepsTheSettings() = runTest(timeout = 10.seconds) {
        val server = Server().apply {
            title = title(type = "series", seasons = """{"season_number":1},{"season_number":2}""")
            offer = """{"offer":"auto","options":$QUALITY,"versions":[{"version":"uhd","offer":"uhd-offer","options":$QUALITY}]}"""
        }
        val vm = open(connect(server), type = "series")
        for (version in listOf(null, "uhd")) {
            vm.openOptions()
            runCurrent()
            vm.chooseVersion(version)
            vm.pickOption("p", "fast")
            assertEquals(mapOf("p" to "fast"), vm.uiState.value.draft?.picks)
            vm.clearSeasons()
            vm.chooseVersion(version)
            assertEquals(mapOf("p" to "fast"), vm.uiState.value.draft?.picks)
        }
    }

    @Test
    fun refreshingAfterTheSeasonsFailedToLoadKeepsThem() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(type = "series", seasons = """{"season_number":1},{"season_number":2}""") }
        val vm = open(connect(server), type = "series")
        vm.openOptions()
        runCurrent()
        vm.toggleSeason(1)
        runCurrent()
        server.seasonsFail = true
        vm.chooseVersion("uhd")
        runCurrent()
        assertFalse(vm.uiState.value.canConfirmOptions)

        server.seasonsFail = false
        vm.refreshOptions()
        runCurrent()
        assertEquals("uhd", vm.uiState.value.draft?.version)
        assertEquals(listOf(1), vm.uiState.value.draft?.seasons)
        assertTrue(vm.uiState.value.canConfirmOptions)
    }

    @Test
    fun refreshingAfterTheSettingsFailedToOpenOpensThem() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(PENDING); mine = record("r1"); offer = SELECTION; editFails = true }
        val vm = open(connect(server))
        vm.openOptions()
        runCurrent()
        vm.editOptions("r1")
        runCurrent()
        assertNull(vm.uiState.value.draft)
        assertTrue(vm.uiState.value.failure != null)

        server.editFails = false
        vm.refreshOptions()
        runCurrent()
        assertEquals("r1", vm.uiState.value.draft?.editingId)

        // Closing after a failure starts over with the title.
        server.editFails = true
        vm.dismissOptions()
        vm.openOptions()
        runCurrent()
        vm.editOptions("r1")
        runCurrent()
        vm.dismissOptions()
        vm.openOptions()
        runCurrent()
        assertTrue(vm.uiState.value.draft != null)
        assertNull(vm.uiState.value.draft?.editingId)
    }

    // Round 2, finding 7
    @Test
    fun aSlowListDoesNotHoldThePagesActions() = runTest(timeout = 10.seconds) {
        val server = Server(selections = false).apply { post = HttpStatusCode.OK to record("r1", version = null, profile = "") }
        val vm = open(connect(server))
        server.title = title(PENDING)
        server.mineGate = CompletableDeferred()
        vm.submitRequest()
        runCurrent()
        assertFalse(vm.uiState.value.busy)
        server.post = HttpStatusCode.GatewayTimeout to "{}"
        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.busy)
        viewModels.clear()
        server.mineGate = null

        val selecting = Server().apply { mine = record("r1"); offer = SELECTION; post = HttpStatusCode.OK to record("r1", outcome = "cancelled") }
        val page = open(connect(selecting))
        page.openOptions()
        runCurrent()
        selecting.mineGate = CompletableDeferred()
        page.cancelSelection("r1")
        runCurrent()
        assertFalse(page.uiState.value.busy)
    }

    // Round 2, finding 8
    @Test
    fun aPageInTheBackStackFollowsItsTitle() = runTest(timeout = 10.seconds) {
        val server = Server(selections = false).apply { title = title(PENDING); mine = record("r1", profile = "") }
        val parts = connect(server, immediate = true)
        val page = open(parts)
        val mine = myRequests(parts)
        server.post = HttpStatusCode.OK to record("r1", profile = "", outcome = "cancelled")
        server.title = title()
        server.mine = ""
        mine.cancel(mine.uiState.value.requests.single())
        runCurrent()
        assertEquals(RequestPrimaryAction.Request, page.uiState.value.primaryAction)

        // One left on "not confirmed" recovers with the next read made anywhere.
        server.titleFails = true
        page.submitRequest()
        server.post = HttpStatusCode.GatewayTimeout to "{}"
        page.load()
        runCurrent()
        assertFalse(page.uiState.value.detail!!.request.requestable)
        server.titleFails = false
        parts.repository.detail("movie", 7)
        runCurrent()
        assertTrue(page.uiState.value.detail!!.request.requestable)
    }

    // Round 2, finding 9
    @Test
    fun aPrefetchBringsBackAWithheldCard() = runTest(timeout = 10.seconds) {
        val server = Server().apply { title = title(PENDING); mine = record("r1", profile = "") }
        val parts = connect(server)
        val hub = hub(parts)
        server.titleFails = true
        val mine = myRequests(parts)
        server.post = HttpStatusCode.OK to record("r1", profile = "", outcome = "cancelled")
        mine.cancel(mine.uiState.value.requests.single())
        runCurrent()
        assertTrue(hub.card().showsNothing())
        server.titleFails = false
        server.title = title()
        mine.refresh()
        runCurrent()
        assertTrue(hub.card().request.requestable)
    }

    // Round 2, finding 11
    @Test
    fun manyTitlesLaterASlowSearchStillGetsWhatChanged() = runTest(timeout = 10.seconds) {
        val server = Server()
        val parts = connect(server)
        val results = CompletableDeferred<Unit>()
        server.searchGate = results
        val hub = hub(parts)
        server.title = title("""{"requestable":false,"status":"queued"}""")
        parts.repository.detail("movie", 7)
        for (id in 1_000..1_300) parts.repository.detail("movie", id)
        results.complete(Unit)
        runCurrent()
        assertEquals("queued", hub.card().request.status)
    }

    private companion object {
        const val PENDING = """{"requestable":false,"status":"pending","request_id":"r1"}"""
        const val UHD = """{"version":"uhd","offer":"uhd-offer","options":[]}"""
        const val STANDARD = """{"version":"standard","offer":"standard-offer","options":[]}"""
        const val QUALITY =
            """[{"label":"Quality profile","key":"p","default":"slow","choices":[{"label":"Slow","value":"slow"},{"label":"Fast","value":"fast"}]}]"""
        const val SELECTION =
            """{"upgrade":true,"offer":"","options":[],"selections":[{"id":"r1","version":"uhd","status":"pending","requested_by_viewer":true,"can_cancel":true}]}"""

        fun title(request: String = """{"requestable":true}""", type: String = "movie", seasons: String = "") =
            """{"media_type":"$type","tmdb_id":7,"title":"Film","request":$request,"seasons":[$seasons]}"""

        fun record(
            id: String, version: String? = "uhd", profile: String = "p1", status: String = "pending", outcome: String = "active",
            created: String = "2026-12-01T00:00:00Z", updated: String = created,
            type: String = "movie", seasons: String = "",
        ) = """{"id":"$id","media_type":"$type","seasons":[$seasons],"tmdb_id":7,"title":"Film","status":"$status","outcome":"$outcome",""" +
            (version?.let { """"requested_version":"$it",""" } ?: "") +
            """"requested_by_profile_id":"$profile","options":[{"label":"Quality profile","value_label":"Slow"}],""" +
            """"created_at":"$created","updated_at":"$updated"}"""
    }
}
