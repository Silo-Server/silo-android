package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.jsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.network.ServerReachabilityMonitor
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.player.AudioCapabilityManager
import org.siloserver.silo.common.player.FinalPlaybackPositionWriter
import org.siloserver.silo.common.player.PlaybackAnalyticsListener
import org.siloserver.silo.common.player.PlaybackCapabilityDetector
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.common.player.video.VideoPlaybackSessionCoordinator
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
import org.siloserver.silo.watchtogether.WatchPartyPlaybackContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvWatchPartyExitTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** A start after the exit would hold the profile's only stream, with nobody watching. */
    @Test
    fun leavingWhileTheOutgoingTitleStopsStartsNothingMore() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val files = mapOf("a" to 41, "b" to 42, "c" to 43)
        // Reading a title's versions is the first request of its start.
        val startedTitles = linkedSetOf<String>()
        val requests = mutableListOf<String>()
        var stopRequested = false
        val stopAnswered = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = this@TvWatchPartyExitTest.dispatcher
            addHandler { request ->
                val path = request.url.encodedPath
                requests += "${request.method.value} $path"
                suspend fun sent(name: String) =
                    SiloJson.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject.getValue(name)
                var status = HttpStatusCode.OK
                val body = when {
                    path == "/api/v2/playback/capabilities" ->
                        """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available","allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],"deliveries":["original_http"]}"""
                    path == "/api/v2/account/me" -> """{"id":"account-1","username":"test","email":"","role":"user"}"""
                    path.removePrefix("/api/v2/watch/") in files -> {
                        val title = path.removePrefix("/api/v2/watch/")
                        startedTitles += title
                        """{"content_id":"$title","type":"movie","title":"$title","versions":[{"file_id":"${files.getValue(title)}","duration_seconds":120}]}"""
                    }
                    path == "/api/v2/playback/start" -> {
                        status = HttpStatusCode.Created
                        """{"protocol_version":3,"server_features":["playback_plan_v3","neutral_playback_v3_contract_v1","sequenced_progress_v1"],"outcome":"playable","session_id":"first","playback_plan":{"plan_id":"plan","plan_attempt_key":"key","session_id":"first","delivery":"original_http","stream":{"url":"https://silo.test/stream/first","protocol":"http_progressive"},"decision_reason":"direct","requested_media_file_id":"41","effective_media_file_id":"41"}}"""
                    }
                    path == "/api/v2/playback/route-events" -> {
                        status = HttpStatusCode.Accepted
                        """{"event_id":${sent("event_id")},"outcome":"accepted"}"""
                    }
                    request.method == HttpMethod.Delete && path == "/api/v2/playback/first" -> {
                        val stopId = sent("stop_id")
                        stopRequested = true
                        stopAnswered.await()
                        """{"stop_id":$stopId,"outcome":"stopped"}"""
                    }
                    else -> {
                        status = HttpStatusCode.NotFound
                        "{}"
                    }
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        })) { install(ContentNegotiation) { json(SiloJson) } }
        val tokens = FakeTokenManager()
        val authorities = object : DurableLoginAuthorityProvider {
            override suspend fun snapshotDurableLoginAuthority() =
                tokens.metadataOwner?.let { DurableLoginAuthority("login-1", it) }
        }
        val sequenced = SequencedPlayback(
            PlaybackV2Api(client, ApiV2Gate.Unrestricted), tokens, authorities, StartupPlaybackJournal(),
        ) { UUID.randomUUID().toString() }
        val manager = PlaybackSessionManager(PlaybackRepository(sequenced), tokens)
        val profiles = object : ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), tokens) {
            override suspend fun getActiveProfileId() = "profile"
            override suspend fun listProfiles(): ApiResult<List<Profile>> =
                ApiResult.Success(listOf(Profile(id = "profile", name = "Profile")))
        }
        val lifecycle = PlaybackSessionLifecycle(
            manager, HealthApi(client), PersonalDataRepository(PersonalDataApi(client)), backgroundScope,
        )
        val context = ApplicationProvider.getApplicationContext<Application>()
        val capabilities = PlaybackCapabilityDetector(
            context,
            AudioCapabilityManager(context),
            LibassBridge(false),
            SiloClientBuildIdentity(buildNumber = "5", channel = "release"),
        )
        val catalog = CatalogRepository(
            CatalogApi(client, watchDetail = WatchDetailV2Api(client, tokens, ApiV2Gate.Unrestricted)),
        )
        val settings = FakePlayerSettingsStore()
        val reachability = ServerReachabilityMonitor(ApiV2Probe(client)::probeFresh, backgroundScope, { null })
        val player = TvPlayerViewModel(
            videoPlaybackCoordinator = VideoPlaybackSessionCoordinator(
                TvVideoPlaybackStarter(
                    catalog, manager, profiles, capabilities, settings, lifecycle, reachability, NoOpUserItemStatePort,
                ),
            ),
            playbackSessionManager = manager,
            playbackAnalytics = PlaybackAnalyticsListener(),
            capabilityDetector = capabilities,
            playerSettingsStore = settings,
            subtitlePosition = org.siloserver.silo.common.settings.SubtitlePositionEditor(settings, backgroundScope),
            introAutoSkipController = IntroAutoSkipController(backgroundScope),
            segmentSkipController = IntroAutoSkipController(backgroundScope),
            sessionLifecycle = lifecycle,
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
            catalogRepository = catalog,
            serverReachabilityMonitor = reachability,
            launchArgs = TvPlayerLaunchArgs(contentId = "a", roomId = "room"),
        )
        val store = ViewModelStore().also { it.put("player", player) }
        fun title(name: String, revision: Long) =
            WatchPartyPlaybackContext("room", revision, name, files.getValue(name), null, 0.0, false)
        // Moves the test clock at real speed: running ahead would time out the stop held below.
        fun waitFor(what: String, done: () -> Boolean) {
            repeat(900) {
                if (done()) return
                advanceTimeBy(10)
                Thread.sleep(10)
            }
            fail("$what; player error ${player.uiState.value.error}; requests $requests")
        }
        try {
            player.loadRoomPlayback(title("a", 1))
            waitFor("the first title never started") {
                player.uiState.value.let { it.sessionId == "first" && !it.isLoading }
            }

            player.loadRoomPlayback(title("b", 2))
            waitFor("the outgoing title was never stopped") { stopRequested }
            player.stopSessionForExitAsync()
            stopAnswered.complete(Unit)
            runCurrent()
            // The room's next snapshot can still arrive before the screen is gone.
            player.loadRoomPlayback(title("c", 3))
            runCurrent()

            assertEquals(setOf("a"), startedTitles)
        } finally {
            stopAnswered.complete(Unit)
            store.clear()
            client.close()
        }
    }
}
