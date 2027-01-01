package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import android.content.ComponentName
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.common.di.playerInfraModule
import org.siloserver.silo.common.di.playerModule
import org.siloserver.silo.common.di.watchPartyModule
import org.siloserver.silo.di.sharedModules
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.diagnostics.diagnosticsModule
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.ChannelDisplayMode
import org.siloserver.silo.common.player.FinalPlaybackPosition
import org.siloserver.silo.common.player.FinalPlaybackPositionWriter
import org.siloserver.silo.domain.player.IntroAutoSkipController
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.player.SiloPlaybackService
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.video.ChannelPlaybackContext
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.common.player.video.VideoPlaybackStartRequest
import org.siloserver.silo.common.player.video.VideoPlaybackStartResult
import org.siloserver.silo.common.player.video.VideoPlaybackStarter
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultSubtitlesApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.SubtitlesRepository
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.repository.port.PlaybackWriteScope
import org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate
import org.siloserver.silo.repository.port.UserItemStatePort
import org.siloserver.silo.cast.SiloCastControlCommand
import org.siloserver.silo.tv.cast.TvSiloCastPlayer
import org.siloserver.silo.tv.di.androidTvModule
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore
import org.siloserver.silo.tv.ui.screens.livetv.TvChannelPlayerSlot
import org.siloserver.silo.tv.ui.screens.livetv.TvChannelPlayerStores
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [TvPlayerViewModel] playing a Live TV channel: what it asks the server to
 * start, what a stopped stream means, and that nothing it does reaches the
 * library. The view model is the real one; the server, the starter and the
 * library's stores are scripted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvChannelPlayerViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun channelAt(liveSeconds: Double = 2045.0) = ChannelPlaybackContext(fileId = 41) { liveSeconds }

    @Test
    fun aChannelStartAsksTheServerForOriginTvAndClientProgressAtTheChannelsPositionAndLeavesTheVersionFree() = runTest(dispatcher) {
        val rig = rig(backgroundScope, channelAt())
        try {
            rig.playing()

            val body = rig.startBodies.single()
            fun text(name: String) = body[name]?.toString()
            assertEquals("\"tv\"", text("origin"))
            assertEquals("\"client\"", text("progress_persistence"))
            assertNull(text("allow_alternate_versions"))
            assertEquals("\"41\"", text("file_id"))
            assertEquals(2045.0, text("start_position")?.toDouble())
            assertTrue(rig.viewModel.isChannelPlayback)
        } finally {
            rig.close()
        }
    }

    @Test
    fun realtimeMarkersNeverRestoreSkipIntroOnAChannel() = runTest(dispatcher) {
        val rig = rig(backgroundScope, channelAt())
        try {
            rig.playing()
            val intro = org.siloserver.silo.model.catalog.TimeRange(0.0, 30.0)
            rig.viewModel.applyMarkersUpdate(
                org.siloserver.silo.playback.PlaybackMarkersUpdate(intro, null, null, null, fileId = 41),
            )
            assertEquals(null, rig.viewModel.uiState.value.intro)
        } finally {
            rig.close()
        }
    }

    @Test
    fun aStreamThatEndsShortOfItsFileIsABrokenPlayAndOnlyTheFilesEndIsAnEnd() = runTest(dispatcher) {
        val rig = rig(backgroundScope, channelAt())
        try {
            rig.playing()
            val reports = mutableListOf<String>()
            backgroundScope.launch { rig.viewModel.channelEnded.collect { reports += "ended" } }
            backgroundScope.launch { rig.viewModel.channelBroke.collect { reports += "broke" } }
            runCurrent()

            // The stream closes at 20:00 of a 56-minute program.
            rig.showing(positionSeconds = 1200.0, durationSeconds = 3360.0)
            rig.viewModel.onApproachingEnd(videoEnded = true)
            runCurrent()
            assertEquals(listOf("broke"), reports)

            rig.showing(positionSeconds = 3358.0, durationSeconds = 3360.0)
            rig.viewModel.onApproachingEnd(videoEnded = true)
            runCurrent()
            assertEquals(listOf("broke", "ended"), reports)
        } finally {
            rig.close()
        }
    }

    /** Chapters, a remote and a phone that only knows the program all end up here. */
    @Test
    fun aChannelThatRoomsPlayTogetherOnlyGoesToLive() = runTest(dispatcher) {
        var together = true
        val rig = rig(backgroundScope, ChannelPlaybackContext(fileId = 41, maySeek = { !together }) { 2045.0 })
        try {
            rig.playing()
            rig.showing(positionSeconds = 1200.0, durationSeconds = 3360.0)
            rig.viewModel.seekImmediate(300.0)
            rig.viewModel.onSkipBy(-10.0)
            rig.viewModel.remoteSeek(300.0)
            assertEquals(1200.0, rig.viewModel.uiState.value.position)
            rig.viewModel.goToLive()
            assertEquals(2045.0, rig.viewModel.uiState.value.position)
            together = false
            rig.viewModel.seekImmediate(300.0)
            assertEquals(300.0, rig.viewModel.uiState.value.position)
        } finally {
            rig.close()
        }
    }

    /** A phone that knows only the program would pause this TV alone. */
    @Test
    fun aPhoneThatKnowsOnlyTheProgramControlsAllRoomsAndRewindsNone() {
        var together = true
        val pressed = mutableListOf<Boolean>()
        val here = mutableListOf<String>()
        val player = object : TvSiloCastPlayer {
            override fun handle(command: SiloCastControlCommand) = here.add(command.name)
            override fun state() = null
        }
        val channel = TvChannelPlayback(
            context = ChannelPlaybackContext(fileId = 41, maySeek = { !together }) { 2045.0 },
            display = ChannelDisplayMode(null), onEnded = {}, onStartFailed = { _, _, _ -> }, onPlayback = { _, _ -> }, onPictureMoves = {}, onTransport = {},
            onSystemPress = { playing -> together.also { if (it) pressed += playing } }, onSystemSeek = {}, onRemote = {},
        )
        val program = TvChannelProgram(player, channel, isPaused = { true })
        val seek = SiloCastControlCommand.seek(300.0)
        assertTrue(listOf(SiloCastControlCommand.play(), SiloCastControlCommand.pause(), SiloCastControlCommand.playPause()).all(program::handle))
        assertEquals(listOf(true, false, true), pressed)
        assertFalse(program.handle(seek), "the phone hears that nothing came of it")
        assertEquals(emptyList(), here)
        together = false
        assertTrue(program.handle(SiloCastControlCommand.pause()) && program.handle(seek))
        assertEquals(listOf(SiloCastControlCommand.Pause, SiloCastControlCommand.Seek), here)
    }

    @Test
    fun aRefusalTheServerMarksRetryableIsTriedAgainAndAnyOtherRefusalIsNot() = runTest(dispatcher) {
        suspend fun transientAfter(result: (VideoPlaybackStartRequest) -> VideoPlaybackStartResult): Boolean {
            val rig = rig(backgroundScope, channelAt(), result)
            try {
                rig.viewModel.awaitState { it.error != null && !it.isLoading }
                assertTrue(rig.startBodies.isEmpty())
                return rig.viewModel.channelFailureTransient
            } finally {
                rig.close()
            }
        }

        // The library's storage is away: the same start is worth another try.
        assertTrue(
            transientAfter {
                VideoPlaybackStartResult.Error(it.contentId, "away", terminalReason = "source_unavailable")
            },
        )
        // A 503 from the start request itself is not a refusal at all.
        assertTrue(transientAfter { VideoPlaybackStartResult.Error(it.contentId, "503") })
        // The file is gone, or the profile may not play it: only the next program can.
        assertFalse(
            transientAfter {
                VideoPlaybackStartResult.Error(it.contentId, "gone", terminalReason = "source_unavailable", retryable = false)
            },
        )
    }

    @Test
    fun aChannelPlayWritesNoTrackPickAndNoResumePointWhereALibraryPlayWritesBoth() = runTest(dispatcher) {
        val returns = org.siloserver.silo.tv.ui.screens.detail.TvDetailTrackSelectionSession

        suspend fun writesFrom(channel: ChannelPlaybackContext?): Triple<Int, Int, Boolean> {
            val rig = rig(backgroundScope, channel)
            rig.playing()
            rig.showing(positionSeconds = 600.0, durationSeconds = 3360.0)

            // An audio pick that took on the player: the point where a
            // library play remembers it for the file.
            rig.viewModel.callPrivate("persistDesiredAudio", 1)
            advanceUntilIdle()
            // Leaving, and the screen going away.
            rig.viewModel.onExit()
            rig.close()
            advanceUntilIdle()
            // What the title's page would show on return: where it was left.
            return Triple(rig.trackWrites.size, rig.positions.size, returns.consumePlaybackReturn(rig.identityGeneration, "movie") != null)
        }

        val (libraryTracks, libraryPositions, libraryReturn) = writesFrom(null)
        assertTrue(libraryTracks > 0, "a library play remembers the audio pick")
        assertTrue(libraryPositions > 0, "a library play writes where it stopped")
        assertTrue(libraryReturn, "a library play tells the title's page where it was left")

        assertEquals(Triple(0, 0, false), writesFrom(channelAt()))
    }

    /** The subtitles settle first, and a phone's login that the channel played under must outlast the stop after that. */
    @Test
    fun aClosedPlayersStopCanBeWaitedForBeforeItIsAskedFor() = runTest(dispatcher) {
        val rig = rig(backgroundScope, channelAt())
        rig.playing()
        rig.store.clear()
        assertFalse("stop session-1" in rig.requests)
        rig.lifecycle.awaitStops()
        assertTrue("stop session-1" in rig.requests)
        rig.close()
    }

    /**
     * The channel goes on to its next program. The order of the two players decides here, so this runs on the
     * real main thread, where a view model starts loading the moment it is made.
     */
    @Test
    fun theNextProgramStartsAtTheFirstTry() {
        Dispatchers.resetMain()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val rig = rig(scope, channelAt())
        rig.viewModel.viewModelScope.cancel() // The rig's own player stays out of it.
        val stores = TvChannelPlayerStores()
        val players = mutableListOf<TvPlayerViewModel>()
        var program by mutableStateOf<String?>("first")
        val app = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            app.get().setContentView(
                ComposeView(app.get()).apply {
                    setContent {
                        TvChannelPlayerSlot(stores, program, waiting = {}) { owner ->
                            viewModel(owner) { rig.newPlayer().also { players += it } }
                        }
                    }
                },
            )
            rest { players.singleOrNull()?.uiState?.value?.sessionId != null }

            rig.requests.clear()
            program = "second"
            rest { players.size == 2 && players.last().uiState.value.run { sessionId != null || error != null } }

            val next = players.last().uiState.value
            assertEquals(null, next.error)
            assertEquals("session-2", next.sessionId)
            assertEquals(listOf("stop session-1", "start session-2"), rig.requests)

            // Nothing is on for a while: the player goes, and the next program finds the way free.
            rig.requests.clear()
            program = null
            rest { rig.requests.isNotEmpty() }
            program = "third"
            rest { players.size == 3 && players.last().uiState.value.run { sessionId != null || error != null } }
            assertEquals(null, players.last().uiState.value.error)
            assertEquals(listOf("stop session-2", "start session-3"), rig.requests)
        } finally {
            stores.release()
            app.pause().stop().destroy()
            rig.close()
            scope.cancel()
        }
    }

    /**
     * The next program's start fails while the viewer is in the guide around the picture. The channel says so in
     * its own panel, so nothing of the player's may take the remote from where it was.
     */
    @Test
    fun aFailedStartLeavesTheRemoteWhereItWas() {
        Dispatchers.resetMain()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val rig = rig(scope, channelAt()) { VideoPlaybackStartResult.Error(it.contentId, "503") }
        val context = ApplicationProvider.getApplicationContext<Application>()
        startKoin {
            androidContext(context)
            // The app's own modules. The device's key store, which the tokens are kept with, is not there in a test.
            modules(sharedModules() + playerModule + playerInfraModule + watchPartyModule + androidTvModule + diagnosticsModule + module { single { context.getSharedPreferences("test", 0) } })
        }
        shadowOf(context).declareComponentUnbindable(ComponentName(context, SiloPlaybackService::class.java))
        val app = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val guide = FocusRequester()
        var guideHasFocus = false
        var failures = 0
        try {
            app.get().setContentView(
                ComposeView(app.get()).apply {
                    setContent {
                        Box(Modifier.size(40.dp).focusRequester(guide).onFocusChanged { guideHasFocus = it.isFocused }.focusable())
                        LaunchedEffect(Unit) { guide.requestFocus() }
                        TvPlayerScreen(
                            contentId = "movie",
                            onExit = {},
                            onReturnToWatchPartyLobby = {},
                            channel = TvChannelPlayback(
                                context = channelAt(), display = ChannelDisplayMode(null), onEnded = {},
                                onStartFailed = { _, _, _ -> failures++ }, onPlayback = { _, _ -> }, onPictureMoves = {}, onTransport = {},
                                onSystemPress = { false }, onSystemSeek = {},
                                onRemote = {},
                            ),
                            viewModel = rig.viewModel,
                        )
                    }
                },
            )
            rest { failures > 0 }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(guideHasFocus)
        } finally {
            app.pause().stop().destroy()
            // The last frame the page asked for. Left behind, it would keep Compose waiting in the next test.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            rig.close()
            scope.cancel()
            stopKoin()
        }
    }

    /** Lets the main thread and the scripted server work until [done], within a real deadline. */
    private fun rest(done: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!done()) {
            check(System.nanoTime() < deadline) { "nothing came of it" }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
    }

    // ---- The rig -----------------------------------------------------------------

    private class Rig(
        val viewModel: TvPlayerViewModel,
        /** Every body sent to `POST /api/v2/playback/start`. */
        val startBodies: List<kotlinx.serialization.json.JsonObject>,
        val trackWrites: List<String>,
        val positions: List<FinalPlaybackPosition>,
        val store: ViewModelStore,
        private val client: HttpClient,
        /** Another player over the same server, session manager and lifecycle. */
        val newPlayer: () -> TvPlayerViewModel,
        /** The starts and stops the server saw. */
        val requests: MutableList<String>,
        val identityGeneration: Long,
        val lifecycle: PlaybackSessionLifecycle,
    ) {
        /** The start answered and the player has its stream. */
        suspend fun playing() = viewModel.awaitState { it.sessionId == "session-1" && !it.isLoading && it.error == null }

        /** The first frame is on screen and the player is at [positionSeconds]. */
        fun showing(positionSeconds: Double, durationSeconds: Double) {
            viewModel.mutableUiState().update {
                it.copy(startedContentId = it.contentId, position = positionSeconds, duration = durationSeconds)
            }
        }

        fun close() {
            store.clear()
            client.close()
        }
    }

    /**
     * The real view model over the real starter, session manager and
     * lifecycle, with a scripted server behind them. [refusal] replaces the
     * starter for the starts the scripted server cannot refuse.
     */
    private fun rig(
        scope: CoroutineScope,
        channel: ChannelPlaybackContext?,
        refusal: ((VideoPlaybackStartRequest) -> VideoPlaybackStartResult)? = null,
    ): Rig {
        val startBodies = mutableListOf<kotlinx.serialization.json.JsonObject>()
        val requests = CopyOnWriteArrayList<String>()
        val client = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                suspend fun sent() = SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                var status = HttpStatusCode.OK
                val body: String = when {
                    path == "/api/v2/playback/capabilities" ->
                        """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],"deliveries":["original_http"]}"""
                    path == "/api/v2/account/me" -> """{"id":"account-1","username":"test","email":"","role":"user"}"""
                    path == "/api/v2/watch/movie" ->
                        """{"content_id":"movie","type":"movie","title":"Title","versions":[{"file_id":"41","duration_seconds":3360}]}"""
                    path == "/api/v2/playback/start" -> {
                        val started = sent()
                        val session = synchronized(startBodies) { startBodies += started; "session-${startBodies.size}" }
                        requests += "start $session"
                        status = HttpStatusCode.Created
                        """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1","sequenced_progress_v1"],"outcome":"playable","session_id":"$session","playback_plan":{"plan_id":"plan","plan_attempt_key":"key","session_id":"$session","delivery":"original_http","stream":{"url":"https://silo.test/stream/$session","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"41","effective_media_file_id":"41"}}"""
                    }
                    path == "/api/v2/playback/route-events" -> {
                        status = HttpStatusCode.Accepted
                        """{"event_id":${sent()["event_id"]},"outcome":"accepted"}"""
                    }
                    request.method == io.ktor.http.HttpMethod.Delete && path.startsWith("/api/v2/playback/session-") -> {
                        requests += "stop ${path.substringAfterLast('/')}"
                        """{"stop_id":${sent()["stop_id"]},"outcome":"stopped"}"""
                    }
                    else -> {
                        status = HttpStatusCode.NotFound
                        """{"error":"not_found","message":"not found"}"""
                    }
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) { install(ContentNegotiation) { json(SiloJson) } }
        val tokens = RigTokenManager()
        val manager = PlaybackSessionManager(
            PlaybackRepository(
                org.siloserver.silo.repository.SequencedPlayback(
                    org.siloserver.silo.network.apiv2.PlaybackV2Api(client, ApiV2Gate.Unrestricted),
                    tokens,
                    object : org.siloserver.silo.network.DurableLoginAuthorityProvider {
                        override suspend fun snapshotDurableLoginAuthority() =
                            org.siloserver.silo.network.DurableLoginAuthority("login-1", tokens.owner)
                    },
                    object : org.siloserver.silo.repository.PlaybackJournalStore {
                        var entries = emptyList<org.siloserver.silo.repository.PlaybackJournalEntry>()
                        override suspend fun read() = entries
                        override suspend fun write(entries: List<org.siloserver.silo.repository.PlaybackJournalEntry>) {
                            this.entries = entries
                        }
                    },
                ) { java.util.UUID.randomUUID().toString() },
            ),
            tokens,
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val personal = PersonalDataRepository(PersonalDataApi(client))
        val lifecycle = PlaybackSessionLifecycle(manager, HealthApi(client), personal, scope)
        val capabilities = PlaybackCapabilityDetector(
            context,
            AudioCapabilityManager(context),
            LibassBridge(false),
            SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
        )
        val settings = FakePlayerSettingsStore()
        val reachability = ServerReachabilityMonitor(
            org.siloserver.silo.network.apiv2.ApiV2Probe(client)::probeFresh,
            scope,
            { null },
        )
        val catalog = CatalogRepository(
            CatalogApi(client, watchDetail = org.siloserver.silo.network.apiv2.WatchDetailV2Api(client, tokens, ApiV2Gate.Unrestricted)),
        )
        val profiles = object : org.siloserver.silo.repository.ProfileRepository(
            org.siloserver.silo.network.api.ProfileApi(client, ApiV2Gate.Unrestricted),
            tokens,
        ) {
            override suspend fun getActiveProfileId() = "profile"
            override suspend fun listProfiles(): ApiResult<List<org.siloserver.silo.model.profile.Profile>> =
                ApiResult.Success(listOf(org.siloserver.silo.model.profile.Profile(id = "profile", name = "Profile")))
        }
        val starter: VideoPlaybackStarter = refusal?.let { VideoPlaybackStarter(it) }
            ?: TvVideoPlaybackStarter(catalog, manager, profiles, capabilities, settings, lifecycle, reachability, NoOpUserItemStatePort)
        val trackWrites = mutableListOf<String>()
        val positions = mutableListOf<FinalPlaybackPosition>()
        val library = object : UserItemStatePort by NoOpUserItemStatePort {
            override suspend fun recordTrackSelection(
                scope: PlaybackWriteScope,
                contentId: String,
                fileId: Int,
                audioUpdate: TrackSelectionFingerprintUpdate,
                subtitleUpdate: TrackSelectionFingerprintUpdate,
            ): Boolean {
                trackWrites += "$contentId:$fileId"
                return true
            }
        }
        val identities = org.siloserver.silo.network.DefaultIdentityTransitionBarrier()
        fun newPlayer() = TvPlayerViewModel(
            identityTransitions = identities,
            videoPlaybackCoordinator = VideoPlaybackSessionCoordinator(starter),
            playbackSessionManager = manager,
            playbackAnalytics = PlaybackAnalyticsListener(),
            capabilityDetector = capabilities,
            playerSettingsStore = settings,
            introAutoSkipController = IntroAutoSkipController(scope),
            segmentSkipController = IntroAutoSkipController(scope),
            sessionLifecycle = lifecycle,
            sleepTimer = SleepTimerController(scope),
            subtitlesRepository = SubtitlesRepository(
                DefaultSubtitlesApi(
                    org.siloserver.silo.network.apiv2.SubtitleReadsV2Api(client, tokens, ApiV2Gate.Unrestricted),
                    org.siloserver.silo.network.apiv2.SubtitleDownloadV2Api(client, tokens, ApiV2Gate.Unrestricted),
                    org.siloserver.silo.network.apiv2.SubtitleAiReadsV2Api(client, tokens, ApiV2Gate.Unrestricted),
                    org.siloserver.silo.network.apiv2.SubtitleAiCreateV2Api(client, tokens, ApiV2Gate.Unrestricted),
                ),
            ),
            userItemStatePort = library,
            finalPlaybackPositionWriter = FinalPlaybackPositionWriter(
                scope = scope,
                scopeProvider = { tokens.owner },
                write = { positions += it },
            ),
            catalogRepository = catalog,
            serverReachabilityMonitor = reachability,
            launchArgs = TvPlayerLaunchArgs(contentId = "movie", preferredFileId = 41, channel = channel),
        )
        val viewModel = newPlayer()
        val store = ViewModelStore().also { it.put("player", viewModel) }
        return Rig(viewModel, startBodies, trackWrites, positions, store, client, ::newPlayer, requests, identities.generation.value, lifecycle)
    }
}

