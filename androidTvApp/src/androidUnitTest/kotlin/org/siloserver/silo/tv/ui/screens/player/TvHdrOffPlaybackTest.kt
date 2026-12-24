package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.view.Display
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.FinalPlaybackPositionWriter
import org.siloserver.silo.common.player.MediaCodecCapabilitiesProbe
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
import org.siloserver.silo.common.player.video.VideoPlaybackStartRequest
import org.siloserver.silo.common.player.video.VideoPlaybackStartResult
import org.siloserver.silo.domain.player.IntroAutoSkipController
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.DefaultSubtitlesApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.ApiV2Probe
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.SubtitleAiCreateV2Api
import org.siloserver.silo.network.apiv2.SubtitleAiReadsV2Api
import org.siloserver.silo.network.apiv2.SubtitleDownloadV2Api
import org.siloserver.silo.network.apiv2.SubtitleReadsV2Api
import org.siloserver.silo.network.apiv2.WatchDetailV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SequencedPlayback
import org.siloserver.silo.repository.SubtitlesRepository
import org.siloserver.silo.repository.port.NoOpUserItemStatePort
import org.siloserver.silo.tv.testing.FakePlayerSettingsStore

/** Playback with the HDR setting off, or being switched off, on a TV whose screen and decoder do HDR10. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class TvHdrOffPlaybackTest {
    private val dispatcher = StandardTestDispatcher()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        shadowOf(display).setDisplayHdrCapabilities(display.displayId, 1000f, 500f, 0f, Display.HdrCapabilities.HDR_TYPE_HDR10)
        ShadowMediaCodecList.reset()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName("c2.vendor.hevc.decoder")
                .setIsHardwareAccelerated(true).setIsSoftwareOnly(false)
                .setCapabilities(
                    MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160))
                        .setColorFormats(intArrayOf(CodecCapabilities.COLOR_FormatYUV420Flexible))
                        .setProfileLevels(
                            arrayOf(
                                CodecProfileLevel().apply {
                                    profile = CodecProfileLevel.HEVCProfileMain10HDR10
                                    level = CodecProfileLevel.HEVCMainTierLevel51
                                },
                            ),
                        ).build(),
                ).build(),
        )
        forgetProbedDecoders()
    }

    @AfterTest
    fun tearDown() {
        ShadowMediaCodecList.reset()
        forgetProbedDecoders()
        Dispatchers.resetMain()
    }

    @Test
    fun anHdrVersionPlaysWhenItIsTheOnlyOneTheDeviceCanPlay() = runTest(dispatcher) {
        val server = Server(transcodes = false)
        val result = startSdrVersion(server, versionChosen = false)
        assertEquals(listOf(false, true), server.hdrReported)
        assertIs<VideoPlaybackStartResult.Ready>(result)
        assertEquals(HDR_FILE, result.fileId)
    }

    @Test
    fun aPinnedSdrVersionIsNotAskedForInHdr() = runTest(dispatcher) {
        val server = Server(transcodes = false)
        val result = startSdrVersion(server, versionChosen = true)
        assertEquals(listOf(false), server.hdrReported)
        assertIs<VideoPlaybackStartResult.Error>(result)
        assertEquals("transcoding_disabled", result.terminalReason)
    }

    @Test
    fun aPausedVideoStaysPausedHoweverLongTheSwitchTakes() = runTest(dispatcher) {
        val server = Server(transcodes = true)
        withPlayer(server) { viewModel ->
            viewModel.onPlayPause()
            server.startTakesMs = 25_000
            viewModel.onSetHdrEnabled(false)
            awaitSession(viewModel, "session-2")
            assertEquals(listOf(true, false), server.hdrReported)
            assertTrue(viewModel.uiState.value.isPaused)
        }
    }

    @Test
    fun playPressedDuringTheSwitchWins() = runTest(dispatcher) {
        val server = Server(transcodes = true)
        withPlayer(server) { viewModel ->
            viewModel.onPlayPause()
            server.startTakesMs = 5_000
            viewModel.onSetHdrEnabled(false)
            server.starts.first { it == 2 }
            viewModel.onPlayPause()
            awaitSession(viewModel, "session-2")
            assertFalse(viewModel.uiState.value.isPaused)
        }
    }

    private suspend fun TestScope.startSdrVersion(server: Server, versionChosen: Boolean): VideoPlaybackStartResult =
        withPlayback(server, FakePlayerSettingsStore().apply { hdrEnabledFlow.value = false }) { playback ->
            playback.starter.start(
                VideoPlaybackStartRequest(
                    contentId = "item",
                    preferredFileId = SDR_FILE,
                    roomId = null,
                    resumePositionOverride = null,
                    versionChosen = versionChosen,
                ),
            )
        }

    /** Runs [block] with the HDR version playing in the real player model. */
    private suspend fun TestScope.withPlayer(server: Server, block: suspend (TvPlayerViewModel) -> Unit) {
        val settings = FakePlayerSettingsStore()
        withPlayback(server, settings) { playback ->
            val client = playback.client
            val tokens = playback.tokens
            val viewModel = TvPlayerViewModel(
                videoPlaybackCoordinator = VideoPlaybackSessionCoordinator(playback.starter),
                playbackSessionManager = playback.manager,
                playbackAnalytics = PlaybackAnalyticsListener(),
                capabilityDetector = playback.detector,
                playerSettingsStore = settings,
                introAutoSkipController = IntroAutoSkipController(backgroundScope),
                segmentSkipController = IntroAutoSkipController(backgroundScope),
                sessionLifecycle = playback.lifecycle,
                sleepTimer = SleepTimerController(backgroundScope),
                subtitlesRepository = SubtitlesRepository(
                    DefaultSubtitlesApi(
                        SubtitleReadsV2Api(client, tokens, ApiV2Gate.Unrestricted),
                        SubtitleDownloadV2Api(client, tokens, ApiV2Gate.Unrestricted),
                        SubtitleAiReadsV2Api(client, tokens, ApiV2Gate.Unrestricted),
                        SubtitleAiCreateV2Api(client, tokens, ApiV2Gate.Unrestricted),
                    ),
                ),
                userItemStatePort = NoOpUserItemStatePort,
                finalPlaybackPositionWriter = FinalPlaybackPositionWriter(backgroundScope, scopeProvider = { null }, write = {}),
                catalogRepository = playback.catalog,
                serverReachabilityMonitor = playback.reachability,
                launchArgs = TvPlayerLaunchArgs(contentId = "item", preferredFileId = HDR_FILE),
            )
            val store = ViewModelStore().also { it.put("player", viewModel) }
            try {
                awaitSession(viewModel, "session-1")
                assertFalse(viewModel.uiState.value.isPaused)
                block(viewModel)
            } finally {
                store.clear()
            }
        }
    }

    private suspend fun TestScope.awaitSession(viewModel: TvPlayerViewModel, sessionId: String) {
        val state = viewModel.uiState.first { it.error != null || it.sessionId == sessionId && !it.isLoading }
        assertEquals(sessionId, state.sessionId, state.error)
        // Whatever else reacts to the new session.
        runCurrent()
    }

    private class Playback(
        val client: HttpClient,
        val tokens: FakeTokenManager,
        val manager: PlaybackSessionManager,
        val lifecycle: PlaybackSessionLifecycle,
        val detector: PlaybackCapabilityDetector,
        val catalog: CatalogRepository,
        val reachability: ServerReachabilityMonitor,
        val starter: TvVideoPlaybackStarter,
    )

    private suspend fun <T> TestScope.withPlayback(
        server: Server,
        settings: FakePlayerSettingsStore,
        block: suspend (Playback) -> T,
    ): T {
        val client = server.client(dispatcher)
        try {
            val tokens = FakeTokenManager()
            val authorities = object : DurableLoginAuthorityProvider {
                override suspend fun snapshotDurableLoginAuthority() =
                    tokens.metadataOwner?.let { DurableLoginAuthority("login-1", it) }
            }
            val sequenced = SequencedPlayback(
                PlaybackV2Api(client, ApiV2Gate.Unrestricted), tokens, authorities, StartupPlaybackJournal(),
            ) { java.util.UUID.randomUUID().toString() }
            val manager = object : PlaybackSessionManager(PlaybackRepository(sequenced), tokens) {
                override suspend fun reportProgress(sessionId: String, position: Double, isPaused: Boolean) =
                    ApiResult.Success(Unit)
            }
            val profiles = object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokens) {
                override suspend fun getActiveProfileId() = "profile"
                override suspend fun listProfiles(): ApiResult<List<Profile>> =
                    ApiResult.Success(listOf(Profile(id = "profile", name = "Profile")))
            }
            val lifecycle = PlaybackSessionLifecycle(
                manager, HealthApi(client), PersonalDataRepository(PersonalDataApi(client)), backgroundScope,
            )
            val detector = PlaybackCapabilityDetector(
                context,
                AudioCapabilityManager(context),
                LibassBridge(false),
                SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
            )
            val catalog = CatalogRepository(CatalogApi(client, watchDetail = WatchDetailV2Api(client, tokens, ApiV2Gate.Unrestricted)))
            val reachability = ServerReachabilityMonitor(ApiV2Probe(client)::probeFresh, backgroundScope, { null })
            val starter = TvVideoPlaybackStarter(
                catalog, manager, profiles, detector, settings, lifecycle, reachability, NoOpUserItemStatePort,
            )
            return block(Playback(client, tokens, manager, lifecycle, detector, catalog, reachability, starter))
        } finally {
            client.close()
        }
    }

    /**
     * A server with an SDR and an HDR version of one title. The device can
     * play only the HDR one, and only when it reports HDR; anything else needs
     * a transcode.
     */
    private class Server(private val transcodes: Boolean) {
        /** The HDR claim of each start request. */
        val hdrReported = mutableListOf<Boolean>()
        val starts = MutableStateFlow(0)
        var startTakesMs = 0L

        fun client(testDispatcher: CoroutineDispatcher) = HttpClient(
            MockEngine(
                MockEngineConfig().apply {
                    dispatcher = testDispatcher
                    addHandler { request ->
                        val (status, content) = when (request.url.encodedPath) {
                            "/api/v2/playback/capabilities" -> HttpStatusCode.OK to
                                """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],"deliveries":["original_http"]}"""
                            "/api/v2/account/me" -> HttpStatusCode.OK to
                                """{"id":"account-1","username":"test","email":"","role":"user"}"""
                            "/api/v2/watch/item" -> HttpStatusCode.OK to
                                """{"content_id":"item","type":"movie","title":"Title","versions":[{"file_id":"$SDR_FILE","duration_seconds":120},{"file_id":"$HDR_FILE","duration_seconds":120,"hdr":true}]}"""
                            "/api/v2/playback/start" -> HttpStatusCode.Created to
                                answerStart(SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject)
                            else -> HttpStatusCode.NotFound to """{"error":"not_found","message":"not found"}"""
                        }
                        respond(content, status, headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                },
            ),
        ) { install(ContentNegotiation) { json(SiloJson) } }

        private suspend fun answerStart(request: JsonObject): String {
            val hdr = request.getValue("client_capabilities").jsonObject["hdr"]?.jsonPrimitive?.boolean == true
            hdrReported += hdr
            val session = "session-${++starts.value}"
            delay(startTakesMs)
            if (!hdr && !transcodes) {
                return """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1"],"outcome":"adaptation_unavailable","terminal":{"reason":"transcoding_disabled","message":"Transcoding is off.","retryable":false}}"""
            }
            return """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1","sequenced_progress_v1"],"outcome":"playable","session_id":"$session","playback_plan":{"plan_id":"plan-$session","plan_attempt_key":"key-$session","session_id":"$session","delivery":"original_http","stream":{"url":"https://silo.test/stream/$session","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"${request.getValue("file_id").jsonPrimitive.content}","effective_media_file_id":"$HDR_FILE"}}"""
        }
    }

    /** The probe reads the device's decoders once per process. */
    private fun forgetProbedDecoders() = MediaCodecCapabilitiesProbe::class.java.getDeclaredField("cached").run {
        isAccessible = true
        set(null, null)
    }

    private companion object {
        const val SDR_FILE = 41
        const val HDR_FILE = 42
    }
}
