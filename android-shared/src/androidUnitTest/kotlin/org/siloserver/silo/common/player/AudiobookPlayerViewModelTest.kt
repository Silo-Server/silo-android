package org.siloserver.silo.common.player

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.StubPlayer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.audiobook.AudiobookBookmarksStore
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.common.data.repository.RoomUserItemStateRepository
import org.siloserver.silo.common.data.sync.OutboxSyncScheduler
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.LegacyDownloadImporter
import org.siloserver.silo.common.downloads.OfflineMediaResolver
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.settings.AccountPaths
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE
import org.siloserver.silo.model.playback.PLAYBACK_PLAN_V3_FEATURE
import org.siloserver.silo.model.playback.PlaybackDecisionOutcome
import org.siloserver.silo.model.playback.PlaybackDecisionResponseV3
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackEffectiveRecipeV3
import org.siloserver.silo.model.playback.PlaybackPlanV3
import org.siloserver.silo.model.playback.PlaybackStreamProtocol
import org.siloserver.silo.model.playback.PlaybackStreamV3
import org.siloserver.silo.model.playback.PlaybackTimelineV3
import org.siloserver.silo.model.playback.SEEK_REANCHOR_V3_FEATURE
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.model.settings.SeekIntervalState
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.SEQUENCED_PROGRESS_FEATURE
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackJournalEntry
import org.siloserver.silo.repository.PlaybackJournalStore
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.repository.ProfileRepository
import org.siloserver.silo.repository.SequencedPlayback
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Moves through a book while the server is slow or refuses, with the real view
 * model against a playback server and an engine. The book has two files of an
 * hour each, and a stream holds 200 seconds of its file.
 */
