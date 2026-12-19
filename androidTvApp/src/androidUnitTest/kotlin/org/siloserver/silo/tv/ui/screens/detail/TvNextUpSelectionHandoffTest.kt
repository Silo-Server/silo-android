package org.siloserver.silo.tv.ui.screens.detail

import org.siloserver.silo.network.apiv2.ApiV2Gate

import androidx.lifecycle.ViewModel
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
import kotlinx.serialization.decodeFromString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.siloserver.silo.domain.settings.ProfileSettingsController
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeAttributeKey
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.CatalogV2Api
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultMetadataAiApi
import org.siloserver.silo.network.api.MetadataAiApi
import org.siloserver.silo.model.metadata.MetadataAiStatus
import org.siloserver.silo.model.metadata.MetadataTranslationJob
import org.siloserver.silo.repository.port.LocalPlaybackProgress
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.api.SettingsApi
import org.siloserver.silo.playback.audioTrackFingerprint
import org.siloserver.silo.playback.subtitleTrackFingerprint
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.MetadataAiRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SettingsRepository
import org.siloserver.silo.repository.port.LocalTrackSelection
import org.siloserver.silo.repository.port.OutboxHandle
import org.siloserver.silo.repository.port.PersonalWrite
import org.siloserver.silo.repository.port.PersonalWriteHandle
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.repository.port.WriteOutcome
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exercises the real detail ViewModel refresh path: series -> seasons -> episodes
 * -> asynchronous target detail, including session and durable track merging.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvNextUpSelectionHandoffTest {
    @Test
    fun delayedTranslationDoesNotRestoreANewerReloadsRemovedEpisodes() = runDetailTest {
        val scenario = Scenario(suffix = "-translation-reload")
        scenario.translationPending = true
        val fixture = createFixture(scenario, acceptingTranslationApi())
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        val initialReads = scenario.completedSeasonOneReads.get()
        val oldRead = CompletableDeferred<Unit>()
        scenario.seasonOneResponses += DetailResponse(oldRead, scenario.episodesJson()
            .replace("\"pending_translation_language\":\"de\"", "\"pending_translation_language\":null"))
        fixture.viewModel.translateShownSeasonEpisodes()
        awaitCondition { scenario.seasonOneResponses.isEmpty() }

        scenario.seasonOnePageOverride = """{"items":[{"content_id":"${scenario.episodeOneId}","season_number":1,"episode_number":1,"overview":"Newer"}]}"""
        fixture.viewModel.refreshOnReturn()
        awaitCondition { fixture.viewModel.uiState.value.episodes.singleOrNull()?.overview == "Newer" }
        oldRead.complete(Unit)
        // A discarded reply keeps polling. The old implementation instead
        // publishes the removed row and treats this completed reply as final.
        awaitCondition {
            fixture.viewModel.uiState.value.episodes.any { it.contentId == scenario.episodeTwoId } ||
                scenario.completedSeasonOneReads.get() >= initialReads + 3
        }

        assertEquals(listOf(scenario.episodeOneId), fixture.viewModel.uiState.value.episodes.map { it.contentId })
        assertEquals("Newer", fixture.viewModel.uiState.value.episodes.single().overview)
        assertFalse(fixture.viewModel.uiState.value.carouselEpisodes.any { it.contentId == scenario.episodeTwoId })
    }

    @Test
    fun translationAppliesLocalProgressToNewEpisodeRows() = runDetailTest {
        val scenario = Scenario(suffix = "-translation-local-progress")
        scenario.seasonOnePageOverride = """{"items":[{"content_id":"${scenario.episodeOneId}","season_number":1,"episode_number":1,"pending_translation_language":"de"}]}"""
        val fixture = createFixture(scenario, acceptingTranslationApi())
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 2 }
        fixture.userState.progress[scenario.episodeTwoId] = LocalPlaybackProgress(201, 30.0, 120.0)
        scenario.seasonOnePageOverride = """{"items":[{"content_id":"${scenario.episodeOneId}","season_number":1,"episode_number":1},{"content_id":"${scenario.episodeTwoId}","season_number":1,"episode_number":2,"user_data":{"played":false,"is_in_progress":false}}]}"""
        fixture.viewModel.translateShownSeasonEpisodes()
        awaitCondition { fixture.viewModel.uiState.value.episodes.size == 2 }

        val inserted = fixture.viewModel.uiState.value.episodes.first { it.contentId == scenario.episodeTwoId }
        assertTrue(inserted.userData?.isInProgress == true)
        assertEquals(30.0, inserted.userData?.positionSeconds)
    }

    @Test
    fun translationAfterAFailedFirstSeasonLoadMakesTheSeasonPlayable() = runDetailTest {
        val scenario = Scenario(suffix = "-season-page-translation-recovery")
        scenario.seasonOneEpisodeFailures.set(1)
        val translationApi = object : MetadataAiApi by acceptingTranslationApi() {
            override suspend fun refreshDetail(contentId: String, scope: AuthScopeSnapshot?) =
                ApiResult.Success(SiloJson.decodeFromString<ItemDetail>(scenario.seasonOnePageJson(pendingTranslation = false)))
        }
        val fixture = createFixture(scenario, translationApi, contentId = scenario.seasonOnePageId)
        awaitCondition {
            fixture.viewModel.uiState.value.let { it.selectedSeason == 1 && !it.episodesLoading && it.detail != null }
        }
        assertTrue(fixture.viewModel.uiState.value.episodes.isEmpty(), "the first season 1 load must fail")

        fixture.viewModel.translateDescription()

        awaitCondition { fixture.viewModel.uiState.value.episodes.isNotEmpty() }
        awaitCondition { fixture.viewModel.uiState.value.nextUpTargetReady }
        assertEquals(scenario.episodeOneId, fixture.viewModel.uiState.value.nextUpEpisode?.contentId)
    }

    private fun acceptingTranslationApi() = object : MetadataAiApi {
        override suspend fun status() = ApiResult.Success(MetadataAiStatus())
        override suspend fun translateDescription(contentId: String, targetLanguage: String,
            scope: AuthScopeSnapshot?) = ApiResult.Success(
                MetadataTranslationJob("job", "season", contentId, targetLanguage, "pending"))
    }

    @Test
    fun routedEpisodeReplacesAnEarlierSeasonJump() = runDetailTest {
        val scenario = Scenario(suffix = "-routed-season-jump")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onSeasonSelected(2)
        awaitEpisode(fixture.viewModel, scenario.seasonTwoEpisodeId)
        fixture.viewModel.onSeasonSelected(1)
        awaitCondition { fixture.viewModel.uiState.value.carouselJump?.contentId == scenario.episodeOneId }
        fixture.viewModel.onEntrySeriesEpisodeRequested(scenario.episodeTwoId)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)
        assertEquals(scenario.episodeTwoId, fixture.viewModel.uiState.value.carouselJump?.contentId)
    }

    @Test
    fun selectingASeasonTheLibraryHasNoneOfShowsAnEmptyRailWithoutReadingIt() = runDetailTest {
        val scenario = Scenario(suffix = "-unavailable-season")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        awaitCondition { viewModel.uiState.value.carouselEpisodes.size == 3 }

        viewModel.onSeasonSelected(5, unavailable = true)
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeason)
            assertFalse(state.episodesLoading)
            assertEquals(emptyList(), state.episodes)
            // The old season's cards leave the rail at once, so focus can't land on them.
            assertEquals(emptyList(), state.carouselEpisodes)
            assertEquals(null, state.nextUpEpisode)
            assertFalse(state.nextUpTargetReady)
        }

        // Neither a return refresh nor a reload reads its episodes or moves the selection.
        val seasonsBefore = scenario.seasonsRequests.get()
        viewModel.refreshOnReturn()
        viewModel.loadAll()
        awaitCondition { scenario.seasonsRequests.get() > seasonsBefore && !viewModel.uiState.value.seasonsLoading }
        delay(50)
        assertEquals(5, viewModel.uiState.value.selectedSeason)
        assertEquals(0, scenario.seasonFiveReads.get())

        viewModel.onSeasonSelected(1)
        awaitEpisode(viewModel, scenario.episodeOneId)
        assertEquals(1, viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun aSelectedSeasonThePickerNoLongerListsFallsBackToTheOpeningSeason() = runDetailTest {
        // Back from a cast page: the page's new season list may no longer list
        // the season selected before (its read failed, or another library gained it).
        val scenario = Scenario(suffix = "-unavailable-season-stranded")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        viewModel.onSeasonSelected(5, unavailable = true)

        // Still listed: kept.
        viewModel.reconcileUnavailableSelection(setOf(5))
        assertEquals(5, viewModel.uiState.value.selectedSeason)

        viewModel.reconcileUnavailableSelection(emptySet())
        assertEquals(1, viewModel.uiState.value.selectedSeason)
        awaitEpisode(viewModel, scenario.episodeOneId)

        // A library season is never moved.
        viewModel.reconcileUnavailableSelection(emptySet())
        assertEquals(1, viewModel.uiState.value.selectedSeason)
        assertEquals(0, scenario.seasonFiveReads.get())
    }

    @Test
    fun aStrandedSelectionFallsBackToTheSeasonTheRouteOpenedOn() = runDetailTest {
        // A series page opened from a Season 2 card: the series detail has no
        // season number, so only the route says where the page opened.
        val scenario = Scenario(suffix = "-unavailable-season-route-entry")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        viewModel.onSeasonSelected(5, unavailable = true)

        viewModel.reconcileUnavailableSelection(emptySet(), openingSeasonNumber = 2)
        assertEquals(2, viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun aFailedFallbackReadKeepsTheFallbackSelectedAndReadsOnce() = runDetailTest {
        // The screen re-runs reconciliation whenever the selection changes, so
        // a rollback to season 5 would read season 1 again for as long as the
        // outage lasts.
        val scenario = Scenario(suffix = "-unavailable-season-failed-fallback")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        viewModel.onSeasonSelected(5, unavailable = true)
        scenario.seasonOneEpisodeFailures.set(Int.MAX_VALUE)

        repeat(3) {
            viewModel.reconcileUnavailableSelection(emptySet())
            awaitCondition { !viewModel.uiState.value.episodesLoading }
            delay(50)
        }

        assertEquals(1, viewModel.uiState.value.selectedSeason)
        assertEquals(1, Int.MAX_VALUE - scenario.seasonOneEpisodeFailures.get())
    }

    @Test
    fun aWithdrawnSeasonsCardsLeaveTheRailWhenItsFallbackReadFails() = runDetailTest {
        // Season 5's last file is removed while it is selected. Season 1 never
        // loads, so nothing caches it and the fallback read fails.
        val scenario = Scenario(suffix = "-withdrawn-season-failed-fallback")
        scenario.seasonFiveInLibrary = true
        scenario.seasonOneEpisodeFailures.set(Int.MAX_VALUE)
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitCondition {
            viewModel.uiState.value.let { it.selectedSeason == 1 && it.seasons.isNotEmpty() && !it.episodesLoading }
        }
        viewModel.onSeasonSelected(5)
        awaitCondition {
            viewModel.uiState.value.let { state ->
                !state.episodesLoading && state.episodes.any { it.contentId == scenario.seasonFiveEpisodeId }
            }
        }

        scenario.seasonFiveInLibrary = false
        viewModel.refreshOnReturn()
        awaitCondition { viewModel.uiState.value.seasons.none { it.seasonNumber == 5 } }
        awaitCondition { !viewModel.uiState.value.episodesLoading }

        viewModel.reconcileUnavailableSelection(emptySet())
        awaitCondition { !viewModel.uiState.value.episodesLoading }
        delay(50)

        viewModel.uiState.value.let { state ->
            assertEquals(1, state.selectedSeason)
            assertTrue(state.episodes.none { it.seasonNumber == 5 })
            assertTrue(state.carouselEpisodes.none { it.seasonNumber == 5 })
            assertNull(state.nextUpEpisode)
        }
    }

    @Test
    fun aSelectedSeasonThatLeftTheLibraryWhileAwayKeepsNoneOfItsEpisodes() = runDetailTest {
        // Season 5 is shown; while the viewer is on another page its files are
        // removed. On return the season list (which no longer holds it) and
        // the season's failed episode read answer in either order, or the list
        // answers before the read starts. The season stays selected as a
        // missing one, with none of its old episodes and nothing to play.
        for (failure in listOf(HttpStatusCode.NotFound, HttpStatusCode.InternalServerError)) {
            for (order in WithdrawnSeasonOrder.entries) {
                val case = "${failure.value} $order"
                // Answers on this thread, so each completed gate below is
                // handled in full, one answer at a time, before the next.
                val scenario = Scenario(
                    suffix = "-season-left-while-away-${failure.value}-$order",
                    engineDispatcher = Dispatchers.Unconfined,
                )
                scenario.seasonFiveInLibrary = true
                val viewModel = createFixture(scenario).viewModel
                awaitEpisode(viewModel, scenario.episodeOneId)
                viewModel.onSeasonSelected(5)
                awaitCondition { viewModel.uiState.value.nextUpEpisode?.contentId == scenario.seasonFiveEpisodeId }

                scenario.seasonFiveInLibrary = false
                scenario.seasonFiveFailure = failure
                val seasonsGate = CompletableDeferred<Unit>()
                val readGate = CompletableDeferred<Unit>()
                if (order != WithdrawnSeasonOrder.ListBeforeRead) {
                    scenario.seasonsGate = seasonsGate
                    scenario.seasonFiveEpisodesGate = readGate
                }
                viewModel.refreshOnReturn()
                when (order) {
                    WithdrawnSeasonOrder.ReadFailsFirst -> {
                        assertEquals(1, scenario.seasonFiveReads.get(), case)
                        readGate.complete(Unit)
                        seasonsGate.complete(Unit)
                    }
                    WithdrawnSeasonOrder.ListFirst -> {
                        assertEquals(1, scenario.seasonFiveReads.get(), case)
                        seasonsGate.complete(Unit)
                        readGate.complete(Unit)
                    }
                    WithdrawnSeasonOrder.ListBeforeRead -> assertEquals(0, scenario.seasonFiveReads.get(), case)
                }

                viewModel.uiState.value.let { state ->
                    assertTrue(state.seasons.none { it.seasonNumber == 5 }, case)
                    assertEquals(5, state.selectedSeason, case)
                    assertEquals(emptyList(), state.episodes, case)
                    assertTrue(state.carouselEpisodes.none { it.seasonNumber == 5 }, case)
                    assertNull(state.nextUpEpisode, case)
                    assertFalse(state.nextUpTargetReady, case)
                }
            }
        }
    }

    private enum class WithdrawnSeasonOrder { ReadFailsFirst, ListFirst, ListBeforeRead }

    @Test
    fun aFailedSwitchBackToTheLibraryKeepsASeasonTheLibraryHasNoneOfUnread() = runDetailTest {
        val scenario = Scenario(suffix = "-unavailable-season-failed-switch")
        // Season 1 never loads, so nothing caches it and the switch back to it fails.
        scenario.seasonOneEpisodeFailures.set(Int.MAX_VALUE)
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitCondition {
            viewModel.uiState.value.let { it.selectedSeason == 1 && it.seasons.isNotEmpty() && !it.episodesLoading }
        }

        viewModel.onSeasonSelected(5, unavailable = true)
        viewModel.onSeasonSelected(1)
        awaitCondition { viewModel.uiState.value.let { it.selectedSeason == 5 && !it.episodesLoading } }

        val seasonsBefore = scenario.seasonsRequests.get()
        viewModel.refreshOnReturn()
        viewModel.loadAll()
        awaitCondition { scenario.seasonsRequests.get() > seasonsBefore && !viewModel.uiState.value.seasonsLoading }
        delay(50)
        assertEquals(5, viewModel.uiState.value.selectedSeason)
        assertEquals(0, scenario.seasonFiveReads.get())
    }

    @Test
    fun aSelectedSeasonTheLibraryHadNoneOfLoadsItsEpisodesOnceItGainsAFile() = runDetailTest {
        val scenario = Scenario(suffix = "-unavailable-season-gains-file")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        viewModel.onSeasonSelected(5, unavailable = true)

        scenario.seasonFiveInLibrary = true
        viewModel.refreshOnReturn()
        awaitCondition { viewModel.uiState.value.episodes.isNotEmpty() }
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeason)
            assertEquals(listOf(scenario.seasonFiveEpisodeId), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun aSeasonThatGainedAFileWhileAwayStaysSelectedWhenThePickerAnswersFirst() = runDetailTest {
        // Back on the page, the picker's new list (which no longer lists
        // season 5, as it gained a file) answers before the library's seasons do.
        val scenario = Scenario(suffix = "-unavailable-season-gains-file-late")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        viewModel.onSeasonSelected(5, unavailable = true)

        scenario.seasonFiveInLibrary = true
        val seasonsBefore = scenario.seasonsRequests.get()
        scenario.seasonsGate = CompletableDeferred()
        viewModel.refreshOnReturn()
        awaitCondition { scenario.seasonsRequests.get() > seasonsBefore }
        viewModel.reconcileUnavailableSelection(emptySet())
        assertEquals(5, viewModel.uiState.value.selectedSeason)

        scenario.seasonsGate?.complete(Unit)
        awaitCondition { viewModel.uiState.value.episodes.isNotEmpty() }
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeason)
            assertEquals(listOf(scenario.seasonFiveEpisodeId), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun aListThatSettlesWhileThePageIsOffScreenWaitsForTheReturnRefresh() = runDetailTest {
        // Back from a cast page, the picker's new list (which no longer lists
        // season 5, as it gained a file) answers while the page is still coming
        // back, before its return refresh has started.
        val scenario = Scenario(suffix = "-unavailable-season-settles-off-screen")
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)
        viewModel.onSeasonSelected(5, unavailable = true)

        scenario.seasonFiveInLibrary = true
        viewModel.onRoutePaused()
        viewModel.reconcileUnavailableSelection(emptySet())
        delay(50)
        assertEquals(5, viewModel.uiState.value.selectedSeason)

        val seasonsBefore = scenario.seasonsRequests.get()
        scenario.seasonsGate = CompletableDeferred()
        viewModel.refreshOnReturn()
        awaitCondition { scenario.seasonsRequests.get() > seasonsBefore }
        assertEquals(5, viewModel.uiState.value.selectedSeason)
        scenario.seasonsGate?.complete(Unit)
        awaitCondition { viewModel.uiState.value.episodes.isNotEmpty() }
        viewModel.uiState.value.let { state ->
            assertEquals(5, state.selectedSeason)
            assertEquals(listOf(scenario.seasonFiveEpisodeId), state.episodes.map { it.contentId })
        }
    }

    @Test
    fun aSeasonThatLeftTheLibraryLeavesTheRailWhileAnotherIsSelected() = runDetailTest {
        // Seasons 1, 2 and 5 are on the rail with season 1 selected. Season 5's
        // last file is removed while the viewer is away; back on the page the
        // episode read answers before the library's seasons do.
        val scenario = Scenario(suffix = "-unselected-season-leaves")
        scenario.seasonFiveInLibrary = true
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitCondition {
            viewModel.uiState.value.let { it.selectedSeason == 1 && it.seasons.any { s -> s.seasonNumber == 5 } && !it.episodesLoading }
        }
        viewModel.onSeasonSelected(5)
        awaitCondition { viewModel.uiState.value.episodes.any { it.contentId == scenario.seasonFiveEpisodeId } }
        viewModel.onSeasonSelected(1)
        awaitCondition {
            viewModel.uiState.value.let { state ->
                state.selectedSeason == 1 && state.carouselEpisodes.map { it.seasonNumber }.distinct() == listOf(1, 2, 5)
            }
        }

        scenario.seasonFiveInLibrary = false
        val readsBefore = scenario.completedSeasonOneReads.get()
        val seasonsBefore = scenario.seasonsRequests.get()
        scenario.seasonsGate = CompletableDeferred()
        viewModel.refreshOnReturn()
        awaitCondition { scenario.completedSeasonOneReads.get() > readsBefore && scenario.seasonsRequests.get() > seasonsBefore }
        delay(100)
        scenario.seasonsGate?.complete(Unit)
        awaitCondition { viewModel.uiState.value.seasons.none { it.seasonNumber == 5 } }
        delay(50)

        viewModel.uiState.value.let { state ->
            assertEquals(1, state.selectedSeason)
            assertEquals(listOf(1, 2), state.carouselEpisodes.map { it.seasonNumber }.distinct())
        }
    }

    @Test
    fun aWatchedWriteThatEndsOnASeasonTheLibraryHasNoneOfReadsNoEpisodes() = runDetailTest {
        val scenario = Scenario(suffix = "-unavailable-season-watched-write")
        val writeGate = CompletableDeferred<Unit>()
        scenario.episodeOneWatchGate = writeGate
        val fixture = createFixture(scenario)
        val viewModel = fixture.viewModel
        awaitEpisode(viewModel, scenario.episodeOneId)

        viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        viewModel.onSeasonSelected(5, unavailable = true)
        val seasonsBefore = scenario.seasonsRequests.get()
        writeGate.complete(Unit)
        // The write's season list refresh is its last step.
        awaitCondition { scenario.seasonsRequests.get() > seasonsBefore }
        delay(50)
        assertEquals(5, viewModel.uiState.value.selectedSeason)
        assertEquals(0, scenario.seasonFiveReads.get())
    }

    @Test
    fun mixedCaseSeriesPublishesAndPrefetchesTheCarousel() = runDetailTest {
        val scenario = Scenario(suffix = "-mixed-case", seriesType = "Series")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun returningToLoadedEpisodeCancelsPendingSeasonJump() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-cancel-jump")
        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onSeasonSelected(2)
        fixture.viewModel.onSeriesEpisodeActivated(scenario.episodeTwoId)
        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
        assertEquals(null, fixture.viewModel.uiState.value.carouselJump)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)
    }

    @Test
    fun focusingAnotherSeasonsGapSelectsThatSeasonWithoutChangingPlayTarget() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-gap-focus")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }

        fixture.viewModel.onSeriesGapFocused(2)
        assertEquals(2, fixture.viewModel.uiState.value.selectedSeason)
        assertEquals(listOf(scenario.seasonTwoEpisodeId), fixture.viewModel.uiState.value.episodes.map { it.contentId })
        // A gap has no file to play: the Play target stays where it was.
        assertEquals(scenario.episodeOneId, fixture.viewModel.uiState.value.nextUpEpisode?.contentId)
        assertEquals(3, fixture.viewModel.uiState.value.carouselEpisodes.size)

        fixture.viewModel.onSeriesGapFocused(1)
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
        // A season outside the loaded window leaves the selection alone.
        fixture.viewModel.onSeriesGapFocused(9)
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun pickingTheSeasonAGapSelectedPlaysThatSeason() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-gap-pick")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        fixture.viewModel.onSeriesGapFocused(2)
        assertEquals(scenario.episodeOneId, fixture.viewModel.uiState.value.nextUpEpisode?.contentId)

        // OK on the Season 2 chip the gap selected: the hero leaves the gap
        // for Season 2's own episode, not Season 1's.
        fixture.viewModel.onSeasonSelected(2)
        awaitEpisode(fixture.viewModel, scenario.seasonTwoEpisodeId)
        assertEquals(2, fixture.viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun prefetchedSeasonExtendsRailWithoutChangingPlayTarget() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-prefetch")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
        assertEquals(scenario.episodeOneId, fixture.viewModel.uiState.value.nextUpEpisode?.contentId)

        fixture.viewModel.onSeriesEpisodeActivated(scenario.seasonTwoEpisodeId)
        awaitEpisode(fixture.viewModel, scenario.seasonTwoEpisodeId)
        assertEquals(2, fixture.viewModel.uiState.value.selectedSeason)
        assertEquals(listOf(scenario.seasonTwoEpisodeId), fixture.viewModel.uiState.value.episodes.map { it.contentId })

        fixture.viewModel.onSeriesEpisodeActivated(scenario.episodeTwoId)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun delayedEdgeRequestsFocusOnlyAfterItsPageArrives() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-delayed")
        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onSeriesEpisodeActivated(scenario.episodeTwoId)
        fixture.viewModel.onCarouselEdgeRequested(scenario.episodeTwoId, 1)
        assertEquals(null, fixture.viewModel.uiState.value.carouselJump)
        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitCondition { fixture.viewModel.uiState.value.carouselJump != null }
        assertEquals(scenario.seasonTwoEpisodeId, fixture.viewModel.uiState.value.carouselJump?.contentId)
        assertTrue(fixture.viewModel.uiState.value.carouselJump?.requestFocus == true)
        // It can land on the season's leading gap card: focusing that clears it, as an episode does.
        fixture.viewModel.onSeriesGapFocused(2)
        assertEquals(null, fixture.viewModel.uiState.value.carouselJump)
    }

    @Test
    fun leavingRailCancelsPendingEdgeFocus() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-focus-cancel")
        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onCarouselEdgeRequested(scenario.episodeTwoId, 1)
        fixture.viewModel.onCarouselFocusLost()
        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        assertEquals(null, fixture.viewModel.uiState.value.carouselJump)
    }

    @Test
    fun backingOntoTheSelectedSeasonsGapCancelsPendingEdgeFocus() = runDetailTest {
        val scenario = Scenario(suffix = "-continuous-gap-cancel")
        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        // Right at Season 1's edge while Season 2 loads, then back onto a Season 1 gap card.
        fixture.viewModel.onCarouselEdgeRequested(scenario.episodeTwoId, 1)
        fixture.viewModel.onSeriesGapFocused(1)
        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitCondition { fixture.viewModel.uiState.value.carouselEpisodes.size == 3 }
        assertEquals(null, fixture.viewModel.uiState.value.carouselJump)
        assertEquals(1, fixture.viewModel.uiState.value.selectedSeason)
    }

    @Test
    fun cancelledPriorSeasonCannotEndReplacementLoad() = runDetailTest {
        val scenario = Scenario(suffix = "-cancelled-season-owner")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        scenario.seasonOneEpisodesGate = CompletableDeferred()
        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        fixture.viewModel.onSeasonSelected(2)
        awaitCondition {
            fixture.viewModel.uiState.value.let { it.selectedSeason == 2 && it.episodesLoading }
        }

        fixture.viewModel.onSeasonSelected(1)
        awaitCondition { fixture.viewModel.uiState.value.selectedSeason == 1 }
        delay(20)

        assertTrue(
            fixture.viewModel.uiState.value.episodesLoading,
            "a canceled season request must not end the replacement request's loading state",
        )

        scenario.seasonOneEpisodesGate?.complete(Unit)
        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitCondition {
            fixture.viewModel.uiState.value.let { state ->
                !state.episodesLoading && state.episodes.all { it.seasonNumber == 1 }
            }
        }
    }

    @Test
    fun seasonRefreshStartedAfterSelectionKeepsThatSelection() = runDetailTest {
        val scenario = Scenario(suffix = "-season-refresh-after-selection")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        fixture.viewModel.onSeasonSelected(2)
        awaitCondition {
            fixture.viewModel.uiState.value.episodes.any { it.seasonNumber == 2 }
        }

        val seasonsBeforeRefresh = scenario.seasonsRequests.get()
        scenario.seasonsGate = CompletableDeferred()
        fixture.viewModel.loadAll()
        awaitCondition { scenario.seasonsRequests.get() > seasonsBeforeRefresh }

        scenario.seasonsGate?.complete(Unit)
        awaitCondition { !fixture.viewModel.uiState.value.seasonsLoading }

        assertEquals(2, fixture.viewModel.uiState.value.selectedSeason)
        assertTrue(fixture.viewModel.uiState.value.episodes.all { it.seasonNumber == 2 })
    }

    @Test
    fun delayedSeasonRefreshPreservesNewerSelectionAndInvalidatesOldPlayTarget() = runDetailTest {
        val scenario = Scenario(suffix = "-season-refresh")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        val seasonsBeforeRefresh = scenario.seasonsRequests.get()
        scenario.seasonsGate = CompletableDeferred()
        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        fixture.viewModel.loadAll()
        awaitCondition { scenario.seasonsRequests.get() > seasonsBeforeRefresh }

        fixture.viewModel.onSeasonSelected(2)
        awaitCondition {
            fixture.viewModel.uiState.value.let { it.selectedSeason == 2 && it.episodesLoading }
        }
        assertEquals(
            scenario.episodeOneId,
            fixture.viewModel.uiState.value.nextUpEpisode?.contentId,
            "the previous target stays rendered so the action row keeps its geometry",
        )
        assertFalse(
            fixture.viewModel.uiState.value.nextUpTargetReady,
            "the placeholder must not remain playable while season 2 loads",
        )

        scenario.seasonsGate?.complete(Unit)
        awaitCondition { !fixture.viewModel.uiState.value.seasonsLoading }
        assertEquals(
            2,
            fixture.viewModel.uiState.value.selectedSeason,
            "a late seasons refresh must not replay its older initial selection",
        )

        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitCondition {
            fixture.viewModel.uiState.value.episodes.any { it.seasonNumber == 2 }
        }
        assertEquals(2, fixture.viewModel.uiState.value.selectedSeason)
        assertTrue(fixture.viewModel.uiState.value.nextUpTargetReady)
    }

    @Test
    fun showSeriesInfoWhileSeasonLoadsKeepsThePreviousSeasonUnplayable() = runDetailTest {
        val scenario = Scenario(suffix = "-series-info-during-season-load")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onSeriesEpisodeActivated(scenario.episodeTwoId)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)

        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        fixture.viewModel.onSeasonSelected(2)
        awaitCondition {
            fixture.viewModel.uiState.value.let { it.selectedSeason == 2 && it.episodesLoading }
        }
        fixture.viewModel.onSeriesEpisodeActivated(null)

        assertFalse(
            fixture.viewModel.uiState.value.nextUpTargetReady,
            "Show Series Info must not make a season 1 episode playable while season 2 loads",
        )

        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitEpisode(fixture.viewModel, scenario.seasonTwoEpisodeId)
        assertEquals(2, fixture.viewModel.uiState.value.selectedSeason)
        assertTrue(fixture.viewModel.uiState.value.nextUpTargetReady)
    }

    @Test
    fun watchingAPlaceholderEpisodeWhileSeasonLoadsKeepsThePreviousSeasonUnplayable() = runDetailTest {
        val scenario = Scenario(suffix = "-watched-during-season-load")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        scenario.seasonTwoEpisodesGate = CompletableDeferred()
        fixture.viewModel.onSeasonSelected(2)
        awaitCondition {
            fixture.viewModel.uiState.value.let { it.selectedSeason == 2 && it.episodesLoading }
        }
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)

        assertFalse(
            fixture.viewModel.uiState.value.nextUpTargetReady,
            "watching a season 1 placeholder must not make season 1 playable while season 2 loads",
        )

        scenario.seasonTwoEpisodesGate?.complete(Unit)
        awaitEpisode(fixture.viewModel, scenario.seasonTwoEpisodeId)
        assertTrue(fixture.viewModel.uiState.value.nextUpTargetReady)
    }

    @Test
    fun aFoldedEntryEpisodeFollowsItsRowsRefreshedWatchState() = runDetailTest {
        val scenario = Scenario(suffix = "-folded-refresh")
        // Ten minutes into a 50-minute video offers Resume; marked watched,
        // its position resets.
        fun page(played: Boolean) = """{"items":[{"content_id":"${scenario.episodeOneId}","season_number":1,"episode_number":1,"episode_number_end":2,"spanned_episodes":[{"content_id":"${scenario.episodeTwoId}","episode_number":2}],"user_data":{"played":$played,"is_in_progress":${!played},"position_seconds":${if (played) 0.0 else 600.0},"duration_seconds":3000.0}}]}"""
        scenario.seasonOnePageOverride = page(played = false)
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onEntrySeriesEpisodeRequested(scenario.episodeTwoId)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)
        assertEquals(true, fixture.viewModel.uiState.value.nextUpEpisode?.userData?.isInProgress)
        assertEquals(600.0, fixture.viewModel.uiState.value.nextUpEpisode?.userData?.resumePositionSeconds())

        // Marked watched elsewhere: the folded page must not keep offering Resume.
        scenario.seasonOnePageOverride = page(played = true)
        fixture.viewModel.refreshOnReturn()
        awaitCondition { fixture.viewModel.uiState.value.episodes.singleOrNull()?.userData?.played == true }
        awaitCondition(timeoutMs = 5_000) { fixture.viewModel.uiState.value.nextUpEpisode?.userData?.played == true }
        val nextUp = fixture.viewModel.uiState.value.nextUpEpisode
        assertEquals(scenario.episodeTwoId, nextUp?.contentId)
        assertNull(nextUp?.userData?.resumePositionSeconds())
    }

    @Test
    fun focusedSeriesEpisodeBecomesHeroPlayAndSelectorTarget() = runDetailTest {
        val scenario = Scenario(suffix = "-focus-target")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        fixture.viewModel.onSeriesEpisodeActivated(scenario.episodeTwoId)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)

        val state = fixture.viewModel.uiState.value
        assertEquals(scenario.episodeTwoId, state.nextUpEpisode?.contentId)
        assertEquals(scenario.episodeTwoId, state.nextUpPlaybackDetail?.contentId)
    }

    @Test
    fun absentVersionCodecAndContainerDecodeAsNull() = runDetailTest {
        val scenario = Scenario(
            suffix = "-null-version-metadata",
            oldVersions = listOf(version(101, "1080p", codec = null, container = null)),
        )
        val fixture = createFixture(scenario)

        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        val version = fixture.viewModel.uiState.value.nextUpPlaybackDetail?.versions?.single()
        assertNull(version?.codecVideo)
        assertNull(version?.container)
    }

    @Test
    fun changingNextUpResolvesOldSourceAgainstNewEpisodeFiles() = runDetailTest {
        val scenario = Scenario(
            suffix = "-source",
            oldVersions = listOf(version(101, "720p"), version(102, "1080p", codec = "hevc")),
            newVersions = listOf(version(201, "480p"), version(202, "1080p", codec = "hevc")),
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpVersionSelected(102)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertEquals(202, fixture.viewModel.uiState.value.selectedNextUpFileId)
    }

    @Test
    fun changingNextUpResolvesSubtitleAtDifferentCombinedIndex() = runDetailTest {
        val french = subtitle(index = 4, language = "fre", external = true, title = "French")
        val scenario = Scenario(
            suffix = "-subtitle-index",
            oldVersions = listOf(
                version(
                    101,
                    "1080p",
                    subtitles = listOf(
                        subtitle(index = 9, language = "eng"),
                        french,
                    ),
                ),
            ),
            newVersions = listOf(
                version(
                    201,
                    "1080p",
                    subtitles = listOf(
                        subtitle(index = 2, language = "spa", external = true),
                        subtitle(index = 8, language = "eng"),
                        french.copy(index = 7),
                    ),
                ),
            ),
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        // Old combined index 0 is the sole external track. On the target,
        // French is the second external track and therefore combined index 1.
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertEquals(1, fixture.viewModel.uiState.value.selectedNextUpSubtitleIndex)
    }

    @Test
    // Auto shows the best file for the preference, not the last-played one
    // (#898), so the subtitle pick resolves against the 1080p files.
    fun lastPlayedFileDoesNotPickTheAutoSourceTheSubtitleResolvesAgainst() = runDetailTest {
        val scenario = Scenario(
            suffix = "-auto-source-subtitle",
            oldVersions = listOf(
                version(101, "1080p", subtitles = listOf(subtitle(1, "eng"))),
                version(102, "720p", subtitles = listOf(subtitle(2, "fre", external = true))),
            ),
            newVersions = listOf(
                version(201, "1080p", subtitles = listOf(subtitle(3, "eng"))),
                version(
                    202,
                    "720p",
                    subtitles = listOf(
                        subtitle(4, "spa", external = true),
                        subtitle(5, "fre", external = true),
                    ),
                ),
            ),
            oldLastFileId = 102,
            newLastFileId = 202,
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertNull(fixture.viewModel.uiState.value.selectedNextUpFileId)
        assertEquals(0, fixture.viewModel.uiState.value.selectedNextUpSubtitleIndex)
    }

    @Test
    fun preferredQualityAutoSourceCapturesAndResolvesSubtitleAgainstTheDisplayedVersions() = runDetailTest {
        val scenario = Scenario(
            suffix = "-preferred-quality-subtitle",
            oldVersions = listOf(
                version(101, "1080p", subtitles = listOf(subtitle(1, "eng"))),
                version(102, "720p", subtitles = listOf(subtitle(2, "fre", external = true))),
            ),
            newVersions = listOf(
                version(201, "1080p", subtitles = listOf(subtitle(3, "eng"))),
                version(
                    202,
                    "720p",
                    subtitles = listOf(
                        subtitle(4, "spa", external = true),
                        subtitle(5, "fre", external = true),
                    ),
                ),
            ),
            preferredQuality = "720p",
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertNull(fixture.viewModel.uiState.value.selectedNextUpFileId)
        assertEquals(1, fixture.viewModel.uiState.value.selectedNextUpSubtitleIndex)
    }

    @Test
    fun explicitOffRemainsOffAcrossNextUpRefresh() = runDetailTest {
        val scenario = Scenario(suffix = "-off")
        TvDetailTrackSelectionSession.remember(
            scenario.episodeTwoId,
            fileId = 201,
            audio = null,
            subtitle = 0,
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpSubtitleTrackSelected(-1)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertEquals(-1, fixture.viewModel.uiState.value.selectedNextUpSubtitleIndex)
    }

    @Test
    fun missingExplicitSubtitleUsesAutoAndDoesNotRestoreTargetDurableSubtitle() = runDetailTest {
        val oldFrench = subtitle(index = 4, language = "fre", external = true, title = "French")
        val targetEnglish = subtitle(index = 8, language = "eng", title = "English")
        val targetAudio = listOf(
            AudioTrack(index = 3, codec = "aac", language = "eng"),
            AudioTrack(index = 7, codec = "ac3", language = "jpn"),
        )
        val scenario = Scenario(
            suffix = "-missing-subtitle",
            oldVersions = listOf(version(101, "1080p", subtitles = listOf(oldFrench))),
            newVersions = listOf(
                version(201, "1080p", subtitles = listOf(targetEnglish), audio = targetAudio),
            ),
        )
        val fixture = createFixture(scenario)
        fixture.userState.saved[scenario.episodeTwoId to 201] = LocalTrackSelection(
            audioFingerprint = audioTrackFingerprint(targetAudio[1]),
            subtitleFingerprint = subtitleTrackFingerprint(targetEnglish),
        )
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        val state = fixture.viewModel.uiState.value
        assertNull(state.selectedNextUpSubtitleIndex)
        assertEquals(1, state.selectedNextUpAudioIndex, "durable audio behavior stays unchanged")
    }

    @Test
    fun autoAllowsExistingTargetDurableSubtitleRestore() = runDetailTest {
        val targetEnglish = subtitle(index = 8, language = "eng", title = "English")
        val scenario = Scenario(
            suffix = "-auto-durable",
            newVersions = listOf(version(201, "1080p", subtitles = listOf(targetEnglish))),
        )
        val fixture = createFixture(scenario)
        fixture.userState.saved[scenario.episodeTwoId to 201] = LocalTrackSelection(
            audioFingerprint = null,
            subtitleFingerprint = subtitleTrackFingerprint(targetEnglish),
        )
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertEquals(0, fixture.viewModel.uiState.value.selectedNextUpSubtitleIndex)
    }

    @Test
    fun nextUpRefreshAfterPlaybackDropsARefusedEpisodeButKeepsItOnATransientFailure() = runDetailTest {
        val scenario = Scenario(suffix = "-return-refresh")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fun playbackReturned() = TvDetailTrackSelectionSession.rememberPlaybackReturn(
            contentId = scenario.episodeOneId,
            fileId = 101,
            audio = null,
            subtitle = null,
            positionSeconds = 12.0,
            durationSeconds = 120.0,
        )

        // A transient failure keeps the Next Up episode on screen.
        scenario.episodeOneFailure = HttpStatusCode.ServiceUnavailable
        val before = scenario.episodeOneRequests.get()
        playbackReturned()
        fixture.viewModel.refreshOnReturn()
        awaitCondition { scenario.episodeOneRequests.get() > before }
        delay(20)
        assertEquals(scenario.episodeOneId, fixture.viewModel.uiState.value.nextUpPlaybackDetail?.contentId)

        // A refusal clears it, as the Next Up load does.
        scenario.episodeOneFailure = HttpStatusCode.NotFound
        playbackReturned()
        fixture.viewModel.refreshOnReturn()
        awaitCondition { fixture.viewModel.uiState.value.nextUpPlaybackDetail == null }
    }

    @Test
    fun returnRefreshShowsTheServerResumePointOnceTheStopHasSettled() = runDetailTest {
        val versions = listOf(
            version(102, "2160p", subtitles = listOf(subtitle(0, "eng"))),
            version(101, "1080p", subtitles = listOf(subtitle(0, "eng"), subtitle(1, "spa"))),
        )
        val scenario = Scenario(suffix = "-settled-return", oldVersions = versions)
        val fixture = createFixture(scenario, contentId = scenario.episodeOneId)
        // Spanish is the subtitle saved for the theatrical cut.
        fixture.userState.saved[scenario.episodeOneId to 101] = LocalTrackSelection(
            audioFingerprint = null,
            subtitleFingerprint = subtitleTrackFingerprint(subtitle(1, "spa")),
        )
        awaitCondition { fixture.viewModel.uiState.value.detail?.contentId == scenario.episodeOneId }
        // Each answer carries its own title, so the test waits for that answer to land.
        // The two files are two cuts, so the last-played file picks the cut.
        fun detailWithUserData(title: String, userData: String) =
            itemDetailJson(scenario.episodeOneId, versions)
                .replace(""""file_id":"101",""", """"file_id":"101","edition_key":"theatrical",""")
                .replace(""""file_id":"102",""", """"file_id":"102","edition_key":"directors-cut",""")
                .replace(""""title":"Episode"""", """"title":"$title"""")
                .replace(""""user_data":{"last_file_id":null}""", """"user_data":$userData""")
        suspend fun returnFromPlayer(exitSeconds: Double, serverUserData: String) {
            val title = "After $exitSeconds"
            scenario.episodeOneResponses.addLast(DetailResponse(null, detailWithUserData(title, serverUserData)))
            TvDetailTrackSelectionSession.rememberPlaybackReturn(
                contentId = scenario.episodeOneId,
                // Played the director's cut on Auto, with its English subtitles.
                fileId = 102,
                audio = null,
                subtitle = 0,
                positionSeconds = exitSeconds,
                durationSeconds = 7200.0,
            )
            fixture.viewModel.refreshOnReturn()
            awaitCondition { fixture.viewModel.uiState.value.detail?.title == title }
        }

        // Restarted at 50:00 and stopped at 2:00, under the minimum resume
        // share: the server kept 50:00, and the page must offer that.
        returnFromPlayer(
            exitSeconds = 120.0,
            serverUserData = """{"is_in_progress":true,"position_seconds":3000.0,"duration_seconds":7200.0,"last_file_id":"101"}""",
        )
        assertEquals(3000.0, fixture.viewModel.uiState.value.detail?.userData?.positionSeconds)
        // That resume point is in the theatrical cut, so the page opens on it,
        // with the subtitle saved for that cut, not the other cut's pick.
        val state = fixture.viewModel.uiState.value
        assertEquals(101, state.detail?.userData?.lastFileId)
        assertEquals(101, selectTvDetailDisplayVersion(state.detail, state.selectedFileId, state.selectedEditionId, state.preferredQuality)?.fileId)
        assertEquals(1, state.selectedSubtitleIndex)

        // A first 40 s of a title: the server kept no resume point, so Play.
        returnFromPlayer(exitSeconds = 40.0, serverUserData = """{"played":false}""")
        val userData = fixture.viewModel.uiState.value.detail?.userData
        assertNull(userData?.positionSeconds)
        assertFalse(userData?.isInProgress == true)
    }

    @Test
    fun staleRefreshCompletionCannotApplyHandoffToAnotherEpisode() = runDetailTest {
        val scenario = Scenario(suffix = "-stale")
        scenario.episodeOneWatchGate = CompletableDeferred()
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        val staleGate = CompletableDeferred<Unit>()
        val freshGate = CompletableDeferred<Unit>()
        scenario.episodeOneResponses.addLast(
            DetailResponse(staleGate, itemDetailJson(scenario.episodeOneId, listOf(version(801, "720p")))),
        )
        scenario.episodeOneResponses.addLast(
            DetailResponse(freshGate, itemDetailJson(scenario.episodeOneId, listOf(version(901, "2160p")))),
        )
        scenario.episodeOneDefaultVersions = listOf(version(901, "2160p"))

        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, false)
        awaitCondition { scenario.pendingEpisodeOneResponses.get() == 1 }
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, false)
        staleGate.complete(Unit)
        awaitCondition { scenario.pendingEpisodeOneResponses.get() == 0 }
        delay(20)

        assertNotEquals(
            801,
            fixture.viewModel.uiState.value.nextUpPlaybackDetail?.versions?.singleOrNull()?.fileId,
        )
        freshGate.complete(Unit)
        awaitCondition {
            fixture.viewModel.uiState.value.nextUpPlaybackDetail?.versions?.singleOrNull()?.fileId == 901
        }
    }

    @Test
    fun carriedSelectionIsNotPersistedBeforeExplicitUserInput() = runDetailTest {
        val scenario = Scenario(
            suffix = "-no-persist",
            oldVersions = listOf(version(101, "1080p", subtitles = listOf(subtitle(4, "fre", external = true)))),
            newVersions = listOf(version(201, "1080p", subtitles = listOf(subtitle(7, "fre", external = true)))),
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpVersionSelected(101)
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)
        awaitCondition { fixture.userState.writes.isNotEmpty() }
        fixture.userState.writes.clear()

        advanceToEpisodeTwo(fixture.viewModel, scenario)

        assertTrue(fixture.userState.writes.none { it.contentId == scenario.episodeTwoId })
        assertNull(TvDetailTrackSelectionSession.recall(scenario.episodeTwoId))
    }

    @Test
    fun profileOrServerChangeClearsPendingNextUpHandoff() = runDetailTest {
        for (kind in listOf(IdentityTransitionKind.PROFILE_SWITCH, IdentityTransitionKind.SERVER_SWITCH)) {
            val scenario = Scenario(suffix = "-${kind.name.lowercase()}")
            val gate = CompletableDeferred<Unit>()
            scenario.episodeTwoGate = gate
            val fixture = createFixture(scenario)
            awaitEpisode(fixture.viewModel, scenario.episodeOneId)
            fixture.viewModel.onNextUpVersionSelected(101)
            fixture.viewModel.onNextUpSubtitleTrackSelected(-1)

            fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
            awaitCondition { scenario.episodeTwoRequests.get() > 0 }
            when (kind) {
                IdentityTransitionKind.PROFILE_SWITCH -> fixture.tokenManager.switchIdentity(kind, profileId = "profile-2")
                IdentityTransitionKind.SERVER_SWITCH -> fixture.tokenManager.switchIdentity(kind, serverId = "server-2")
                else -> error("unexpected kind")
            }
            gate.complete(Unit)
            awaitCondition {
                val state = fixture.viewModel.uiState.value
                state.nextUpEpisode?.contentId == scenario.episodeTwoId &&
                    state.didLoadNextUpPlaybackDetail &&
                    !state.isLoadingNextUpPlaybackDetail
            }

            val state = fixture.viewModel.uiState.value
            assertNull(state.selectedNextUpFileId)
            assertNull(state.selectedNextUpSubtitleIndex)
        }
    }

    @Test
    fun explicitSelectorInputBeforePendingInstallWins() = runDetailTest {
        val french = subtitle(index = 4, language = "fre", external = true)
        val scenario = Scenario(
            suffix = "-selector-before-install",
            oldVersions = listOf(
                version(101, "720p"),
                version(102, "1080p", codec = "hevc", subtitles = listOf(french)),
            ),
            newVersions = listOf(
                version(201, "720p"),
                version(202, "1080p", codec = "hevc", subtitles = listOf(french.copy(index = 7))),
            ),
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpVersionSelected(102)
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)

        val identityGate = CompletableDeferred<Unit>()
        val previousSnapshotCalls = fixture.tokenManager.snapshotCalls.get()
        fixture.tokenManager.snapshotResponses.addLast(
            SnapshotResponse(identityGate, fixture.tokenManager.currentScope()),
        )
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitCondition { fixture.tokenManager.snapshotCalls.get() > previousSnapshotCalls }

        fixture.viewModel.onNextUpVersionSelected(201)
        fixture.viewModel.onNextUpSubtitleTrackSelected(-1)
        identityGate.complete(Unit)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)

        val state = fixture.viewModel.uiState.value
        assertEquals(201, state.selectedNextUpFileId)
        assertEquals(-1, state.selectedNextUpSubtitleIndex)
    }

    @Test
    fun explicitSelectorInputDuringDurableResolutionWins() = runDetailTest {
        val french = subtitle(index = 4, language = "fre", external = true)
        val scenario = Scenario(
            suffix = "-selector-during-durable",
            oldVersions = listOf(
                version(101, "720p"),
                version(102, "1080p", codec = "hevc", subtitles = listOf(french)),
            ),
            newVersions = listOf(
                version(201, "720p"),
                version(202, "1080p", codec = "hevc", subtitles = listOf(french.copy(index = 7))),
            ),
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpVersionSelected(102)
        fixture.viewModel.onNextUpSubtitleTrackSelected(0)

        val durableGate = CompletableDeferred<Unit>()
        val targetKey = scenario.episodeTwoId to 202
        fixture.userState.readGates[targetKey] = durableGate
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitCondition { targetKey in fixture.userState.startedReads }

        fixture.viewModel.onNextUpVersionSelected(201)
        fixture.viewModel.onNextUpSubtitleTrackSelected(-1)
        durableGate.complete(Unit)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)

        val state = fixture.viewModel.uiState.value
        assertEquals(201, state.selectedNextUpFileId)
        assertEquals(-1, state.selectedNextUpSubtitleIndex)
    }

    @Test
    fun nullAuthScopeFailsClosedBeforeHandoffInstall() = runDetailTest {
        val scenario = Scenario(suffix = "-null-scope")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpSubtitleTrackSelected(-1)
        fixture.tokenManager.snapshotResponses.addLast(SnapshotResponse(gate = null, scope = null))

        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitCondition {
            val state = fixture.viewModel.uiState.value
            state.nextUpEpisode?.contentId == scenario.episodeTwoId &&
                state.didLoadNextUpPlaybackDetail &&
                !state.isLoadingNextUpPlaybackDetail
        }

        assertEquals(0, scenario.episodeTwoRequests.get())
        assertNull(fixture.viewModel.uiState.value.selectedNextUpSubtitleIndex)
    }

    @Test
    fun nullProfileSnapshotIsNotFilledFromSeparateTokenRead() = runDetailTest {
        val scenario = Scenario(suffix = "-null-profile")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        fixture.viewModel.onNextUpSubtitleTrackSelected(-1)
        fixture.tokenManager.snapshotResponses.addLast(
            SnapshotResponse(gate = null, scope = fixture.tokenManager.currentScope(profileId = null)),
        )

        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitCondition {
            val state = fixture.viewModel.uiState.value
            state.nextUpEpisode?.contentId == scenario.episodeTwoId &&
                state.didLoadNextUpPlaybackDetail &&
                !state.isLoadingNextUpPlaybackDetail
        }

        val state = fixture.viewModel.uiState.value
        assertNull(state.nextUpPlaybackDetail)
        assertNull(state.selectedNextUpSubtitleIndex)
    }

    @Test
    fun lateDurableSeedForPriorEpisodeCannotRememberCarriedTarget() = runDetailTest {
        val scenario = Scenario(
            suffix = "-late-seed",
            oldVersions = listOf(version(101, "1080p")),
            newVersions = listOf(version(201, "1080p")),
        )
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        val oldKey = scenario.episodeOneId to 101
        fixture.userState.saved[oldKey] = LocalTrackSelection(
            audioFingerprint = null,
            subtitleFingerprint = null,
        )
        val seedGate = CompletableDeferred<Unit>()
        fixture.userState.readGates[oldKey] = seedGate

        fixture.viewModel.onNextUpVersionSelected(101)
        awaitCondition { oldKey in fixture.userState.startedReads }
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitEpisode(fixture.viewModel, scenario.episodeTwoId)
        seedGate.complete(Unit)
        delay(20)

        assertNull(TvDetailTrackSelectionSession.recall(scenario.episodeTwoId))
    }

    @Test
    fun markingSelectedSeasonWatchedChecksItsEpisodesAndRefreshesTheSeason() = runDetailTest {
        val scenario = Scenario(suffix = "-season-watched")
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        val season = fixture.viewModel.uiState.value.seasons.first { it.seasonNumber == 1 }
        val seasonRequestsBefore = scenario.seasonsRequests.get()

        fixture.viewModel.onSetSeasonWatched(season, true)

        val optimistic = fixture.viewModel.uiState.value
        assertEquals(true, optimistic.seasons.first { it.seasonNumber == 1 }.userData?.played)
        assertTrue(optimistic.episodes.all { it.userData?.played == true })
        awaitCondition {
            scenario.seasonsRequests.get() > seasonRequestsBefore &&
                fixture.viewModel.uiState.value.seasons.first { it.seasonNumber == 1 }.userData?.played == true
        }
        assertEquals(1, scenario.seasonOneWatchRequests.get())
        assertTrue(scenario.episodeOneWatched && scenario.episodeTwoWatched)
        assertTrue(fixture.viewModel.uiState.value.episodes.all { it.userData?.played == true })
    }

    @Test
    fun failedSeasonWatchedRestoresTheSeasonAndItsEpisodes() = runDetailTest {
        val scenario = Scenario(suffix = "-season-watched-fails")
        scenario.seasonOneWatchFails = true
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        val season = fixture.viewModel.uiState.value.seasons.first { it.seasonNumber == 1 }

        fixture.viewModel.onSetSeasonWatched(season, true)
        awaitCondition {
            scenario.seasonOneWatchRequests.get() == 1 &&
                fixture.viewModel.uiState.value.episodes.none { it.userData?.played == true }
        }

        val state = fixture.viewModel.uiState.value
        assertFalse(state.seasons.first { it.seasonNumber == 1 }.userData?.played == true)
        assertEquals(scenario.episodeOneId, state.nextUpEpisode?.contentId)
    }

    @Test
    fun failedSeasonWatchedKeepsAnEpisodeMarkedWhileItWasPending() = runDetailTest {
        val scenario = Scenario(suffix = "-season-watched-overlap")
        scenario.episodeTwoWatched = true
        scenario.seasonOneWatchFails = true
        scenario.seasonOneWatchGate = CompletableDeferred()
        val fixture = createFixture(scenario)
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)
        val season = fixture.viewModel.uiState.value.seasons.first { it.seasonNumber == 1 }

        fixture.viewModel.onSetSeasonWatched(season, true)
        awaitCondition { scenario.seasonOneWatchRequests.get() == 1 }
        fixture.viewModel.onSetEpisodeWatched(scenario.episodeTwoId, false)
        awaitCondition { !scenario.episodeTwoWatched }
        scenario.seasonOneWatchGate?.complete(Unit)

        awaitCondition {
            fixture.viewModel.uiState.value.seasons.first { it.seasonNumber == 1 }.userData?.played != true &&
                fixture.viewModel.uiState.value.episodes.none { it.userData?.played == true }
        }
        val played = fixture.viewModel.uiState.value.episodes.associate { it.contentId to (it.userData?.played == true) }
        // Episode one reverts with the failed season write; episode two keeps its own change.
        assertEquals(mapOf(scenario.episodeOneId to false, scenario.episodeTwoId to false), played)
    }

    @Test
    fun seriesReturnRereadsEpisodesAndSeasonsAfterThePlayerStopLands() = runDetailTest {
        val scenario = Scenario(suffix = "-series-return-settle")
        scenario.episodeTwoWatched = true
        val stop = CompletableDeferred<Unit>()
        val fixture = createFixture(scenario, awaitPlaybackSettled = { stop.await() })
        awaitEpisode(fixture.viewModel, scenario.episodeOneId)

        // The player closes on episode one's credits: it records its returns and
        // sends the final progress and stop in the background.
        TvDetailTrackSelectionSession.rememberPlaybackReturn(
            contentId = scenario.episodeOneId,
            fileId = 101,
            audio = null,
            subtitle = null,
            positionSeconds = 118.0,
            durationSeconds = 120.0,
        )
        TvDetailTrackSelectionSession.rememberSeriesReturn(
            TvDetailTrackSelectionSession.SeriesReturn(
                seriesId = scenario.seriesId,
                episodeId = scenario.episodeTwoId,
                seasonNumber = 1,
                identityGeneration = fixture.identityTransitions.generation.value,
            ),
        )
        val seasonsBefore = scenario.seasonsRequests.get()
        val episodesBefore = scenario.completedSeasonOneReads.get()
        fixture.viewModel.refreshOnReturn()
        // The page's immediate reads answer before the stop lands.
        awaitCondition {
            scenario.seasonsRequests.get() > seasonsBefore &&
                scenario.completedSeasonOneReads.get() > episodesBefore
        }

        scenario.episodeOneWatched = true
        stop.complete(Unit)

        awaitCondition(timeoutMs = 5_000) {
            val state = fixture.viewModel.uiState.value
            state.episodes.firstOrNull { it.contentId == scenario.episodeOneId }?.userData?.played == true &&
                state.seasons.firstOrNull { it.seasonNumber == 1 }?.userData?.played == true
        }
    }

    // ------------------------------------------------------------------

    private val createdViewModels = mutableListOf<ViewModel>()

    private fun runDetailTest(block: suspend () -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            block()
        } finally {
            createdViewModels.forEach { viewModel ->
                viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
            createdViewModels.clear()
            Dispatchers.resetMain()
        }
    }

    private fun createFixture(
        scenario: Scenario,
        metadataApi: MetadataAiApi? = null,
        contentId: String = scenario.seriesId,
        awaitPlaybackSettled: suspend () -> Unit = {},
    ): Fixture {
        val identityTransitions = DefaultIdentityTransitionBarrier()
        val tokenManager = FakeTokenManager(identityTransitions)
        val client = scenario.client(tokenManager)
        val userState = RecordingUserItemState(tokenManager)
        // Queued snapshots below control handoff races. Personal writes capture
        // the same current identity without consuming those handoff checkpoints.
        val personalTokens = object : TokenManager by tokenManager {
            override suspend fun snapshotCurrentScope() = tokenManager.currentScope()
        }
        val catalogRepository = CatalogRepository(
            catalogApi = CatalogApi(client, CatalogV2Api(client, ApiV2Gate.Unrestricted, tokenManager)),
            identityTransitions = identityTransitions,
        )
        val personalDataRepository = PersonalDataRepository(
            personalDataApi = PersonalDataApi(client, tokenManager = personalTokens),
            userItemStatePort = userState,
            identityTransitions = identityTransitions,
        )
        val profileRepository = ProfileRepository(
            profileApi = ProfileApi(client, ApiV2Gate.Unrestricted, tokenManager),
            tokenManager = tokenManager,
            identityTransitions = identityTransitions,
        )
        val viewModel = TvItemDetailViewModel(
            catalogRepository = catalogRepository,
            personalDataRepository = personalDataRepository,
            playerSettingsStore = FakePlayerSettingsStore().apply {
                preferredQualityFlow.value = scenario.preferredQuality
            },
            profileRepository = profileRepository,
            profileSettings = ProfileSettingsController(SettingsRepository(UnavailableSettingsApi())),
            metadataAiRepository = MetadataAiRepository(metadataApi ?: DefaultMetadataAiApi(client, gate = ApiV2Gate.Unrestricted)),
            contentId = contentId,
            userItemState = userState,
            tokenManager = tokenManager,
            identityTransitions = identityTransitions,
            awaitPlaybackSettled = awaitPlaybackSettled,
        ).also { createdViewModels += it }
        return Fixture(viewModel, userState, tokenManager, identityTransitions)
    }

    private suspend fun advanceToEpisodeTwo(viewModel: TvItemDetailViewModel, scenario: Scenario) {
        viewModel.onSetEpisodeWatched(scenario.episodeOneId, true)
        awaitEpisode(viewModel, scenario.episodeTwoId)
    }

    private suspend fun awaitEpisode(viewModel: TvItemDetailViewModel, contentId: String) {
        awaitCondition {
            val state = viewModel.uiState.value
            state.nextUpEpisode?.contentId == contentId &&
                state.nextUpPlaybackDetail?.contentId == contentId &&
                state.didLoadNextUpPlaybackDetail
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 30_000, predicate: () -> Boolean) {
        withContext(Dispatchers.IO) {
            withTimeout(timeoutMs) {
                while (!predicate()) delay(10)
            }
        }
    }

    private data class Fixture(
        val viewModel: TvItemDetailViewModel,
        val userState: RecordingUserItemState,
        val tokenManager: FakeTokenManager,
        val identityTransitions: DefaultIdentityTransitionBarrier,
    )

    private class Scenario(
        val suffix: String = "",
        val seriesType: String = "series",
        val oldVersions: List<VersionFixture> = listOf(version(101, "1080p")),
        val newVersions: List<VersionFixture> = listOf(version(201, "1080p")),
        val oldLastFileId: Int? = null,
        val newLastFileId: Int? = null,
        val preferredQuality: String = "auto",
        /**
         * Where the fake server answers. By default its own threads, so view-model
         * work resumes off the test thread. [Dispatchers.Unconfined] answers on the
         * caller's thread, so a completed gate is handled in full before
         * `complete` returns, one answer at a time as on the main thread.
         */
        val engineDispatcher: CoroutineDispatcher? = null,
    ) {
        val seriesId = "series$suffix"
        val seasonOnePageId = "season-1-page$suffix"
        val episodeOneId = "episode-1$suffix"
        val episodeTwoId = "episode-2$suffix"
        val seasonTwoEpisodeId = "season-2-episode-1$suffix"
        var episodeOneWatched = false
        var episodeTwoWatched = false
        var seasonOneWatchFails = false
        var seasonOneWatchGate: CompletableDeferred<Unit>? = null
        val seasonOneWatchRequests = AtomicInteger()
        var episodeTwoGate: CompletableDeferred<Unit>? = null
        var episodeOneWatchGate: CompletableDeferred<Unit>? = null
        var seasonsGate: CompletableDeferred<Unit>? = null
        var seasonOneEpisodesGate: CompletableDeferred<Unit>? = null
        var seasonTwoEpisodesGate: CompletableDeferred<Unit>? = null
        var translationPending = false
        var seasonOnePageOverride: String? = null
        val seasonOneResponses = ConcurrentLinkedDeque<DetailResponse>()
        val completedSeasonOneReads = AtomicInteger()
        /** Season 1 episode reads answer 500 while this stays above zero. */
        val seasonOneEpisodeFailures = AtomicInteger()
        val seasonsRequests = AtomicInteger()
        /** Episode reads of season 5, which the library has none of until [seasonFiveInLibrary]. */
        val seasonFiveReads = AtomicInteger()
        @Volatile var seasonFiveInLibrary = false
        val seasonFiveEpisodeId = "season-5-episode-1$suffix"
        /** Holds season 5's failed episode read once it is out of the library. */
        var seasonFiveEpisodesGate: CompletableDeferred<Unit>? = null
        /** How season 5's episode read fails once it is out of the library. */
        @Volatile var seasonFiveFailure = HttpStatusCode.NotFound
        private val seasonFiveListing: String
            get() = if (seasonFiveInLibrary) """,{"content_id":"season-5$suffix","season_number":5,"title":"Season 5"}""" else ""
        val episodeTwoRequests = AtomicInteger()
        val pendingEpisodeOneResponses = AtomicInteger()
        var episodeOneDefaultVersions = oldVersions
        val episodeOneResponses = ConcurrentLinkedDeque<DetailResponse>()
        /** When set, episode one's detail answers with this status instead. */
        @Volatile var episodeOneFailure: HttpStatusCode? = null
        val episodeOneRequests = AtomicInteger()

        fun client(tokenManager: FakeTokenManager): HttpClient = HttpClient(
            MockEngine(MockEngineConfig().apply { engineDispatcher?.let { dispatcher = it }; addHandler { request ->
                if (request.url.encodedPath.startsWith("/api/v2/")) {
                    // The engine runs handlers on its own threads, so comparing
                    // against the live scope races any concurrent transition.
                    // Check the owner against the servers its own generation had.
                    val owner = request.attributes[AuthScopeAttributeKey]
                    assertTrue(owner.serverId in tokenManager.serversDuring(owner.identityGeneration))
                }
                fun json(content: String) = respond(
                    content = content,
                    status = HttpStatusCode.OK,
                    headers = JSON_HEADERS,
                )
                when (request.url.encodedPath) {
                    "/api/v2/catalog/items/$seriesId" -> json(
                        """{"content_id":"$seriesId","type":"$seriesType","title":"Series","cast":[],"crew":[],"versions":[],"subtitles":[]}""",
                    )
                    "/api/v2/catalog/series/$seriesId/seasons" -> {
                        seasonsRequests.incrementAndGet()
                        seasonsGate?.await()
                        json(
                            """{"items":[
                                {"content_id":"season-1$suffix","season_number":1,"title":"Season 1","user_data":{"played":${episodeOneWatched && episodeTwoWatched}}},
                                {"content_id":"season-2$suffix","season_number":2,"title":"Season 2"}$seasonFiveListing
                            ]}""".trimIndent(),
                        )
                    }
                    "/api/v2/catalog/items/$seasonOnePageId" -> json(seasonOnePageJson(pendingTranslation = true))
                    "/api/v2/catalog/series/$seriesId/seasons/1/episodes" -> if (seasonOneEpisodeFailures.getAndDecrement() > 0) {
                        respond(
                            content = """{"error":"unavailable","message":"unavailable"}""",
                            status = HttpStatusCode.InternalServerError,
                            headers = JSON_HEADERS,
                        )
                    } else {
                        val queued = seasonOneResponses.pollFirst()
                        queued?.gate?.await()
                        if (queued == null) seasonOneEpisodesGate?.await()
                        completedSeasonOneReads.incrementAndGet()
                        json(queued?.json ?: seasonOnePageOverride ?: episodesJson())
                    }
                    "/api/v2/catalog/series/$seriesId/seasons/5/episodes" -> if (seasonFiveInLibrary) {
                        json(
                            """{"items":[{"content_id":"$seasonFiveEpisodeId","season_number":5,"episode_number":1,"title":"Five"}]}""",
                        )
                    } else {
                        seasonFiveReads.incrementAndGet()
                        seasonFiveEpisodesGate?.await()
                        respond(
                            content = """{"error":"unavailable","message":"unavailable"}""",
                            status = seasonFiveFailure,
                            headers = JSON_HEADERS,
                        )
                    }
                    "/api/v2/catalog/series/$seriesId/seasons/2/episodes" -> {
                        seasonTwoEpisodesGate?.await()
                        json(
                            """{"items":[
                                {"content_id":"$seasonTwoEpisodeId","season_number":2,"episode_number":1,"title":"Season Two"}
                            ]}""".trimIndent(),
                        )
                    }
                    "/api/v2/catalog/items/$episodeOneId" -> {
                        episodeOneRequests.incrementAndGet()
                        val queued = episodeOneResponses.pollFirst()
                        val failure = episodeOneFailure
                        if (failure != null) {
                            respond(
                                content = """{"error":"refused","message":"refused"}""",
                                status = failure,
                                headers = JSON_HEADERS,
                            )
                        } else if (queued == null) {
                            json(itemDetailJson(episodeOneId, episodeOneDefaultVersions, oldLastFileId))
                        } else {
                            pendingEpisodeOneResponses.set(episodeOneResponses.size)
                            queued.gate?.await()
                            json(queued.json)
                        }
                    }
                    "/api/v2/catalog/items/$episodeTwoId" -> {
                        episodeTwoRequests.incrementAndGet()
                        episodeTwoGate?.await()
                        json(itemDetailJson(episodeTwoId, newVersions, newLastFileId))
                    }
                    "/api/v2/catalog/items/$seasonTwoEpisodeId" ->
                        json(itemDetailJson(seasonTwoEpisodeId, newVersions, newLastFileId))
                    "/api/v2/watched/$episodeOneId" -> {
                        episodeOneWatchGate?.await()
                        episodeOneWatched = request.method.value != "DELETE"
                        respond("", HttpStatusCode.NoContent)
                    }
                    "/api/v2/watched/season-1$suffix" -> {
                        seasonOneWatchRequests.incrementAndGet()
                        seasonOneWatchGate?.await()
                        if (seasonOneWatchFails) {
                            respond(
                                content = """{"type":"about:blank","title":"failed","status":500}""",
                                status = HttpStatusCode.InternalServerError,
                                headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                            )
                        } else {
                            val watched = request.method.value != "DELETE"
                            episodeOneWatched = watched
                            episodeTwoWatched = watched
                            respond("", HttpStatusCode.NoContent)
                        }
                    }
                    "/api/v2/watched/$episodeTwoId" -> {
                        episodeTwoWatched = request.method.value != "DELETE"
                        respond("", HttpStatusCode.NoContent)
                    }
                    "/api/v2/profiles" -> json(
                        """{"items":[{"id":"profile-1","name":"Profile","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z"}]}""",
                    )
                    else -> respond(
                        content = """{"error":"not_found","message":"not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = JSON_HEADERS,
                    )
                }
            } }),
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }

        fun seasonOnePageJson(pendingTranslation: Boolean): String =
            """{"content_id":"$seasonOnePageId","type":"season","title":"Season 1","series_id":"$seriesId","season_number":1,""" +
                """"pending_translation_language":${if (pendingTranslation) "\"de\"" else "null"},"cast":[],"crew":[],"versions":[],"subtitles":[]}"""

        fun episodesJson(): String =
            """{"items":[
                {"content_id":"$episodeOneId","season_number":1,"episode_number":1,"title":"One","pending_translation_language":${if (translationPending) "\"de\"" else "null"},"user_data":{"played":$episodeOneWatched}},
                {"content_id":"$episodeTwoId","season_number":1,"episode_number":2,"title":"Two","user_data":{"played":$episodeTwoWatched}}
            ]}""".trimIndent()
    }

    private class RecordingUserItemState(private val tokens: FakeTokenManager) : UserItemStatePort {
        data class Write(val contentId: String, val fileId: Int, val kind: String, val fingerprint: String?)

        val saved = ConcurrentHashMap<Pair<String, Int>, LocalTrackSelection>()
        val writes = CopyOnWriteArrayList<Write>()
        val readGates = ConcurrentHashMap<Pair<String, Int>, CompletableDeferred<Unit>>()
        val startedReads: MutableSet<Pair<String, Int>> = ConcurrentHashMap.newKeySet()
        val progress = ConcurrentHashMap<String, LocalPlaybackProgress>()
        override suspend fun localPlaybackProgress(contentId: String, includeSent: Boolean) = progress[contentId]
        override suspend fun localPlaybackProgressForContent(contentIds: List<String>, includeSent: Boolean) = progress.filterKeys { it in contentIds }

        private var nextPersonalWrite = 0L
        override suspend fun beginPersonalWrite(command: PersonalWrite) =
            PersonalWriteHandle(++nextPersonalWrite, tokens.currentScope(), command)

        override suspend fun recordWatched(contentId: String, watched: Boolean) = OutboxHandle.NONE
        override suspend fun recordFavorite(contentId: String, favorite: Boolean) = OutboxHandle.NONE
        override suspend fun recordRating(contentId: String, rating: Int?) = OutboxHandle.NONE
        override suspend fun resolve(handle: OutboxHandle, outcome: WriteOutcome) = Unit

        override suspend fun recordAudioTrackSelection(
            contentId: String,
            fileId: Int,
            audioFingerprint: String?,
        ) {
            writes += Write(contentId, fileId, "audio", audioFingerprint)
        }

        override suspend fun recordSubtitleTrackSelection(
            contentId: String,
            fileId: Int,
            subtitleFingerprint: String?,
        ) {
            writes += Write(contentId, fileId, "subtitle", subtitleFingerprint)
        }

        override suspend fun localTrackSelection(contentId: String, fileId: Int): LocalTrackSelection? {
            val key = contentId to fileId
            startedReads += key
            readGates[key]?.await()
            return saved[key]
        }
    }

    private class FakeTokenManager(
        private val identityTransitions: IdentityTransitionBarrier,
    ) : TokenManager {
        @Volatile var serverId = "server-1"
        @Volatile var profileId = "profile-1"

        // Server committed by each generation. The barrier bumps the generation
        // before the switch block runs, so a scope stamped in between carries
        // the new generation with the previous server.
        private val committedServers = ConcurrentHashMap(mapOf(0L to serverId))
        val snapshotCalls = AtomicInteger()
        val snapshotResponses = ConcurrentLinkedDeque<SnapshotResponse>()

        override val sessionExpired: SharedFlow<Unit> = MutableSharedFlow()
        override suspend fun getAccessToken(): String = "token"
        override suspend fun getRefreshToken(): String? = null
        override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) = Unit
        override suspend fun clearTokens() = Unit
        override suspend fun invalidateSession() = Unit
        override suspend fun getProfileId(): String = profileId
        override suspend fun setProfileId(profileId: String?) {
            this.profileId = profileId.orEmpty()
        }
        override suspend fun getProfileToken(): String? = null
        override suspend fun setProfileToken(token: String?) = Unit
        override suspend fun getServerUrl(): String = "https://tv.example"
        override suspend fun setServerUrl(url: String) = Unit
        override suspend fun getCurrentServerId(): String = serverId
        override suspend fun switchActiveServer(serverId: String?) {
            this.serverId = serverId.orEmpty()
        }
        override suspend fun signOutCurrentServer() = Unit
        suspend fun switchIdentity(
            kind: IdentityTransitionKind,
            serverId: String = this.serverId,
            profileId: String = this.profileId,
        ) = identityTransitions.changing(kind) {
            // Record before publishing so no reader sees the new server unrecorded.
            committedServers[identityTransitions.generation.value] = serverId
            this.serverId = serverId
            this.profileId = profileId
        }

        fun serversDuring(generation: Long): Set<String> =
            setOfNotNull(committedServers[generation - 1], committedServers[generation])

        fun currentScope(profileId: String? = this.profileId) = AuthScopeSnapshot(
            serverId = serverId,
            profileId = profileId,
            serverUrl = "https://tv.example",
            profileToken = null,
            identityGeneration = identityTransitions.generation.value,
        )

        override suspend fun snapshotCurrentScope(): AuthScopeSnapshot? {
            snapshotCalls.incrementAndGet()
            val queued = snapshotResponses.pollFirst()
            queued?.gate?.await()
            return if (queued != null) queued.scope else currentScope()
        }
    }

    private class UnavailableSettingsApi : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted)) {
        override suspend fun getContractCapabilities(): ApiResult<org.siloserver.silo.model.settings.SettingsContractCapabilities> =
            ApiResult.Error(404, "not_found", "404 page not found")
    }

    private data class DetailResponse(val gate: CompletableDeferred<Unit>?, val json: String)
    private data class SnapshotResponse(
        val gate: CompletableDeferred<Unit>?,
        val scope: AuthScopeSnapshot?,
    )

    private data class VersionFixture(
        val fileId: Int,
        val resolution: String,
        val codec: String?,
        val container: String?,
        val subtitles: List<SubtitleTrack>,
        val audio: List<AudioTrack>,
    )

    private companion object {
        val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

        fun version(
            fileId: Int,
            resolution: String,
            codec: String? = "h264",
            container: String? = "mkv",
            subtitles: List<SubtitleTrack> = emptyList(),
            audio: List<AudioTrack> = emptyList(),
        ) = VersionFixture(fileId, resolution, codec, container, subtitles, audio)

        fun subtitle(
            index: Int,
            language: String,
            external: Boolean = false,
            title: String? = null,
        ) = SubtitleTrack(
            index = index,
            codec = "srt",
            language = language,
            title = title,
            external = external,
        )

        fun itemDetailJson(
            contentId: String,
            versions: List<VersionFixture>,
            lastFileId: Int? = null,
        ): String =
            """{"content_id":"$contentId","type":"episode","title":"Episode","cast":[],"crew":[],"subtitles":[],"user_data":{"last_file_id":${lastFileId?.let { "\"$it\"" } ?: "null"}},"versions":[${versions.joinToString(",", transform = ::versionJson)}]}"""

        private fun jsonString(value: String?): String = value?.let { "\"$it\"" } ?: "null"

        private fun versionJson(version: VersionFixture): String =
            """{"file_id":"${version.fileId}","resolution":"${version.resolution}","codec_video":${jsonString(version.codec)},"container":${jsonString(version.container)},"subtitle_tracks":[${version.subtitles.joinToString(",", transform = ::subtitleJson)}],"audio_tracks":[${version.audio.joinToString(",", transform = ::audioJson)}]}"""

        private fun subtitleJson(track: SubtitleTrack): String =
            """{"index":${track.index},"codec":"${track.codec}","language":"${track.language}","title":${track.title?.let { "\"$it\"" } ?: "null"},"forced":${track.forced},"external":${track.external}}"""

        private fun audioJson(track: AudioTrack): String =
            """{"index":${track.index},"codec":"${track.codec}","language":"${track.language}"}"""
    }
}
