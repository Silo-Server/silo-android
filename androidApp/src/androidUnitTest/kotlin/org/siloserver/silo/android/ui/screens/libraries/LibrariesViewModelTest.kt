package org.siloserver.silo.android.ui.screens.libraries

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.LibrarySectionItemsV2Api
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.repository.port.NoOpCatalogCachePort
import org.siloserver.silo.model.personal.UserLibrary
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LibrariesViewModelTest {
    @Test
    fun recommendedLatePinDoesNotPublish() = runTest {
        val fixture = DeferredLibrariesFixture(setOf("sections:1"))
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = fixture.viewModel()
        val store = ViewModelStore().also { it.put("libraries", viewModel) }
        try {
            fixture.awaitRequest("sections:1")
            val request = viewModel.onlyActiveRequest()
            fixture.owner = fixture.owner.copy(profileToken = "new")
            fixture.complete("sections:1", sectionsBody("stale"))
            request.join()
            assertEquals(emptyList(), viewModel.uiState.value.sections)
            assertEquals(false, viewModel.uiState.value.isLoadingSections)
        } finally { store.clear(); Dispatchers.resetMain(); fixture.close() }
    }

    @Test
    fun libraryListRecheckRecoversShortOrClearedListsAndKeepsThemOnlyOnTransientFailure() = runTest {
        val fixture = DeferredLibrariesFixture(
            deferredKeys = emptySet(),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        fixture.librariesBody = """
            {"items":[{"id":"1","name":"First","type":"movies","sort_order":0}],"page":{"has_more":false}}
        """.trimIndent()
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = fixture.viewModel(catalogCache = InMemoryLibraryCache())
        val store = ViewModelStore().also { it.put("libraries", viewModel) }
        try {
            fixture.awaitRequest("libraries")
            fixture.awaitRequest("sections:1")
            viewModel.uiState.first { !it.isLoadingLibraries && it.libraries.size == 1 }

            // The server now returns the full list: the re-check picks it up
            // and keeps the open library selected.
            fixture.librariesBody = null
            viewModel.refreshLibraryList()
            fixture.awaitRequest("libraries")
            val recovered = viewModel.uiState.first { !it.isLoadingLibraries && it.libraries.size == 2 }
            assertEquals(1, recovered.selectedLibraryId)

            // A failed re-check leaves the list on screen instead of an error.
            fixture.librariesStatus = HttpStatusCode.InternalServerError
            viewModel.refreshLibraryList()
            fixture.awaitRequest("libraries")
            val afterFailure = viewModel.uiState.first { !it.isLoadingLibraries }
            assertEquals(listOf(1, 2), afterFailure.libraries.map { it.id })
            assertEquals(null, afterFailure.librariesError)

            // Revoked access is not transient: the list clears.
            fixture.librariesStatus = HttpStatusCode.Forbidden
            viewModel.refreshLibraryList()
            fixture.awaitRequest("libraries")
            val afterForbidden = viewModel.uiState.first { !it.isLoadingLibraries }
            assertEquals(emptyList(), afterForbidden.libraries)

            // A transient failure next must not resurrect the pre-403 list
            // from the offline cache.
            fixture.librariesStatus = HttpStatusCode.ServiceUnavailable
            viewModel.refreshLibraryList()
            fixture.awaitRequest("libraries")
            assertEquals(emptyList(), viewModel.uiState.first { !it.isLoadingLibraries }.libraries)

            // Access returns: the list recovers and the cleared rows reload,
            // even though the selected library is unchanged.
            fixture.librariesStatus = HttpStatusCode.OK
            viewModel.refreshLibraryList()
            fixture.awaitRequest("libraries")
            fixture.awaitRequest("sections:1")
            assertEquals(1, viewModel.uiState.first { it.libraries.size == 2 }.selectedLibraryId)
        } finally {
            store.clear()
            Dispatchers.resetMain()
            fixture.close()
        }
    }

    @Test
    fun accessChangeReloadsSubtabsThatWereAlreadyLoaded() = runTest {
        val fixture = DeferredLibrariesFixture(deferredKeys = emptySet())
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = fixture.viewModel()
        val store = ViewModelStore().also { it.put("libraries", viewModel) }
        try {
            fixture.awaitRequest("libraries")
            fixture.awaitRequest("sections:1")
            viewModel.uiState.first { !it.isLoadingSections }
            viewModel.selectTab(LibrariesSubtab.Browse)
            fixture.awaitRequest("filters")
            fixture.awaitRequest("catalog:1:added_at:desc")
            viewModel.uiState.first { it.catalogItems.isNotEmpty() && it.availableFilters != null }
            viewModel.selectTab(LibrariesSubtab.Recommended)

            viewModel.refreshAfterAccessChange()
            fixture.awaitRequest("libraries")
            fixture.awaitRequest("sections:1")

            // Browse was loaded under the old policy: opening it again must
            // refetch its titles and facets instead of returning early (the
            // request never arrives without the fix, and runTest times out).
            viewModel.selectTab(LibrariesSubtab.Browse)
            fixture.awaitRequest("filters")
            fixture.awaitRequest("catalog:1:added_at:desc")
        } finally {
            store.clear()
            Dispatchers.resetMain()
            fixture.close()
        }
    }

    private suspend fun LibrariesViewModel.onlyActiveRequest(): Job = withTimeout(5_000) {
        while (true) {
            val activeRequests = viewModelScope.coroutineContext[Job]
                ?.children
                ?.filter { it.isActive }
                ?.toList()
                .orEmpty()
            when (activeRequests.size) {
                0 -> error("Expected an active Libraries request")
                1 -> return@withTimeout activeRequests.single()
                else -> delay(1)
            }
        }
        error("Unreachable")
    }

    /** A real library cache, so a failed read can fall back to the list it holds. */
    private class InMemoryLibraryCache : CatalogCachePort {
        @Volatile var libraries: List<UserLibrary>? = null
        override suspend fun cacheLibraries(libraries: List<UserLibrary>) { this.libraries = libraries }
        override suspend fun getCachedLibraries() = libraries
    }

    private class DeferredLibrariesFixture(
        private val deferredKeys: Set<String>,
        engineDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        var owner = AuthScopeSnapshot("s", "p", "https://example.invalid", "pin", identityGeneration = 1)
        /** Overrides the immediate two-library list; [librariesStatus] fails it instead. */
        @Volatile var librariesBody: String? = null
        @Volatile var librariesStatus: HttpStatusCode = HttpStatusCode.OK
        private val tokens = object : TokenManager by TokenManagerImpl() { override suspend fun snapshotCurrentScope() = owner }
        private val requests = Channel<String>(Channel.UNLIMITED)
        private val pendingRequests = mutableListOf<String>()
        private val responses = deferredKeys.associateWith { CompletableDeferred<String>() }
        private val client = HttpClient(
            MockEngine(MockEngineConfig().apply {
                dispatcher = engineDispatcher
                addHandler { request ->
                    val key = when (request.url.encodedPath) {
                        "/api/v2/user/libraries" -> "libraries"
                        "/api/v2/catalog/filters" -> "filters"
                        "/api/v2/catalog" -> {
                            fun field(name: String): String? = request.url.parameters[name]
                            // The header's one-title size read, not a page of the grid or a shelf.
                            val isCountProbe = field("limit") == "1" && field("sort") == null && field("skip_total") != "true"
                            if (isCountProbe) {
                                requests.send("count:${field("library_id")}:${field("type")}")
                                return@addHandler respondJson(catalogBody("count"))
                            }
                            val rawSort = field("sort")
                            val sort = rawSort?.removePrefix("-")
                            val order = field("order") ?: if (rawSort?.startsWith("-") == true) "desc" else "asc"
                            "catalog:${field("library_id")}:$sort:$order"
                        }
                        else -> {
                            val segments = request.url.encodedPath.split('/')
                            val family = segments.last()
                            "$family:${segments[4]}"
                        }
                    }
                    requests.send(key)
                    val body = responses[key]?.await() ?: immediateBody(key)
                    val status = if (key == "libraries") librariesStatus else HttpStatusCode.OK
                    if (status != HttpStatusCode.OK) {
                        respond(content = "", status = status)
                    } else {
                        respondJson(body)
                    }
                }
            }),
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }

        fun viewModel(catalogCache: CatalogCachePort = NoOpCatalogCachePort) = LibrariesViewModel(
            personalDataRepository = PersonalDataRepository(PersonalDataApi(client), catalogCache = catalogCache),
            sectionRepository = SectionRepository(SectionApi(client, sectionItems = LibrarySectionItemsV2Api(client, tokens, ApiV2Gate.Unrestricted))),
            catalogRepository = CatalogRepository(CatalogApi(client)),
        )

        suspend fun awaitRequest(expected: String) {
            val pendingIndex = pendingRequests.indexOf(expected)
            if (pendingIndex >= 0) {
                pendingRequests.removeAt(pendingIndex)
                return
            }
            while (true) {
                val actual = requests.receive()
                if (actual == expected) return
                pendingRequests += actual
            }
        }

        fun complete(key: String, body: String) {
            checkNotNull(responses[key]) { "No deferred response for $key" }.complete(body)
        }

        fun close() {
            client.close()
        }

        private fun immediateBody(key: String): String = when {
            key == "libraries" -> librariesBody ?: """
                {"items":[
                  {"id":"1","name":"First","type":"movies","sort_order":0},
                  {"id":"2","name":"Second","type":"movies","sort_order":1}
                ],"page":{"has_more":false}}
            """.trimIndent()
            key == "filters" -> EMPTY_FILTERS
            key.startsWith("sections:") -> """{"sections":[]}"""
            key.startsWith("catalog:") -> catalogBody("immediate")
            else -> error("Unexpected request key $key")
        }

        private fun MockRequestHandleScope.respondJson(body: String) = respond(
            content = body,
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }

    companion object {
        private fun sectionsBody(id: String) = """
            {
              "sections":[{
                "id":"$id",
                "section_type":"recently_added",
                "title":"$id",
                "items":[{"content_id":"$id-item","type":"movie","title":"$id"}]
              }]
            }
        """.trimIndent()

        private fun catalogBody(id: String) = """
            {
              "total":1,
              "total_exact":true,
              "window_cursor":"window",
              "page":{"has_more":false},
              "items":[{"content_id":"$id","type":"movie","title":"$id"}]
            }
        """.trimIndent()

        private const val EMPTY_FILTERS =
            """{"genres":[],"studios":[],"networks":[],"countries":[],""" +
                """"original_languages":[],"content_ratings":[],"authors":[],"narrators":[],"series":[]}"""
    }
}