@UnstableApi
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class AudiobookPlayerViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val identity = Identity()
    private val engine = Engine()
    private val seeks = AudiobookSeekRouter()
    private lateinit var player: AudiobookPlayerViewModel

    /** Where each session started: the file, and the seconds into it. */
    private val starts = mutableListOf<Pair<Int, Double>>()
    private var startAnswer = CompletableDeferred(Unit)
    private var onReplan: suspend (positionSeconds: Double) -> Pair<HttpStatusCode, String> = { error("not expected") }
    private val written = java.util.concurrent.CopyOnWriteArrayList<FinalPlaybackPosition>()
    private val places = RoomUserItemStateRepository(db, { identity.scope })

    @BeforeTest
    fun setUp() = Dispatchers.setMain(main)

    @AfterTest
    fun tearDown() {
        runBlocking { withContext(main) { player.viewModelScope.cancel() } }
        scope.cancel()
        Dispatchers.resetMain()
        main.close()
        db.close()
    }

    @Test
    fun aSlowStartOfTheNextFileIsAskedForOnce() = runBlocking {
        open()
        startAnswer = CompletableDeferred()
        play(3_599.8)
        waitFor { starts.size == 2 }
        // The engine is still at the end of the first file.
        repeat(3) { play(3_600.0) }
        startAnswer.complete(Unit)
        waitFor { player.uiState.value.selectedFileId == 2 }
        assertEquals(listOf(1 to 0.0, 2 to 0.25), starts)
    }

    @Test
    fun aSeekDuringAServerSeekEndsAtTheNewerPlace() = runBlocking {
        open()
        play(60.0)
        val answer = CompletableDeferred<Unit>()
        var shownBetween: String? = null
        onReplan = { position ->
            if (position == 500.0) answer.await() else shownBetween = player.uiState.value.streamUrl
            HttpStatusCode.OK to wire(plan("session-1", 1, position))
        }
        onMain { seeks.seekTo(500.0) }
        // In the stream there is, but the one coming doesn't hold it.
        onMain { seeks.seekTo(150.0) }
        play(61.0)
        answer.complete(Unit)

        waitFor { player.uiState.value.streamUrl.orEmpty().endsWith("at=150.0") }
        assertEquals("at=0.0", shownBetween?.substringAfter('?'), "nothing plays the older place")
        mount()
        play(engine.seconds)
        assertEquals(150.0, player.uiState.value.positionSeconds)
    }

    @Test
    fun aSessionTheServerEndsDuringASeekKeepsThePlaceHeard() = runBlocking {
        open()
        play(60.0)
        onReplan = {
            HttpStatusCode.Gone to """{"type":"/problems/playback_session_ended","title":"Playback session ended","status":410}"""
        }
        onMain { seeks.seekTo(500.0) }
        waitFor { player.uiState.value.sessionEndedByServer }
        onMain { player.flushPosition() }
        waitFor { written.isNotEmpty() }
        assertEquals(listOf(60.0), written.map { it.positionSeconds })

        assertNull(engine.currentMediaItem, "nothing left for system controls to act on")
        onMain { seeks.seekTo(4_000.0) }
        delay(300)
        assertEquals(listOf(1 to 0.0), starts)
    }

    // ── The device ──────────────────────────────────────────────────────

    private suspend fun open() {
        player = withContext(main) { newPlayer() }
        waitFor { player.uiState.value.streamUrl != null }
        mount()
    }

    /** As the player screens hand the engine the current stream. */
    private suspend fun mount() = onMain {
        engine.setMediaItem(
            MediaItem.Builder().setMediaId(player.mediaId).setUri(checkNotNull(player.uiState.value.streamUrl)).build(),
        )
        engine.seconds = player.resumePositionSeconds.value ?: 0.0
        player.consumeResumePosition()
        player.onPlayingChanged(true)
    }

    /** The engine gets to [seconds] of the file it plays. */
    private suspend fun play(seconds: Double) = onMain {
        engine.seconds = seconds
        player.onPositionChanged(seconds, engine.currentMediaItem?.localConfiguration?.uri?.toString(), isLoaded = true)
    }

    private suspend fun onMain(block: () -> Unit) = withContext(main) { block() }

    private suspend fun waitFor(condition: suspend () -> Boolean) = withTimeout(15_000) {
        while (!withContext(main) { condition() }) delay(10)
    }

    private class Engine : ForwardingPlayer(StubPlayer()) {
        private var item: MediaItem? = null
        var seconds = 0.0
        override fun getCurrentMediaItem(): MediaItem? = item
        override fun setMediaItem(mediaItem: MediaItem) { item = mediaItem }
        override fun clearMediaItems() { item = null }
        override fun seekTo(positionMs: Long) { seconds = positionMs / 1000.0 }
        override fun getPlayerError(): PlaybackException? = null
        override fun pause() = Unit
        override fun stop() = Unit
    }

    private fun newPlayer(): AudiobookPlayerViewModel {
        val client = HttpClient(server) { install(ContentNegotiation) { json(SiloJson) } }
        val journal = object : PlaybackJournalStore {
            var entries = emptyList<PlaybackJournalEntry>()
            override suspend fun read() = entries
            override suspend fun write(entries: List<PlaybackJournalEntry>) { this.entries = entries }
        }
        val playback = PlaybackSessionManager(
            PlaybackRepository(SequencedPlayback(PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, journal) {
                UUID.randomUUID().toString()
            }),
            identity,
        )
        val personalData = PersonalDataRepository(PersonalDataApi(client, ApiV2Gate.Unrestricted, identity), places)
        val entry = ServerEntry("server", "https://example.invalid", accountId = "listener", profileId = "reader")
        return AudiobookPlayerViewModel(
            catalogRepository = CatalogRepository(CatalogApi(client)),
            playbackSessionManager = playback,
            playbackSessionLifecycle = PlaybackSessionLifecycle(playback, HealthApi(client), personalData, scope),
            capabilityDetector = PlaybackCapabilityDetector(
                context, AudioCapabilityManager(context), LibassBridge(false),
                buildIdentity = SiloClientBuildIdentity(buildNumber = "test", channel = "test"),
            ),
            bookmarksStore = AudiobookBookmarksStore(tmp.newFolder()),
            userItemStatePort = places,
            personalDataRepository = personalData,
            outboxSyncScheduler = OutboxSyncScheduler { },
            finalPlaybackPositionWriter = FinalPlaybackPositionWriter(scope, { identity.scope }) { written += it },
            serverRegistry = fake<ServerRegistry>(
                "getActiveEntry" to MutableStateFlow<ServerEntry?>(entry),
                "getActiveServerId" to MutableStateFlow<String?>("server"),
                "getActiveAccountId" to MutableStateFlow<String?>("listener"),
            ),
            profileRepository = ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), identity),
            offlineMediaResolver = OfflineMediaResolver(
                DownloadMetadataStore(db), DownloadStorage(tmp.newFolder()), LegacyDownloadImporter(tmp.newFolder(), db),
            ),
            audiobookSettings = AudiobookSettingsStore(context, getActiveProfileId = { null }),
            playerSettings = AccountPaths(),
            activePlayer = ActivePlayerHolder().apply { set(engine) },
            seekIntervalStore = fake<SeekIntervalStore>(
                "getState" to MutableStateFlow(SeekIntervalState()),
                "getLastError" to MutableStateFlow<String?>(null),
            ),
            audiobookSeekRouter = seeks,
            savedStateHandle = SavedStateHandle(mapOf("contentId" to "book")),
        )
    }

    private inline fun <reified T : Any> fake(vararg members: Pair<String, Any>): T = Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java),
    ) { _, method, _ -> members.toMap()[method.name] } as T

    private class Identity : TokenManager by TokenManagerImpl(), DurableLoginAuthorityProvider {
        val scope = AuthScopeSnapshot(
            "server", "reader", "https://example.invalid", "proof",
            identityGeneration = 1, isIdentityGenerationStamped = true, credentialEpoch = 1,
        )
        override suspend fun snapshotCurrentScope() = scope
        override suspend fun snapshotDurableLoginAuthority() = DurableLoginAuthority("login", scope)
        override suspend fun getProfileId() = "reader"
        override suspend fun getServerUrl() = "https://example.invalid"
        override suspend fun getCurrentServerId() = "server"
    }

    // ── The server ──────────────────────────────────────────────────────

    private val server = MockEngine { request ->
        val path = request.url.encodedPath
        val sent = request.body.toByteArray().decodeToString()
            .takeIf { it.startsWith("{") }?.let { SiloJson.parseToJsonElement(it).jsonObject }
        var status = HttpStatusCode.OK
        val body = when {
            path == "/api/v2/catalog/items/book" -> DETAIL
            path == "/api/v2/playback/capabilities" ->
                """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available",
                |"allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],
                |"deliveries":["server_remux_hls"]}""".trimMargin()
            path == "/api/v2/account/me" -> """{"id":"account-1","username":"test","email":"","role":"user"}"""
            path == "/api/v2/playback/start" -> {
                status = HttpStatusCode.Created
                val file = checkNotNull(sent).getValue("file_id").jsonPrimitive.content.toInt()
                val position = sent.getValue("start_position").jsonPrimitive.double
                starts += file to position
                val session = "session-${starts.size}"
                startAnswer.await()
                wire(plan(session, file, position))
            }
            path.endsWith("/replan") -> {
                val (code, answer) = onReplan(checkNotNull(sent).getValue("position_seconds").jsonPrimitive.double)
                status = code
                answer
            }
            path == "/api/v2/playback/route-events" -> {
                status = HttpStatusCode.Accepted
                """{"event_id":${sent?.get("event_id")},"outcome":"accepted"}"""
            }
            request.method == HttpMethod.Delete -> """{"stop_id":${sent?.get("stop_id")},"outcome":"stopped"}"""
            path.endsWith("/progress") -> """{"outcome":"accepted"}"""
            else -> "{}"
        }
        val type = if (status.value < 400) "application/json" else "application/problem+json"
        respond(body, status, headersOf(HttpHeaders.ContentType, type))
    }

    private fun wire(plan: PlaybackDecisionResponseV3): String = SiloJson.encodeToString(plan)
        .replace(Regex("(\"(?:requested|effective)_media_file_id\"):(\\d+)"), "$1:\"$2\"")

    private fun plan(session: String, file: Int, position: Double) = PlaybackDecisionResponseV3(
        protocolVersion = 3,
        serverFeatures = listOf(
            PLAYBACK_PLAN_V3_FEATURE, NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE, SEQUENCED_PROGRESS_FEATURE, SEEK_REANCHOR_V3_FEATURE,
        ),
        outcome = PlaybackDecisionOutcome.PLAYABLE,
        sessionId = session,
        playbackPlan = PlaybackPlanV3(
            planId = "plan-$session",
            planAttemptKey = "v3:test:$session",
            sessionId = session,
            delivery = PlaybackDelivery.SERVER_REMUX_HLS,
            stream = PlaybackStreamV3(
                url = "/api/v2/stream/$session/master.m3u8?at=$position",
                protocol = PlaybackStreamProtocol.HLS,
                container = "mpegts",
                mimeType = "application/x-mpegURL",
            ),
            timeline = PlaybackTimelineV3(
                sourceStartSeconds = position,
                playerStartSeconds = position,
                seekWindowStartSeconds = position,
                seekWindowEndSeconds = position + 200,
                canSeekAnywhere = false,
            ),
            effectiveRecipe = PlaybackEffectiveRecipeV3(audioCodec = "aac"),
            decisionReason = "test",
            requestedMediaFileId = file,
            effectiveMediaFileId = file,
        ),
    )

    private companion object {
        val DETAIL = (1..2).joinToString(
            prefix = """{"content_id":"book","type":"audiobook","title":"Book","cast":[],"crew":[],"subtitles":[],
                |"audiobook":{"total_duration_seconds":7200},"versions":[""".trimMargin(),
            postfix = "]}",
        ) {
            """{"file_id":"$it","duration":3600,"presentation_kind":"audiobook_part",
                |"presentation_group_key":"g","presentation_part_index":$it,"presentation_part_total":2}""".trimMargin()
        }
    }
}
