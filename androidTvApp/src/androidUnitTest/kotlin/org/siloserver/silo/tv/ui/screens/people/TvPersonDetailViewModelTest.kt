package org.siloserver.silo.tv.ui.screens.people

import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.network.api.DefaultRequestsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.model.feature.RequestsFeatureStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TvPersonDetailViewModelTest {
    // Filter titles are catalog strings; read their English through a Robolectric context.
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun loadMoreAppendsSecondPageUsingTheServerCursor() = runPersonTest {
        val queries = mutableListOf<Map<String, String?>>()
        val viewModel = createViewModel(queries)
        awaitState(viewModel) { !it.isLoading && !it.isLoadingItems && it.items.size == 59 }

        viewModel.loadMoreIfNeeded()
        awaitState(viewModel) { !it.isLoadingItems && it.items.size == 60 }

        val ids = viewModel.uiState.value.items.map { it.contentId }
        assertFalse("ebook-hidden" in ids)
        assertTrue("audiobook-1" in ids)
        assertEquals("movie-59", ids.last())
        assertEquals(120, viewModel.uiState.value.totalItems)
        assertTrue(viewModel.uiState.value.hasMore)
        assertEquals("snap-1", queries.last()["cursor"])
    }

    @Test
    fun filterChangeResetsItemsAndCursor() = runPersonTest {
        val queries = mutableListOf<Map<String, String?>>()
        val viewModel = createViewModel(queries)
        awaitState(viewModel) { !it.isLoading && !it.isLoadingItems && it.items.size == 59 }

        viewModel.loadMoreIfNeeded()
        awaitState(viewModel) { !it.isLoadingItems && it.items.size == 60 }
        viewModel.applyFilter(TvPersonMediaFilter.Audiobooks)
        awaitState(viewModel) {
            !it.isLoadingItems &&
                it.selectedFilter == TvPersonMediaFilter.Audiobooks &&
                it.items.map { item -> item.contentId } == listOf("audiobook-filtered")
        }

        assertEquals("audiobook", queries.last()["type"])
        assertFalse("cursor" in queries.last().keys)
    }

    @Test
    fun tvFiltersExcludeReadingSurface() = runPersonTest {
        val viewModel = createViewModel()
        awaitState(viewModel) { !it.isLoading && !it.isLoadingItems }

        assertEquals(
            listOf("All", "Movies", "Series", "Audiobooks", "Music"),
            viewModel.uiState.value.availableFilters.map { context.getString(it.title) },
        )
        assertFalse(viewModel.uiState.value.availableFilters.any { context.getString(it.title) == "Reading" })
    }

    @Test
    fun audiobookPreferenceHidesFilterAndAllResults() = runPersonTest {
        val viewModel = TvPersonDetailViewModel(
            catalogRepository = repositoryFor(mutableListOf()),
            personId = 7,
            showAudiobooksProvider = { false },
        ).also { createdViewModels += it }
        awaitState(viewModel) { !it.isLoading && !it.isLoadingItems && it.items.isNotEmpty() }

        assertFalse(viewModel.uiState.value.availableFilters.contains(TvPersonMediaFilter.Audiobooks))
        assertFalse(viewModel.uiState.value.items.any { it.type == "audiobook" })
    }

    @Test
    fun openingAPageAsksForTheRequestsStatusNoMoreThanTheStoreDid() = runPersonTest {
        var statusReads = 0
        val client = HttpClient(
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/v2/requests/status" -> {
                        synchronized(this@TvPersonDetailViewModelTest) { statusReads++ }
                        respondJson("""{"requests_enabled":true,"allowed":true,"state":"available"}""")
                    }
                    "/api/v2/capabilities/person-missing-titles" ->
                        respondJson("""{"revision":"r1","state":"available","allowed":true}""")
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        val requests = RequestsRepository(DefaultRequestsApi(client, ApiV2Gate.Unrestricted))
        val feature = RequestsFeatureStore(requests)
        // The shell already knows the status when the page opens.
        feature.refresh()
        val viewModel = TvPersonDetailViewModel(
            repositoryFor(mutableListOf()),
            personId = 7,
            requestsRepository = requests,
            requestsFeature = feature,
        ).also { createdViewModels += it }
        awaitState(viewModel) { !it.isLoading && !it.isLoadingItems }
        withContext(Dispatchers.IO) {
            withTimeout(30_000) { while (viewModel.missingState.value.capability == null) delay(10) }
        }
        assertEquals(1, statusReads)
    }

    @Test
    fun retryAfterAFailedFirstLoadAsksForTheNotInLibraryCapabilityAgain() = runPersonTest {
        // Offline on open: the person and the capability probe both fail.
        var capabilityProbes = 0
        val client = HttpClient(
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/v2/capabilities/person-missing-titles" -> {
                        val probe = synchronized(this@TvPersonDetailViewModelTest) { ++capabilityProbes }
                        if (probe == 1) {
                            respond("", HttpStatusCode.ServiceUnavailable)
                        } else {
                            respondJson("""{"revision":"r1","state":"available","allowed":true}""")
                        }
                    }
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        val viewModel = TvPersonDetailViewModel(
            repositoryFor(mutableListOf(), failFirstPerson = true),
            personId = 7,
            requestsRepository = RequestsRepository(DefaultRequestsApi(client, ApiV2Gate.Unrestricted)),
        ).also { createdViewModels += it }
        awaitState(viewModel) { !it.isLoading && it.error != null }
        withContext(Dispatchers.IO) { withTimeout(30_000) { while (capabilityProbes < 1) delay(10) } }

        // Retry until the page has the capability: a retry pressed while the
        // first probe is still out shares it, and only a later one asks again.
        var retries = 0
        while (viewModel.missingState.value.capability == null) {
            check(++retries <= 100) { "Retry never asked for the capability again" }
            viewModel.reload()
            withContext(Dispatchers.IO) { repeat(20) { if (viewModel.missingState.value.capability == null) delay(10) } }
        }
        awaitState(viewModel) { !it.isLoading && it.person != null }
        assertTrue(capabilityProbes >= 2)
    }

    private val createdViewModels = mutableListOf<androidx.lifecycle.ViewModel>()

    private fun createViewModel(
        queries: MutableList<Map<String, String?>> = mutableListOf(),
    ): TvPersonDetailViewModel =
        TvPersonDetailViewModel(repositoryFor(queries), personId = 7)
            .also { createdViewModels += it }

    private fun runPersonTest(block: suspend () -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            // Cancel viewModelScope coroutines BEFORE resetting Main: they
            // dispatch on Dispatchers.Main, and one still alive when a later
            // test calls setMain throws IllegalStateException from
            // TestMainDispatcher — the CI-only flake on this class.
            createdViewModels.forEach { it.viewModelScope.cancel() }
            createdViewModels.clear()
            Dispatchers.resetMain()
        }
    }

    private suspend fun awaitState(
        viewModel: TvPersonDetailViewModel,
        predicate: (TvPersonDetailUiState) -> Boolean,
    ) {
        withContext(Dispatchers.IO) {
            withTimeout(30_000) {
                while (!predicate(viewModel.uiState.value)) {
                    delay(10)
                }
            }
        }
    }

    private fun repositoryFor(
        queries: MutableList<Map<String, String?>>,
        /** The first person read fails, as offline. */
        failFirstPerson: Boolean = false,
    ): CatalogRepository {
        var personReads = 0
        val client = HttpClient(
            MockEngine { request ->
                queries += request.url.parameters.names().associateWith { request.url.parameters[it] }
                when (request.url.encodedPath) {
                    "/api/v2/catalog/people/7" -> {
                        val read = synchronized(queries) { ++personReads }
                        if (failFirstPerson && read == 1) {
                            respond("", HttpStatusCode.ServiceUnavailable)
                        } else {
                            respondJson("""{"id":"7","name":"Person","birth_date":"1972-06-16"}""")
                        }
                    }
                    "/api/v2/catalog" -> {
                        val body = when (request.url.parameters["type"]) {
                            "audiobook" -> catalogBody(
                                total = 1,
                                hasMore = false,
                                snapshot = "snap-audio",
                                items = listOf(item("audiobook-filtered", "Audiobook Filtered", "audiobook")),
                            )
                            "music" -> catalogBody(
                                total = 1,
                                hasMore = false,
                                snapshot = "snap-music",
                                items = listOf(item("music-1", "Music 1", "music")),
                            )
                            "movie" -> catalogBody(
                                total = 1,
                                hasMore = false,
                                snapshot = "snap-movie",
                                items = listOf(item("movie-filtered", "Movie Filtered", "movie")),
                            )
                            "series" -> catalogBody(
                                total = 1,
                                hasMore = false,
                                snapshot = "snap-series",
                                items = listOf(item("series-1", "Series 1", "series")),
                            )
                            else -> {
                                if (request.url.parameters["cursor"] == "snap-1") {
                                    catalogBody(
                                        total = 120,
                                        hasMore = true,
                                        snapshot = "snap-2",
                                        items = listOf(item("movie-59", "Movie 59", "movie")),
                                    )
                                } else {
                                    catalogBody(
                                        total = 120,
                                        hasMore = true,
                                        snapshot = "snap-1",
                                        items = (1..58).map { item("movie-$it", "Movie $it", "movie") } +
                                            item("ebook-hidden", "Hidden Ebook", "ebook") +
                                            item("audiobook-1", "Audiobook 1", "audiobook"),
                                    )
                                }
                            }
                        }
                        respondJson(body)
                    }
                    else -> error("Unexpected path ${request.url.encodedPath}")
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
        return CatalogRepository(CatalogApi(client))
    }

    private fun MockRequestHandleScope.respondJson(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private fun catalogBody(
        total: Int,
        hasMore: Boolean,
        snapshot: String,
        items: List<String>,
    ): String = """
        {
          "total": $total,
          "total_exact": true,
          "window_cursor": "window",
          "page": {"has_more": $hasMore${if (hasMore) """, "next_cursor": "$snapshot"""" else ""}},
          "items": [${items.joinToString(",")}]
        }
    """.trimIndent()

    private fun item(id: String, title: String, type: String): String =
        """{"content_id":"$id","title":"$title","type":"$type"}"""
}
