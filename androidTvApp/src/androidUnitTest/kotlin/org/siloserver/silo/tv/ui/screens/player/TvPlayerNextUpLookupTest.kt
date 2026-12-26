package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import androidx.lifecycle.ViewModelStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodesResponse
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonsResponse
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.repository.ArtworkSurface
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.tv.testing.stateForTest
import org.siloserver.silo.tv.testing.testTvPlayerViewModel

/** What the player knows about a next item it does not have. Up Next only calls a title finished when it is. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvPlayerNextUpLookupTest {
    private val dispatcher = StandardTestDispatcher()
    private val server = FakeServer()
    private val cache = FakeCatalogCache()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aSpecialIsNotTheEndOfTheSeries() = player { viewModel ->
        // The server leaves season_number out for season zero.
        viewModel.playing { copy(contentType = "episode", seasonNumber = null, episodeNumber = 3) }
        viewModel.lookUp()
        assertNotEquals(TvNextUpLookup.NothingNext, viewModel.uiState.value.nextUpLookup)

        viewModel.playing { copy(contentType = "movie", seriesId = null, seasonNumber = null, episodeNumber = null) }
        viewModel.lookUp()
        assertEquals(TvNextUpLookup.NothingNext, viewModel.uiState.value.nextUpLookup)
    }

    @Test
    fun aCachedSeasonListDoesNotProveTheEndOfTheSeries() = player { viewModel ->
        cache.seasons = listOf(season(1))
        cache.episodes = mapOf(1 to listOf(episode(1, 1)))
        viewModel.playing { copy(contentType = "episode", seasonNumber = 1, episodeNumber = 1) }

        server.down = true
        viewModel.lookUp()
        assertEquals(TvNextUpLookup.Failed, viewModel.uiState.value.nextUpLookup)

        // Back by the end, the server names the season the cache did not have.
        server.down = false
        server.answers["/api/v2/catalog/series/show/seasons/1/episodes"] = """{"items":[${episodeJson(1, 1)}]}"""
        server.answers["/api/v2/catalog/series/show/seasons"] = """{"items":[${seasonJson(1)},${seasonJson(2)}]}"""
        server.answers["/api/v2/catalog/series/show/seasons/2/episodes"] = """{"items":[${episodeJson(2, 1)}]}"""
        viewModel.onApproachingEnd(videoEnded = true)
        settle()
        assertEquals("s2e1", viewModel.uiState.value.nextEpisode?.contentId)
    }

    @Test
    fun aCachedNextEpisodeIsStillOffered() = player { viewModel ->
        cache.episodes = mapOf(1 to listOf(episode(1, 1), episode(1, 2)))
        server.down = true
        viewModel.playing { copy(contentType = "episode", seasonNumber = 1, episodeNumber = 1) }
        viewModel.lookUp()
        assertEquals("s1e2", viewModel.uiState.value.nextEpisode?.contentId)
    }

    @Test
    fun aFailedShuffleReadIsNotTheEndOfTheShuffle() = player(shuffleId = "sh1") { viewModel ->
        viewModel.playing { copy(contentType = "movie") }
        server.down = true
        viewModel.lookUp()
        viewModel.onApproachingEnd()
        settle()
        assertEquals(TvNextUpLookup.Failed, viewModel.uiState.value.nextUpLookup)

        // The end asks once more, and here the server says that nothing else can play.
        server.down = false
        server.statuses[SHUFFLE] = HttpStatusCode.Conflict
        viewModel.onApproachingEnd(videoEnded = true)
        settle()
        assertEquals(TvNextUpLookup.NothingNext, viewModel.uiState.value.nextUpLookup)
        assertNull(viewModel.uiState.value.nextEpisode)
    }

    @Test
    fun aReplacedShuffleReadSaysNothing() = player(shuffleId = "sh1") { viewModel ->
        viewModel.playing { copy(contentType = "movie") }
        val first = CompletableDeferred<Unit>().also { server.gates += it }
        val second = CompletableDeferred<Unit>().also { server.gates += it }
        server.statuses[SHUFFLE] = HttpStatusCode.ServiceUnavailable
        viewModel.lookUp()
        viewModel.onApproachingEnd(videoEnded = true)
        settle()

        first.complete(Unit)
        settle()
        assertEquals(TvNextUpLookup.Loading, viewModel.uiState.value.nextUpLookup)

        server.statuses.clear()
        server.answers[SHUFFLE] = SHUFFLE_JSON
        second.complete(Unit)
        settle()
        assertEquals("mv-2", viewModel.uiState.value.nextEpisode?.contentId)
    }

    private fun player(shuffleId: String? = null, test: suspend TestScope.(TvPlayerViewModel) -> Unit) = runTest(dispatcher) {
        val args = TvPlayerLaunchArgs(contentId = "s1e1", shuffleId = shuffleId)
        val viewModel = testTvPlayerViewModel(backgroundScope, server.client, args, cache)
        val store = ViewModelStore().also { it.put("player", viewModel) }
        try {
            test(viewModel)
        } finally {
            store.clear()
        }
    }

    private fun TestScope.settle() = runCurrent()

    /** Puts an item on screen without starting playback. */
    private fun TvPlayerViewModel.playing(item: TvPlayerViewModel.UiState.() -> TvPlayerViewModel.UiState) = stateForTest.update {
        it.copy(isLoading = false, contentId = "s1e1", seriesId = "show", seriesTitle = "Show").item()
    }

    /** The lookup every start makes once its item is ready. */
    private fun TvPlayerViewModel.lookUp() {
        TvPlayerViewModel::class.java.getDeclaredMethod("resolveNextEpisode").also { it.isAccessible = true }.invoke(this)
        dispatcher.scheduler.runCurrent()
    }

    private inner class FakeServer {
        var down = false
        val answers = mutableMapOf<String, String>()
        val statuses = mutableMapOf<String, HttpStatusCode>()
        /** Holds back the shuffle reads, in the order they were sent. */
        val gates = ArrayDeque<CompletableDeferred<Unit>>()

        val client = HttpClient(MockEngine) {
            engine {
                dispatcher = this@TvPlayerNextUpLookupTest.dispatcher
                addHandler { request ->
                    val path = request.url.encodedPath
                    if (path == SHUFFLE) gates.removeFirstOrNull()?.await()
                    val status = when {
                        down -> HttpStatusCode.ServiceUnavailable
                        path in statuses -> statuses.getValue(path)
                        path in answers -> HttpStatusCode.OK
                        else -> HttpStatusCode.NotFound
                    }
                    if (status.isSuccess()) {
                        respond(answers.getValue(path), status, headersOf(HttpHeaders.ContentType, "application/json"))
                    } else {
                        respond(
                            """{"type":"https://siloserver.org/docs/api/v2/problems/x","title":"T","status":${status.value},"detail":"d"}""",
                            status,
                            headersOf(HttpHeaders.ContentType, "application/problem+json"),
                        )
                    }
                }
            }
            install(ContentNegotiation) { json(SiloJson) }
        }
    }

    private class FakeCatalogCache : CatalogCachePort {
        var seasons: List<Season>? = null
        var episodes: Map<Int, List<EpisodeListItem>> = emptyMap()

        override suspend fun getCachedSeasons(seriesId: String) = seasons?.let(::SeasonsResponse)
        override suspend fun getCachedEpisodes(seriesId: String, seasonNumber: Int, surface: ArtworkSurface) =
            episodes[seasonNumber]?.let(::EpisodesResponse)
    }

    private companion object {
        const val SHUFFLE = "/api/v2/shuffles/sh1"
        const val SHUFFLE_JSON = """{"id":"sh1","scope":{"kind":"library","id":"1","title":"Films"},""" +
            """"current":{"content_id":"s1e1","type":"movie","title":"One"},""" +
            """"next":{"content_id":"mv-2","type":"movie","title":"Two"},""" +
            """"created_at":"2026-10-05T10:00:00.000Z","updated_at":"2026-10-05T10:00:00.000Z"}"""

        fun season(number: Int) = Season(contentId = "s$number", seasonNumber = number)
        fun episode(season: Int, number: Int) =
            EpisodeListItem(contentId = "s${season}e$number", seasonNumber = season, episodeNumber = number)
        fun seasonJson(number: Int) = """{"content_id":"s$number","season_number":$number}"""
        fun episodeJson(season: Int, number: Int) =
            """{"content_id":"s${season}e$number","season_number":$season,"episode_number":$number}"""
    }
}
