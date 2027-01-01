package org.siloserver.silo.android.ui.screens.player

import androidx.media3.common.Player
import org.siloserver.silo.android.ui.screens.detail.ItemDetailUiState
import org.siloserver.silo.android.ui.screens.detail.autoSubtitleProfile
import org.siloserver.silo.android.ui.screens.detail.subtitleAutoContext
import org.siloserver.silo.common.player.PlayWhenReadyReconciliationGate
import org.siloserver.silo.network.apiv2.ApiV2Gate

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.RemoteState
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import kotlin.test.assertNotNull
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.LegacyDownloadImporter
import org.siloserver.silo.common.downloads.OfflineMediaResolver
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.DirectGatewayRoutes
import org.siloserver.silo.common.player.FinalPlaybackPosition
import org.siloserver.silo.common.player.FinalPlaybackPositionWriter
import org.siloserver.silo.common.player.Playability
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackNetworkEvidenceProvider
import org.siloserver.silo.common.player.PlaybackNetworkSnapshot
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.StartParams
import org.siloserver.silo.common.player.VideoSessionStartV3
import org.siloserver.silo.common.player.video.PlaybackDiagnosticsCode
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.common.player.video.VideoPlaybackStartRequest
import org.siloserver.silo.common.player.video.VideoPlaybackStartResult
import org.siloserver.silo.common.player.video.VideoPlaybackStarter
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.domain.player.BufferingQualityMode
import org.siloserver.silo.domain.player.IntroAutoSkipController
import org.siloserver.silo.domain.player.IntroSkipMode
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.playback.ClientCodecCapabilities
import org.siloserver.silo.model.playback.ClientPlaybackContext
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackSessionResponse
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackTimeline
import org.siloserver.silo.model.playback.PlaybackTrackIdentityV3
import org.siloserver.silo.model.playback.SelectedPlaybackTracksV3
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultSubtitlesApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SubtitlesRepository
import org.siloserver.silo.repository.port.LocalTrackSelection
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.playback.audioTrackFingerprint
import org.siloserver.silo.playback.encodeCatalogSubtitlePreference
import org.siloserver.silo.watchtogether.WatchPartyPlaybackContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerViewModelLoadOwnershipIntegrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // StandardTestDispatcher, NOT Unconfined. Unconfined resumes continuations
    // inline on whichever thread completed the suspending call, and reentrant
    // resumptions land in that thread's internal unconfined event loop — a queue
    // the test scheduler cannot reach. Waiting for such a continuation from
    // another dispatcher was a genuine race: measured 2 failures in 6 idle runs.
    // A standard dispatcher gives every continuation an explicit scheduler queue
    // that `runTest` drains while the test body is suspended.
    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: SiloDatabase
    private val downloads by lazy { DownloadStorage(tmp.newFolder()) }

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SiloDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @AfterTest
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun recreatedScreenObservesAppliedSubtitleMountWithoutRemountingRetainedPlayback() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session"))
            viewModel.awaitState { it.sessionId == "session" && !it.isLoading }
            val state = viewModel.uiState.value
            val mount = MobileSubtitleMount(state.mediaMountGeneration, state.subtitleRefreshNonce)
            viewModel.onSubtitleMediaMountApplied(mount)
            viewModel.onMediaMountApplied(mount.generation)
            assertTrue(viewModel.isCurrentSubtitleMount(mount))

            // A replacement composition subscribes after the original collector is gone.
            val reattachedMount = viewModel.mountedSubtitleMount.first()
            assertEquals(mount, reattachedMount)
            assertFalse(viewModel.shouldApplyMediaMount(mount.generation))
            assertTrue(viewModel.isCurrentSubtitleMount(reattachedMount))

            viewModel.onSubtitleMediaMountChanging()
            assertNull(viewModel.mountedSubtitleMount.first())
            assertFalse(viewModel.isCurrentSubtitleMount(reattachedMount))
            viewModel.onSubtitleMediaMountApplied(mount)
            assertTrue(viewModel.isCurrentSubtitleMount(viewModel.mountedSubtitleMount.first()))

            viewModel.loadContent(contentId = "next", preferredFileId = 2)
            assertNull(viewModel.mountedSubtitleMount.value)
            assertFalse(viewModel.isCurrentSubtitleMount(mount))
            starter.awaitRequestCount(2)
            starter.complete(1, ready(starter.request(1), "next-session"))
            viewModel.awaitState { it.sessionId == "next-session" && !it.isLoading }
        } finally {
            store.clear()
        }
    }

    @Test
    fun sequencedSessionRenewalPreservesPausedStateAndRespectsViewerToggleDuringLoad() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        fixture.manager.sequenced = true
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            fun sessionResponse(id: String) = PlaybackSessionResponse(
                sessionId = id,
                userId = 1,
                profileId = PROFILE_ID,
                mediaFileId = 1,
                playMethod = PlayMethod.DIRECT,
                streamUrl = "https://example.invalid/stream/$id",
            )
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            val firstReady = ready(starter.request(0), "session-1")
            fixture.lifecycle.adoptActiveSession(
                StartParams(
                    contentId = "movie",
                    fileId = 1,
                    capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                    audioTrackIndex = null,
                    qualityPreference = null,
                ),
                sessionResponse("session-1"),
            )
            starter.complete(0, firstReady)
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            assertFalse(viewModel.uiState.value.isPaused)

            // Viewer pauses, then the server evicts the sequenced session (404 not_found).
            viewModel.onPlayPause()
            assertTrue(viewModel.uiState.value.isPaused)
            fixture.lifecycle.reportPosition(45.0, 200.0, isPaused = true, expectedSessionId = "session-1")
            fixture.manager.progressResult = ApiResult.Error(404, "not_found", "Session expired")

            runCurrent()
            testScheduler.advanceTimeBy(PlaybackSessionLifecycle.PROGRESS_REPORT_INTERVAL_MS + 100)
            runCurrent()
            starter.awaitRequestCount(2)
            // Keep session-2 healthy while it mounts in the UI, then evict it below.
            fixture.manager.progressResult = ApiResult.Success(Unit)
            val secondReady = ready(starter.request(1), "session-2")
            fixture.lifecycle.adoptActiveSession(
                StartParams(
                    contentId = "movie",
                    fileId = 1,
                    capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                    audioTrackIndex = null,
                    qualityPreference = null,
                ),
                sessionResponse("session-2"),
            )
            starter.complete(1, secondReady)
            viewModel.awaitState { it.sessionId == "session-2" && !it.isLoading }
            assertTrue(viewModel.uiState.value.isPaused, "paused renewal must stay paused")
            assertFalse(viewModel.uiState.value.isPlaying, "paused renewal must not report isPlaying")
            viewModel.onFirstVideoFrameRendered(viewModel.uiState.value.mediaMountGeneration)

            // Trigger another renewal while paused, and have the viewer press Play mid-load:
            // explicit viewer intent during load must win over the initial paused state.
            fixture.lifecycle.reportPosition(45.0, 200.0, isPaused = true, expectedSessionId = "session-2")
            fixture.manager.progressResult = ApiResult.Error(404, "not_found", "Session expired")
            runCurrent()
            testScheduler.advanceTimeBy(PlaybackSessionLifecycle.PROGRESS_REPORT_INTERVAL_MS + 100)
            runCurrent()
            starter.awaitRequestCount(3)
            fixture.manager.progressResult = ApiResult.Success(Unit)
            viewModel.onPlayPause() // viewer unpauses while renewal is in flight
            assertFalse(viewModel.uiState.value.isPaused)
            val thirdReady = ready(starter.request(2), "session-3")
            fixture.lifecycle.adoptActiveSession(
                StartParams(
                    contentId = "movie",
                    fileId = 1,
                    capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                    audioTrackIndex = null,
                    qualityPreference = null,
                ),
                sessionResponse("session-3"),
            )
            starter.complete(2, thirdReady)
            viewModel.awaitState { it.sessionId == "session-3" && !it.isLoading }
            assertFalse(viewModel.uiState.value.isPaused, "viewer unpause during load must win")
            assertTrue(viewModel.uiState.value.isPlaying)
        } finally {
            store.clear()
        }
    }

    @Test
    fun staleMountPlayerErrorAndPreflightAreIgnoredOutsideNextUpTransition() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-1"))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            val currentMount = viewModel.uiState.value.mediaMountGeneration
            assertFalse(viewModel.uiState.value.isNextUpTransitioning)

            // Late error and preflight verdict carrying a retired mount token must be dropped
            // unconditionally, even outside a Next Up transition.
            val staleMount = currentMount - 1
            viewModel.onPlayerError(
                androidx.media3.common.PlaybackException(
                    "stale decoder error",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                ),
                mediaMountGeneration = staleMount,
            )
            viewModel.onUnsupportedPlayback(
                Playability.UnsupportedDvProfile(7),
                mediaMountGeneration = staleMount,
            )
            runCurrent()

            assertNull(viewModel.uiState.value.error)
            assertEquals("session-1", viewModel.uiState.value.sessionId)
            assertEquals(1, starter.startedRequestCount)
        } finally {
            store.clear()
        }
    }

    @Test
    fun differentContentLoadsCompletingOutOfOrderKeepNewestAndStopStaleReady() =
        runTest(dispatcher) {
            val starter = DeferredNonCooperativeStarter()
            val fixture = playerViewModel(starter, backgroundScope)
            val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
            try {
                fixture.viewModel.loadContent(contentId = "old", preferredFileId = 1)
                starter.awaitRequestCount(1)
                fixture.viewModel.loadContent(contentId = "new", preferredFileId = 2)
                starter.awaitRequestCount(2)

                starter.complete(1, ready(starter.request(1), "new-session"))
                fixture.viewModel.awaitState {
                    it.contentId == "new" && it.sessionId == "new-session" && !it.isLoading
                }
                starter.complete(0, ready(starter.request(0), "old-session"))
                fixture.manager.awaitStopped("old-session")

                val state = fixture.viewModel.uiState.value
                assertEquals("new", state.contentId)
                assertEquals("new-session", state.sessionId)
                assertEquals(2, state.mediaFileId)
                assertEquals(listOf("old-session"), fixture.manager.stoppedSessions)
            } finally {
                store.clear()
            }
        }

    @Test
    fun sameTitleReloadsStartWithThePickedQualityAndAnotherTitleDropsIt() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            assertNull(starter.request(0).preferredQualityOverride)

            // What a committed Quality menu pick leaves behind.
            viewModel.setPickedQuality("720p-medium")
            starter.complete(0, VideoPlaybackStartResult.ServerUnreachable(contentId = "movie"))
            viewModel.awaitState { it.serverUnreachable }
            viewModel.playIgnoringServerReachability()
            starter.awaitRequestCount(2)
            assertEquals("720p-medium", starter.request(1).preferredQualityOverride)

            viewModel.loadContent(contentId = "other", preferredFileId = 2)
            starter.awaitRequestCount(3)
            assertNull(starter.request(2).preferredQualityOverride)
        } finally {
            store.clear()
        }
    }

    @Test
    fun playDownloadedNeitherStreamsNorPlaysAnotherFileWhenTheCopyIsGone() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope, serverReachable = true)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            // File 1 was removed after the viewer was asked; another version is still saved.
            saveDownload("movie", fileId = 2)
            val viewModel = fixture.viewModel
            viewModel.choosePlaySource(PlaySource.Download, "movie", 1)
            viewModel.loadContent("movie", preferredFileId = 1, playIntent = true)

            viewModel.awaitState { !it.isLoading }
            assertEquals(PlayerViewModel.DOWNLOAD_REMOVED_MESSAGE, viewModel.uiState.value.error)
            assertNull(viewModel.uiState.value.streamUrl)
            assertEquals(0, starter.startedRequestCount)

            viewModel.streamRemovedDownload()
            starter.awaitRequestCount(1)
            assertEquals(1, starter.request(0).preferredFileId)
            assertTrue(starter.request(0).sendsPlayIntent())
        } finally {
            store.clear()
        }
    }

    @Test
    fun aVersionThatCannotStartGivesWayToTheOneThatWasPlaying() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        val detail = org.siloserver.silo.model.catalog.WatchDetail(
            contentId = "movie", type = "movie", title = "Movie",
            versions = listOf(FileVersion(fileId = 1), FileVersion(fileId = 2)),
        )
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a").copy(watchDetail = detail, startPositionSeconds = 600.0))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            viewModel.setPickedQuality("720p-medium")
            viewModel.onPlayPause()
            val playing = viewModel.uiState.value
            assertTrue(playing.isPaused)

            viewModel.onSelectVersion(1)
            starter.awaitRequestCount(2)
            assertEquals(2, starter.request(1).preferredFileId)
            starter.complete(1, VideoPlaybackStartResult.Error("movie", "This version can't be played."))

            starter.awaitRequestCount(3)
            assertEquals(1, starter.request(2).preferredFileId)
            assertFalse(starter.request(2).versionChosen)
            assertEquals(playing.position, starter.request(2).resumePositionOverride)
            assertEquals("720p-medium", starter.request(2).preferredQualityOverride)
            assertNull(viewModel.uiState.value.error)
            starter.complete(2, ready(starter.request(2), "session-c").copy(watchDetail = detail))
            viewModel.awaitState { it.sessionId == "session-c" && !it.isLoading }
            assertTrue(viewModel.uiState.value.isPaused)

            // Another viewer signed in meanwhile: the old one's title must not start again.
            viewModel.onSelectVersion(1)
            starter.awaitRequestCount(4)
            starter.complete(3, VideoPlaybackStartResult.Error("movie", MobilePlayerStartErrors.IDENTITY_CHANGED + "x"))
            viewModel.awaitState { it.error != null && !it.isLoading }
            assertEquals(4, starter.startedRequestCount)
        } finally {
            store.clear()
        }
    }

    @Test
    fun trackPicksHeldForANetworkMoveKeepTheirRouteIntent() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            val sidecar = org.siloserver.silo.model.playback.PlayerSubtitleInfo(
                index = 3,
                language = "en",
                url = "/api/v2/stream/s1/subtitles/3.vtt",
            )
            viewModel.mutableUiState().update {
                it.copy(
                    contentId = "movie",
                    subtitleTracks = listOf(sidecar),
                    audioTracks = listOf(AudioTrack(index = 0), AudioTrack(index = 1)),
                )
            }
            val routeIntent = viewModel.privateField<MobilePlayerRouteIntentState>("routeIntentState")
            routeIntent.beginLoad(
                contentId = "movie",
                fileId = null,
                quality = null,
                audioTrackIndex = null,
                subtitleTrackIndex = null,
                resumePositionSeconds = null,
                preserveCurrent = false,
            )
            // An earlier pick has set up the track transaction for this title.
            viewModel.onSelectAudio(0)
            runCurrent()
            assertFalse(routeIntent.current!!.subtitleTrackIsExplicit)

            val move = kotlinx.coroutines.CompletableDeferred<Unit>()
            viewModel.privateField<PicksDuringNetworkMove>("picksDuringNetworkMove")
                .holdUntilDone(backgroundScope.async { move.await() })
            viewModel.onSelectSubtitle(0)
            viewModel.onSelectAudio(1)
            // The move lands and publishes the tracks it committed, with no
            // transaction in flight.
            viewModel.landNetworkMove(org.siloserver.silo.model.playback.SubtitleIdentity.Off)
            move.complete(Unit)
            runCurrent()

            val intent = routeIntent.current!!
            assertTrue(intent.subtitleTrackIsExplicit, "the subtitle pick is the viewer's")
            assertEquals(1, intent.audioTrackIndex)
            assertTrue(intent.audioTrackIsExplicit, "the audio pick is the viewer's")
        } finally {
            store.clear()
        }
    }

    @Test
    fun clearDuringDeferredLoadRejectsAndStopsLateReady() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }

        fixture.viewModel.loadContent(contentId = "movie", preferredFileId = 8)
        starter.awaitRequestCount(1)
        store.clear()

        starter.complete(0, ready(starter.request(0), "late-session"))
        fixture.manager.awaitStopped("late-session")

        val state = fixture.viewModel.uiState.value
        assertNull(state.sessionId)
        assertNull(state.streamUrl)
        assertFalse(state.isPlaying)
    }

    @Test
    fun nextUpKeepsTheOutgoingCardUntilTheSuccessorFrame() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent("episode-a", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a"))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            val outgoingMount = viewModel.uiState.value.mediaMountGeneration
            viewModel.offerNextEpisode()

            viewModel.playUpNextNow()
            starter.awaitRequestCount(2)
            viewModel.playUpNextNow()
            runCurrent()
            assertTrue(viewModel.uiState.value.isNextUpTransitioning)
            assertTrue(viewModel.uiState.value.showUpNext)
            assertEquals("episode-b", starter.request(1).contentId)
            starter.complete(1, ready(starter.request(1), "session-b"))
            viewModel.awaitState { it.sessionId == "session-b" && !it.isLoading }

            viewModel.onFirstVideoFrameRendered(outgoingMount)
            assertTrue(viewModel.uiState.value.isNextUpTransitioning)
            viewModel.dismissUpNext()
            assertTrue(viewModel.uiState.value.showUpNext)
            viewModel.onFirstVideoFrameRendered(viewModel.uiState.value.mediaMountGeneration)
            assertFalse(viewModel.uiState.value.isNextUpTransitioning)
            assertFalse(viewModel.uiState.value.showUpNext)
            assertNull(viewModel.uiState.value.nextEpisode)
        } finally {
            store.clear()
        }
    }

    @Test
    fun failedSessionStopStillStartsTheSuccessor() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent("episode-a", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a"))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            fixture.lifecycle.adoptActiveSession(
                params = StartParams(
                    contentId = "episode-a", fileId = 1, capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                ),
                session = allocatedReady("session-a").session,
                manageProgress = false,
            )
            fixture.manager.sequenced = true
            fixture.manager.stopResult = ApiResult.Error(503, "stop_pending", "Stop is pending")
            viewModel.offerNextEpisode()
            viewModel.playUpNextNow()
            fixture.manager.awaitStopped("session-a")
            // The playback journal retries the stop before a later start; it never holds up this one.
            starter.awaitRequestCount(2)
            assertEquals(2, starter.startedRequestCount)
        } finally {
            store.clear()
        }
    }

    @Test
    fun successorStartupFailureIsHandledWhilePredecessorFailureIsIgnored() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent("episode-a", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a"))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            val outgoingMount = viewModel.uiState.value.mediaMountGeneration
            viewModel.offerNextEpisode()
            viewModel.playUpNextNow()
            starter.awaitRequestCount(2)
            starter.complete(1, ready(starter.request(1), "session-b").copy(
                fileId = 2, mediaFileId = 2, versions = listOf(FileVersion(fileId = 2)),
            ))
            viewModel.awaitState { it.sessionId == "session-b" && !it.isLoading }
            val failure = Playability.StartupStalled(0, 15_000, "decoder_no_output")
            viewModel.onUnsupportedPlayback(failure, outgoingMount)
            runCurrent()
            assertNull(viewModel.uiState.value.error)
            assertTrue(viewModel.uiState.value.isNextUpTransitioning)

            // This fixture has no allocated manager session, so a real recovery
            // request fails. Up Next comes back over the finished episode and waits.
            viewModel.onUnsupportedPlayback(failure, viewModel.uiState.value.mediaMountGeneration)
            viewModel.awaitState { it.upNextStartFailure != null }
            val state = viewModel.uiState.value
            assertNull(state.error)
            assertTrue(state.showUpNext)
            assertFalse(state.isNextUpTransitioning)
            assertNull(state.upNextCountdownSeconds)
            assertEquals("episode-a" to "episode-b", state.contentId to state.nextEpisode?.contentId)
        } finally {
            store.clear()
        }
    }

    @Test
    fun retryGoesOnFromTheTitlePositionItFailedAt() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        fixture.manager.sequenced = true
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            fixture.lifecycle.adoptActiveSession(
                StartParams(
                    contentId = "movie",
                    fileId = 1,
                    capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                    audioTrackIndex = null,
                    qualityPreference = null,
                ),
                PlaybackSessionResponse(
                    sessionId = "session-1",
                    userId = 1,
                    profileId = PROFILE_ID,
                    mediaFileId = 1,
                    playMethod = PlayMethod.DIRECT,
                    streamUrl = "https://example.invalid/stream/session-1",
                ),
            )
            // The stream begins 40 minutes into the title and fails two minutes later.
            val plan = executionPlan().copy(
                timeline = org.siloserver.silo.model.playback.PlaybackTimeline(timelineOffsetSeconds = 2_400.0),
            )
            starter.complete(0, ready(starter.request(0), "session-1").copy(playbackPlan = plan))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            val mount = viewModel.uiState.value.mediaMountGeneration
            viewModel.onMediaMountApplied(mount)
            viewModel.onFirstVideoFrameRendered(mount)
            viewModel.onPositionChanged(120_000L, 4_800_000L)
            viewModel.mutableUiState().update { it.copy(error = PlayerMessage.Raw("stopped"), playbackPlan = null) }
            // The failed stream's own clock is no title position.
            viewModel.onPositionChanged(121_000L, 4_800_000L)

            viewModel.retry()
            starter.awaitRequestCount(2)

            assertEquals(2_520.0, fixture.manager.finalPositions["session-1"], "the stop saves the place")
            assertEquals(2_520.0, starter.request(1).resumePositionOverride)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aForcedTrackIsCarriedOnlyWhenTheViewerPickedIt() = runTest(dispatcher) {
        val forced = PlayerSubtitleInfo(index = 0, language = "ko", codec = "srt", forced = true, url = "")
        val english = PlayerSubtitleInfo(index = 1, language = "en", codec = "srt", url = "")
        // The track picked on the title page; one that never loads leaves the forced track playing.
        for (pick in listOf(null, forced, english)) {
            val starter = DeferredNonCooperativeStarter()
            val fixture = playerViewModel(starter, backgroundScope)
            fixture.manager.sequenced = true
            val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
            try {
                val viewModel = fixture.viewModel
                viewModel.loadContent(contentId = "movie", preferredFileId = 1, initialSubtitleTrackIndex = pick?.index)
                starter.awaitRequestCount(1)
                starter.complete(0, ready(starter.request(0), "session-1").copy(playbackPlan = executionPlan(), subtitleUrls = listOf(forced, english)))
                viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
                val mount = viewModel.uiState.value.mediaMountGeneration
                viewModel.onMediaMountApplied(mount)
                viewModel.onFirstVideoFrameRendered(mount)
                viewModel.mutableUiState().update {
                    it.copy(
                        committedSubtitleIdentity = mobileSubtitleIdentity(forced),
                        pendingSubtitleIdentity = null,
                        error = PlayerMessage.Raw("stopped"),
                        playbackPlan = null,
                    )
                }

                viewModel.retry()
                starter.awaitRequestCount(2)

                assertEquals(pick == forced, starter.request(1).carriedTrackChoices?.subtitle != null, "pick=$pick")
            } finally {
                store.clear()
            }
        }
    }

    @Test
    fun retryWhileChromecastPlaysLeavesThePhonePaused() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            // The screen opens with Chromecast already connected.
            viewModel.castOwnsPlayback = true
            viewModel.remotePause()
            starter.complete(0, VideoPlaybackStartResult.Error(contentId = "movie", message = "failed"))
            viewModel.awaitState { it.error != null }

            viewModel.retry()
            starter.awaitRequestCount(2)
            starter.complete(1, ready(starter.request(1), "session-2"))
            viewModel.awaitState { it.sessionId == "session-2" && !it.isLoading }
            assertTrue(viewModel.uiState.value.isPaused, "the receiver plays, not the phone")
        } finally {
            store.clear()
        }
    }

    @Test
    fun chromecastEndsThePhonesSessionAndThePhoneGoesOnWhereItStopped() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            val allocated = allocatedReady("phone")
            fixture.lifecycle.adoptActiveSession(
                params = StartParams(
                    contentId = "movie", fileId = 1, capabilities = allocated.capabilities,
                    clientPlaybackContext = allocated.clientPlaybackContext,
                ),
                session = allocated.session,
                manageProgress = false,
            )
            starter.complete(0, ready(starter.request(0), "phone"))
            viewModel.awaitState { it.sessionId == "phone" && !it.isLoading }
            viewModel.castOwnsPlayback = true
            viewModel.remotePause()

            assertFalse(viewModel.handOffToCast(fileId = 2), "the receiver loaded another title")
            assertEquals("phone", viewModel.uiState.value.sessionId)
            assertTrue(viewModel.handOffToCast(fileId = 1))
            fixture.manager.awaitStopped("phone")
            assertNull(viewModel.uiState.value.sessionId)
            assertNull(viewModel.uiState.value.streamUrl)
            assertEquals("movie", viewModel.uiState.value.contentId)

            viewModel.castOwnsPlayback = false
            assertTrue(viewModel.resumeAfterCast(positionSeconds = 1_800.0))
            starter.awaitRequestCount(2)
            assertEquals(1_800.0, starter.request(1).resumePositionOverride)
            assertEquals(1, starter.request(1).preferredFileId)
            starter.complete(1, ready(starter.request(1), "phone-2"))
            viewModel.awaitState { it.sessionId == "phone-2" && !it.isLoading }
            assertFalse(viewModel.uiState.value.isPaused, "the phone plays again")
            assertFalse(viewModel.resumeAfterCast(positionSeconds = 1.0), "it has its own session again")
        } finally {
            store.clear()
        }
    }

    @Test
    fun phoneGoesOnAfterChromecastWithTheFileThatPlayedAlsoAfterARefusedStart() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 1, initialAudioTrackIndex = 0, initialSubtitleTrackIndex = 0)
            starter.awaitRequestCount(1)
            // The server plays another file than the one asked for.
            starter.complete(0, ready(starter.request(0), "phone").copy(fileId = 2, mediaFileId = 2))
            viewModel.awaitState { it.sessionId == "phone" && !it.isLoading }
            val mount = viewModel.uiState.value.mediaMountGeneration
            viewModel.onMediaMountApplied(mount)
            viewModel.onFirstVideoFrameRendered(mount)
            viewModel.onPositionChanged(600_000L, 7_200_000L)
            viewModel.mutableUiState().update {
                it.copy(audioTracks = listOf(AudioTrack(index = 0), AudioTrack(index = 1)), selectedAudioIndex = 1)
            }

            assertTrue(viewModel.handOffToCast(fileId = 2))
            assertTrue(viewModel.resumeAfterCast(positionSeconds = 1_800.0))
            starter.awaitRequestCount(2)
            assertEquals(2, starter.request(1).preferredFileId)
            assertEquals(1, starter.request(1).audioTrackIndex, "that file's track, not file 1's")
            assertNull(starter.request(1).subtitleTrackIndex, "file 1's number names another track here")
            starter.complete(1, VideoPlaybackStartResult.Error(contentId = "movie", message = "failed"))
            viewModel.awaitState { it.error != null }

            viewModel.retry()
            starter.awaitRequestCount(3)
            assertEquals(1_800.0, starter.request(2).resumePositionOverride, "where the receiver stopped")
        } finally {
            store.clear()
        }
    }

    @Test
    fun failedSeekKeepsOnlyALivePendingGatewayMount() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val viewModel = fixture.viewModel
        val store = ViewModelStore().also { it.put("player", viewModel) }
        val route = Any()
        val stream = "http://127.0.0.1:41234/d/test-route/movie"
        try {
            checkNotNull(DirectGatewayRoutes.register(route, stream, sessionId = "session-a") { true })
            viewModel.loadContent("movie", preferredFileId = 41)
            starter.awaitRequestCount(1)
            val allocated = allocatedReady("session-a")
            fixture.lifecycle.adoptActiveSession(
                params = StartParams(
                    contentId = "movie", fileId = 41, capabilities = allocated.capabilities,
                    clientPlaybackContext = allocated.clientPlaybackContext,
                ),
                session = allocated.session.copy(streamUrl = stream),
                manageProgress = false,
            )
            starter.complete(0, ready(starter.request(0), "session-a").copy(
                playbackPlan = executionPlan().copy(askedSiloDirect = true),
                streamUrl = stream,
            ))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            val pending = viewModel.uiState.value.mediaMountGeneration
            assertTrue(viewModel.shouldApplyMediaMount(pending))

            // Until the mount is applied, even a native seek needs a server
            // re-anchor. The fixture has no manager attempt, so the seek fails.
            viewModel.onSeek(45.0)
            assertTrue(viewModel.uiState.value.isBuffering)
            viewModel.awaitState { !it.isBuffering }
            assertNull(viewModel.uiState.value.error)
            assertEquals(0.0, viewModel.uiState.value.position)
            assertTrue(viewModel.shouldApplyMediaMount(pending))

            // An open can also lose the previous route without returning a
            // replacement. No pending mount may read that gateway afterwards.
            DirectGatewayRoutes.unregister(route)
            viewModel.onSeek(60.0)
            viewModel.awaitState { it.error != null }
            assertNull(viewModel.uiState.value.streamUrl)
            assertNull(viewModel.uiState.value.sessionId)
            assertFalse(viewModel.shouldApplyMediaMount(pending))
            assertEquals(listOf("session-a"), fixture.manager.stoppedSessions)
        } finally {
            DirectGatewayRoutes.unregister(route)
            store.clear()
        }
    }

    @Test
    fun aPauseFromTheLockScreenOutlastsASeekToAnotherStream() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val viewModel = fixture.viewModel
        val store = ViewModelStore().also { it.put("player", viewModel) }
        try {
            viewModel.loadContent("movie", preferredFileId = 41)
            starter.awaitRequestCount(1)
            val allocated = allocatedReady("session")
            fixture.lifecycle.adoptActiveSession(
                params = StartParams(
                    contentId = "movie", fileId = 41, capabilities = allocated.capabilities,
                    clientPlaybackContext = allocated.clientPlaybackContext,
                ),
                session = allocated.session,
                manageProgress = false,
            )
            // The stream begins at minute 40, so a seek to minute 10 needs another one.
            starter.complete(0, ready(starter.request(0), "session").copy(
                versions = listOf(FileVersion(fileId = 41)),
                playbackPlan = executionPlan().copy(
                    timeline = PlaybackTimeline(
                        timelineOffsetSeconds = 2_400.0,
                        seekWindowStartSeconds = 2_400.0,
                        seekWindowEndSeconds = 7_200.0,
                    ),
                ),
            ))
            viewModel.awaitState { it.sessionId == "session" && !it.isLoading }
            val mount = viewModel.uiState.value.mediaMountGeneration
            viewModel.onMediaMountApplied(mount)
            viewModel.onFirstVideoFrameRendered(mount)
            viewModel.onPositionChanged(positionMs = 5_000L, durationMs = 4_800_000L)
            fixture.manager.reanchorResult = ApiResult.Success(allocatedReady("session"))

            viewModel.onOutsidePlayPause(paused = true, byViewer = true)
            viewModel.onSeek(600.0)

            viewModel.awaitState { it.mediaMountGeneration > mount }
            assertTrue(viewModel.uiState.value.isPaused)
        } finally {
            store.clear()
        }
    }

    @Test
    fun outageEndReopenRemountsAndRecoversOnlyOnlineWithTheServerAnswering() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val network = MutableStateFlow(PlaybackNetworkSnapshot(connected = false))
        val evidence = object : PlaybackNetworkEvidenceProvider {
            override fun snapshot() = network.value
            override val updates get() = network
        }
        val fixture = playerViewModel(starter, backgroundScope, serverReachable = true, network = evidence)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent("movie", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a").copy(playbackPlan = executionPlan()))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            var mount = viewModel.uiState.value.mediaMountGeneration
            viewModel.onMediaMountApplied(mount)

            // No attempt to record a transport reopen on, so the error is an
            // outage at once: wait for the network and the server, then reopen.
            viewModel.onPlayerError(connectionFailed())
            viewModel.awaitState { it.mediaMountGeneration != mount }
            val reopened = viewModel.uiState.value
            // The screen's mount effect applies only an awaited generation.
            assertTrue(viewModel.shouldApplyMediaMount(reopened.mediaMountGeneration))
            assertEquals("client_retry=outage_end", reopened.playbackPlan?.decisionTrace?.last())
            assertNull(reopened.error)

            // The reopened route fails while the device is offline: still an
            // outage, so it waits and reopens again rather than replanning.
            mount = reopened.mediaMountGeneration
            viewModel.onMediaMountApplied(mount)
            viewModel.onPlayerError(connectionFailed())
            viewModel.awaitState { it.mediaMountGeneration != mount }
            assertNull(viewModel.uiState.value.error)

            // Online, with the server answering, the failure is the route's:
            // failure recovery runs (and fails against this fake server).
            mount = viewModel.uiState.value.mediaMountGeneration
            viewModel.onMediaMountApplied(mount)
            network.value = PlaybackNetworkSnapshot(connected = true)
            viewModel.onPlayerError(connectionFailed())
            viewModel.awaitState { it.error != null }
            assertEquals(mount, viewModel.uiState.value.mediaMountGeneration)
        } finally {
            store.clear()
        }
    }

    @Test
    fun roomStartStreamsTheRoomFilePausedAndEveryRestartKeepsTheRoom() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            val room = WatchPartyPlaybackContext(
                roomId = "room",
                selectionRevision = 3,
                contentId = "movie",
                fileId = 41,
                libraryId = 7,
                positionSeconds = 120.0,
                paused = false,
            )
            viewModel.startRoomPlayback(room)
            starter.awaitRequestCount(1)
            val request = starter.request(0)
            assertEquals(room, request.room)
            assertEquals("room", request.roomId)
            assertEquals("movie", request.contentId)
            assertEquals(41, request.preferredFileId)
            assertEquals(7, request.libraryId)

            starter.complete(0, ready(request, "session-3"))
            viewModel.awaitState { it.sessionId == "session-3" && !it.isLoading }
            advanceUntilIdle()
            // Only the room's command may start playback.
            assertTrue(viewModel.uiState.value.isPaused)
            assertFalse(viewModel.uiState.value.isPlaying)
            assertEquals("session-3", viewModel.roomObservation.value.sessionId)
            assertEquals(3L, viewModel.roomObservation.value.selectionRevision)

            // The screen collecting the same epoch again (recreation) restarts nothing.
            viewModel.startRoomPlayback(room)
            advanceUntilIdle()
            assertEquals(1, starter.startedRequestCount)

            // A new epoch never exposes the outgoing session under its revision.
            val next = room.copy(selectionRevision = 4, fileId = 42)
            viewModel.startRoomPlayback(next)
            starter.awaitRequestCount(2)
            advanceUntilIdle()
            assertNull(viewModel.roomObservation.value.sessionId)
            assertEquals(4L, viewModel.roomObservation.value.selectionRevision)
            assertTrue(viewModel.roomObservation.value.seekPending)

            // Retry and Try Anyway replay the room start, never a solo one.
            starter.complete(1, VideoPlaybackStartResult.ServerUnreachable(contentId = "movie"))
            viewModel.awaitState { it.serverUnreachable }
            viewModel.playIgnoringServerReachability()
            starter.awaitRequestCount(3)
            val retry = starter.request(2)
            assertEquals(next, retry.room)
            assertEquals(42, retry.preferredFileId)
            assertTrue(retry.force)
        } finally {
            store.clear()
        }
    }

    @Test
    fun theRoomsNextTitleLoadsOnlyAfterTheOutgoingOneStoppedAndASkippedOneNeverStarts() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            fun title(name: String, revision: Long) =
                WatchPartyPlaybackContext("room", revision, "movie-$name", 40 + revision.toInt(), null, 0.0, false)
            viewModel.startRoomPlayback(title("a", 1))
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a"))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            fixture.lifecycle.adoptActiveSession(
                params = StartParams(
                    contentId = "movie-a", fileId = 41, capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                ),
                session = allocatedReady("session-a").session,
            )
            fixture.lifecycle.reportPosition(75.0, 200.0, isPaused = false, expectedSessionId = "session-a")
            fixture.manager.sequenced = true
            val stopGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            fixture.manager.stopGate = stopGate

            viewModel.startRoomPlayback(title("b", 2))
            fixture.manager.awaitStopped("session-a")
            assertEquals(75.0, fixture.manager.finalPositions["session-a"])
            // The stop is still under way: with one stream allowed, a start now would be refused.
            viewModel.startRoomPlayback(title("c", 3))
            // The stopped session's media fails; that must not start anything either.
            viewModel.onPlayerError(connectionFailed())
            runCurrent()
            assertEquals(1, starter.startedRequestCount)
            assertTrue(viewModel.isRoomMediaMounting())

            stopGate.complete(Unit)
            starter.awaitRequestCount(2)
            runCurrent()
            assertEquals("movie-c", starter.request(1).contentId)
            assertEquals(2, starter.startedRequestCount)
            assertEquals(listOf("session-a"), fixture.manager.stoppedSessions)

            // Another file of the title that is loading is a fallback: nothing plays, so nothing is stopped.
            viewModel.startRoomPlayback(title("c", 3).copy(fileId = 50))
            starter.awaitRequestCount(3)
            assertEquals(50, starter.request(2).preferredFileId)
            assertEquals(listOf("session-a"), fixture.manager.stoppedSessions)
        } finally {
            store.clear()
        }
    }

    @Test
    fun theOutgoingTitlesPlaceIsSavedForItAndNeverForTheRoomsNextOne() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            fixture.manager.sequenced = true
            fun title(name: String, revision: Long) =
                WatchPartyPlaybackContext("room", revision, "movie-$name", 40 + revision.toInt(), null, 0.0, false)
            viewModel.startRoomPlayback(title("a", 1))
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a").copy(sourceStartPositionSeconds = 75.0))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }

            viewModel.startRoomPlayback(title("b", 2))
            starter.awaitRequestCount(2)
            // The next title has no session yet: nothing of it was watched.
            viewModel.onExit()
            runCurrent()

            assertEquals(
                listOf(Triple("movie-a", 41, 75.0)),
                fixture.finalPositions.map { Triple(it.contentId, it.fileId, it.positionSeconds) },
            )
        } finally {
            store.clear()
        }
    }

    @Test
    fun roomStartRefusalIsHandedToTheRoomWithoutChoosingAnotherFile() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            val room = WatchPartyPlaybackContext(
                roomId = "room",
                selectionRevision = 5,
                contentId = "movie",
                fileId = 41,
                libraryId = null,
                positionSeconds = 0.0,
                paused = true,
            )
            viewModel.startRoomPlayback(room)
            starter.awaitRequestCount(1)
            starter.complete(
                0,
                VideoPlaybackStartResult.Error(
                    contentId = "movie",
                    message = "This title needs HDR tone mapping.",
                    diagnosticsCode = PlaybackDiagnosticsCode.serverTerminal("hdr_transcode_unsupported"),
                    terminalReason = "hdr_transcode_unsupported",
                ),
            )
            viewModel.awaitState { it.error != null }
            advanceUntilIdle()
            assertEquals(
                PlayerViewModel.RoomRefusal(room, fileId = 41, reason = "hdr_transcode_unsupported"),
                viewModel.roomRefusal.value,
            )
            assertEquals(1, starter.startedRequestCount)
            viewModel.roomRefusal.value?.let(viewModel::consumeRoomRefusal)
            assertNull(viewModel.roomRefusal.value)
        } finally {
            store.clear()
        }
    }

    @Test
    fun outsideRoomSeekStaysUnreportableUntilTheRestoreLands() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.startRoomPlayback(
                WatchPartyPlaybackContext("room", 3, "movie", 41, null, 20.0, false),
            )
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-3"))
            viewModel.awaitState { it.sessionId == "session-3" && !it.isLoading }
            advanceUntilIdle()
            viewModel.onMediaMountApplied(viewModel.uiState.value.mediaMountGeneration)

            fun sample(positionMs: Long) {
                viewModel.onRoomEngineSample(
                    positionMs, positionMs, playWhenReady = true, isPlaying = true,
                    playbackState = androidx.media3.common.Player.STATE_READY,
                )
                viewModel.onPositionChanged(positionMs, 300_000L)
            }
            sample(20_000L)
            assertFalse(viewModel.roomObservation.value.seekPending)

            // A MediaSession controller has already jumped to 80 seconds.
            // PlayerScreen arms the undo before publishing that sample.
            viewModel.applyRoomSeek(20.0)
            sample(80_000L)
            assertEquals(80.0, viewModel.roomObservation.value.sourcePositionSeconds)
            assertTrue(viewModel.roomObservation.value.seekPending)
            assertEquals(20.0, viewModel.immediateSeeks.first())

            sample(20_000L)
            assertEquals(20.0, viewModel.roomObservation.value.sourcePositionSeconds)
            assertFalse(viewModel.roomObservation.value.seekPending)
        } finally {
            store.clear()
        }
    }

    @Suppress("UNCHECKED_CAST")
    // ---- Live TV channel playback ---------------------------------------------

    private fun channelAt(liveSeconds: Double = 2045.0) =
        org.siloserver.silo.common.player.video.ChannelPlaybackContext(fileId = 41) { liveSeconds }

    @Test
    fun aChannelThatRoomsPlayTogetherOnlyGoesToLiveAndSaysWhenNoStreamIsFree() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            val channel = org.siloserver.silo.common.player.video.ChannelPlaybackContext(fileId = 41, maySeek = { false }) { 2045.0 }
            viewModel.loadContent(contentId = "movie", preferredFileId = 41, channel = channel)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-1"))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            val before = viewModel.uiState.value.position
            viewModel.seekImmediate(300.0)
            viewModel.onSeek(300.0)
            viewModel.onSkipBy(-10.0)
            assertEquals(before, viewModel.uiState.value.position)
            viewModel.goToLive()
            assertEquals(2045.0, viewModel.uiState.value.position)

            viewModel.loadContent(contentId = "movie", preferredFileId = 41)
            starter.awaitRequestCount(2)
            starter.complete(1, VideoPlaybackStartResult.Error(
                contentId = "movie", message = "No.", terminalReason = "stream_limit_reached", retryable = true,
            ))
            viewModel.awaitState { it.error != null }
            assertTrue(viewModel.channelHasNoStream)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aChannelLoadKeepsItsChannelThroughEveryRestart() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            val channel = channelAt()
            viewModel.loadContent(contentId = "movie", preferredFileId = 41, channel = channel)
            starter.awaitRequestCount(1)
            val first = starter.request(0)
            assertSame(channel, first.channel)
            assertNull(first.allowAlternateVersions())
            assertEquals(2045.0, first.channelStartPosition())
            assertTrue(viewModel.isChannelPlayback)

            // Try Anyway after an unreachable server is still a channel start.
            starter.complete(0, VideoPlaybackStartResult.ServerUnreachable(contentId = "movie"))
            viewModel.awaitState { it.serverUnreachable }
            viewModel.playIgnoringServerReachability()
            starter.awaitRequestCount(2)
            assertSame(channel, starter.request(1).channel)
            assertNull(starter.request(1).allowAlternateVersions())

            // So is a reload that names no channel: a renewal, a recovery.
            starter.complete(1, ready(starter.request(1), "session-1"))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            viewModel.loadContent(contentId = "movie", preferredFileId = 41, resumePositionOverride = 300.0)
            starter.awaitRequestCount(3)
            assertSame(channel, starter.request(2).channel)
            // A renewal keeps a rewound viewer's place, never past the channel.
            assertEquals(300.0, starter.request(2).channelStartPosition())
        } finally {
            store.clear()
        }
    }

    @Test
    fun onAChannelAStreamThatEndsShortOfItsFileIsABrokenPlayAndOnlyTheFilesEndIsAnEnd() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 41, channel = channelAt())
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-1"))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            val reports = mutableListOf<String>()
            backgroundScope.launch { viewModel.channelEnded.collect { reports += "ended" } }
            backgroundScope.launch { viewModel.channelBroke.collect { reports += "broke" } }
            runCurrent()

            // The stream closes at 20:00 of a 56-minute program.
            viewModel.onFirstVideoFrameRendered(viewModel.uiState.value.mediaMountGeneration)
            viewModel.mutableUiState().update { it.copy(position = 1200.0, duration = 3360.0) }
            viewModel.onApproachingEnd(videoEnded = true)
            runCurrent()
            assertEquals(listOf("broke"), reports)

            viewModel.mutableUiState().update { it.copy(position = 3358.0) }
            viewModel.onApproachingEnd(videoEnded = true)
            runCurrent()
            assertEquals(listOf("broke", "ended"), reports)
            // A channel has no Up Next, whichever way its player stopped.
            assertFalse(viewModel.uiState.value.showUpNext)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aPlayerErrorInTheMiddleOfAChannelPlayReachesTheChannelAsAFailure() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            val channel = channelAt()
            viewModel.loadContent(contentId = "movie", preferredFileId = 41, channel = channel)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-1"))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            viewModel.onFirstVideoFrameRendered(viewModel.uiState.value.mediaMountGeneration)
            viewModel.mutableUiState().update { it.copy(position = 600.0, duration = 3360.0) }

            viewModel.onPlayerError(
                androidx.media3.common.PlaybackException(
                    "decoder failed",
                    null,
                    androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
                ),
                mediaMountGeneration = viewModel.uiState.value.mediaMountGeneration,
            )
            advanceUntilIdle()

            // The channel screen reads exactly this as "the play failed": an
            // error with nothing loading. Any restart the player tried on its
            // own first is still a start of the same channel.
            val state = viewModel.uiState.value
            assertTrue(state.error != null && !state.isLoading, "error=${state.error} loading=${state.isLoading}")
            for (index in 0 until starter.startedRequestCount) assertSame(channel, starter.request(index).channel)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aChannelTakesAHeadsetsPauseForTheViewersAndNoneOfTheSystems() = runTest(dispatcher) {
        val fixture = playerViewModel(DeferredNonCooperativeStarter(), backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            var now = 0L
            val gate = PlayWhenReadyReconciliationGate { now }
            fun hear(playWhenReady: Boolean, reason: Int) =
                viewModel.takeOutsidePlayPause(playWhenReady, gate.onPlayWhenReadyChanged(playWhenReady, reason))
            fun paused() = viewModel.uiState.value.isPaused
            assertFalse(paused())

            // Another app's sound, and a headset that was pulled out.
            hear(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
            hear(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
            assertFalse(paused())

            hear(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            assertTrue(paused())
            hear(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            assertFalse(paused())

            // The app's own button changes the state first and the player after it. A quick second press stands.
            viewModel.onPlayPause()
            gate.requestProgrammaticChange(false)
            viewModel.onPlayPause()
            hear(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            assertFalse(paused())
        } finally {
            store.clear()
        }
    }

    @Test
    fun aChannelPlayWritesNoTrackPickAndNoResumePointWhereALibraryPlayWritesBoth() = runTest(dispatcher) {
        suspend fun writesFrom(channel: org.siloserver.silo.common.player.video.ChannelPlaybackContext?): Pair<Int, Int> {
            val trackWrites = mutableListOf<String>()
            val port = object : UserItemStatePort by NoOpUserItemStatePort {
                override suspend fun recordTrackSelection(
                    scope: org.siloserver.silo.repository.port.PlaybackWriteScope,
                    contentId: String,
                    fileId: Int,
                    audioUpdate: org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate,
                    subtitleUpdate: org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate,
                ): Boolean {
                    trackWrites += "$contentId:$fileId"
                    return true
                }
            }
            val starter = DeferredNonCooperativeStarter()
            val fixture = playerViewModel(starter, backgroundScope, userItemStatePort = port)
            fixture.manager.sequenced = true
            val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
            val viewModel = fixture.viewModel
            viewModel.loadContent(contentId = "movie", preferredFileId = 41, channel = channel)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-1"))
            viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading }
            viewModel.onFirstVideoFrameRendered(viewModel.uiState.value.mediaMountGeneration)
            viewModel.mutableUiState().update { it.copy(position = 600.0, duration = 3360.0) }

            // The viewer picks another audio track and a subtitle, and the
            // audio pick takes on the player: the point where a library play
            // remembers it for the file.
            viewModel.onSelectAudio(1)
            viewModel.onSelectSubtitle(0)
            viewModel.callPrivate("persistDesiredAudio", 1)
            advanceUntilIdle()
            // Leaving, and the screen going away.
            viewModel.onExit()
            store.clear()
            advanceUntilIdle()
            return trackWrites.size to fixture.finalPositions.size
        }

        val (libraryTracks, libraryPositions) = writesFrom(null)
        assertTrue(libraryTracks > 0, "a library play remembers the audio pick")
        assertTrue(libraryPositions > 0, "a library play writes where it stopped")

        assertEquals(0 to 0, writesFrom(channelAt()))
    }

    private fun PlayerViewModel.callPrivate(name: String, vararg args: Any) {
        PlayerViewModel::class.java.declaredMethods.first { it.name == name }
            .apply { isAccessible = true }
            .invoke(this, *args)
    }

    private fun PlayerViewModel.mutableUiState(): MutableStateFlow<PlayerViewModel.PlayerUiState> =
        PlayerViewModel::class.java.getDeclaredField("_uiState").let {
            it.isAccessible = true
            it.get(this) as MutableStateFlow<PlayerViewModel.PlayerUiState>
        }

    @Suppress("UNCHECKED_CAST")
    private fun <T> PlayerViewModel.privateField(name: String): T =
        PlayerViewModel::class.java.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(this) as T
        }

    /** What a network move's adoption does: resets the track transaction to the tracks it committed. */
    private fun PlayerViewModel.landNetworkMove(committedSubtitle: org.siloserver.silo.model.playback.SubtitleIdentity) {
        val context = PlayerViewModel::class.java
            .getDeclaredMethod("mobileSubtitleContext", PlayerViewModel.PlayerUiState::class.java)
            .apply { isAccessible = true }
            .invoke(this, uiState.value) as MobileSubtitlePlaybackContext
        privateField<MobileSubtitleTransactionAdapter>("mobileSubtitleTransactions")
            .resetContent(context, committedSubtitle)
    }

    private fun PlayerViewModel.setPickedQuality(quality: String) {
        PlayerViewModel::class.java.getDeclaredField("sessionQualityOverride").let {
            it.isAccessible = true
            it.set(this, quality)
        }
    }

    private fun PlayerViewModel.offerNextEpisode() {
        mutableUiState().update { it.copy(nextEpisode = PlayerViewModel.NextEpisodeInfo(
            contentId = "episode-b", seasonNumber = 1, episodeNumber = 2,
            title = "Next", stillUrl = null, stillThumbhash = null, runtimeMinutes = 20,
        )) }
    }

    @Test
    fun aGroupedPhoneStreamsTheNextEpisodeAlthoughItHasADownloadOfIt() = runTest(dispatcher) {
        for (grouped in listOf(false, true)) {
            val starter = DeferredNonCooperativeStarter()
            val fixture = playerViewModel(starter, backgroundScope, remoteDevices = remoteDevices("episode-a", grouped), downloaded = "episode-b")
            val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
            try {
                val viewModel = fixture.viewModel
                viewModel.loadContent("episode-a", preferredFileId = 1)
                starter.awaitRequestCount(1)
                starter.complete(0, ready(starter.request(0), "session-a"))
                viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
                viewModel.offerNextEpisode()
                viewModel.playUpNextNow()
                if (!grouped) {
                    viewModel.awaitState { it.contentId == "episode-b" && it.streamUrl?.startsWith("file:") == true }
                    assertEquals(1, starter.startedRequestCount, "alone it plays the download")
                    continue
                }
                starter.awaitRequestCount(2)
                assertEquals("episode-b", starter.request(1).contentId)
                starter.complete(1, VideoPlaybackStartResult.Error("episode-b", "No"))
                viewModel.awaitState { it.upNextStartFailure != null }
                // Its group follows the session, so a second try needs one too, also from a headset.
                viewModel.onOutsidePlayPause(paused = false, byViewer = true)
                starter.awaitRequestCount(3)
            } finally {
                store.clear()
            }
        }
    }

    @Test
    fun aSharedPauseOrSeekTakesBackTheNextEpisodeLikeOnePressedHere() = runTest(dispatcher) {
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            viewModel.loadContent("episode-a", preferredFileId = 1)
            starter.awaitRequestCount(1)
            starter.complete(0, ready(starter.request(0), "session-a"))
            viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
            viewModel.offerNextEpisode()
            viewModel.onApproachingEnd(videoEnded = true)
            assertNotNull(viewModel.uiState.value.upNextCountdownSeconds)

            // It only catches up with its leader. Nobody pressed anything.
            viewModel.applyGroupSeek(100.0, byViewer = false)
            viewModel.applyGroupPlaying(false, byViewer = false)
            assertNotNull(viewModel.uiState.value.upNextCountdownSeconds)

            viewModel.applyGroupPlaying(false, byViewer = true)
            assertNull(viewModel.uiState.value.upNextCountdownSeconds)
            assertTrue(viewModel.uiState.value.showUpNext, "Play Now stays")
            viewModel.applyGroupSeek(60.0, byViewer = true)
            assertFalse(viewModel.uiState.value.showUpNext)
            testScheduler.advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, starter.startedRequestCount)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aRemoteStartPlaysTheSubtitleItsSourcePlays() = runTest(dispatcher) {
        fun track(index: Int, title: String, language: String) = SubtitleTrack(index = index, title = title, language = language, codec = "srt")
        fun mounted(index: Int, label: String, language: String) =
            PlayerSubtitleInfo(index = index, label = label, language = language, codec = "srt", url = "https://silo.test/$index.vtt")
        // The server's index 2 is German. The catalog's third row is French.
        val version = FileVersion(fileId = 1, subtitleTracks = listOf(track(0, "English", "en"), track(2, "German", "de"), track(7, "French", "fr")))
        val rows = listOf(mounted(0, "English", "en"), mounted(2, "German", "de"), mounted(7, "French", "fr"))
        for ((attempt, picked) in listOf("attempt" to "German", null to "French")) {
            val starter = DeferredNonCooperativeStarter()
            val fixture = playerViewModel(starter, backgroundScope)
            val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
            try {
                val viewModel = fixture.viewModel
                viewModel.loadContent("episode-a", preferredFileId = 1, initialSubtitleTrackIndex = 2, remoteAttempt = attempt)
                starter.awaitRequestCount(1)
                starter.complete(0, ready(starter.request(0), "session-a").copy(versions = listOf(version), subtitleUrls = rows))
                viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
                val state = viewModel.uiState.value
                assertEquals(picked, state.subtitleTracks.getOrNull(state.selectedSubtitleIndex)?.label, "from ${attempt ?: "the detail page"}")
            } finally {
                store.clear()
            }
        }
    }

    /** A finished download of [contentId], as the player finds it on this device. */
    private suspend fun saveDownload(contentId: String, fileId: Int) {
        val target = downloads.prepareWrite(SERVER_ID, "", PROFILE_ID, fileId, fileName = "$fileId.mkv")
        target.openOutputStream().use { it.write(ByteArray(10)) }
        downloads.completeWrite(target.uriString)
        DownloadMetadataStore(db).writeSidecar(
            SERVER_ID, "", PROFILE_ID,
            DownloadSidecar(
                record = DownloadRecord(
                    id = "download-$fileId", contentId = contentId, mediaFileId = fileId, fileSize = 10, bytesSent = 10,
                    kind = "queued", status = "completed", createdAt = "2026-06-09T00:00:00Z",
                ),
                title = contentId, fileName = "$fileId.mkv", container = "mkv", updatedAtMs = 1L,
            ),
        )
    }

    private fun playerViewModel(
        starter: DeferredNonCooperativeStarter,
        scope: CoroutineScope,
        shufflesApi: org.siloserver.silo.network.apiv2.ShufflesV2Api? = null,
        network: PlaybackNetworkEvidenceProvider = PlaybackNetworkEvidenceProvider.None,
        /** The reachability probe answers; otherwise it has no server to probe. */
        serverReachable: Boolean = false,
        userItemStatePort: UserItemStatePort = NoOpUserItemStatePort,
        remoteDevices: RemoteDevices? = null,
        /** Content that is on this device in full. */
        downloaded: String? = null,
    ): PlayerFixture {
        val client = noOpClient()
        val tokenManager = FakeTokenManager()
        val profileRepository = FakeProfileRepository(client, tokenManager)
        val manager = RecordingPlaybackSessionManager(client, tokenManager)
        val healthApi = HealthApi(client)
        val personalDataRepository = PersonalDataRepository(PersonalDataApi(client))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val capabilityDetector = PlaybackCapabilityDetector(
            context,
            AudioCapabilityManager(context),
            LibassBridge(false),
            SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
        )
        val lifecycle = PlaybackSessionLifecycle(manager, healthApi, personalDataRepository, scope)
        val finalPositions = mutableListOf<FinalPlaybackPosition>()
        return PlayerFixture(
            viewModel = PlayerViewModel(
                videoPlaybackCoordinator = VideoPlaybackSessionCoordinator(starter),
                catalogRepository = CatalogRepository(CatalogApi(client)),
                playbackSessionManager = manager,
                playbackAnalytics = PlaybackAnalyticsListener(),
                profileRepository = profileRepository,
                personalDataRepository = personalDataRepository,
                capabilityDetector = capabilityDetector,
                offlineMediaResolver = OfflineMediaResolver(
                    DownloadMetadataStore(db),
                    downloads.also { if (downloaded != null) it.keep(downloaded) },
                    LegacyDownloadImporter(tmp.newFolder(), db),
                ),
                serverRegistry = FakeServerRegistry(),
                serverReachabilityMonitor = if (serverReachable) {
                    reachableServerMonitor(scope)
                } else {
                    ServerReachabilityMonitor(org.siloserver.silo.network.apiv2.ApiV2Probe(client)::probeFresh, scope, { null })
                },
                playerSettingsStore = FakePlayerSettingsStore(),
                introAutoSkipController = IntroAutoSkipController(scope),
                segmentSkipController = IntroAutoSkipController(scope),
                sessionLifecycle = lifecycle,
                sleepTimer = SleepTimerController(scope),
                subtitlesRepository = SubtitlesRepository(
                    DefaultSubtitlesApi(
                        org.siloserver.silo.network.apiv2.SubtitleReadsV2Api(client, tokenManager, ApiV2Gate.Unrestricted),
                        org.siloserver.silo.network.apiv2.SubtitleDownloadV2Api(client, tokenManager, ApiV2Gate.Unrestricted),
                        org.siloserver.silo.network.apiv2.SubtitleAiReadsV2Api(client, tokenManager, ApiV2Gate.Unrestricted),
                        org.siloserver.silo.network.apiv2.SubtitleAiCreateV2Api(client, tokenManager, ApiV2Gate.Unrestricted),
                    ),
                ),
                userItemStatePort = userItemStatePort,
                finalPlaybackPositionWriter = FinalPlaybackPositionWriter(
                    scope = scope,
                    scopeProvider = tokenManager::snapshotCurrentScope,
                    write = { finalPositions += it },
                ),
                shuffleFeatureStore = shufflesApi?.let { org.siloserver.silo.model.feature.ShuffleFeatureStore(it) },
                networkEvidenceProvider = network,
                remoteDevices = remoteDevices,
            ),
            manager = manager,
            lifecycle = lifecycle,
            finalPositions = finalPositions,
        )
    }

    private fun DownloadStorage.keep(contentId: String) {
        val target = prepareWrite(SERVER_ID, "", PROFILE_ID, 2, fileName = "$contentId.mkv")
        target.openOutputStream().use { it.write(ByteArray(10)) }
        completeWrite(target.uriString)
        kotlinx.coroutines.runBlocking {
            DownloadMetadataStore(db).writeSidecar(SERVER_ID, "", PROFILE_ID, DownloadSidecar(
                record = DownloadRecord(
                    id = "download", contentId = contentId, mediaFileId = 2, fileSize = 10, bytesSent = 10,
                    kind = "queued", status = "completed", createdAt = "2026-06-09T00:00:00Z",
                ),
                title = contentId, fileName = "$contentId.mkv", container = "mkv", updatedAtMs = 1L,
            ))
        }
    }

    /** What this phone knows about its group while it plays [contentId]. */
    private fun remoteDevices(contentId: String, grouped: Boolean): RemoteDevices {
        val client = noOpClient()
        val tokens = FakeTokenManager()
        val devices = RemoteDevices(
            PlaybackV2Api(client, ApiV2Gate.Unrestricted), tokens, DefaultIdentityTransitionBarrier(),
            object : DeviceMetadataProvider { override suspend fun current(): SiloDeviceMetadata? = null },
            PlaybackSessionLifecycle(
                RecordingPlaybackSessionManager(client, tokens), HealthApi(client), PersonalDataRepository(PersonalDataApi(client)), CoroutineScope(dispatcher),
            ),
        )
        val self = RemoteDevice("me", "Phone", "android", "session-a", contentId, "1", groupId = "g".takeIf { grouped })
        @Suppress("UNCHECKED_CAST")
        val state = RemoteDevices::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(devices) as MutableStateFlow<RemoteState>
        state.value = RemoteState(roster = RemoteSnapshot("me", 1, 1, listOf(self)), group = true)
        return devices
    }

    /** A shuffle server whose answers each test scripts; it records every request. */
    private class FakeShuffleServer {
        val requests: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

        /**
         * The requests so far. The engine records them on its own thread, so
         * read a copy taken under the list's lock: iterating the live list
         * while a request lands throws ConcurrentModificationException.
         */
        fun seen(): List<String> = synchronized(requests) { requests.toList() }
        var advance: String = shuffle(current = MOVIE_B, next = EPISODE_C)
        /** Holds the skip response until completed, to model a slow Pick Another. */
        var skipGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        val api = org.siloserver.silo.network.apiv2.ShufflesV2Api(
            HttpClient(MockEngine.create {
                addHandler { request ->
                    val body = (request.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
                    requests += "${request.method.value} ${request.url.encodedPath} $body".trim()
                    val path = request.url.encodedPath
                    val (status, json) = when {
                        request.method.value == "DELETE" -> HttpStatusCode.NoContent to ""
                        path == "/api/v2/shuffles" -> HttpStatusCode.Created to
                            shuffle(current = EPISODE_A, next = MOVIE_B)
                        path.endsWith("/advance") -> HttpStatusCode.OK to advance
                        path.endsWith("/skip") -> {
                            skipGate?.await()
                            HttpStatusCode.OK to shuffle(current = EPISODE_A, next = EPISODE_C)
                        }
                        else -> HttpStatusCode.OK to shuffle(current = EPISODE_A, next = MOVIE_B)
                    }
                    respond(json, status, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }) { install(ContentNegotiation) { json(SiloJson) } },
            FakeTokenManager(),
            ApiV2Gate.Unrestricted,
        )

        companion object {
            const val EPISODE_A =
                """{"content_id":"episode-a","type":"episode","title":"Pilot","series_title":"Show","season_number":1,"episode_number":1}"""
            const val MOVIE_B = """{"content_id":"movie-b","type":"movie","title":"Film","runtime":90}"""
            const val EPISODE_C =
                """{"content_id":"episode-c","type":"episode","title":"Third","series_title":"Show","season_number":0,"episode_number":3}"""

            fun shuffle(current: String, next: String) =
                """{"id":"sh1","scope":{"kind":"season","id":"show-S1","title":"Season 1","parent_title":"Show"},"current":$current,"next":$next,"created_at":"2026-10-05T10:00:00.000Z","updated_at":"2026-10-05T10:00:00.000Z"}"""
        }
    }

    private suspend fun TestScope.startShuffledEpisode(
        starter: DeferredNonCooperativeStarter,
        viewModel: PlayerViewModel,
    ) {
        viewModel.attachShuffle("sh1")
        viewModel.loadContent("episode-a", preferredFileId = 1, resumePositionOverride = 0.0, suppressResumeRewind = true)
        starter.awaitRequestCount(1)
        starter.complete(0, ready(starter.request(0), "session-a"))
        viewModel.awaitState { it.sessionId == "session-a" && !it.isLoading }
        runCurrent()
    }

    @Test
    fun shuffleAnnouncesTheServerPickAndAdvancesToItFromTheBeginning() = runTest(dispatcher) {
        val server = FakeShuffleServer()
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope, server.api)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            startShuffledEpisode(starter, viewModel)
            viewModel.awaitState { it.nextEpisode != null }
            assertEquals("movie-b", viewModel.uiState.value.nextEpisode?.contentId)

            viewModel.onApproachingEnd(videoEnded = true)
            assertTrue(viewModel.uiState.value.showUpNext)
            assertEquals(PlayerViewModel.UP_NEXT_COUNTDOWN_SECONDS, viewModel.uiState.value.upNextCountdownSeconds)

            viewModel.playUpNextNow()
            starter.awaitRequestCount(2)
            // A second press while the advance is in flight plays the same pick once.
            viewModel.playUpNextNow()
            runCurrent()
            val successor = starter.request(1)
            assertEquals("movie-b", successor.contentId)
            assertEquals(0.0, successor.resumePositionOverride)
            assertTrue(successor.suppressResumeRewind)
            assertEquals(2, starter.startedRequestCount)
            assertEquals(
                1,
                server.seen().count { it == """POST /api/v2/shuffles/sh1/advance {"from_content_id":"episode-a"}""" },
            )

            starter.complete(1, ready(successor, "session-b"))
            viewModel.awaitState { it.sessionId == "session-b" && !it.isLoading }
            viewModel.onFirstVideoFrameRendered(viewModel.uiState.value.mediaMountGeneration)
            runCurrent()
            // The advance already named the following pick; no sequential episode replaces it.
            assertEquals("episode-c", viewModel.uiState.value.nextEpisode?.contentId)
        } finally {
            store.clear()
        }
    }

    @Test
    fun playNowDuringASlowPickAnotherPlaysTheNewPick() = runTest(dispatcher) {
        val server = FakeShuffleServer().apply { skipGate = kotlinx.coroutines.CompletableDeferred() }
        server.advance = FakeShuffleServer.shuffle(FakeShuffleServer.EPISODE_C, FakeShuffleServer.MOVIE_B)
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope, server.api)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            startShuffledEpisode(starter, viewModel)
            viewModel.awaitState { it.nextEpisode != null }
            viewModel.onApproachingEnd(videoEnded = true)

            viewModel.pickAnotherShuffle()
            runCurrent()
            assertTrue(viewModel.uiState.value.shuffle?.pickingAnother == true)
            // Play Now while Pick Another is still waiting for the server.
            viewModel.playUpNextNow()
            runCurrent()
            assertTrue(server.seen().none { it.contains("/advance") })

            requireNotNull(server.skipGate).complete(Unit)
            starter.awaitRequestCount(2)
            assertEquals("episode-c", starter.request(1).contentId)
            val seen = server.seen()
            val skip = seen.indexOfFirst { it.contains("/skip") }
            val advance = seen.indexOfFirst { it.contains("/advance") }
            assertTrue(skip in 0 until advance)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aReplacementLoadDuringThePartChangeStopKeepsThePartChangeFromLoading() = runTest(dispatcher) {
        val server = FakeShuffleServer()
        val starter = DeferredNonCooperativeStarter()
        val fixture = playerViewModel(starter, backgroundScope, server.api)
        val store = ViewModelStore().also { it.put("player", fixture.viewModel) }
        try {
            val viewModel = fixture.viewModel
            startShuffledEpisode(starter, viewModel)
            // Part 1 of a two-part pick is playing; part 2 is queued.
            PlayerViewModel::class.java.getDeclaredField("shuffleNextPartFileId").let {
                it.isAccessible = true
                it.set(viewModel, 2)
            }
            fixture.lifecycle.adoptActiveSession(
                params = StartParams(
                    contentId = "episode-a", fileId = 1, capabilities = ClientCodecCapabilities(),
                    clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                ),
                session = allocatedReady("session-a").session,
                manageProgress = false,
            )
            fixture.manager.sequenced = true
            val stopGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            fixture.manager.stopGate = stopGate

            // Part 1 ends: the part change stops the session and is held there.
            viewModel.onApproachingEnd(videoEnded = true)
            fixture.manager.awaitStopped("session-a")
            // A replacement load of the same item starts while that stop is pending.
            viewModel.loadContent("episode-a", preferredFileId = 1, preserveRouteIntent = true)
            stopGate.complete(Unit)
            starter.awaitRequestCount(2)
            runCurrent()

            assertEquals(2, starter.startedRequestCount)
            assertEquals(1, starter.request(1).preferredFileId)
        } finally {
            store.clear()
        }
    }

    private fun ready(
        request: VideoPlaybackStartRequest,
        sessionId: String,
    ) = VideoPlaybackStartResult.Ready(
        contentId = request.contentId,
        fileId = request.preferredFileId,
        streamUrl = "stream-$sessionId",
        playMethod = PlayMethod.DIRECT,
        title = request.contentId,
        subtitle = null,
        artworkUrl = null,
        startPositionSeconds = 0.0,
        sessionId = sessionId,
        mediaFileId = request.preferredFileId,
    )

    private fun executionPlan() = org.siloserver.silo.model.playback.PlaybackExecutionPlan(
        planId = "plan-a",
        delivery = PlaybackDelivery.ORIGINAL_HTTP,
        routeFamily = org.siloserver.silo.model.playback.PlaybackRouteFamily.PLATFORM_NATIVE,
    )

    /** A reachability monitor whose probe always finds the server. */
    private fun reachableServerMonitor(scope: CoroutineScope) = ServerReachabilityMonitor(
        {
            org.siloserver.silo.network.apiv2.ApiV2ProbeResult.V2(
                org.siloserver.silo.network.apiv2.SystemInfo(
                    "test",
                    2,
                    "digest",
                    org.siloserver.silo.network.apiv2.SystemInfoLinks("/openapi", "/capabilities"),
                ),
            )
        },
        scope,
        { org.siloserver.silo.common.network.ReachabilityTarget(SERVER_ID, "https://silo.test", 1) },
    )

    private fun connectionFailed() = androidx.media3.common.PlaybackException(
        "connection failed",
        null,
        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    )

    private data class PlayerFixture(
        val viewModel: PlayerViewModel,
        val manager: RecordingPlaybackSessionManager,
        val lifecycle: PlaybackSessionLifecycle,
        val finalPositions: List<FinalPlaybackPosition>,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MobileVideoPlaybackStarterCancellationTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun cancellationAfterAllocationBeforeAdoptionStopsSessionAndPropagates() =
        runTest(dispatcher) {
            val client = starterCatalogClient()
            val manager = RecordingPlaybackSessionManager(client, FakeTokenManager())
            val adoptionEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
            var allocated = false
            val starter = starter(
                client,
                manager,
                allocator = {
                    allocated = true
                    ApiResult.Success(allocatedReady("allocated-session"))
                },
                adopter = { _, _ ->
                    adoptionEntered.complete(Unit)
                    awaitCancellation()
                },
            )

            var cancellationPropagatedFromStarter = false
            var starterReturnedNormally = false
            val result = async {
                try {
                    starter.start(
                        VideoPlaybackStartRequest(
                            contentId = "starter",
                            preferredFileId = 41,
                            roomId = null,
                            resumePositionOverride = null,
                        ),
                    ).also { starterReturnedNormally = true }
                } catch (error: CancellationException) {
                    cancellationPropagatedFromStarter = true
                    throw error
                }
            }
            adoptionEntered.await()
            assertTrue(allocated)

            result.cancel()
            assertFailsWith<CancellationException> { result.await() }

            assertTrue(cancellationPropagatedFromStarter)
            assertFalse(starterReturnedNormally)
            assertEquals(listOf("allocated-session"), manager.stoppedSessions)
            assertEquals(listOf(true), manager.stopContextsActive)
        }

    @Test
    fun aStartTheServerNeverAnswersIsReportedWithoutItsAddress() = runTest(dispatcher) {
        val client = starterCatalogClient()
        val timeout = io.ktor.client.plugins.HttpRequestTimeoutException("http://203.0.113.7:8080/api/v2/playback/start", 60_000)
        val result = starter(
            client,
            RecordingPlaybackSessionManager(client, FakeTokenManager()),
            allocator = { ApiResult.NetworkError(timeout) },
        ).start(VideoPlaybackStartRequest(contentId = "starter", preferredFileId = 41, roomId = null, resumePositionOverride = null))

        assertTrue(result is VideoPlaybackStartResult.Error)
        assertEquals(
            "The server took too long to respond. Try again.",
            MobilePlayerStartErrors.message(result.message).text(ApplicationProvider.getApplicationContext<Application>()),
        )
    }

    private fun TestScope.starter(
        client: HttpClient,
        manager: RecordingPlaybackSessionManager,
        allocator: MobileVideoSessionAllocator,
        adopter: MobileVideoSessionAdopter = MobileVideoSessionAdopter { _, _ -> },
    ): MobileVideoPlaybackStarter {
        val tokenManager = FakeTokenManager()
        val context = ApplicationProvider.getApplicationContext<Application>()
        return MobileVideoPlaybackStarter(
            catalogRepository = CatalogRepository(CatalogApi(client, watchDetail = org.siloserver.silo.network.apiv2.WatchDetailV2Api(client, tokenManager, ApiV2Gate.Unrestricted))),
            playbackSessionManager = manager,
            profileRepository = FakeProfileRepository(client, tokenManager),
            capabilityDetector = PlaybackCapabilityDetector(
                context,
                AudioCapabilityManager(context),
                LibassBridge(false),
                SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
            ),
            playerSettingsStore = FakePlayerSettingsStore(),
            sessionLifecycle = PlaybackSessionLifecycle(
                manager,
                HealthApi(client),
                PersonalDataRepository(PersonalDataApi(client)),
                backgroundScope,
            ),
            reachabilityMonitor = ServerReachabilityMonitor(org.siloserver.silo.network.apiv2.ApiV2Probe(client)::probeFresh, backgroundScope, { null }),
            sessionAllocator = allocator,
            sessionAdopter = adopter,
        )
    }

    private fun starterCatalogClient(): HttpClient =
        HttpClient(
            MockEngine { request ->
                if (request.url.encodedPath == "/api/v2/watch/starter") {
                    respond(
                        content = """
                            {
                              "content_id": "starter",
                              "type": "movie",
                              "title": "Starter",
                              "versions": [
                                {
                                  "file_id": "41",
                                  "container": "mkv",
                                  "duration_seconds": 120.0
                                }
                              ]
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                } else {
                    respond(
                        content = """{"error":"not_found","message":"not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = JSON_HEADERS,
                    )
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
}

/**
 * The phone starter must take its subtitle preferences from the server's
 * resolved `effective_*` fields, the way TvVideoPlaybackStarter does.
 *
 * The settings screens write these preferences canonically now
 * (`PUT /settings/values/{key}?scope=profile`); nothing on the server mirrors
 * a canonical write back into `user_profiles`, so the profile columns
 * `GET /profiles` serves are stale from the first edit. Reading them here is
 * how the same profile ends up auto-selecting a different subtitle track on
 * the phone than on the TV.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MobileVideoPlaybackStarterSubtitlePreferenceTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun serverResolvedSubtitlePreferencesWinOverTheStaleProfileColumns() = runTest(dispatcher) {
        val ready = start(
            effective = """
                "effective_subtitle_language": "ja",
                "effective_subtitle_mode": "always",
                "effective_show_forced_subtitles": false,
            """.trimIndent(),
            // What GET /profiles still serves after a canonical-only write.
            profile = Profile(
                id = PROFILE_ID,
                name = "Profile",
                subtitleLanguage = "en",
                subtitleMode = "off",
                showForcedSubtitles = true,
            ),
        )

        assertEquals("ja", ready.preferredTextLanguage)
        assertEquals("always", ready.preferredSubtitleMode)
        assertFalse(ready.showForcedSubtitles)
    }

    @Test
    fun anItemSetToNoLanguageIsNotGivenTheProfiles() = runTest(dispatcher) {
        val profile = Profile(id = PROFILE_ID, name = "Profile", subtitleLanguage = "en")
        val item = org.siloserver.silo.model.catalog.ItemDetail(contentId = "starter", type = "movie", title = "Starter")
        fun onThePage(effective: String?) = subtitleAutoContext(
            item.copy(effectiveSubtitleLanguage = effective),
            version = null,
            selectedAudioIndex = null,
            profile = profile,
        )?.preferredLanguage

        assertNull(onThePage(effective = ""))
        assertEquals("en", onThePage(effective = null))
        assertNull(start(effective = "\"effective_subtitle_language\": \"\",", profile = profile).preferredTextLanguage)

        // Back to Auto on the page: a None that isn't the profile's leaves the answer unknown.
        val backToAuto = ItemDetailUiState(
            pickedSeriesSubtitleChoices = mapOf("starter" to org.siloserver.silo.model.playback.PendingSeriesSubtitleChoice(null)),
        )
        assertNull(backToAuto.autoSubtitleProfile(item.copy(effectiveSubtitleLanguage = ""), profile))
        assertEquals(profile, backToAuto.autoSubtitleProfile(item, profile))
    }

    private fun assertChannelStart(allocation: MobileVideoSessionAllocation?, adopted: StartParams?, startPosition: Double) {
        assertEquals(org.siloserver.silo.model.playback.PLAYBACK_ORIGIN_TV, allocation?.origin)
        assertEquals(org.siloserver.silo.model.playback.ProgressPersistenceV3.CLIENT, allocation?.progressPersistence)
        assertNull(allocation?.allowAlternateVersions)
        assertEquals(41, allocation?.fileId)
        assertEquals(startPosition, allocation?.startPosition)
        assertNull(adopted?.allowAlternateVersions)
        assertEquals(false, adopted?.writesProgress)
    }

    @Test
    fun aChannelStartAsksForOriginTvAndClientProgressAtTheChannelsPositionAndLeavesTheVersionFree() = runTest(dispatcher) {
        var allocation: MobileVideoSessionAllocation? = null
        var adopted: StartParams? = null

        start(
            effective = "",
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            versionFields = "",
            onAllocation = { allocation = it },
            onAdoption = { adopted = it },
            channel = org.siloserver.silo.common.player.video.ChannelPlaybackContext(fileId = 41) { 2045.0 },
        )

        assertChannelStart(allocation, adopted, startPosition = 2045.0)
    }

    @Test
    fun aChannelStartRenewedAfterItsSessionWentMissingIsStillAChannelStart() = runTest(dispatcher) {
        var allocation: MobileVideoSessionAllocation? = null
        var adopted: StartParams? = null
        val ready = allocatedReady("renewed-session")

        start(
            effective = "",
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            versionFields = "",
            onAllocation = { allocation = it },
            onAdoption = { adopted = it },
            readyStart = ready,
            channel = org.siloserver.silo.common.player.video.ChannelPlaybackContext(fileId = 41) { 2045.0 },
            // The viewer was five minutes in, behind the channel, when the session vanished.
            resumePositionOverride = 300.0,
            recoveryStartParams = StartParams(
                contentId = "starter",
                fileId = 41,
                capabilities = ready.capabilities,
                startPosition = 300.0,
                clientPlaybackContext = ready.clientPlaybackContext,
                writesProgress = false,
            ),
        )

        assertChannelStart(allocation, adopted, startPosition = 300.0)
    }

    @Test
    fun aLibraryStartCarriesNoOriginAndLeavesProgressToTheServer() = runTest(dispatcher) {
        var allocation: MobileVideoSessionAllocation? = null
        var adopted: StartParams? = null

        start(
            effective = "",
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            versionFields = "",
            onAllocation = { allocation = it },
            onAdoption = { adopted = it },
        )

        assertNull(allocation?.origin)
        assertEquals(org.siloserver.silo.model.playback.ProgressPersistenceV3.SERVER, allocation?.progressPersistence)
        assertEquals(true, adopted?.writesProgress)
    }

    @Test
    fun persistedPerFileTracksAreIncludedInTheInitialV3Allocation() = runTest(dispatcher) {
        val audioTracks = listOf(
            AudioTrack(codec = "aac", language = "en", title = "Stereo"),
            AudioTrack(codec = "truehd", language = "en", title = "Atmos"),
        )
        // Catalog order intentionally differs from the server's combined
        // external-then-embedded subtitle index space. English is catalog
        // ordinal 0 but combined index 1.
        val subtitleTracks = listOf(
            SubtitleTrack(index = 12, codec = "subrip", language = "en", title = "English"),
            SubtitleTrack(index = 0, codec = "srt", language = "fr", title = "French", external = true),
        )
        val persisted = LocalTrackSelection(
            audioFingerprint = audioTrackFingerprint(audioTracks[1]),
            subtitleFingerprint = encodeCatalogSubtitlePreference(subtitleTracks, 0),
        )
        val localState = object : UserItemStatePort by NoOpUserItemStatePort {
            override suspend fun localTrackSelection(contentId: String, fileId: Int) = persisted
        }
        var allocation: MobileVideoSessionAllocation? = null

        start(
            // The series choice on the server is this same English track, so
            // the per-file memory may restore it.
            effective = """
                "effective_subtitle_track_signature": {"source":"embedded","language":"en","codec":"subrip","label":"English"},
            """.trimIndent(),
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            versionFields = """
                "audio_tracks": [
                  {"codec":"aac","language":"en","title":"Stereo"},
                  {"codec":"truehd","language":"en","title":"Atmos"}
                ],
                "subtitle_tracks": [
                  {"index":12,"codec":"subrip","language":"en","title":"English","external":false},
                  {"index":0,"codec":"srt","language":"fr","title":"French","external":true}
                ]
            """.trimIndent(),
            userItemStatePort = localState,
            audioLanguage = "eng",
            onAllocation = { allocation = it },
        )

        assertEquals(1, allocation?.audioTrackIndex)
        assertEquals(1, allocation?.subtitleTrackIndex)
    }

    @Test
    fun audioLanguageSettingIsResolvedBeforeTheInitialV3Allocation() = runTest(dispatcher) {
        var allocation: MobileVideoSessionAllocation? = null

        start(
            effective = "",
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            versionFields = """
                "audio_tracks": [
                  {"codec":"aac","language":"eng","title":"English"},
                  {"codec":"truehd","language":"ja-JP","title":"Japanese","default":true}
                ]
            """.trimIndent(),
            audioLanguage = "jpn",
            onAllocation = { allocation = it },
        )

        assertEquals(1, allocation?.audioTrackIndex)
    }

    @Test
    fun theServersSeriesAudioChoiceOutranksPerFileMemoryButNotAPick() {
        val tracks = listOf(
            AudioTrack(codec = "aac", language = "eng", title = "English"),
            AudioTrack(codec = "aac", language = "eng", title = "Commentary"),
            AudioTrack(codec = "aac", language = "jpn", title = "Japanese"),
        )
        // An older pick on this device; the series choice (Japanese) has
        // since been made here or on another device.
        val persisted = LocalTrackSelection(audioFingerprint = audioTrackFingerprint(tracks[1]), subtitleFingerprint = null)
        fun select(explicit: Int?, server: Int?) = resolveMobileInitialTrackSelection(
            explicitAudioTrackIndex = explicit,
            explicitSubtitleTrackIndex = null,
            audioTracks = tracks,
            subtitleTracks = emptyList(),
            persisted = persisted,
            preferredAudioLanguage = "eng",
            capabilities = ClientCodecCapabilities(codecsAudio = listOf("aac")),
            serverAudioTrackIndex = server,
        ).audioTrackIndex

        assertEquals(2, select(explicit = null, server = 2))
        assertEquals(0, select(explicit = 0, server = 2))
        // No server answer: the per-file memory, as before.
        assertEquals(1, select(explicit = null, server = null))
    }

    @Test
    fun serverSelectedSubtitleIndexIsRetainedForSessionRenewal() = runTest(dispatcher) {
        var adoptedParams: StartParams? = null

        start(
            effective = "",
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            readyStart = allocatedReady("subtitle-session", selectedSubtitleIndex = 4),
            onAdoption = { adoptedParams = it },
        )

        assertEquals(4, adoptedParams?.subtitleTrackIndex)
    }

    @Test
    fun mobileDataStartsAtTheCellularPair() = runTest(dispatcher) {
        var allocation: MobileVideoSessionAllocation? = null

        start(
            effective = "",
            profile = Profile(id = PROFILE_ID, name = "Profile"),
            network = PlaybackNetworkSnapshot(connected = true, metered = true, transport = "cellular", cellular = true),
            onAllocation = { allocation = it },
        )

        // The store's cellular defaults: Auto, up to 10 Mbps.
        assertEquals("auto", allocation?.qualityPreference)
        assertEquals(10_000, allocation?.maxBitrateKbps)
    }

    private suspend fun TestScope.start(
        effective: String,
        profile: Profile,
        versionFields: String = "",
        audioLanguage: String = "",
        userItemStatePort: UserItemStatePort = NoOpUserItemStatePort,
        onAllocation: (MobileVideoSessionAllocation) -> Unit = {},
        readyStart: VideoSessionStartV3.Ready = allocatedReady("subtitle-session"),
        onAdoption: (StartParams) -> Unit = {},
        network: PlaybackNetworkSnapshot = PlaybackNetworkSnapshot(),
        channel: org.siloserver.silo.common.player.video.ChannelPlaybackContext? = null,
        resumePositionOverride: Double? = null,
        recoveryStartParams: StartParams? = null,
    ): VideoPlaybackStartResult.Ready {
        val client = catalogClient(effective, versionFields)
        val tokenManager = FakeTokenManager()
        val profileRepository = FakeProfileRepository(client, tokenManager, profile)
        val manager = RecordingPlaybackSessionManager(client, tokenManager)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val starter = MobileVideoPlaybackStarter(
            catalogRepository = CatalogRepository(CatalogApi(client, watchDetail = org.siloserver.silo.network.apiv2.WatchDetailV2Api(client, tokenManager, ApiV2Gate.Unrestricted))),
            playbackSessionManager = manager,
            profileRepository = profileRepository,
            capabilityDetector = PlaybackCapabilityDetector(
                context,
                AudioCapabilityManager(context),
                LibassBridge(false),
                SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
            ),
            playerSettingsStore = FakePlayerSettingsStore(audioLanguage),
            sessionLifecycle = PlaybackSessionLifecycle(
                manager,
                HealthApi(client),
                PersonalDataRepository(PersonalDataApi(client)),
                backgroundScope,
            ),
            reachabilityMonitor = ServerReachabilityMonitor(org.siloserver.silo.network.apiv2.ApiV2Probe(client)::probeFresh, backgroundScope, { null }),
            userItemStatePort = userItemStatePort,
            sessionAllocator = {
                assertEquals(tokenManager.metadataOwner, it.expectedMetadataOwner)
                onAllocation(it)
                ApiResult.Success(readyStart)
            },
            sessionAdopter = { params, _ -> onAdoption(params) },
            networkEvidenceProvider = { network },
        )

        val result = starter.start(
            VideoPlaybackStartRequest(
                contentId = "starter",
                preferredFileId = 41,
                roomId = null,
                resumePositionOverride = resumePositionOverride,
                recoveryStartParams = recoveryStartParams,
                channel = channel,
            ),
        )
        assertTrue(result is VideoPlaybackStartResult.Ready, "expected a ready start, got $result")
        return result
    }

    private fun catalogClient(effective: String, versionFields: String): HttpClient {
        val extraVersionFields = versionFields
            .trim()
            .takeIf(String::isNotEmpty)
            ?.let { ",\n$it" }
            .orEmpty()
        return HttpClient(
            MockEngine { request ->
                if (request.url.encodedPath == "/api/v2/watch/starter") {
                    respond(
                        content = """
                            {
                              "content_id": "starter",
                              "type": "movie",
                              "title": "Starter",
                              $effective
                              "versions": [
                                {
                                  "file_id": "41",
                                  "container": "mkv",
                                  "duration_seconds": 120.0
                                  $extraVersionFields
                                }
                              ]
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                } else {
                    respond(
                        content = """{"error":"not_found","message":"not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = JSON_HEADERS,
                    )
                }
            },
        ) {
            install(ContentNegotiation) { json(SiloJson) }
        }
    }
}

private class DeferredNonCooperativeStarter : VideoPlaybackStarter {
    private data class Pending(
        val request: VideoPlaybackStartRequest,
        val continuation: Continuation<VideoPlaybackStartResult>,
        var completed: Boolean = false,
    )

    private val pending = mutableListOf<Pending>()

    /** Replayable so a request that lands before the wait begins is still seen. */
    private val requestCount = MutableStateFlow(0)
    val startedRequestCount: Int get() = requestCount.value

    override suspend fun start(request: VideoPlaybackStartRequest): VideoPlaybackStartResult =
        suspendCoroutine { continuation ->
            requestCount.value = synchronized(pending) {
                pending += Pending(request, continuation)
                pending.size
            }
        }

    fun request(index: Int): VideoPlaybackStartRequest =
        synchronized(pending) { pending[index].request }

    fun complete(index: Int, result: VideoPlaybackStartResult) {
        val continuation = synchronized(pending) {
            pending[index].also {
                check(!it.completed) { "Request $index already completed" }
                it.completed = true
            }.continuation
        }
        continuation.resume(result)
    }

    suspend fun awaitRequestCount(count: Int) {
        awaitRealTime { requestCount.first { it >= count } }
    }
}

private class RecordingPlaybackSessionManager(
    client: HttpClient,
    tokenManager: TokenManager,
) : PlaybackSessionManager(
    PlaybackRepository(testSequencedPlayback(client, tokenManager)),
    tokenManager,
) {
    var sequenced = false
    var progressResult: ApiResult<Unit> = ApiResult.Success(Unit)
    var stopResult: ApiResult<Unit> = ApiResult.Success(Unit)
    /** The position each stop carried, by session. */
    val finalPositions = mutableMapOf<String, Double?>()
    /** Holds every stop until completed, to model a slow stop request. */
    var stopGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    override fun isSequenced(sessionId: String): Boolean = sequenced

    override suspend fun reportProgress(
        sessionId: String,
        position: Double,
        isPaused: Boolean,
    ): ApiResult<Unit> = progressResult

    private val stopped = mutableListOf<String>()
    private val stopActiveContexts = mutableListOf<Boolean>()
    private val stoppedSignal = MutableStateFlow<Set<String>>(emptySet())

    val stoppedSessions: List<String>
        get() = synchronized(stopped) { stopped.toList() }

    val stopContextsActive: List<Boolean>
        get() = synchronized(stopActiveContexts) { stopActiveContexts.toList() }

    override suspend fun stopSession(
        sessionId: String,
        finalPosition: Double?,
        finalIsPaused: Boolean?,
    ): ApiResult<Unit> {
        val contextActive = currentCoroutineContext().isActive
        synchronized(stopped) {
            stopped += sessionId
            stopActiveContexts += contextActive
            finalPositions[sessionId] = finalPosition
        }
        stoppedSignal.update { it + sessionId }
        stopGate?.await()
        return stopResult
    }

    suspend fun awaitStopped(sessionId: String) {
        awaitRealTime { stoppedSignal.first { sessionId in it } }
    }

    /** Answers a seek that needs another stream. */
    var reanchorResult: ApiResult<VideoSessionStartV3>? = null

    override suspend fun reanchorActiveVideoSession(
        positionSeconds: Double,
        diagnostics: Map<String, String>,
        isCurrent: () -> Boolean,
    ): ApiResult<VideoSessionStartV3> =
        reanchorResult ?: super.reanchorActiveVideoSession(positionSeconds, diagnostics, isCurrent)
}

private class FakeProfileRepository(
    client: HttpClient,
    tokenManager: TokenManager,
    private val profile: Profile = Profile(id = PROFILE_ID, name = "Profile"),
) : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokenManager) {
    override suspend fun getActiveProfileId(): String = PROFILE_ID

    override suspend fun listProfiles(): ApiResult<List<Profile>> = ApiResult.Success(listOf(profile))
}

private class FakeTokenManager : TokenManager {
    var metadataOwner: org.siloserver.silo.network.AuthScopeSnapshot? = org.siloserver.silo.network.AuthScopeSnapshot(SERVER_ID, PROFILE_ID, "https://silo.test", null, identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
    var beforeSnapshot: suspend () -> Unit = {}
    override suspend fun snapshotCurrentScope(): org.siloserver.silo.network.AuthScopeSnapshot? {
        beforeSnapshot()
        return metadataOwner
    }
    override val sessionExpired = MutableSharedFlow<Unit>()
    override suspend fun getAccessToken(): String = "access-token"
    override suspend fun getRefreshToken(): String? = null
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) = Unit
    override suspend fun clearTokens() = Unit
    override suspend fun invalidateSession() = Unit
    override suspend fun getProfileId(): String = PROFILE_ID
    override suspend fun setProfileId(profileId: String?) = Unit
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) = Unit
    override suspend fun getServerUrl(): String = "https://silo.test"
    override suspend fun setServerUrl(url: String) = Unit
    override suspend fun getCurrentServerId(): String = SERVER_ID
    override suspend fun switchActiveServer(serverId: String?) = Unit
    override suspend fun signOutCurrentServer() = Unit
}

private class FakeServerRegistry : ServerRegistry {
    override val entries: StateFlow<List<ServerEntry>> = MutableStateFlow(emptyList())
    override val activeServerId: StateFlow<String?> = MutableStateFlow(SERVER_ID)
    override val activeEntry: StateFlow<ServerEntry?> = MutableStateFlow(null)
    override suspend fun addOrUpdate(url: String, fetchedName: String?): String = SERVER_ID
    override suspend fun rename(serverId: String, userOverrideName: String?) = Unit
    override suspend fun setFetchedName(serverId: String, fetchedName: String?) = Unit
    override suspend fun setProfileId(serverId: String, profileId: String?) = Unit
    override suspend fun remove(serverId: String) = Unit
    override suspend fun signOut(serverId: String) = Unit
    override suspend fun switchTo(serverId: String) = Unit
    override suspend fun touchActive() = Unit
}

private class FakePlayerSettingsStore(
    private val audioLanguage: String = "",
) : PlayerSettingsStore {
    override val introSkipModeFlow: Flow<IntroSkipMode> = flowOf(IntroSkipMode.ASK)
    override val bufferingQualityModeFlow: Flow<BufferingQualityMode> = flowOf(BufferingQualityMode.Default)
    override val autoSkipCreditsFlow: Flow<Boolean> = flowOf(false)
    override val autoPlayNextFlow: Flow<Boolean> = flowOf(true)
    override val themeMusicEnabledFlow: Flow<Boolean> = flowOf(false)
    override val themeMusicLoopFlow: Flow<Boolean> = flowOf(false)
    override val hdrEnabledFlow: Flow<Boolean> = flowOf(true)
    override val dvProfile7HDR10FallbackFlow: Flow<Boolean> = flowOf(true)
    override val dolbyVisionEnabledFlow: Flow<Boolean> = flowOf(true)
    override val matchContentFrameRateFlow: Flow<Boolean> = flowOf(false)
    override val pictureInPictureEnabledFlow: Flow<Boolean> = flowOf(true)
    override val forceHdrPassthroughFlow: Flow<Boolean> = flowOf(false)
    override val downloadsWifiOnlyFlow: Flow<Boolean> = flowOf(true)
    override val keepWatchedDownloadsFlow: Flow<Boolean> = flowOf(false)
    override val defaultDownloadQualityFlow: Flow<String> = flowOf("original")
    override val playbackSpeedFlow: Flow<Double> = flowOf(1.0)
    override val audioSyncMsFlow: Flow<Int> = flowOf(0)
    override val subtitleSyncMsFlow: Flow<Int> = flowOf(0)
    override val nextUpPromptSecondsFlow: Flow<Int> = flowOf(30)
    override val sleepTimerDefaultMinutesFlow: Flow<Int> = flowOf(30)
    override val resumeRewindSecondsFlow: Flow<Int> = flowOf(7)
    override val passOutThresholdFlow: Flow<Int> = flowOf(3)
    override val preferredQualityFlow: Flow<String> = flowOf("auto")
    override val maxBitrateKbpsFlow: Flow<Int?> = flowOf(null)
    override val audioLanguageFlow: Flow<String> = flowOf(audioLanguage)
    override val videoGravityFlow: Flow<String> = flowOf("fit")
    override val orientationModeFlow: Flow<String> = flowOf("auto")
    override val subtitleAppearanceFlow: Flow<SubtitleAppearance> = flowOf(SubtitleAppearance.DEFAULT)
    override val savedCustomSubtitleAppearanceFlow: Flow<SubtitleAppearance> =
        flowOf(SubtitleAppearance.DEFAULT)
    override val subtitleUsesDeviceOverrideFlow: Flow<Boolean> = flowOf(false)
    override val subtitleMatchesDeviceFlow: Flow<Boolean> = flowOf(false)
    override val showAudiobooksFlow: Flow<Boolean> = flowOf(false)
    override val effectiveSubtitleAppearanceFlow: Flow<SubtitleAppearance> =
        flowOf(SubtitleAppearance.DEFAULT)

    override suspend fun setIntroSkipMode(value: IntroSkipMode) = Unit
    override suspend fun setBufferingQualityMode(value: BufferingQualityMode) = Unit
    override suspend fun setAutoSkipCredits(value: Boolean) = Unit
    override suspend fun setAutoPlayNext(value: Boolean) = Unit
    override suspend fun setThemeMusicEnabled(value: Boolean) = Unit
    override suspend fun setThemeMusicLoop(value: Boolean) = Unit
    override suspend fun setHdrEnabled(value: Boolean) = Unit
    override suspend fun setDvProfile7HDR10Fallback(value: Boolean) = Unit
    override suspend fun setDolbyVisionEnabled(value: Boolean) = Unit
    override suspend fun setMatchContentFrameRate(value: Boolean) = Unit
    override suspend fun setPictureInPictureEnabled(value: Boolean) = Unit
    override suspend fun setForceHdrPassthrough(value: Boolean) = Unit
    override suspend fun setDownloadsWifiOnly(value: Boolean) = Unit
    override suspend fun setKeepWatchedDownloads(value: Boolean) = Unit
    override suspend fun setDefaultDownloadQuality(value: String) = Unit
    override suspend fun setPlaybackSpeed(value: Double) = Unit
    override suspend fun setAudioSyncMs(value: Int) = Unit
    override suspend fun setSubtitleSyncMs(value: Int) = Unit
    override suspend fun setNextUpPromptSeconds(value: Int) = Unit
    override suspend fun setSleepTimerDefaultMinutes(value: Int) = Unit
    override suspend fun setResumeRewindSeconds(value: Int) = Unit
    override suspend fun setPassOutThreshold(value: Int) = Unit
    override suspend fun setPreferredQuality(value: String) = Unit
    override suspend fun setAudioLanguage(value: String) = Unit
    override suspend fun setVideoGravity(value: String) = Unit
    override suspend fun setOrientationMode(value: String) = Unit
    override suspend fun setSubtitleAppearance(value: SubtitleAppearance) = Unit
    override suspend fun flushProjectedSubtitleAppearance() = Unit
    override suspend fun refreshFromServer() = Unit
    override suspend fun setSubtitleDeviceOverrideEnabled(enabled: Boolean) = Unit
    override suspend fun setSubtitleMatchesDevice(enabled: Boolean) = Unit
    override suspend fun setShowAudiobooks(enabled: Boolean) = Unit
    override suspend fun resetDeviceSetting(key: String) = Unit
    override suspend fun resetAllDeviceSettings() = true
    override suspend fun flushPendingDeviceSettings() = Unit
}

private fun allocatedReady(
    sessionId: String,
    selectedSubtitleIndex: Int? = null,
): VideoSessionStartV3.Ready {
    val selectedSubtitle = selectedSubtitleIndex?.let { index ->
        PlaybackTrackIdentityV3("file:41:subtitle:$index", index)
    }
    val plan = PlaybackPlanV3(
        planId = "plan-$sessionId",
        planAttemptKey = "v3:test:$sessionId",
        sessionId = sessionId,
        delivery = PlaybackDelivery.ORIGINAL_HTTP,
        stream = PlaybackStreamV3(
            url = "https://silo.test/stream/$sessionId",
            protocol = PlaybackStreamProtocol.HTTP_PROGRESSIVE,
            container = "mkv",
        ),
        decisionReason = "test",
        effectiveMediaFileId = 41,
        selectedTracks = SelectedPlaybackTracksV3(subtitle = selectedSubtitle),
    )
    return VideoSessionStartV3.Ready(
        session = PlaybackSessionResponse(
            sessionId = sessionId,
            userId = 1,
            profileId = PROFILE_ID,
            mediaFileId = 41,
            playMethod = PlayMethod.DIRECT,
            streamUrl = plan.stream.url,
        ),
        plan = plan,
        playbackAttemptId = "playback-attempt",
        planAttemptId = "plan-attempt",
        planAttemptKey = "plan-key",
        capabilities = ClientCodecCapabilities(),
        clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
    )
}

private fun noOpClient(): HttpClient =
    HttpClient(
        MockEngine {
            respond(
                content = """{"error":"not_found","message":"not found"}""",
                status = HttpStatusCode.NotFound,
                headers = JSON_HEADERS,
            )
        },
    ) {
        install(ContentNegotiation) { json(SiloJson) }
    }

private suspend fun PlayerViewModel.awaitState(
    predicate: (PlayerViewModel.PlayerUiState) -> Boolean,
) {
    awaitRealTime { uiState.first(predicate) }
}

/**
 * Runs [block] under a REAL, generous deadline.
 *
 * The deadline has to be real: this load path does unavoidable work on
 * `Dispatchers.IO` before it ever reaches the fake starter — the offline
 * preflight in `PlayerViewModel.tryLocalPlayback` and, beneath it,
 * `LegacyDownloadImporter` both hard-code that dispatcher — and virtual time
 * cannot advance a real thread. A purely virtual timeout raced straight past
 * that work and failed every test in this class.
 *
 * What must NOT come back is polling. Waiters here suspend on a signal, so a
 * result that arrives before the wait begins is still seen, and a waiter can no
 * longer give up on work that simply had not been dispatched yet.
 */
private suspend fun <T> awaitRealTime(block: suspend () -> T): T =
    withContext(Dispatchers.Default) {
        // The deadline exists to turn a hang into a failure, not to police
        // latency — a passing test signals in milliseconds and never waits.
        // Five seconds was tight enough that a full-suite run, with dozens of
        // Robolectric classes competing for the same JVM, could blow it while
        // the work was merely slow. That looked exactly like the race this
        // helper was written to remove, which is worse than useless.
        withTimeout(30_000) { block() }
    }

private const val SERVER_ID = "server"
private const val PROFILE_ID = "profile"
private val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MobileStartupMetadataOwnerTest {
    @Test fun missingAndLateMetadataAuthorityCannotAllocate() = runTest {
        for (stage in listOf("missing", "metadata")) runScenario(stage)
    }
    @Test fun injectedAllocatorRetainsOwnerAndLateAdoptionCannotPublish() = runTest {
        for (stage in listOf("allocation", "adoption")) runScenario(stage)
    }
    private suspend fun TestScope.runScenario(stage: String) {
        val tokens = FakeTokenManager()
        val original = tokens.metadataOwner
        if (stage == "missing") tokens.metadataOwner = null
        var reads = 0
        var allocations = 0
        var adoptions = 0
        val client = HttpClient(MockEngine { req ->
            assertEquals("/api/v2/watch/starter", req.url.encodedPath)
            reads++
            if (stage == "metadata") tokens.metadataOwner = original!!.copy(profileToken = "replacement")
            respond("""{"content_id":"starter","type":"movie","title":"Starter","versions":[{"file_id":"41","duration_seconds":120}]}""", HttpStatusCode.OK, JSON_HEADERS)
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val manager = RecordingPlaybackSessionManager(client, tokens)
            val context = ApplicationProvider.getApplicationContext<Application>()
            val starter = MobileVideoPlaybackStarter(
                CatalogRepository(CatalogApi(client, watchDetail = org.siloserver.silo.network.apiv2.WatchDetailV2Api(client, tokens, ApiV2Gate.Unrestricted))),
                manager, FakeProfileRepository(client, tokens),
                PlaybackCapabilityDetector(context, AudioCapabilityManager(context), LibassBridge(false), SiloClientBuildIdentity(buildNumber = "5", channel = "release")),
                FakePlayerSettingsStore(),
                PlaybackSessionLifecycle(manager, HealthApi(client), PersonalDataRepository(PersonalDataApi(client)), backgroundScope),
                ServerReachabilityMonitor(org.siloserver.silo.network.apiv2.ApiV2Probe(client)::probeFresh, backgroundScope, { null }),
                sessionAllocator = {
                    allocations++
                    assertEquals(original, it.expectedMetadataOwner)
                    if (stage == "allocation") tokens.metadataOwner = original!!.copy(identityGeneration = 3)
                    ApiResult.Success(allocatedReady("owner-session"))
                },
                sessionAdopter = { _, _ ->
                    adoptions++
                    if (stage == "adoption") tokens.metadataOwner = original!!.copy(credentialEpoch = 2)
                },
            )
            val failed = starter.start(VideoPlaybackStartRequest(contentId = "starter", preferredFileId = 41, roomId = null, resumePositionOverride = null)) as VideoPlaybackStartResult.Error
            assertTrue(MobilePlayerStartErrors.concernsViewer(failed.message), failed.message)
            assertEquals(if (stage == "missing") 0 else 1, reads)
            assertEquals(if (stage in listOf("missing", "metadata")) 0 else 1, allocations)
            assertEquals(if (stage == "adoption") 1 else 0, adoptions)
            assertEquals(if (allocations == 0) emptyList() else listOf("owner-session"), manager.stoppedSessions)
        } finally { client.close() }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MobileStartupAdoptedOwnerCleanupTest {
    @Test fun finalOwnerRejectionRetiresActualLifecycle() = runTest { scenario(false, false) }
    @Test fun finalSnapshotCancellationProtectsNewerLifecycle() = runTest { scenario(true, true) }

    private suspend fun TestScope.scenario(cancel: Boolean, replace: Boolean) {
        val tokens = FakeTokenManager()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine { req ->
            // No fabricated final progress, recovery probe or extra cleanup transport.
            assertEquals("/api/v2/watch/starter", req.url.encodedPath)
            respond("""{"content_id":"starter","type":"movie","title":"Starter","versions":[{"file_id":"41","duration_seconds":120}]}""", HttpStatusCode.OK, JSON_HEADERS)
        }) { install(ContentNegotiation) { json(SiloJson) } }
        try {
            val manager = RecordingPlaybackSessionManager(client, tokens)
            val lifecycle = PlaybackSessionLifecycle(manager, HealthApi(client), PersonalDataRepository(PersonalDataApi(client)), backgroundScope)
            var held = false
            tokens.beforeSnapshot = {
                if (!held && lifecycle.ownsSession("rejected")) {
                    held = true
                    entered.complete(Unit)
                    release.await()
                }
            }
            val context = ApplicationProvider.getApplicationContext<Application>()
            val starter = MobileVideoPlaybackStarter(
                CatalogRepository(CatalogApi(client, watchDetail = org.siloserver.silo.network.apiv2.WatchDetailV2Api(client, tokens, ApiV2Gate.Unrestricted))),
                manager, FakeProfileRepository(client, tokens),
                PlaybackCapabilityDetector(context, AudioCapabilityManager(context), LibassBridge(false), SiloClientBuildIdentity(buildNumber = "5", channel = "release")),
                FakePlayerSettingsStore(), lifecycle,
                ServerReachabilityMonitor(org.siloserver.silo.network.apiv2.ApiV2Probe(client)::probeFresh, backgroundScope, { null }),
                sessionAllocator = { ApiResult.Success(allocatedReady("rejected")) },
                // Deliberately use production lifecycle adoption, not sessionAdopter.
            )
            val start = async {
                starter.start(VideoPlaybackStartRequest(contentId = "starter", preferredFileId = 41, roomId = null, resumePositionOverride = null))
            }
            entered.await()
            assertTrue(lifecycle.state.value is org.siloserver.silo.common.player.SessionState.Active)
            if (replace) {
                lifecycle.adoptActiveSession(
                    StartParams(
                        contentId = "starter", fileId = 41, capabilities = ClientCodecCapabilities(),
                        clientPlaybackContext = ClientPlaybackContext(formFactor = "mobile", appVersion = "test"),
                    ),
                    allocatedReady("newer").session,
                )
            }
            tokens.metadataOwner = tokens.metadataOwner!!.copy(profileToken = "replacement")
            if (cancel) {
                start.cancel()
                start.join()
                assertTrue(start.isCancelled)
            } else {
                release.complete(Unit)
                assertTrue(start.await() is VideoPlaybackStartResult.Error)
            }
            assertEquals(listOf("rejected"), manager.stoppedSessions)
            assertTrue(manager.stopContextsActive.all { it })
            if (replace) {
                assertTrue(lifecycle.ownsSession("newer"))
                assertTrue(lifecycle.state.value is org.siloserver.silo.common.player.SessionState.Active)
            } else {
                assertEquals(org.siloserver.silo.common.player.SessionState.Idle, lifecycle.state.value)
                assertFalse(lifecycle.ownsSession("rejected"))
            }
        } finally { client.close() }
    }
}

private fun testSequencedPlayback(client: HttpClient, tokens: TokenManager): org.siloserver.silo.repository.SequencedPlayback {
    val journal = object : org.siloserver.silo.repository.PlaybackJournalStore {
        var entries = emptyList<org.siloserver.silo.repository.PlaybackJournalEntry>()
        override suspend fun read() = entries
        override suspend fun write(entries: List<org.siloserver.silo.repository.PlaybackJournalEntry>) { this.entries = entries }
    }
    val authorities = object : org.siloserver.silo.network.DurableLoginAuthorityProvider {
        override suspend fun snapshotDurableLoginAuthority(): org.siloserver.silo.network.DurableLoginAuthority? = null
    }
    return org.siloserver.silo.repository.SequencedPlayback(
        org.siloserver.silo.network.apiv2.PlaybackV2Api(client, ApiV2Gate.Unrestricted), tokens, authorities, journal) { "stop" }
}
