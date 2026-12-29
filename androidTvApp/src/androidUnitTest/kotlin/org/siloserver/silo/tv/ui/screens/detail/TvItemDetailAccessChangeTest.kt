package org.siloserver.silo.tv.ui.screens.detail

import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.PersonalWriteHandle
import org.siloserver.silo.repository.port.PersonalWrite
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.AuthScopeSnapshot
import kotlinx.coroutines.test.runCurrent
import androidx.lifecycle.viewModelScope
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultMetadataAiApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.SettingsV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.MetadataAiRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An access change refreshes an open TV detail page. A refusal replaces the
 * page with the error, and neither the durable cached copy nor an answer from
 * before the change may bring the refused title back. The same goes for a book
 * that has nothing left to play, and a page keeps the audiobook that is open.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvItemDetailAccessChangeTest {

    @Test
    fun `an access change on a still refused title does not repaint its cached detail`() = runDetailTest {
        var available = true
        val viewModel = createViewModel(
            available = { available },
            cached = ItemDetail(contentId = CONTENT_ID, type = "movie", title = "Cached"),
        )
        viewModel.loadAll()
        advanceUntilIdle()

        available = false
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        // A second, unrelated access change runs the full load, which paints
        // the durable cached copy before the live request is refused again.
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.detail)
        assertTrue(viewModel.uiState.value.error != null)
    }

    @Test
    fun `an older quiet refresh does not restore a title an access change refused`() = runDetailTest {
        var available = true
        val returnResponse = CompletableDeferred<Unit>()
        val viewModel = createViewModel(available = { available }, holdFirst = returnResponse, holdRequest = 2)
        viewModel.loadAll()
        advanceUntilIdle()
        // A return refresh answered under the old policy but held back.
        viewModel.refreshOnReturn()
        advanceUntilIdle()

        available = false
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        returnResponse.complete(Unit)
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.detail)
        assertTrue(viewModel.uiState.value.error != null)
    }

    @Test
    fun `a book whose last audiobook is out of reach leaves the page as on a first load`() = runDetailTest {
        var editions = edition("audio-1")
        val viewModel = createViewModel(available = { true }, bookEditions = { editions })
        viewModel.loadAll()
        advanceUntilIdle()
        assertEquals("audio-1", viewModel.uiState.value.detail?.contentId)

        editions = """{"content_id":"ebook-1","format":"ebook","files":[{"file_id":"9","container":"epub"}]}"""
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.detail)
        assertTrue(viewModel.uiState.value.error != null)
    }

    @Test
    fun `an audiobook without files has no Play and is not what the page opens on`() = runDetailTest {
        var editions = edition("audio-1", files = "") + "," + edition("audio-2")
        val viewModel = createViewModel(available = { true }, bookEditions = { editions })
        viewModel.loadAll()
        advanceUntilIdle()
        assertEquals("audio-2" to true, viewModel.uiState.value.run { detail?.contentId to hasAudiobookToPlay })

        editions = edition("audio-1", files = "")
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        assertEquals("audio-1" to false, viewModel.uiState.value.run { detail?.contentId to hasAudiobookToPlay })
    }

    @Test
    fun `a selected audiobook that loses its files makes way for one that plays`() = runDetailTest {
        var editions = edition("audio-1") + "," + edition("audio-2")
        val viewModel = createViewModel(available = { true }, bookEditions = { editions })
        viewModel.loadAll()
        advanceUntilIdle()
        viewModel.onSelectEdition("audio-2")

        editions = edition("audio-1") + "," + edition("audio-2", files = "")
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        assertEquals("audio-1", viewModel.uiState.value.detail?.contentId)

        // Someone can still look at the other one, and keeps it through the next refresh.
        viewModel.onSelectEdition("audio-2")
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        assertEquals("audio-2", viewModel.uiState.value.detail?.contentId)
    }

    @Test
    fun `a Finished that fails takes back its own audiobook and leaves the open one`() = runDetailTest {
        val answer = CompletableDeferred<Unit>()
        val marked = mutableListOf<String>()
        val viewModel = createViewModel(
            available = { true },
            bookEditions = { edition("audio-1", position = 250) + "," + edition("audio-2") },
            // Every other answer is a 404, which fails the mark.
            onWatchedWrite = { marked += it; answer.await() },
        )
        viewModel.loadAll()
        advanceUntilIdle()

        viewModel.onToggleWatched()
        runCurrent()
        assertEquals("audio-1" to true, viewModel.uiState.value.run { detail?.contentId to isWatched })
        viewModel.onSelectEdition("audio-2")
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals("audio-2" to false, viewModel.uiState.value.run { detail?.contentId to isWatched })

        viewModel.onSelectEdition("audio-1")
        runCurrent()
        assertEquals(250.0 to false, viewModel.uiState.value.run { detail?.userData?.positionSeconds to isWatched })
        assertEquals(listOf("/api/v2/watched/audio-1"), marked)
    }

    // ------------------------------------------------------------------

    private val createdViewModels = mutableListOf<androidx.lifecycle.ViewModel>()

    private fun runDetailTest(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            // Cancel viewModelScope work and let the cancellations finish
            // while Main is still the test dispatcher.
            createdViewModels.forEach { it.viewModelScope.cancel() }
            createdViewModels.clear()
            advanceUntilIdle()
            Dispatchers.resetMain()
        }
    }

    /**
     * With [holdFirst], detail request number [holdRequest] reads [available]
     * when it arrives but answers only once [holdFirst] completes.
     */
    private fun TestScope.createViewModel(
        available: () -> Boolean,
        cached: ItemDetail? = null,
        holdFirst: CompletableDeferred<Unit>? = null,
        holdRequest: Int = 1,
        /** The page is a book with these editions, as JSON. */
        bookEditions: (() -> String)? = null,
        /** Hears the path of each watched write before it fails. */
        onWatchedWrite: suspend (String) -> Unit = {},
    ): TvItemDetailViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var detailRequests = 0
        val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val isDetail = request.url.encodedPath == "/api/v2/catalog/items/$CONTENT_ID"
                        val allowed = isDetail && available()
                        if (isDetail && ++detailRequests == holdRequest) holdFirst?.await()
                        if (request.url.encodedPath.startsWith("/api/v2/watched/")) onWatchedWrite(request.url.encodedPath)
                        when {
                            !isDetail -> respond(
                                """{"type":"about:blank","title":"not_found","status":404,"detail":"not found"}""",
                                HttpStatusCode.NotFound,
                                PROBLEM_HEADERS,
                            )
                            allowed && bookEditions != null -> respond(
                                """{"content_id":"$CONTENT_ID","type":"book","title":"Book","cast":[],"crew":[],"versions":[],"subtitles":[],""" +
                                    """"book":{"formats":["audiobook","ebook"],"editions":[${bookEditions()}]}}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                            allowed -> respond(
                                """{"content_id":"$CONTENT_ID","type":"movie","title":"Movie","cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                            else -> respond(
                                """{"type":"about:blank","title":"not_found","status":404,"detail":"Item not found"}""",
                                HttpStatusCode.NotFound,
                                PROBLEM_HEADERS,
                            )
                        }
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }
        val scope = AuthScopeSnapshot("server", "profile", "https://silo.example", null)
        val tokenManager = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = scope
        }
        val userItemState = object : UserItemStatePort by NoOpUserItemStatePort {
            override suspend fun beginPersonalWrite(command: PersonalWrite) = PersonalWriteHandle(1L, scope, command)
        }
        return TvItemDetailViewModel(
            catalogRepository = CatalogRepository(
                CatalogApi(client),
                catalogCache = object : CatalogCachePort {
                    override suspend fun getCachedItemDetail(contentId: String): ItemDetail? = cached
                },
                requestDispatcher = dispatcher,
            ),
            personalDataRepository = PersonalDataRepository(PersonalDataApi(client, tokenManager = tokenManager), userItemStatePort = userItemState),
            playerSettingsStore = FakePlayerSettingsStore(),
            profileRepository = ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokenManager),
            profileSettings = ProfileSettingsController(
                SettingsRepository(SettingsApi(SettingsV2Api(client, tokenManager, ApiV2Gate.Unrestricted))),
            ),
            metadataAiRepository = MetadataAiRepository(DefaultMetadataAiApi(client, gate = ApiV2Gate.Unrestricted)),
            contentId = CONTENT_ID,
            tokenManager = tokenManager,
            identityTransitions = DefaultIdentityTransitionBarrier(),
        ).also { createdViewModels += it }
    }

    private fun edition(id: String, files: String = """{"file_id":"3","container":"mp3"}""", position: Int = 0) =
        """{"content_id":"$id","format":"audiobook","duration_seconds":1000,"position_seconds":$position,"files":[$files]}"""

    private companion object {
        const val CONTENT_ID = "movie-1"
        val PROBLEM_HEADERS = headersOf(HttpHeaders.ContentType, "application/problem+json")
    }
}