private class RigTokenManager : TokenManager {
    val owner = AuthScopeSnapshot("server", "profile", "https://silo.test", null, identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1)
    override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = owner
    override val sessionExpired = MutableSharedFlow<Unit>()
    override suspend fun getAccessToken(): String = "access-token"
    override suspend fun getRefreshToken(): String? = null
    override suspend fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) = Unit
    override suspend fun clearTokens() = Unit
    override suspend fun invalidateSession() = Unit
    override suspend fun getProfileId(): String = "profile"
    override suspend fun setProfileId(profileId: String?) = Unit
    override suspend fun getProfileToken(): String? = null
    override suspend fun setProfileToken(token: String?) = Unit
    override suspend fun getServerUrl(): String = "https://silo.test"
    override suspend fun setServerUrl(url: String) = Unit
    override suspend fun getCurrentServerId(): String = "server"
    override suspend fun switchActiveServer(serverId: String?) = Unit
    override suspend fun signOutCurrentServer() = Unit
}

@Suppress("UNCHECKED_CAST")
private fun TvPlayerViewModel.mutableUiState(): MutableStateFlow<TvPlayerViewModel.UiState> =
    TvPlayerViewModel::class.java.getDeclaredField("_uiState")
        .apply { isAccessible = true }
        .get(this) as MutableStateFlow<TvPlayerViewModel.UiState>

private fun TvPlayerViewModel.callPrivate(name: String, vararg args: Any) {
    TvPlayerViewModel::class.java.declaredMethods.first { it.name == name }
        .apply { isAccessible = true }
        .invoke(this, *args)
}

/**
 * Waits under a real deadline: the load does work on other dispatchers before
 * it reaches the scripted starter, which virtual time cannot advance.
 */
private suspend fun TvPlayerViewModel.awaitState(predicate: (TvPlayerViewModel.UiState) -> Boolean) {
    withContext(Dispatchers.Default) { withTimeout(30_000) { uiState.first(predicate) } }
}
