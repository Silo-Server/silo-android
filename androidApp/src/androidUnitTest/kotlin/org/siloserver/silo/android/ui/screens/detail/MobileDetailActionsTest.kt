package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.download.DownloadQuality
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.siloserver.silo.model.download.DownloadRequest
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.android.ui.screens.book.bookPageEditions
import org.siloserver.silo.android.ui.screens.downloads.DownloadsPageFixture
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import android.app.Application
import org.siloserver.silo.model.book.bookPage
import androidx.lifecycle.SavedStateHandle
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.download.DownloadsListResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.repository.port.CatalogCachePort
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.PersonalWrite
import org.siloserver.silo.repository.port.PersonalWriteHandle
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.book.BookDetail
import org.siloserver.silo.model.book.BookEdition
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.network.api.DownloadsApi
import org.siloserver.silo.network.api.EbookReaderApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.RecommendationApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.EbookReaderRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.RecommendationRepository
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import sun.misc.Unsafe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MobileDetailActionsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aSecondEpisodeChangeWaitsForTheFirstSoAFailureRestoresTheResumePoint() = runItemDetailTest {
        val answer = CompletableDeferred<Unit>()
        val failure = ApiResult.Error(503, "unavailable", "Unavailable")
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ answer.await(); failure }, { failure }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository)
        val resume = LeafItemUserData(played = false, isInProgress = true, positionSeconds = 600.0)
        viewModel.seedSeriesDetail(listOf(EpisodeListItem("season-1-episode-1", 1, 1, userData = resume)))

        viewModel.setEpisodeWatched("season-1-episode-1", true)
        runCurrent()
        viewModel.setEpisodeWatched("season-1-episode-1", false)
        runCurrent()
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals(resume, viewModel.uiState.value.episodes.single().userData)
        assertEquals(listOf(true), repository.watchedCalls)
    }

    @Test
    fun failedSeasonWatchedKeepsEpisodesMarkedWhileItWasPending() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf(
                {
                    delay(100)
                    ApiResult.Error(500, "failed", "season failed")
                },
                { ApiResult.Success(Unit) },
            ),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository, recordingCatalogRepository(mutableListOf()))
        viewModel.seedSeriesDetail(
            seasonOneEpisodes = listOf(
                EpisodeListItem(contentId = "s1e1", seasonNumber = 1, episodeNumber = 1),
                EpisodeListItem(
                    contentId = "s1e2",
                    seasonNumber = 1,
                    episodeNumber = 2,
                    userData = LeafItemUserData(played = true),
                ),
            ),
        )
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[0], true)
        runCurrent()
        viewModel.setEpisodeWatched("s1e2", false)
        advanceUntilIdle()

        assertEquals(listOf("/api/v2/watched/season-1", "/api/v2/watched/s1e2"), repository.watchedPaths)
        val state = viewModel.uiState.value
        assertFalse(state.seasons[0].userData?.played == true)
        val played = state.episodes.associate { it.contentId to (it.userData?.played == true) }
        // E1 reverts with the failed season write; E2 keeps its own successful change.
        assertEquals(mapOf("s1e1" to false, "s1e2" to false), played)
    }

    @Test
    fun selectingSeriesEpisodeImmediatelyResetsItsPlaybackOverrides() = runItemDetailTest {
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = pendingCatalogRepository(),
        )
        viewModel.seedSeriesDetail()

        viewModel.selectVersion(1)
        viewModel.selectAudioTrack(2)
        viewModel.selectSubtitle(3)
        viewModel.selectSeriesEpisode("season-1-episode-1")
        // uiState is a derived flow; let it observe the synchronous reset.
        runCurrent()

        val state = viewModel.uiState.value
        assertEquals("season-1-episode-1", state.selectedEpisodeContentId)
        assertEquals(null, state.selectedEpisodeDetail)
        assertTrue(state.isLoadingSelectedEpisodeDetail)
        assertEquals(0, state.selectedVersionIndex)
        assertEquals(0, state.selectedAudioIndex)
        assertEquals(-1, state.selectedSubtitleIndex)
        assertFalse(state.hasExplicitVersionSelection)
        assertFalse(state.hasExplicitAudioSelection)
        assertFalse(state.hasExplicitSubtitleSelection)
    }

    @Test
    fun accessChangeOnAStillRefusedTitleDoesNotRepaintItsCachedDetail() = runItemDetailTest {
        var available = true
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = switchableCatalogRepository(
                available = { available },
                cached = ItemDetail(contentId = "movie-1", type = "movie", title = "Cached"),
            ),
            contentId = "movie-1",
        )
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
    fun anOlderQuietRefreshDoesNotRestoreATitleAnAccessChangeRefused() = runItemDetailTest {
        var available = true
        val returnResponse = CompletableDeferred<Unit>()
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = switchableCatalogRepository(
                available = { available },
                holdFirst = returnResponse,
                holdRequest = 2,
            ),
            contentId = "movie-1",
        )
        advanceUntilIdle()
        // Back from the player: this read is answered under the old policy but held back.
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

    /** [unsafeInstance]'s downloader fails when it is asked to start anything. */
    @Test
    fun aBookIsNeverDownloadedAndAnEditionThatIsGoneIsNotReplaced() = runItemDetailTest {
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf(), engineDispatcher = StandardTestDispatcher(testScheduler)),
        )
        val book = book(listOf(BookEdition(contentId = "edition-1", format = "audiobook")))
        viewModel.seed(ItemDetailUiState(isLoading = false, detail = book))
        val messages = mutableListOf<UiText>()
        backgroundScope.launch { viewModel.downloadFailureMessages.collect { messages += it } }
        runCurrent()

        viewModel.onDownloadTapped(FileVersion(fileId = 1), "Book")
        viewModel.onDownloadTapped(
            FileVersion(fileId = 2),
            "Book",
            episode = ItemDetail(contentId = "edition-2", type = "audiobook", title = "Book"),
        )
        runCurrent()

        assertEquals(List<UiText>(2) { UiText.Res(CommonR.string.detail_books_editionGone) }, messages)
    }

    @Test
    fun aFailedFinishedTakesBackItsOwnEditionWhicheverIsOpen() = runItemDetailTest {
        val answer = CompletableDeferred<Unit>()
        val failure = ApiResult.Error(503, "unavailable", "Unavailable")
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ answer.await(); failure }, { failure }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository)
        val editions = listOf("audio-1", "audio-2").map { BookEdition(it, "audiobook", positionSeconds = 250.0, progressRatio = 0.25) }
        viewModel.seed(ItemDetailUiState(isLoading = false, detail = book(editions)))

        viewModel.toggleEditionFinished("audio-1")
        runCurrent()
        assertEquals(listOf(true, false), viewModel.shownEditions().map { it.played })
        viewModel.selectBookEdition("audio-2")
        viewModel.toggleEditionFinished("audio-2")
        runCurrent()
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("/api/v2/watched/audio-1", "/api/v2/watched/audio-2"), repository.watchedPaths)
        assertEquals(editions, viewModel.shownEditions())
        assertEquals("audio-2", viewModel.uiState.value.selectedBookEditionId)
    }

    /** The edition's page stays open when its book can't be loaded, and its own answer already names the book. */
    @Test
    fun anEditionsPageSavesFavoriteAndWatchlistForItsBook() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(mutableListOf(), engineDispatcher = StandardTestDispatcher(testScheduler))
        val viewModel = itemDetailViewModel(repository, pendingCatalogRepository(), contentId = "audio-1")
        viewModel.seed(ItemDetailUiState(isLoading = false, detail = ItemDetail("audio-1", "audiobook", title = "Book", workId = "book-1")))

        viewModel.toggleFavorite()
        viewModel.toggleWatchlist()

        assertEquals(listOf("book-1", "book-1"), repository.memberships.actions.value.keys.map { it.itemId })
    }

    /** A book has no files: with its ID, nothing plays, opens or downloads. */
    @Test
    fun playReadAndDownloadGetTheEditionOnTheScreen() = runItemDetailTest {
        val requested = CompletableDeferred<String>()
        val downloads = DownloadsPageFixture(tmp, DownloadsRepository(object : EmptyDownloadsApi(StandardTestDispatcher(testScheduler)) {
            override suspend fun create(
                request: DownloadRequest,
                scope: AuthScopeSnapshot?,
            ): ApiResult<DownloadRecord> {
                requested.complete(request.contentId)
                return ApiResult.Error(503, "unavailable", "Unavailable")
            }
        }))
        val viewModel = itemDetailViewModel(RecordingPersonalDataRepository(mutableListOf()), downloadEnqueuer = downloads.enqueuer)
        val book = book(listOf(BookEdition("audio-1", "audiobook"), BookEdition("ebook-1", "ebook")))
        viewModel.seed(ItemDetailUiState(isLoading = false, detail = book))
        val played = mutableListOf<String>()
        val read = mutableListOf<Pair<String, Int?>>()
        fun actions(edition: String) =
            EditionActions(book.bookPage(edition), onPlay = { id, _, _ -> played += id }, onRead = { id, file -> read += id to file })

        actions("audio-1").play()
        actions("ebook-1").read(fileId = 7, picked = false)
        actions("ebook-1").read(fileId = 7, picked = true)
        viewModel.onDownloadTapped(
            FileVersion(fileId = 7), "Book", downloadQuality = DownloadQuality.Original, episode = actions("ebook-1").download,
        )
        // It asks the download database first, on that one's own threads.
        val downloaded = withContext(Dispatchers.Default) { withTimeout(30_000) { requested.await() } }
        downloads.close()

        assertEquals(listOf("audio-1"), played)
        // Unless someone picked a file, the reader opens the one read last.
        assertEquals(listOf("ebook-1" to null, "ebook-1" to 7), read)
        assertEquals("ebook-1", downloaded)
    }

    /** A book has the page of a book however few editions it has. An older server's ebook is none and keeps its own. */
    @Test
    fun aBookWithOneEbookHasTheBookPageAndAnOlderServersEbookDoesNot() {
        fun editions(title: ItemDetail, openId: String) = bookPageEditions(title, openId, onSelect = {}, onOpenOtherFormat = {})

        val single = assertNotNull(editions(book(listOf(BookEdition("ebook-1", "ebook"))), "ebook-1"))
        assertFalse(single.hasChoice)
        assertNull(single.otherFormat)
        assertNull(editions(ItemDetail(contentId = "ebook-1", type = "ebook", title = "Book"), "ebook-1"))
    }

    private fun book(editions: List<BookEdition>) = ItemDetail(
        contentId = "book-1",
        type = "book",
        title = "Book",
        playContentId = editions.first().contentId,
        book = BookDetail(editions = editions),
    )

    private fun ItemDetailViewModel.shownEditions() = uiState.value.detail?.book?.editions.orEmpty()

    /**
     * Serves `movie-1` while [available] is true and a 404 problem otherwise.
     * [cached] stands in for the durable detail cache, which a refusal does
     * not evict. With [holdFirst], detail request number [holdRequest] reads
     * [available] when it arrives but answers only once [holdFirst] completes.
     */
    private fun kotlinx.coroutines.test.TestScope.switchableCatalogRepository(
        available: () -> Boolean,
        cached: ItemDetail? = null,
        holdFirst: CompletableDeferred<Unit>? = null,
        holdRequest: Int = 1,
    ): CatalogRepository {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var detailRequests = 0
        val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val isDetail = request.url.encodedPath == "/api/v2/catalog/items/movie-1"
                        val allowed = isDetail && available()
                        if (isDetail && ++detailRequests == holdRequest) holdFirst?.await()
                        when {
                            !isDetail -> respond("{}")
                            allowed -> respond(
                                """{"content_id":"movie-1","type":"movie","title":"Movie","cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                            else -> respond(
                                """{"type":"about:blank","title":"not_found","status":404,"detail":"Item not found"}""",
                                HttpStatusCode.NotFound,
                                headersOf(HttpHeaders.ContentType, "application/problem+json"),
                            )
                        }
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }
        return CatalogRepository(
            CatalogApi(client),
            catalogCache = object : CatalogCachePort {
                override suspend fun getCachedItemDetail(contentId: String): ItemDetail? = cached
            },
            requestDispatcher = dispatcher,
        )
    }

    private val viewModels = mutableListOf<ViewModel>()

    /**
     * Every mock engine in a test runs on the scheduler dispatcher, so no
     * response can arrive from a real thread after Main is reset — that
     * dispatches into a missing Main dispatcher and fails the test at random.
     */
    private fun runItemDetailTest(block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            viewModels.forEach { it.viewModelScope.cancel() }
            viewModels.clear()
            Dispatchers.resetMain()
        }
    }

    /** Records catalog paths; every read fails to decode, so state stays as seeded. */
    private fun kotlinx.coroutines.test.TestScope.recordingCatalogRepository(
        requests: MutableList<String>,
    ): CatalogRepository = CatalogRepository(
        CatalogApi(
            dummyHttpClient(StandardTestDispatcher(testScheduler)) { request ->
                requests += request.url.encodedPath
                respond("{}")
            },
        ),
    )

    /** A catalog client that never answers, so a selection's loading flag stays observable. */
    private fun kotlinx.coroutines.test.TestScope.pendingCatalogRepository(): CatalogRepository = CatalogRepository(
        CatalogApi(dummyHttpClient(StandardTestDispatcher(testScheduler)) { CompletableDeferred<Unit>().await(); respond("{}") }),
    )

    private fun kotlinx.coroutines.test.TestScope.itemDetailViewModel(
        personalDataRepository: RecordingPersonalDataRepository,
        catalogRepository: CatalogRepository? = null,
        contentId: String? = null,
        downloadEnqueuer: org.siloserver.silo.common.downloads.DownloadEnqueuer = unsafeInstance(),
    ): ItemDetailViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return ItemDetailViewModel(
            catalogRepository = catalogRepository ?: CatalogRepository(CatalogApi(dummyHttpClient(dispatcher))),
            personalDataRepository = personalDataRepository,
            downloadsRepository = DownloadsRepository(EmptyDownloadsApi(dispatcher)),
            downloadEnqueuer = downloadEnqueuer,
            ebookReaderRepository = dummyEbookReaderRepository(dispatcher),
            recommendationRepository = RecommendationRepository(RecommendationApi(dummyHttpClient(dispatcher))),
            metadataAiRepository = org.siloserver.silo.repository.MetadataAiRepository(
                org.siloserver.silo.network.api.DefaultMetadataAiApi(dummyHttpClient(dispatcher), gate = org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
            ),
            savedStateHandle = SavedStateHandle(contentId?.let { mapOf("contentId" to it) } ?: emptyMap()),
        ).also { viewModels += it }
    }

    private fun ItemDetailViewModel.seedSeriesDetail(
        seasonOneEpisodes: List<EpisodeListItem> = listOf(
            EpisodeListItem(
                contentId = "season-1-episode-1",
                seasonNumber = 1,
                episodeNumber = 1,
            ),
        ),
    ) {
        val seasonTwoEpisodes = listOf(
            EpisodeListItem(
                contentId = "season-2-episode-1",
                seasonNumber = 2,
                episodeNumber = 1,
            ),
        )
        seed(ItemDetailUiState(
            isLoading = false,
            detail = ItemDetail(
                contentId = "series-1",
                type = "series",
                title = "Series",
            ),
            seasons = listOf(
                Season(contentId = "season-1", seasonNumber = 1),
                Season(contentId = "season-2", seasonNumber = 2),
            ),
            selectedSeasonNumber = 1,
            episodes = seasonOneEpisodes,
            episodesBySeason = mapOf(
                1 to seasonOneEpisodes,
                2 to seasonTwoEpisodes,
            ),
        ))
    }

    @Suppress("UNCHECKED_CAST")
    private fun ItemDetailViewModel.seed(state: ItemDetailUiState) {
        val field = ItemDetailViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        (field.get(this) as MutableStateFlow<ItemDetailUiState>).value = state
    }

    /**
     * Watched writes are v2 personal writes: the repository pins a
     * [PersonalWriteHandle] from the port, then PUTs/DELETEs
     * `/api/v2/watched/{id}` under that scope. Each queued response answers
     * one write in order; anything else is a 204.
     */
    private class RecordingPersonalDataRepository private constructor(
        private val responses: MutableList<suspend () -> ApiResult<Unit>>,
        private val scope: AuthScopeSnapshot,
        private val engineDispatcher: kotlinx.coroutines.CoroutineDispatcher?,
        val watchedCalls: MutableList<Boolean>,
        val watchedPaths: MutableList<String>,
    ) : PersonalDataRepository(
        personalDataApi = PersonalDataApi(
            HttpClient(
                MockEngine(
                    MockEngineConfig().apply {
                        engineDispatcher?.let { dispatcher = it }
                        addHandler { request ->
                            if (!request.url.encodedPath.startsWith("/api/v2/watched/")) {
                                return@addHandler respond("", HttpStatusCode.NotFound)
                            }
                            watchedCalls += request.method == HttpMethod.Post
                            watchedPaths += request.url.encodedPath
                            when (val outcome = responses.removeFirstOrNull()?.invoke() ?: ApiResult.Success(Unit)) {
                                is ApiResult.Success -> respond("", HttpStatusCode.NoContent)
                                is ApiResult.Error -> respond(
                                    """{"type":"about:blank","title":"${outcome.error}","status":${outcome.code},"detail":"${outcome.message}"}""",
                                    HttpStatusCode.fromValue(outcome.code),
                                    headersOf(HttpHeaders.ContentType, "application/problem+json"),
                                )
                                is ApiResult.NetworkError -> throw outcome.exception
                            }
                        }
                    },
                ),
            ) { install(ContentNegotiation) { json(SiloJson) } },
            tokenManager = object : TokenManager by TokenManagerImpl() {
                override suspend fun snapshotCurrentScope() = scope
            },
        ),
        userItemStatePort = object : UserItemStatePort by NoOpUserItemStatePort {
            override suspend fun beginPersonalWrite(command: PersonalWrite) = PersonalWriteHandle(1L, scope, command)
        },
    ) {
        constructor(
            responses: MutableList<suspend () -> ApiResult<Unit>>,
            engineDispatcher: kotlinx.coroutines.CoroutineDispatcher? = null,
        ) : this(
            responses,
            AuthScopeSnapshot("s1", "p1", "https://silo.example", "pt", identityGeneration = 1),
            engineDispatcher,
            mutableListOf(),
            mutableListOf(),
        )
    }

    private object NoDevices : org.siloserver.silo.network.DeviceMetadataProvider {
        override suspend fun current(): org.siloserver.silo.network.SiloDeviceMetadata? = null
    }

    private open class EmptyDownloadsApi(dispatcher: CoroutineDispatcher) : DownloadsApi(
        registry = org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), NoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
        tokens = org.siloserver.silo.network.TokenManagerImpl(),
        creation = org.siloserver.silo.network.apiv2.DownloadCreationV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), NoDevices,
            org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), NoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
    ) {
        override suspend fun list(scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<DownloadsListResponse> =
            ApiResult.Success(DownloadsListResponse(downloads = emptyList()))
    }

    private fun dummyEbookReaderRepository(dispatcher: CoroutineDispatcher): EbookReaderRepository {
        val v2 = org.siloserver.silo.network.apiv2.EbookReaderV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted)
        return EbookReaderRepository(EbookReaderApi(v2), v2)
    }

    private inline fun <reified T : Any> unsafeInstance(): T {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        return (field.get(null) as Unsafe).allocateInstance(T::class.java) as T
    }

    companion object {
        private fun dummyHttpClient(
            dispatcher: CoroutineDispatcher,
            handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData = { respond("{}") },
        ): HttpClient = HttpClient(MockEngine(MockEngineConfig().apply { this.dispatcher = dispatcher; addHandler(handler) }))
    }
}
