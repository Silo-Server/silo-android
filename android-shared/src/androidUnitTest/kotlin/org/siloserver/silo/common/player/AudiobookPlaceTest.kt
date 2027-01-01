package org.siloserver.silo.common.player

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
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
import io.ktor.http.toHttpDate
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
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
import org.siloserver.silo.common.data.sync.SyncEngine
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.common.downloads.DownloadStorage
import org.siloserver.silo.common.downloads.LegacyDownloadImporter
import org.siloserver.silo.common.downloads.OfflineMediaResolver
import org.siloserver.silo.common.network.SiloClientBuildIdentity
import org.siloserver.silo.common.settings.AccountPaths
import org.siloserver.silo.common.settings.SeekIntervalStore
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.catalog.LeafItemUserData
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
import org.siloserver.silo.network.api.EbookReaderApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.EbookReaderV2Api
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Which place a book keeps and resumes at, through the real player view model,
 * position writer, Room store and sync engine, against a server that applies
 * the real one's progress rules. The book has two parts of an hour each.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class AudiobookPlaceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = BookServer()
    private val identity = Identity()
    private val client = HttpClient(server.engine) { install(ContentNegotiation) { json(SiloJson) } }
    private val personalDataApi = PersonalDataApi(client, ApiV2Gate.Unrestricted, identity)
    private val places = RoomUserItemStateRepository(db, { identity.scope })
    private val players = mutableListOf<AudiobookPlayerViewModel>()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(main)

    @AfterTest
    fun tearDown() {
        runBlocking { withContext(main) { players.forEach { it.viewModelScope.cancel() } } }
        scope.cancel()
        Dispatchers.resetMain()
        main.close()
        db.close()
    }

    @Test
    fun aJumpThatNeverPlaysLeavesTheLastPlaceHeard() = runBlocking {
        val player = open()
        player.listen(at = 600.0)

        // Into the other part, near the book's end, and the part doesn't start.
        server.start = { _, _ -> respondFailure() }
        withContext(main) { player.seekTo(7_100.0) }
        waitFor { player.uiState.value.error != null }
        assertEquals(7_100.0, player.uiState.value.positionSeconds, "Retry still goes to the chapter asked for")
        withContext(main) { player.flushPosition() }
        assertEquals(600.0, storedPlace())

        // Again, closed while the part still loads.
        server.start = { _, _ -> awaitCancellation() }
        withContext(main) {
            player.retryPlayback()
            player.stopPlaybackSession()
        }
        assertEquals(600.0, storedPlace())
        sync()
        assertEquals(600.0, server.position)
        assertEquals(false, server.completed)
    }

    /** It drops a place in the first 5%, and one past 90% of a book it then calls finished. */
    @Test
    fun aPlaceTheServerAcceptsButDoesNotSaveGoesOnHere() = runBlocking {
        for (heard in listOf(200.0, 6_560.0)) {
            place(heard)
            sync()
            assertEquals(heard, open().resumePlace())
        }
        assertEquals(true, server.completed)
    }

    @Test
    fun aPlaceSavedAfterTheDetailWasReadIsNotMovedBack() = runBlocking {
        server.save(1_000.0, at = Instant.now().minusSeconds(600))
        place(5_000.0)
        server.afterDetail = { sync() }
        assertEquals(5_000.0, open().resumePlace())
        assertEquals(5_000.0, server.position)
    }

    @Test
    fun aDetailKeptFromBeforeAPlaceWasSavedDoesNotWinOffline() = runBlocking {
        val books = PersonalDataRepository(personalDataApi, places)
        val kept = LeafItemUserData(positionSeconds = 1_000.0)
        for (heard in listOf(200.0, 5_000.0, 7_198.0)) {
            place(heard)
            sync()
            // The progress list has it already, the detail read before it doesn't.
            books.audiobookUserData("book", kept)
            assertEquals(heard, books.audiobookUserData("book", kept, live = false)?.positionSeconds)
        }

        // Once a detail shows it, that is the one kept, and the server's answer stands.
        place(5_000.0)
        sync()
        books.audiobookUserData("book", LeafItemUserData(positionSeconds = 5_000.0))
        assertNull(books.audiobookUserData("book", null, live = false)?.positionSeconds)
    }

    @Test
    fun aNewerPlaceFromAnotherDeviceWinsEvenWhenThisClockIsFast() = runBlocking {
        server.clockOffsetMs = -10 * 60_000L
        place(3_000.0)
        sync()
        server.save(2_000.0, at = server.now().plusSeconds(5))
        assertEquals(2_000.0, open().resumePlace())
    }

    @Test
    fun aPlaceSentFromASlowClockIsNotLostToAnOlderOne() = runBlocking {
        server.clockOffsetMs = 60 * 60_000L
        server.save(1_000.0, at = server.now().minusSeconds(600))
        place(3_000.0)
        sync()
        assertEquals(3_000.0, server.position)
        assertEquals(3_000.0, open().resumePlace())
    }

    // ── The device ──────────────────────────────────────────────────────

    /** A phone's profile may be signed out once what this returns is done. */
    @Test
    fun leavingBeforeTheServerStartedTheBookWaitsForThatSessionToEnd() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.start = { file, position ->
            asked.complete(Unit)
            answer.await()
            respondPlan(file, position)
        }
        val player = withContext(main) { newPlayer() }
        players += player
        withTimeout(15_000) { asked.await() }

        val stop = assertNotNull(withContext(main) { player.stopPlaybackSession() })
        answer.complete(Unit)
        withTimeout(15_000) { stop.join() }
        assertEquals(1, server.stops)
    }

    private suspend fun open(): AudiobookPlayerViewModel {
        server.start = { file, position -> respondPlan(file, position) }
        val player = withContext(main) { newPlayer() }
        players += player
        waitFor { player.uiState.value.streamUrl != null }
        return player
    }

    private suspend fun AudiobookPlayerViewModel.resumePlace(): Double? = withContext(main) {
        uiState.value.positionSeconds.takeIf { it > 0 }
    }

    /** The engine plays the first part and reports it is [at] this second. */
    private suspend fun AudiobookPlayerViewModel.listen(at: Double) = withContext(main) {
        onPlayingChanged(true)
        onPositionChanged(at, checkNotNull(uiState.value.streamUrl), true)
    }

    /** A place queued by an earlier listen. */
    private suspend fun place(positionSeconds: Double) {
        val scope = checkNotNull(writer.captureScope())
        val at = System.currentTimeMillis()
        assertEquals(true, places.recordPosition(scope, "book", 1, positionSeconds, 7_200.0, at, runStartedAtMs = at - 1_000))
    }

    /** What this device stored, once the writer has caught up. */
    private suspend fun storedPlace(): Double? {
        delay(300)
        return places.localPositionForContent("book")?.positionSeconds
    }

    private suspend fun sync() {
        delay(300)
        val ebooks = EbookReaderApi(EbookReaderV2Api(client, identity, ApiV2Gate.Unrestricted))
        SyncEngine(db, personalDataApi, ebooks, { identity.scope }).drainOnce()
    }

    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(15_000) {
        while (!withContext(main) { condition() }) delay(10)
    }

    private val writer = FinalPlaybackPositionWriter(scope, { identity.scope }) {
        places.recordPosition(
            it.scope, it.contentId, it.fileId, it.positionSeconds, it.durationSeconds,
            eventTimeMs = it.eventTimeMs, runStartedAtMs = it.runStartedAtMs,
        )
    }

    private fun newPlayer(): AudiobookPlayerViewModel {
        val journal = object : PlaybackJournalStore {
            var entries = emptyList<PlaybackJournalEntry>()
            override suspend fun read() = entries
            override suspend fun write(entries: List<PlaybackJournalEntry>) { this.entries = entries }
        }
        val playback = PlaybackSessionManager(
            PlaybackRepository(SequencedPlayback(PlaybackV2Api(client, ApiV2Gate.Unrestricted), identity, identity, journal) {
                java.util.UUID.randomUUID().toString()
            }),
            identity,
        )
        val personalData = PersonalDataRepository(personalDataApi, places)
        val entry = ServerEntry("server", "https://example.invalid", accountId = "listener", profileId = "reader")
        val registry = fake<ServerRegistry>(
            "getActiveEntry" to MutableStateFlow<ServerEntry?>(entry),
            "getActiveServerId" to MutableStateFlow<String?>("server"),
            "getActiveAccountId" to MutableStateFlow<String?>("listener"),
        )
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
            finalPlaybackPositionWriter = writer,
            serverRegistry = registry,
            profileRepository = ProfileRepository(ProfileApi(client, ApiV2Gate.Unrestricted), identity),
            offlineMediaResolver = OfflineMediaResolver(
                DownloadMetadataStore(db), DownloadStorage(tmp.newFolder()), LegacyDownloadImporter(tmp.newFolder(), db),
            ),
            audiobookSettings = AudiobookSettingsStore(context, getActiveProfileId = { null }),
            playerSettings = AccountPaths(),
            activePlayer = ActivePlayerHolder(),
            seekIntervalStore = fake<SeekIntervalStore>(
                "getState" to MutableStateFlow(SeekIntervalState()),
                "getLastError" to MutableStateFlow<String?>(null),
            ),
            audiobookSeekRouter = AudiobookSeekRouter(),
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

    /** Its progress rules are silo-server's `ResolveProgressState`, `SetProgressIfNewer` and `clientclock.Clamp`. */
    private class BookServer {
        var position: Double? = null
        var completed = false
        private var savedAt: Instant = Instant.EPOCH
        /** Its clock, against this device's. */
        var clockOffsetMs = 0L
        /** Runs once, between a detail's answer being ready and this device getting it. */
        var afterDetail: (suspend () -> Unit)? = null
        var start: suspend Answer.(file: Int, position: Double) -> Unit = { _, _ -> error("not opened yet") }
        private var sessions = 0
        var stops = 0
            private set

        fun now(): Instant = Instant.now().plusMillis(clockOffsetMs)

        fun save(position: Double, at: Instant, completed: Boolean = false) {
            this.position = position
            this.completed = this.completed || completed
            savedAt = at
        }

        inner class Answer(var status: HttpStatusCode = HttpStatusCode.OK, var body: String = "{}") {
            fun respondFailure() {
                status = HttpStatusCode.InternalServerError
                body = """{"type":"about:blank","title":"failed","status":500,"detail":"This part can't be played."}"""
            }

            fun respondPlan(file: Int, position: Double) {
                val session = "session-${++sessions}"
                status = HttpStatusCode.Created
                body = SiloJson.encodeToString(plan(session, file, position))
                    .replace(Regex("(\"(?:requested|effective)_media_file_id\"):(\\d+)"), "$1:\"$2\"")
            }
        }

        private fun plan(session: String, file: Int, position: Double) = PlaybackDecisionResponseV3(
            protocolVersion = 3,
            serverFeatures = listOf(PLAYBACK_PLAN_V3_FEATURE, NEUTRAL_PLAYBACK_V3_CONTRACT_FEATURE, SEQUENCED_PROGRESS_FEATURE),
            outcome = PlaybackDecisionOutcome.PLAYABLE,
            sessionId = session,
            playbackPlan = PlaybackPlanV3(
                planId = "plan-$session",
                planAttemptKey = "v3:test:$session",
                sessionId = session,
                delivery = PlaybackDelivery.SERVER_REMUX_HLS,
                stream = PlaybackStreamV3(
                    url = "/api/v2/stream/$session/master.m3u8",
                    protocol = PlaybackStreamProtocol.HLS,
                    container = "mpegts",
                    mimeType = "application/x-mpegURL",
                ),
                timeline = PlaybackTimelineV3(sourceStartSeconds = position, playerStartSeconds = position),
                effectiveRecipe = PlaybackEffectiveRecipeV3(audioCodec = "aac"),
                decisionReason = "test",
                requestedMediaFileId = file,
                effectiveMediaFileId = file,
            ),
        )

        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val sent = request.body.toByteArray().decodeToString()
                .takeIf { it.startsWith("{") }?.let { SiloJson.parseToJsonElement(it).jsonObject }
            val answer = Answer()
            when {
                path == "/api/v2/catalog/items/book" -> {
                    answer.body = detail()
                    afterDetail.also { afterDetail = null }?.invoke()
                }
                path == "/api/v2/playback/capabilities" -> answer.body =
                    """{"installation_id":"11111111-1111-4111-8111-111111111111","revision":"1","state":"available",
                       |"allowed":true,"protocol_versions":[3],"features":["sequenced_progress_v1"],
                       |"deliveries":["server_remux_hls"]}""".trimMargin()
                path == "/api/v2/account/me" -> answer.body = """{"id":"account-1","username":"test","email":"","role":"user"}"""
                path == "/api/v2/playback/start" -> start(
                    answer,
                    checkNotNull(sent).getValue("file_id").jsonPrimitive.content.toInt(),
                    sent.getValue("start_position").jsonPrimitive.double,
                )
                path == "/api/v2/playback/route-events" -> {
                    answer.status = HttpStatusCode.Accepted
                    answer.body = """{"event_id":${sent?.get("event_id")},"outcome":"accepted"}"""
                }
                path == "/api/v2/progress" -> answer.body = listing()
                path == "/api/v2/sync/progress" -> answer.body = accept(checkNotNull(sent))
                request.method == HttpMethod.Delete -> {
                    stops++
                    answer.body = """{"stop_id":${sent?.get("stop_id")},"outcome":"stopped"}"""
                }
                path.endsWith("/progress") -> answer.body = """{"outcome":"accepted"}"""
            }
            respond(
                answer.body, answer.status,
                headersOf(
                    HttpHeaders.ContentType to listOf(if (answer.status.value < 400) "application/json" else "application/problem+json"),
                    HttpHeaders.Date to listOf(GMTDate(now().toEpochMilli()).toHttpDate()),
                ),
            )
        }

        private fun detail(): String {
            fun part(index: Int) = """{"file_id":"$index","duration":$PART_SECONDS,"presentation_kind":"audiobook_part",
                |"presentation_group_key":"g","presentation_part_index":$index,"presentation_part_total":2}""".trimMargin()
            val userData = position?.let { ""","user_data":{"played":$completed,"position_seconds":$it}""" }.orEmpty()
            return """{"content_id":"book","type":"audiobook","title":"Book","cast":[],"crew":[],"subtitles":[],
                |"audiobook":{"total_duration_seconds":7200},"versions":[${part(1)},${part(2)}]$userData}""".trimMargin()
        }

        private fun listing(): String {
            val book = position?.let {
                """{"media_item_id":"book","position_seconds":$it,"completed":$completed,"updated_at":"${Instant.ofEpochSecond(savedAt.epochSecond)}"}"""
            }
            return """{"items":[${book.orEmpty()}],"page":{"has_more":false}}"""
        }

        private fun accept(body: JsonObject): String {
            val item = body.getValue("items").jsonArray.single().jsonObject
            val position = item.getValue("position_ms").jsonPrimitive.double / 1000
            val share = position * 1000 / item.getValue("duration_ms").jsonPrimitive.double
            val event = Instant.parse(item.getValue("updated_at").jsonPrimitive.content)
                .let { if (it.isAfter(now().plusSeconds(120))) now() else it }
            if (share >= 0.05 && (this.position == null || event.isAfter(savedAt))) {
                save(if (share > 0.9) 0.0 else position, at = event, completed = share > 0.9)
            }
            return """{"items":[{"index":0,"media_item_id":"book","status":"success"}]}"""
        }
    }

    private companion object {
        const val PART_SECONDS = 3_600.0
    }
}
