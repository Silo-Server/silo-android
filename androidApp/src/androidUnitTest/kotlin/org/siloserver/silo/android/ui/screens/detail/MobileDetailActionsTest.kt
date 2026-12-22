package org.siloserver.silo.android.ui.screens.detail

import androidx.lifecycle.SavedStateHandle
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.download.DownloadRecord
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
import org.siloserver.silo.network.api.MetadataAiApi
import org.siloserver.silo.model.metadata.MetadataAiStatus
import org.siloserver.silo.model.metadata.MetadataTranslationJob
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
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MobileDetailActionsTest {
    @Test
    fun delayedTranslationDoesNotRestoreANewerReloadsRemovedEpisodes() = runItemDetailTest {
        assertTranslationPreservesReload(reloadAdmittedFirst = false)
    }

    @Test
    fun translationStartedDuringReloadPreservesThePublishedReload() = runItemDetailTest {
        assertTranslationPreservesReload(reloadAdmittedFirst = true)
    }

    @Test
    fun delayedTranslationDoesNotRepopulateASeasonInvalidatedAfterAWatchedWrite() = runItemDetailTest {
        val translationRead = CompletableDeferred<Unit>()
        var seasonOneReads = 0
        val client = dummyHttpClient(StandardTestDispatcher(testScheduler)) { request ->
            when {
                request.url.encodedPath.endsWith("/seasons/1/episodes") -> {
                    if (++seasonOneReads == 1) {
                        translationRead.await()
                        respond(
                            """{"items":[{"content_id":"season-1-episode-1","season_number":1,"episode_number":1,"user_data":{"played":false}}]}""",
                            HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    } else respond("", HttpStatusCode.ServiceUnavailable)
                }
                request.url.encodedPath.endsWith("/seasons/2/episodes") -> respond(
                    """{"items":[{"content_id":"season-2-episode-1","season_number":2,"episode_number":1}]}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                )
                else -> respond("{}")
            }
        }
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf(), engineDispatcher = StandardTestDispatcher(testScheduler)),
            catalogRepository = CatalogRepository(CatalogApi(client)),
            metadataApi = acceptingTranslationApi(),
        )
        viewModel.seedSeriesDetail(listOf(EpisodeListItem(
            "season-1-episode-1", 1, 1, pendingTranslationLanguage = "de",
        )))
        viewModel.translateShownSeasonEpisodes()
        advanceUntilIdle()
        assertEquals(1, seasonOneReads)
        viewModel.selectSeason(2)
        advanceUntilIdle()
        viewModel.setSeasonWatched(viewModel.uiState.value.seasons.first(), true)
        advanceUntilIdle()
        assertFalse(1 in viewModel.uiState.value.episodesBySeason)

        translationRead.complete(Unit)
        advanceUntilIdle()
        assertFalse(1 in viewModel.uiState.value.episodesBySeason)
        assertEquals(2, viewModel.uiState.value.selectedSeasonNumber)
    }

    private fun acceptingTranslationApi() = object : MetadataAiApi {
        override suspend fun status() = ApiResult.Success(MetadataAiStatus())
        override suspend fun translateDescription(
            contentId: String,
            targetLanguage: String,
            scope: AuthScopeSnapshot?,
        ) = ApiResult.Success(MetadataTranslationJob("job", "season", contentId, targetLanguage, "pending"))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.assertTranslationPreservesReload(reloadAdmittedFirst: Boolean) {
        val translationRead = CompletableDeferred<Unit>()
        val reloadRead = CompletableDeferred<Unit>()
        val translationReadNumber = if (reloadAdmittedFirst) 2 else 1
        var episodeReads = 0
        val client = dummyHttpClient(StandardTestDispatcher(testScheduler)) { request ->
            when {
                request.url.encodedPath.endsWith("/seasons/1/episodes") -> {
                    val admitted = ++episodeReads
                    val response = if (admitted == translationReadNumber) {
                        translationRead.await()
                        """{"items":[{"content_id":"season-1-episode-1","season_number":1,"episode_number":1,"overview":"Older"},{"content_id":"removed-episode","season_number":1,"episode_number":2}]}"""
                    } else {
                        reloadRead.await()
                        """{"items":[{"content_id":"season-1-episode-1","season_number":1,"episode_number":1,"overview":"Newer"}]}"""
                    }
                    respond(response, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> respond("{}")
            }
        }
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf(), engineDispatcher = StandardTestDispatcher(testScheduler)),
            catalogRepository = CatalogRepository(CatalogApi(client)),
            metadataApi = acceptingTranslationApi(),
        )
        viewModel.seedSeriesDetail(listOf(EpisodeListItem(
            "season-1-episode-1", 1, 1, pendingTranslationLanguage = "de",
        )))
        if (reloadAdmittedFirst) {
            viewModel.refreshOnReturn()
            advanceUntilIdle()
            assertEquals(1, episodeReads)
        }
        viewModel.translateShownSeasonEpisodes()
        advanceUntilIdle()
        assertEquals(translationReadNumber, episodeReads)

        if (!reloadAdmittedFirst) {
            viewModel.refreshOnReturn()
            advanceUntilIdle()
        }
        reloadRead.complete(Unit)
        advanceUntilIdle()
        assertEquals("Newer", viewModel.uiState.value.episodes.single().overview)
        translationRead.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("season-1-episode-1"), viewModel.uiState.value.episodes.map { it.contentId })
        assertEquals("Newer", viewModel.uiState.value.episodes.single().overview)
        assertEquals(viewModel.uiState.value.episodes, viewModel.uiState.value.episodesBySeason[1])
    }

    @Test
    fun watchedTogglePersistsOptimisticStateOnSuccess() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository, contentId = "movie-1")
        viewModel.seedDetail(played = false)

        viewModel.toggleWatched()
        advanceUntilIdle()

        assertEquals(listOf(true), repository.watchedCalls)
        assertEquals(true, viewModel.uiState.value.detail?.userData?.played)
    }

    @Test
    fun watchedToggleRevertsOnLatestFailureOnly() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf(
                {
                    delay(100)
                    ApiResult.Error(500, "failed", "first failed")
                },
                { ApiResult.Error(500, "failed", "second failed") },
            ),
            // The first reply's delay must be virtual time so the second toggle overtakes it.
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository, contentId = "movie-1")
        viewModel.seedDetail(played = false)

        viewModel.toggleWatched()
        viewModel.toggleWatched()
        advanceUntilIdle()

        assertEquals(listOf(true, false), repository.watchedCalls)
        assertEquals(
            true,
            viewModel.uiState.value.detail?.userData?.played,
            "The second failed toggle should roll back to the state it observed; the older first failure must not overwrite it.",
        )
    }

    @Test
    fun cachedSeasonSwitchDoesNotReloadEpisodes() = runItemDetailTest {
        val catalogRequests = mutableListOf<String>()
        val catalogRepository = CatalogRepository(
            CatalogApi(
                HttpClient(
                    MockEngine { request ->
                        catalogRequests += request.url.encodedPath
                        respond("{}")
                    },
                ),
            ),
        )
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = catalogRepository,
        )
        viewModel.seedSeriesDetail()

        viewModel.selectSeason(2)
        viewModel.selectSeason(1)
        advanceUntilIdle()

        assertEquals(emptyList(), catalogRequests)
        assertEquals(1, viewModel.uiState.value.selectedSeasonNumber)
        assertEquals(listOf("season-1-episode-1"), viewModel.uiState.value.episodes.map { it.contentId })
    }

    @Test
    fun selectingASeasonTheLibraryHasNoneOfShowsNoEpisodesWithoutReadingThem() = runItemDetailTest {
        // Every catalog read fails here, so a read of season 5 would undo the selection.
        val catalogRequests = mutableListOf<String>()
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            recordingCatalogRepository(catalogRequests),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail()

        viewModel.selectSeason(5, unavailable = true)
        advanceUntilIdle()
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeasonNumber)
            assertEquals(emptyList(), state.episodes)
            assertFalse(state.isLoadingEpisodes)
            assertEquals(null, state.selectedEpisodeContentId)
        }

        // A return refresh keeps it and reads no episodes for it either.
        viewModel.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)
        assertTrue(catalogRequests.none { "/seasons/5/" in it }, catalogRequests.toString())

        viewModel.selectSeason(1)
        advanceUntilIdle()
        assertEquals(1, viewModel.uiState.value.selectedSeasonNumber)
        assertEquals(listOf("season-1-episode-1"), viewModel.uiState.value.episodes.map { it.contentId })
    }

    @Test
    fun aSelectedSeasonThePickerNoLongerListsFallsBackToTheOpeningSeason() = runItemDetailTest {
        // Back from a cast page: the page's new season list may no longer list
        // the season selected before (its read failed, or another library gained it).
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            recordingCatalogRepository(mutableListOf()),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail()
        viewModel.selectSeason(5, unavailable = true)

        // Still listed: kept.
        viewModel.reconcileUnavailableSelection(setOf(5))
        advanceUntilIdle()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)

        viewModel.reconcileUnavailableSelection(emptySet())
        advanceUntilIdle()
        viewModel.uiState.value.let { state ->
            assertEquals(1, state.selectedSeasonNumber)
            assertEquals(listOf("season-1-episode-1"), state.episodes.map { it.contentId })
        }

        // A library season is never moved.
        viewModel.selectSeason(2)
        advanceUntilIdle()
        viewModel.reconcileUnavailableSelection(emptySet())
        advanceUntilIdle()
        assertEquals(2, viewModel.uiState.value.selectedSeasonNumber)
    }

    @Test
    fun aFailedFallbackReadKeepsTheFallbackSelectedAndReadsOnce() = runItemDetailTest {
        // Every catalog read fails here. The screen re-runs reconciliation
        // whenever the selection changes, so a rollback to season 5 would
        // make it read season 1 again for as long as the outage lasts.
        val catalogRequests = mutableListOf<String>()
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            recordingCatalogRepository(catalogRequests),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail(cachesEpisodes = false)
        viewModel.selectSeason(5, unavailable = true)

        repeat(3) {
            viewModel.reconcileUnavailableSelection(emptySet())
            advanceUntilIdle()
        }

        assertEquals(1, viewModel.uiState.value.selectedSeasonNumber)
        assertFalse(viewModel.uiState.value.isLoadingEpisodes)
        assertEquals(1, catalogRequests.count { it.endsWith("/seasons/1/episodes") }, catalogRequests.toString())
    }

    @Test
    fun aFailedSwitchBackToTheLibraryKeepsASeasonTheLibraryHasNoneOfUnread() = runItemDetailTest {
        // Every catalog read fails here, so the switch to season 1 fails.
        val catalogRequests = mutableListOf<String>()
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            recordingCatalogRepository(catalogRequests),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail(cachesEpisodes = false)

        viewModel.selectSeason(5, unavailable = true)
        viewModel.selectSeason(1)
        advanceUntilIdle()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)

        viewModel.refreshOnReturn()
        advanceUntilIdle()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)
        assertTrue(catalogRequests.none { "/seasons/5/" in it }, catalogRequests.toString())
    }

    @Test
    fun aFailedSwitchBackToASeasonThatLeftTheLibraryRestoresNoneOfItsOldEpisodes() = runItemDetailTest {
        // Season 2 was read (its episodes cached), then its files were removed:
        // the refreshed list holds seasons 1 and 3. Every catalog read fails.
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            recordingCatalogRepository(mutableListOf()),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail()
        viewModel.replaceSeasons(
            listOf(Season(contentId = "season-1", seasonNumber = 1), Season(contentId = "season-3", seasonNumber = 3)),
        )

        viewModel.selectSeason(2, unavailable = true)
        viewModel.selectSeason(3)
        advanceUntilIdle()

        viewModel.uiState.value.let { state ->
            assertEquals(2, state.selectedSeasonNumber)
            assertEquals(emptyList(), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun aSelectedSeasonThatLeftTheLibraryWhileAwayKeepsNoneOfItsEpisodeState() = runItemDetailTest {
        // Season 2 is shown with its first episode selected; while the viewer
        // is on another page its files are removed. On return the season list
        // holds seasons 1 and 3, and season 2's episode read fails first.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seasonsGate = CompletableDeferred<Unit>()
        var returned = false
        val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val json = headersOf(HttpHeaders.ContentType, "application/json")
                        when (request.url.encodedPath) {
                            "/api/v2/catalog/items/season-2-episode-1" -> respond(
                                """{"content_id":"season-2-episode-1","type":"episode","title":"Episode",""" +
                                    """"season_number":2,"episode_number":1,"cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                                HttpStatusCode.OK,
                                json,
                            )
                            "/api/v2/catalog/series/series-1/seasons" -> {
                                if (returned) seasonsGate.await()
                                respond(
                                    """{"items":[{"content_id":"season-1","season_number":1},""" +
                                        """{"content_id":"season-3","season_number":3}]}""",
                                    HttpStatusCode.OK,
                                    json,
                                )
                            }
                            "/api/v2/catalog/series/series-1/seasons/2/episodes" -> respond(
                                """{"type":"about:blank","title":"not_found","status":404,"detail":"Season not found"}""",
                                HttpStatusCode.NotFound,
                                headersOf(HttpHeaders.ContentType, "application/problem+json"),
                            )
                            else -> respond("{}")
                        }
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            CatalogRepository(CatalogApi(client), requestDispatcher = dispatcher),
            contentId = "series-1",
        )
        advanceUntilIdle()
        viewModel.seedSeriesDetail()
        viewModel.selectSeason(2)
        viewModel.ensureSelectedEpisodeDetailLoaded()
        advanceUntilIdle()
        viewModel.uiState.value.let { state ->
            assertEquals("season-2-episode-1", state.selectedEpisodeContentId)
            assertEquals("season-2-episode-1", state.selectedEpisodeDetail?.contentId)
        }

        returned = true
        viewModel.refreshOnReturn()
        advanceUntilIdle()
        seasonsGate.complete(Unit)
        advanceUntilIdle()

        viewModel.uiState.value.let { state ->
            assertEquals(2, state.selectedSeasonNumber)
            assertEquals(emptyList(), state.episodes.map { it.contentId })
            assertFalse(state.isLoadingEpisodes)
            assertEquals(null, state.selectedEpisodeContentId)
            assertEquals(null, state.selectedEpisodeDetail)
        }
    }

    @Test
    fun aSelectedSeasonTheLibraryHadNoneOfLoadsItsEpisodesOnceItGainsAFile() = runItemDetailTest {
        // The server now lists season 5 with its first episode.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val body = when (request.url.encodedPath) {
                            "/api/v2/catalog/series/series-1/seasons" ->
                                """{"items":[{"content_id":"season-1","season_number":1},""" +
                                    """{"content_id":"season-2","season_number":2},{"content_id":"season-5","season_number":5}]}"""
                            "/api/v2/catalog/series/series-1/seasons/5/episodes" ->
                                """{"items":[{"content_id":"season-5-episode-1","season_number":5,"episode_number":1}]}"""
                            else -> "{}"
                        }
                        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            CatalogRepository(CatalogApi(client), requestDispatcher = dispatcher),
            contentId = "series-1",
        )
        // The page's own first load (its detail read fails) settles before the seed.
        advanceUntilIdle()
        viewModel.seedSeriesDetail()
        viewModel.selectSeason(5, unavailable = true)

        viewModel.refreshOnReturn()
        advanceUntilIdle()
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeasonNumber)
            assertEquals(listOf("season-5-episode-1"), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun aSeasonThatGainedAFileWhileAwayStaysSelectedWhenThePickerAnswersFirst() = runItemDetailTest {
        // Season 5 had no files; while the viewer is on another page it gains
        // one. Back on the page, the picker's new list (which no longer lists
        // season 5) answers before the library's seasons do.
        val seasonsGate = CompletableDeferred<Unit>()
        var returned = false
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            seasonFiveGainsAFileCatalog { if (returned) seasonsGate.await() },
            contentId = "series-1",
        )
        advanceUntilIdle()
        viewModel.seedSeriesDetail()
        viewModel.selectSeason(5, unavailable = true)

        returned = true
        viewModel.refreshOnReturn()
        runCurrent()
        viewModel.reconcileUnavailableSelection(emptySet())
        advanceUntilIdle()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)

        seasonsGate.complete(Unit)
        advanceUntilIdle()
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeasonNumber)
            assertEquals(listOf("season-5-episode-1"), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun aListThatSettlesWhileThePageIsOffScreenWaitsForTheReturnRefresh() = runItemDetailTest {
        // Back from a cast page, the picker's new list (which no longer lists
        // season 5, as it gained a file) answers while the page is still coming
        // back, before its return refresh has started.
        val seasonsGate = CompletableDeferred<Unit>()
        var returned = false
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf()),
            seasonFiveGainsAFileCatalog { if (returned) seasonsGate.await() },
            contentId = "series-1",
        )
        advanceUntilIdle()
        viewModel.seedSeriesDetail()
        viewModel.selectSeason(5, unavailable = true)

        viewModel.onRoutePaused()
        returned = true
        viewModel.reconcileUnavailableSelection(emptySet())
        advanceUntilIdle()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)

        viewModel.onRouteResumed()
        runCurrent()
        assertEquals(5, viewModel.uiState.value.selectedSeasonNumber)
        seasonsGate.complete(Unit)
        advanceUntilIdle()
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeasonNumber)
            assertEquals(listOf("season-5-episode-1"), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun markingEpisodeWatchedUpdatesTheEpisodeAndSeasonCache() = runItemDetailTest {

        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository)
        viewModel.seedSeriesDetail()

        viewModel.setEpisodeWatched("season-1-episode-1", true)
        advanceUntilIdle()

        assertEquals(listOf(true), repository.watchedCalls)
        assertEquals(true, viewModel.uiState.value.episodes.single().userData?.played)
        assertEquals(
            true,
            viewModel.uiState.value.episodesBySeason.getValue(1).single().userData?.played,
        )
    }

    @Test
    fun returningFromAFinishedSeasonSelectsTheNextSeasonsEpisode() = runItemDetailTest {
        val returns = SeriesPlaybackReturns(org.siloserver.silo.network.DefaultIdentityTransitionBarrier())
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf(), engineDispatcher = StandardTestDispatcher(testScheduler)),
            contentId = "series-1",
            seriesPlaybackReturns = returns,
        )
        viewModel.seedSeriesDetail()
        viewModel.selectSeriesEpisode("season-1-episode-1")

        viewModel.onRoutePaused()
        returns.record(
            SeriesPlaybackReturn(
                seriesId = "series-1",
                episode = SeriesPlaybackReturn.Episode("season-1-episode-1", 1),
                finished = true,
                next = SeriesPlaybackReturn.Episode("season-2-episode-1", 2),
            ),
            returns.identityGeneration,
        )
        viewModel.onRouteResumed()
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.selectedSeasonNumber)
        assertEquals("season-2-episode-1", viewModel.uiState.value.selectedEpisodeContentId)
    }

    /** A page on season 1's two episodes whose viewer comes back from [playback]. */
    private fun kotlinx.coroutines.test.TestScope.seriesPageAfter(
        playback: SeriesPlaybackReturn,
        catalog: CatalogRepository? = null,
        seasonTwoCached: Boolean = true,
        listed: Int = 2,
    ): ItemDetailViewModel {
        val returns = SeriesPlaybackReturns(org.siloserver.silo.network.DefaultIdentityTransitionBarrier())
        val viewModel = itemDetailViewModel(
            RecordingPersonalDataRepository(mutableListOf(), engineDispatcher = StandardTestDispatcher(testScheduler)),
            catalog,
            contentId = "series-1",
            seriesPlaybackReturns = returns,
        )
        viewModel.seedSeriesDetail(
            (1..listed).map { EpisodeListItem("season-1-episode-$it", seasonNumber = 1, episodeNumber = it) },
        )
        viewModel.replaceSeasons(listOf(1, 2).map { Season("season-$it", seasonNumber = it, episodeCount = 2) })
        if (!seasonTwoCached) viewModel.forgetEpisodes(season = 2)
        viewModel.selectSeason(1)
        viewModel.selectSeriesEpisode("season-1-episode-1")
        viewModel.onRoutePaused()
        returns.record(playback, returns.identityGeneration)
        viewModel.onRouteResumed()
        return viewModel
    }

    private fun finishedInSeasonOne(episode: Int) = SeriesPlaybackReturn(
        seriesId = "series-1",
        episode = SeriesPlaybackReturn.Episode("season-1-episode-$episode", 1),
        finished = true,
    )

    @Test
    fun aFinaleFinishedWithoutAKnownNextEpisodeOpensTheNextSeason() = runItemDetailTest {
        val viewModel = seriesPageAfter(finishedInSeasonOne(2))
        advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.selectedSeasonNumber)
        assertEquals("season-2-episode-1", viewModel.uiState.value.selectedEpisodeContentId)
    }

    @Test
    fun aNextSeasonThatCannotLoadLeavesTheFinishedFinaleSelected() = runItemDetailTest {
        val nextEpisode = SeriesPlaybackReturn.Episode("season-2-episode-1", 2)
        for (next in listOf(null, nextEpisode)) {
            val viewModel = seriesPageAfter(finishedInSeasonOne(2).copy(next = next), seasonTwoCached = false)
            advanceUntilIdle()

            assertEquals(1, viewModel.uiState.value.selectedSeasonNumber)
            assertEquals("season-1-episode-2", viewModel.uiState.value.selectedEpisodeContentId)
        }
    }

    @Test
    fun anEpisodeTheOldListLacksIsSelectedOnceTheRefreshBringsItUnlessTheViewerPicks() = runItemDetailTest {
        val playback = finishedInSeasonOne(2).copy(next = SeriesPlaybackReturn.Episode("season-1-episode-3", 1))

        val returned = seriesPageAfter(playback, threeEpisodeCatalog(season = 1))
        advanceUntilIdle()
        assertEquals("season-1-episode-3", returned.uiState.value.selectedEpisodeContentId)

        val picked = seriesPageAfter(playback, threeEpisodeCatalog(season = 1))
        picked.selectSeriesEpisode("season-1-episode-2")
        advanceUntilIdle()
        assertEquals("season-1-episode-2", picked.uiState.value.selectedEpisodeContentId)
    }

    @Test
    fun anEpisodeInAnotherSeasonIsSelectedOnceListedUnlessTheViewerPicksASeason() = runItemDetailTest {
        val third = SeriesPlaybackReturn.Episode("season-2-episode-3", 2)
        // The page's list of season 2 has only its first episode.
        val returned = seriesPageAfter(
            SeriesPlaybackReturn("series-1", third, finished = false),
            threeEpisodeCatalog(season = 2),
        )
        advanceUntilIdle()
        assertEquals("season-2-episode-3", returned.uiState.value.selectedEpisodeContentId)

        for (next in listOf(null, third)) {
            val picked = seriesPageAfter(
                finishedInSeasonOne(2).copy(next = next),
                threeEpisodeCatalog(season = 2),
                seasonTwoCached = false,
            )
            picked.selectSeason(3)
            picked.selectSeason(2)
            advanceUntilIdle()
            // The first unwatched one, as after any pick of that season.
            assertEquals("season-2-episode-2", picked.uiState.value.selectedEpisodeContentId)
        }
    }

    /** Lists three episodes in [season], the first one watched. */
    private fun kotlinx.coroutines.test.TestScope.threeEpisodeCatalog(season: Int) = CatalogRepository(
        CatalogApi(
            dummyHttpClient(StandardTestDispatcher(testScheduler)) { request ->
                if (!request.url.encodedPath.endsWith("/seasons/$season/episodes")) return@dummyHttpClient respond("{}")
                val rows = (1..3).joinToString(",") {
                    """{"content_id":"season-$season-episode-$it","season_number":$season,"episode_number":$it,""" +
                        """"user_data":{"played":${it == 1}}}"""
                }
                respond(
                    """{"items":[$rows]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ),
    )

    @Test
    fun markingTheLastUnwatchedEpisodeAlsoUpdatesTheSeriesWatchedState() = runItemDetailTest {
        var written = false
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ written = true; ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository, seriesCatalogRepository { written }, contentId = "series-1")
        advanceUntilIdle()
        viewModel.seedSeriesDetail()
        assertFalse(viewModel.uiState.value.detail?.userData?.played == true)

        viewModel.setEpisodeWatched("season-1-episode-1", true)
        advanceUntilIdle()

        assertEquals(listOf("/api/v2/watched/season-1-episode-1"), repository.watchedPaths)
        assertEquals(true, viewModel.uiState.value.detail?.userData?.played)
    }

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
    fun aDelayedSeriesReadDoesNotUndoANewerSeasonChange() = runItemDetailTest {
        val delayed = CompletableDeferred<Unit>()
        var reads = 0
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }, { ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val catalog = seriesCatalogRepository {
            // The first load, then the held read after the episode, then the season's.
            if (++reads == 2) { delayed.await(); true } else false
        }
        val viewModel = itemDetailViewModel(repository, catalog, contentId = "series-1")
        advanceUntilIdle()
        viewModel.seedSeriesDetail()

        viewModel.setEpisodeWatched("season-1-episode-1", true)
        advanceUntilIdle()
        viewModel.setSeasonWatched(viewModel.uiState.value.seasons.first(), false)
        advanceUntilIdle()
        delayed.complete(Unit)
        advanceUntilIdle()

        assertEquals(3, reads)
        assertEquals(false, viewModel.uiState.value.detail?.userData?.played)
    }

    /** Answers the series' own detail with [played]; its seasons and episodes are unavailable. */
    private fun kotlinx.coroutines.test.TestScope.seriesCatalogRepository(played: suspend () -> Boolean) =
        CatalogRepository(CatalogApi(dummyHttpClient(StandardTestDispatcher(testScheduler)) { request ->
            if (request.url.encodedPath.endsWith("/items/series-1")) {
                respond(
                    """{"content_id":"series-1","type":"series","title":"Series","cast":[],"crew":[],"versions":[],"subtitles":[],"user_data":{"played":${played()}}}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.ServiceUnavailable)
            }
        }))

    @Test
    fun episodePageHeroRepaintsAfterLongPressWatchedChange() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository)
        viewModel.seedEpisodeDetail()

        viewModel.setEpisodeWatched("season-1-episode-1", true)
        advanceUntilIdle()

        assertEquals(true, viewModel.uiState.value.detail?.userData?.played)
        assertEquals(true, viewModel.uiState.value.episodes.single().userData?.played)
    }

    @Test
    fun markingSeasonWatchedWritesTheSeasonAndRefreshesWhatItChanged() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val catalogRequests = mutableListOf<String>()
        val viewModel = itemDetailViewModel(repository, recordingCatalogRepository(catalogRequests))
        viewModel.seedSeriesDetail()
        // uiState is a derived flow; let it observe the seeded state.
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[1], true)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(listOf("/api/v2/watched/season-2"), repository.watchedPaths)
        assertEquals(listOf(true), repository.watchedCalls)
        assertEquals(true, state.seasons[1].userData?.played)
        assertFalse(state.seasons[0].userData?.played == true)
        assertFalse(state.episodes.single().userData?.played == true)
        assertTrue("/api/v2/catalog/series/series-1/seasons" in catalogRequests)
        assertTrue("/api/v2/catalog/series/series-1/seasons/1/episodes" in catalogRequests)
        // The changed season reloads when it is next selected; the visible one is kept.
        assertEquals(setOf(1), state.episodesBySeason.keys)
    }

    @Test
    fun markingVisibleSeasonWatchedChecksItsEpisodes() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository, recordingCatalogRepository(mutableListOf()))
        viewModel.seedSeriesDetail()
        // uiState is a derived flow; let it observe the seeded state.
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[0], true)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(listOf("/api/v2/watched/season-1"), repository.watchedPaths)
        assertEquals(true, state.episodes.single().userData?.played)
        assertEquals(true, state.episodesBySeason.getValue(1).single().userData?.played)
        // Season 2 was not changed, so its cached episodes stay.
        assertFalse(state.episodesBySeason.getValue(2).single().userData?.played == true)
    }

    @Test
    fun failedSeasonWatchedRestoresTheSeasonAndItsEpisodes() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Error(500, "failed", "season failed") }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val catalogRequests = mutableListOf<String>()
        val viewModel = itemDetailViewModel(repository, recordingCatalogRepository(catalogRequests))
        viewModel.seedSeriesDetail()
        // uiState is a derived flow; let it observe the seeded state.
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[0], true)
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(listOf("/api/v2/watched/season-1"), repository.watchedPaths)
        assertFalse(state.seasons[0].userData?.played == true)
        assertFalse(state.episodes.single().userData?.played == true)
        assertFalse(state.episodesBySeason.getValue(1).single().userData?.played == true)
        assertEquals(emptyList(), catalogRequests)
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
    fun failedSeasonAndEpisodeWritesBothRollBack() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf(
                {
                    delay(100)
                    ApiResult.Error(500, "failed", "season failed")
                },
                { ApiResult.Error(500, "failed", "episode failed") },
            ),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(repository, recordingCatalogRepository(mutableListOf()))
        viewModel.seedSeriesDetail()
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[0], true)
        runCurrent()
        viewModel.setEpisodeWatched("season-1-episode-1", false)
        advanceUntilIdle()

        // The episode's failed write rolls back to the season's optimistic state;
        // the season rollback must then still undo that.
        assertFalse(viewModel.uiState.value.episodes.single().userData?.played == true)
        assertFalse(viewModel.uiState.value.seasons[0].userData?.played == true)
    }

    @Test
    fun markingSeasonWatchedClearsTheVisibleResumePoint() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        // Every catalog read fails, so the post-write refresh cannot correct the list.
        val viewModel = itemDetailViewModel(repository, recordingCatalogRepository(mutableListOf()))
        viewModel.seedSeriesDetail(
            seasonOneEpisodes = listOf(
                EpisodeListItem(
                    contentId = "s1e1",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    userData = LeafItemUserData(isInProgress = true, positionSeconds = 120.0, durationSeconds = 1000.0),
                ),
            ),
        )
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[0], true)
        advanceUntilIdle()

        val episode = viewModel.uiState.value.episodes.single()
        assertEquals(true, episode.userData?.played)
        assertEquals(null, episode.userData?.positionSeconds)
        assertFalse(episode.userData?.isInProgress == true)
    }

    @Test
    fun failedSeasonWriteDoesNotUndoANewerSeriesWrite() = runItemDetailTest {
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
        val viewModel = itemDetailViewModel(
            repository,
            recordingCatalogRepository(mutableListOf()),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail()
        runCurrent()

        viewModel.setSeasonWatched(viewModel.uiState.value.seasons[0], true)
        runCurrent()
        viewModel.toggleWatched()
        advanceUntilIdle()

        assertEquals(listOf("/api/v2/watched/season-1", "/api/v2/watched/series-1"), repository.watchedPaths)
        val state = viewModel.uiState.value
        assertEquals(true, state.detail?.userData?.played)
        assertEquals(true, state.seasons[0].userData?.played)
        assertEquals(true, state.episodes.single().userData?.played)
    }

    @Test
    fun seriesWriteAppliesToAnEpisodeWhoseNewerWriteFailed() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf(
                {
                    delay(100)
                    ApiResult.Success(Unit)
                },
                { ApiResult.Error(500, "failed", "episode failed") },
            ),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        // Every catalog read fails, so only the series callback can update the episode.
        val viewModel = itemDetailViewModel(
            repository,
            recordingCatalogRepository(mutableListOf()),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail()
        runCurrent()

        viewModel.toggleWatched()
        runCurrent()
        viewModel.setEpisodeWatched("season-1-episode-1", true)
        advanceUntilIdle()

        assertEquals(listOf("/api/v2/watched/series-1", "/api/v2/watched/season-1-episode-1"), repository.watchedPaths)
        assertEquals(true, viewModel.uiState.value.episodes.single().userData?.played)
    }

    @Test
    fun seriesWriteKeepsAnEpisodeWrittenSuccessfullyWhileItWasPending() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf(
                {
                    delay(100)
                    ApiResult.Success(Unit)
                },
                { ApiResult.Success(Unit) },
                { ApiResult.Error(500, "failed", "episode failed") },
            ),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val viewModel = itemDetailViewModel(
            repository,
            recordingCatalogRepository(mutableListOf()),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail(
            seasonOneEpisodes = listOf(
                EpisodeListItem(
                    contentId = "s1e1",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    userData = LeafItemUserData(played = true),
                ),
            ),
        )
        runCurrent()

        viewModel.toggleWatched()
        runCurrent()
        viewModel.setEpisodeWatched("s1e1", false)
        runCurrent()
        viewModel.setEpisodeWatched("s1e1", true)
        advanceUntilIdle()

        // The successful unmark stands; the failed re-mark and the later series
        // response do not overwrite it.
        assertFalse(viewModel.uiState.value.episodes.single().userData?.played == true)
    }

    @Test
    fun markingSeriesWatchedRefreshesSeasonsAndVisibleEpisodes() = runItemDetailTest {
        val repository = RecordingPersonalDataRepository(
            mutableListOf({ ApiResult.Success(Unit) }),
            engineDispatcher = StandardTestDispatcher(testScheduler),
        )
        val catalogRequests = mutableListOf<String>()
        val viewModel = itemDetailViewModel(
            repository,
            recordingCatalogRepository(catalogRequests),
            contentId = "series-1",
        )
        viewModel.seedSeriesDetail()

        viewModel.toggleWatched()
        advanceUntilIdle()

        assertEquals(listOf("/api/v2/watched/series-1"), repository.watchedPaths)
        assertEquals(true, viewModel.uiState.value.detail?.userData?.played)
        assertTrue("/api/v2/catalog/series/series-1/seasons" in catalogRequests)
        assertTrue("/api/v2/catalog/series/series-1/seasons/1/episodes" in catalogRequests)
        assertEquals(setOf(1), viewModel.uiState.value.episodesBySeason.keys)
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
    fun accessChangeReloadsARefusedTitleOnceAccessReturns() = runItemDetailTest {
        var available = true
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = switchableCatalogRepository(available = { available }),
            contentId = "movie-1",
        )
        advanceUntilIdle()
        assertEquals("movie-1", viewModel.uiState.value.detail?.contentId)

        available = false
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        assertEquals(null, viewModel.uiState.value.detail)

        available = true
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()

        assertEquals("movie-1", viewModel.uiState.value.detail?.contentId)
        assertEquals(null, viewModel.uiState.value.error)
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
    fun accessChangeDuringTheFirstLoadReplacesIt() = runItemDetailTest {
        var available = true
        val firstResponse = CompletableDeferred<Unit>()
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = switchableCatalogRepository(available = { available }, holdFirst = firstResponse),
            contentId = "movie-1",
        )
        // The first request is answered under the old policy but held back.
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.isLoading)

        available = false
        viewModel.refreshAfterAccessChange()
        firstResponse.complete(Unit)
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.detail)
        assertTrue(viewModel.uiState.value.error != null)
    }

    @Test
    fun aRefusedTitleWithACompletedDownloadKeepsItsCachedDetail() = runItemDetailTest {
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = switchableCatalogRepository(
                available = { false },
                cached = ItemDetail(contentId = "movie-1", type = "movie", title = "Cached"),
            ),
            contentId = "movie-1",
            downloads = listOf(
                DownloadRecord(
                    id = "download-1",
                    contentId = "movie-1",
                    mediaFileId = 7,
                    kind = "original",
                    status = "completed",
                    createdAt = "2026-01-01T00:00:00Z",
                ),
            ),
        )
        advanceUntilIdle()

        // The server deleted the title; its local play and delete actions stay.
        assertEquals("movie-1", viewModel.uiState.value.detail?.contentId)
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

    @Test
    fun aQuietRefreshReplacingAnAccessChangeRefreshStillShowsTheRefusal() = runItemDetailTest {
        var available = true
        val accessResponse = CompletableDeferred<Unit>()
        val viewModel = itemDetailViewModel(
            personalDataRepository = RecordingPersonalDataRepository(mutableListOf()),
            catalogRepository = switchableCatalogRepository(
                available = { available },
                holdFirst = accessResponse,
                holdRequest = 2,
            ),
            contentId = "movie-1",
        )
        advanceUntilIdle()

        available = false
        viewModel.refreshAfterAccessChange()
        advanceUntilIdle()
        // A return refresh replaces the unfinished access-change read.
        viewModel.refreshOnReturn()
        advanceUntilIdle()
        accessResponse.complete(Unit)
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.detail)
        assertTrue(viewModel.uiState.value.error != null)
    }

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

    /**
     * The server once season 5 has a file: it lists seasons 1, 2 and 5, and
     * season 5's first episode. [beforeSeasons] runs before the season list answers.
     */
    private fun kotlinx.coroutines.test.TestScope.seasonFiveGainsAFileCatalog(
        beforeSeasons: suspend () -> Unit,
    ): CatalogRepository {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    this.dispatcher = dispatcher
                    addHandler { request ->
                        val body = when (request.url.encodedPath) {
                            "/api/v2/catalog/series/series-1/seasons" -> {
                                beforeSeasons()
                                """{"items":[{"content_id":"season-1","season_number":1},""" +
                                    """{"content_id":"season-2","season_number":2},{"content_id":"season-5","season_number":5}]}"""
                            }
                            "/api/v2/catalog/series/series-1/seasons/5/episodes" ->
                                """{"items":[{"content_id":"season-5-episode-1","season_number":5,"episode_number":1}]}"""
                            else -> "{}"
                        }
                        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }
        return CatalogRepository(CatalogApi(client), requestDispatcher = dispatcher)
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
        downloads: List<DownloadRecord> = emptyList(),
        metadataApi: MetadataAiApi? = null,
        seriesPlaybackReturns: SeriesPlaybackReturns? = null,
    ): ItemDetailViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return ItemDetailViewModel(
            catalogRepository = catalogRepository ?: CatalogRepository(CatalogApi(dummyHttpClient(dispatcher))),
            personalDataRepository = personalDataRepository,
            downloadsRepository = DownloadsRepository(EmptyDownloadsApi(dispatcher, downloads)),
            downloadEnqueuer = unsafeInstance(),
            ebookReaderRepository = dummyEbookReaderRepository(dispatcher),
            recommendationRepository = RecommendationRepository(RecommendationApi(dummyHttpClient(dispatcher))),
            metadataAiRepository = org.siloserver.silo.repository.MetadataAiRepository(
                metadataApi ?: org.siloserver.silo.network.api.DefaultMetadataAiApi(dummyHttpClient(dispatcher), gate = org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
            ),
            savedStateHandle = SavedStateHandle(contentId?.let { mapOf("contentId" to it) } ?: emptyMap()),
            seriesPlaybackReturns = seriesPlaybackReturns,
        ).also { viewModels += it }
    }

    @Suppress("UNCHECKED_CAST")
    private fun ItemDetailViewModel.seedSeriesDetail(
        seasonOneEpisodes: List<EpisodeListItem> = listOf(
            EpisodeListItem(
                contentId = "season-1-episode-1",
                seasonNumber = 1,
                episodeNumber = 1,
            ),
        ),
        cachesEpisodes: Boolean = true,
    ) {
        val field = ItemDetailViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val flow = field.get(this) as MutableStateFlow<ItemDetailUiState>
        val seasonTwoEpisodes = listOf(
            EpisodeListItem(
                contentId = "season-2-episode-1",
                seasonNumber = 2,
                episodeNumber = 1,
            ),
        )
        flow.value = ItemDetailUiState(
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
            episodesBySeason = if (cachesEpisodes) {
                mapOf(
                    1 to seasonOneEpisodes,
                    2 to seasonTwoEpisodes,
                )
            } else {
                emptyMap()
            },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun ItemDetailViewModel.replaceSeasons(seasons: List<Season>) {
        val field = ItemDetailViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val flow = field.get(this) as MutableStateFlow<ItemDetailUiState>
        flow.value = flow.value.copy(seasons = seasons)
    }

    @Suppress("UNCHECKED_CAST")
    private fun ItemDetailViewModel.forgetEpisodes(season: Int) {
        val field = ItemDetailViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val flow = field.get(this) as MutableStateFlow<ItemDetailUiState>
        flow.value = flow.value.copy(episodesBySeason = flow.value.episodesBySeason - season)
    }

    @Suppress("UNCHECKED_CAST")
    private fun ItemDetailViewModel.seedDetail(played: Boolean) {
        val field = ItemDetailViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val flow = field.get(this) as MutableStateFlow<ItemDetailUiState>
        flow.value = ItemDetailUiState(
            isLoading = false,
            detail = ItemDetail(
                contentId = "movie-1",
                type = "movie",
                title = "Movie",
                userData = LeafItemUserData(played = played),
            ),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun ItemDetailViewModel.seedEpisodeDetail() {
        val field = ItemDetailViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        val flow = field.get(this) as MutableStateFlow<ItemDetailUiState>
        val episode = EpisodeListItem(
            contentId = "season-1-episode-1",
            seasonNumber = 1,
            episodeNumber = 1,
            userData = LeafItemUserData(played = false),
        )
        flow.value = ItemDetailUiState(
            isLoading = false,
            detail = ItemDetail(
                contentId = episode.contentId,
                type = "episode",
                title = "Episode",
                userData = LeafItemUserData(played = false),
            ),
            selectedSeasonNumber = 1,
            episodes = listOf(episode),
            episodesBySeason = mapOf(1 to listOf(episode)),
        )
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

    private class EmptyDownloadsApi(
        dispatcher: CoroutineDispatcher,
        private val records: List<DownloadRecord> = emptyList(),
    ) : DownloadsApi(
        registry = org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), NoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
        tokens = org.siloserver.silo.network.TokenManagerImpl(),
        creation = org.siloserver.silo.network.apiv2.DownloadCreationV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), NoDevices,
            org.siloserver.silo.network.apiv2.DownloadRegistryV2Api(dummyHttpClient(dispatcher), org.siloserver.silo.network.TokenManagerImpl(), NoDevices, org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted),
    ) {
        override suspend fun list(scope: org.siloserver.silo.network.AuthScopeSnapshot?): ApiResult<DownloadsListResponse> =
            ApiResult.Success(DownloadsListResponse(downloads = records))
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
