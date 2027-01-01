package org.siloserver.silo.common.livetv

import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.viewModelScope
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.common.player.PlaybackSessionManager
import org.siloserver.silo.common.player.testSequencedPlayback
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.DeviceMetadataProvider
import org.siloserver.silo.network.SiloDeviceMetadata
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.api.HealthApi
import org.siloserver.silo.network.api.PersonalDataApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.network.apiv2.PlaybackV2Api
import org.siloserver.silo.network.apiv2.RemoteCommand
import org.siloserver.silo.network.apiv2.RemoteDevice
import org.siloserver.silo.network.apiv2.RemotePresence
import org.siloserver.silo.network.apiv2.RemoteResponse
import org.siloserver.silo.network.apiv2.RemoteSnapshot
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.OpenProgram
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.PlaybackRepository
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel

/**
 * Commands of other devices against the real Live TV: what the server hears of each stream while channels are looked
 * up, refused, left and replaced. An account may have one stream, and the server gives it on by what it hears here.
 */
@RunWith(RobolectricTestRunner::class)
class LiveRoomsTest {
    private val media = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        start()
    }
    private val mediaClient = OkHttpClient()
    private val owner = AuthScopeSnapshot("s", "p", "http://127.0.0.1:${media.port}", "pin", identityGeneration = 1)
    private val tokens = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = owner
    }

    /** The live sessions the server counts, by channel. */
    private val counted = linkedMapOf<String, String>()
    private var made = 0

    /** What the server says to a stop, by channel. */
    private val stopAnswers = mutableMapOf<String, HttpStatusCode>()

    /** Channels whose source doesn't answer. */
    private val refused = mutableSetOf<String>()
    private val synced = mutableListOf<RemotePresence>()
    private val replies = mutableListOf<RemoteResponse>()
    private val roster = MutableStateFlow(RemoteSnapshot("me", 1, 0, listOf(RemoteDevice("me", "Here", "android_tv", channels = true))))
    private val http = HttpClient(MockEngine) {
        install(ContentNegotiation) { json(SiloJson) }
        engine {
            dispatcher = Dispatchers.Main
            addHandler { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith("/playback/capabilities") -> answer(
                        """{"installation_id":"d","allowed":true,"state":"available","protocol_versions":[3],
                            "features":["remote_devices_v1","remote_channels_v1"]}""",
                    )
                    path.endsWith("/remote/sync") -> {
                        val said = SiloJson.decodeFromString<RemotePresence>(request.body.toByteArray().decodeToString()).also(synced::add)
                        if (said.waitMs > 0 && roster.value.commands.isEmpty()) {
                            withTimeoutOrNull(said.waitMs.toLong()) { roster.first { it.revision != said.revision } }
                        }
                        answer(snapshot())
                    }
                    path.contains("/remote/") -> {
                        val reply = SiloJson.decodeFromString<RemoteResponse>(request.body.toByteArray().decodeToString()).also(replies::add)
                        asks(roster.value.commands.filter { it.id != reply.commandId })
                        answer(snapshot())
                    }
                    request.method == HttpMethod.Post && path.endsWith("/session") -> {
                        val channel = path.split('/').dropLast(1).last()
                        if (channel in refused) {
                            answer("""{"type":"tv_unsupported_source","title":"","status":422,"detail":""}""", HttpStatusCode.UnprocessableEntity)
                        } else {
                            val replaces = Regex("\"replace_session_id\":\"([^\"]+)\"").find(request.body.toByteArray().decodeToString())
                            replaces?.let { counted -= it.groupValues[1] }
                            val id = "s${++made}"
                            counted[id] = channel
                            answer(session(id, channel), HttpStatusCode.Created)
                        }
                    }
                    request.method == HttpMethod.Delete -> {
                        val id = path.substringAfterLast('/')
                        val status = stopAnswers[counted[id]] ?: HttpStatusCode.NoContent
                        if (status == HttpStatusCode.NoContent) counted -= id
                        respond("", status)
                    }
                    else -> {
                        val id = counted.keys.firstOrNull { path.endsWith("/$it") || path.contains("/$it/") }
                        if (id != null) answer(session(id, counted.getValue(id)))
                        else answer("""{"type":"tv_session_ended","title":"","status":410,"detail":""}""", HttpStatusCode.Gone)
                    }
                }
            }
        }
    }

    private fun MockRequestHandleScope.answer(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private fun session(id: String, channel: String) = """{"id":"$id","channel_id":"$channel","state":"ready",
        "heartbeat_interval_seconds":15,"timeshift_window_seconds":300,"master_url":"/api/v2/tv/live/s/$id/master.m3u8"}"""

    private fun snapshot() = SiloJson.encodeToString(roster.value.copy(serverMs = serverNow()))
    private fun serverNow() = CLOCK + SystemClock.elapsedRealtime()
    private fun asks(commands: List<RemoteCommand>) = roster.update { it.copy(revision = it.revision + 1, commands = commands) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Channels that are still looked up. */
    private val lookups = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val guideServer = LiveTvTestServer().apply {
        lookup = { id ->
            lookups[id]?.await()
            if (id.startsWith("gone")) ApiResult.Error(404, "not_found", "Not found.") else ApiResult.Success(this@LiveRoomsTest.channel(id))
        }
        tuneAnswer = { id ->
            ApiResult.Success(
                TvTune(
                    "on_air", serverTime = iso(0), lineupRevision = "r", fileId = "7", mediaItemId = "film-$id",
                    startPositionSeconds = 60.0, slotEndAt = iso(3_600), program = TvProgram("p-$id", title = "Film"),
                ),
            )
        }
    }
    private val store = LiveTvStore(guideServer, NoTvSettings, scope, { CLOCK }, { emptyFlow() })
    private val scheduled = LiveTvChannelViewModel(store, now = { CLOCK })
    private val guide = LiveTvGuideViewModel(store, CatalogRepository(CatalogApi(http)))

    /** The library's player, which has a session for the program that is on. */
    private val programs = MutableStateFlow<List<OpenProgram>>(emptyList())
    private var programsStop = true
    private val cleanup = LiveStreamCleanup()
    private val releases = ChannelReleases(cleanup, programs, ::programStops, awaitStops = {})
    private val stream = LiveStreamPlayer(OkHttpDataSource.Factory(mediaClient), cleanup = cleanup)
    private val viewer = LiveViewer()
    private val devices = RemoteDevices(
        PlaybackV2Api(http, ApiV2Gate.Unrestricted), tokens, DefaultIdentityTransitionBarrier(),
        object : DeviceMetadataProvider {
            override suspend fun current() = SiloDeviceMetadata("me", "Here", "android-tv")
        },
        PlaybackSessionLifecycle(
            PlaybackSessionManager(PlaybackRepository(testSequencedPlayback(http, tokens)), tokens),
            HealthApi(http), PersonalDataRepository(PersonalDataApi(http)), scope = scope,
        ),
        releases = releases, lasting = scope,
    )
    private val app = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = app.get()

    private fun channel(id: String) = TvChannel(id, "Channel $id", mode = if (id.startsWith("film")) "scheduled" else "live")

    private fun programStops(id: String) {
        programs.update { all -> if (programsStop) all.filter { it.attemptId != id } else all.map { if (it.attemptId == id) it.copy(stopAsked = true) else it } }
    }

    private fun show() {
        scope.launch {
            scheduled.state.map { it.play?.mountKey }.distinctUntilChanged().collectLatest { play ->
                val id = UUID.randomUUID().toString()
                if (play != null) programs.update { it + OpenProgram(id, "session", stopAsked = false) } else return@collectLatest
                try {
                    awaitCancellation()
                } finally {
                    programStops(id)
                }
            }
        }
        scope.launch { devices.foreground(tv = true, canOpen = { true }, openChannels = {}) {} }
        val page = ComposeView(activity)
        page.setContent {
            val rooms = rememberLiveRooms(
                devices, viewer, stream, scheduled, guide, store, activity, requestPlay = { it() }, releases,
                close = {
                    viewer.close()
                    viewer.stopSessions(stream, scheduled)
                },
            )
            BindLiveViewer(viewer, stream, LiveTvV2Api(http, tokens, ApiV2Gate.Unrestricted), store, scheduled, activity, onLeft = null, releases = rooms.releases)
            val state by scheduled.state.collectAsState()
            if (viewer.channel?.mode != "live" && state.play == null) ScheduledChannelWaiting(viewer, scheduled) {}
        }
        activity.setContentView(page)
        rest()
    }

    private fun rest(seconds: Int = 2) = repeat(seconds * 20) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        if (it % 4 == 0) Thread.sleep(2)
    }

    /** The channel that opens has its picture. */
    private fun picture() {
        viewer.pictureShown(checkNotNull(viewer.channel))
        rest()
    }

    /** What the viewer picks here, and its viewing. */
    private fun watches(id: String): String {
        viewer.watch(channel(id), GuideUiState()) { it() }
        rest()
        picture()
        return checkNotNull(viewer.viewing).id
    }

    private fun command(action: String, channel: String, names: String?, opens: String? = null) = RemoteCommand(
        id = UUID.randomUUID().toString(), operationId = "o", operationAction = if (action == "stop") "stop_all" else action, action = action,
        sessionId = names, channelId = channel, playbackAttemptId = opens, expiresAtMs = serverNow() + if (action == "stop") 15_000 else 90_000,
    )

    private fun tunes(from: String, to: String, viewing: String) {
        asks(listOf(command("tune", to, from, viewing)))
        rest()
    }

    private fun stops(viewing: String): RemoteCommand = command("stop", "x", viewing).also {
        asks(listOf(it))
        rest()
    }

    private fun lastReply() = replies.last().let { it.result to it.sessionId }
    private val told get() = synced.last().sessionId

    private fun viewing(number: Int) = "00000000-0000-4000-8000-" + "$number".padStart(12, '0')

    @AfterTest
    fun close() {
        app.pause().stop().destroy()
        stream.stop()
        scheduled.session.close()
        viewer.viewModelScope.cancel()
        scope.cancel()
        http.close()
        mediaClient.dispatcher.executorService.shutdownNow()
        mediaClient.connectionPool.evictAll()
        media.shutdown()
        // Last: a frame that is still asked for would hold up every composition of the tests after this one.
        rest()
    }

    /** The stop takes the channel away the first time it is delivered. Nothing is left to ask about its stream after that. */
    @Test
    fun aStopIsNotAnsweredUntilTheServerHasConfirmedWhatAnOpeningChannelTook() {
        show()
        val before = watches("film-1")
        stopAnswers["b"] = HttpStatusCode.Unauthorized
        tunes(before, "b", viewing(2))
        assertEquals(listOf("b"), counted.values.toList())
        val stop = stops(before)
        rest(3)
        assertNull(viewer.channel)
        // Delivered once more, with nothing left on the screen.
        asks(listOf(stop))
        rest()
        assertTrue(replies.isEmpty(), "refused is not stopped")
        stopAnswers.clear()
        rest(5)
        assertEquals(listOf(stop.id to "ended"), replies.map { it.commandId to it.result })
        assertEquals(before, replies.single().sessionId)
        assertTrue(counted.isEmpty())
    }

    @Test
    fun aChannelLeftWhileItOpensIsNotCalledOverBeforeItsStreamIsFree() {
        show()
        stopAnswers["b"] = HttpStatusCode.TooManyRequests
        val before = watches("film-1")
        tunes(before, "b", viewing(2))
        // Back.
        viewer.close()
        rest()
        assertTrue(replies.isEmpty())
        stopAnswers.clear()
        rest(5)
        assertEquals("failed" to null, lastReply())
        assertTrue(counted.isEmpty())
    }

    @Test
    fun aChannelIsToldNoLongerThanTheServerCountsItsStream() {
        show()
        val before = watches("a")
        assertEquals(before, told)
        // The other kind waits for the stream, and its picture is a while away.
        tunes(before, "film-1", viewing(2))
        assertTrue(counted.isEmpty())
        assertNull(told)
        picture()
        assertEquals("started" to viewing(2), lastReply())
        assertEquals(viewing(2), told)

        // From one live channel to the next the stream is handed on, and the channel before plays until then.
        programsStop = false
        tunes(viewing(2), "b", viewing(3))
        assertEquals(viewing(2), told, "its stop is not confirmed")
        programsStop = true
        rest(5)
        assertNull(told)
        picture()
        assertEquals(viewing(3), told)
    }

    @Test
    fun aPictureIsToldWhateverThePlayerSaysInThatMoment() {
        show()
        var last = watches("a")
        for (turn in 1..12) {
            tunes(last, if (turn % 2 == 0) "a" else "b", viewing(turn))
            stream.toggle()
            // Wherever the news of it is by then.
            repeat(turn - 1) { shadowOf(Looper.getMainLooper()).runOneTask() }
            viewer.pictureShown(checkNotNull(viewer.channel))
            rest()
            last = viewing(turn)
            assertEquals(last, told, "after $turn")
            assertEquals("started" to last, lastReply())
        }
    }

    @Test
    fun aStopThatComesLateLeavesWhatTheViewerPickedMeanwhile() {
        show()
        val before = watches("a")
        stopAnswers["a"] = HttpStatusCode.ServiceUnavailable
        viewer.watch(channel("film-1"), GuideUiState()) { it() }
        rest()
        stops(before)
        assertTrue(replies.isEmpty())
        stopAnswers.clear()
        rest(5)
        assertEquals("ended" to before, lastReply())
        assertEquals("film-1", viewer.channel?.id)
        picture()
        assertEquals(viewer.viewing?.id, told)
    }

    /** The command's channel is still looked up, and the viewer has gone on by then. */
    @Test
    fun aStopDuringALookupLeavesWhatTheViewerPickedMeanwhile() {
        show()
        val before = watches("film-1")
        lookups["b"] = CompletableDeferred()
        tunes(before, "b", viewing(2))
        programsStop = false
        viewer.watch(channel("a"), GuideUiState()) { it() }
        rest()
        stops(before)
        programsStop = true
        rest(5)
        assertEquals("a", viewer.channel?.id)
        assertEquals("ended" to before, lastReply())
    }

    /** Both commands name the channel before. The first one's has opened a stream by then. */
    @Test
    fun aNewerChangeEndsTheOneBeforeItAlsoWhenItComesToNothing() {
        for (kind in listOf("a", "film-1")) {
            if (kind == "a") show()
            val before = watches(kind)
            tunes(before, "b", viewing(2))
            assertEquals("b", viewer.channel?.id)
            val found = CompletableDeferred<Unit>().also { lookups["gone"] = it }
            tunes(before, "gone", viewing(3))
            // Too late: nobody waits for it any more.
            viewer.pictureShown(channel("b"))
            rest()
            assertTrue(replies.isEmpty())
            found.complete(Unit)
            rest()
            assertTrue(replies.isEmpty(), "the channel from before has no picture yet")
            assertEquals(kind, viewer.channel?.id)
            picture()
            assertEquals("failed" to before, lastReply())
            assertEquals(before, told)
            assertFalse("b" in counted.values)
            replies.clear()
        }
    }

    @Test
    fun aChangeBackToTheChannelThatPlaysKeepsItsStreamUnderTheNewViewing() {
        show()
        val before = watches("a")
        tunes(before, "b", viewing(2))
        tunes(before, "a", viewing(3))
        picture()
        assertEquals("started" to viewing(3), lastReply())
        assertEquals(listOf("a"), counted.values.toList())
        stopAnswers["a"] = HttpStatusCode.Forbidden
        stops(viewing(3))
        assertEquals("started" to viewing(3), lastReply(), "its stream is still taken")
        stopAnswers.clear()
        rest(5)
        assertEquals("ended" to viewing(3), lastReply())
    }

    @Test
    fun aChannelThatOpensForTheOthersDoesNotOpenWhenTheAppComesBack() {
        show()
        val before = watches("a")
        tunes(before, "b", viewing(2))
        app.pause().stop()
        rest()
        assertEquals("failed", replies.last().result)
        app.restart().start().resume()
        rest()
        assertEquals("a", viewer.channel?.id)
        assertFalse("b" in counted.values)
    }

    private companion object {
        const val CLOCK = 1_800_000_000_000L

        fun iso(seconds: Long): String = Instant.ofEpochMilli(CLOCK).plusSeconds(seconds).toString()
    }
}
