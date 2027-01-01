package org.siloserver.silo.common.livetv

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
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
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.common.player.probe.LiveStreamActivity
import org.siloserver.silo.common.player.probe.PlayerMediaActivity
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel

/** The viewer, the real live player and the app's comings and goings. Nothing the viewer paused or closed plays again by itself. */
@RunWith(RobolectricTestRunner::class)
class LiveViewerPlaybackTest {
    class Page : ComponentActivity() {
        var rebuilding = false

        override fun isChangingConfigurations() = rebuilding || super.isChangingConfigurations()
    }

    private class LiveSession(val id: String, val channel: String) {
        var end: String? = null

        fun wire() = """{"id":"$id","channel_id":"$channel","state":"${if (end == null) "ready" else "ended"}",
            "heartbeat_interval_seconds":15,"timeshift_window_seconds":300,"end_reason":${end?.let { "\"$it\"" }},
            "master_url":"/api/v2/tv/live/s/$id/master.m3u8"}"""
    }

    /** Asks for a picture and never gets one, so nothing here depends on a player's timing. */
    private val media = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        start()
    }
    private val mediaClient = OkHttpClient()
    private val sessions = CopyOnWriteArrayList<LiveSession>()
    private val starts get() = sessions.map { it.channel }

    /** Each player asks for these before its first start. */
    @Volatile private var capabilityReads = 0

    /** Holds the answer to a start of the channel "refused". */
    private val refusal = CompletableDeferred<Unit>()
    private val owner = AuthScopeSnapshot("s", "p", "http://127.0.0.1:${media.port}", "pin", identityGeneration = 1)
    private val http = HttpClient(MockEngine) {
        install(ContentNegotiation) { json(SiloJson) }
        engine {
            dispatcher = Dispatchers.Main
            addHandler { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith("/playback/capabilities") -> {
                        capabilityReads++
                        answer("""{"installation_id":"d","allowed":true,"state":"available","protocol_versions":[3],"features":[]}""")
                    }
                    path.endsWith("/refused/session") -> {
                        refusal.await()
                        answer("""{"type":"tv_unsupported_source","title":"","status":422,"detail":""}""", HttpStatusCode.UnprocessableEntity)
                    }
                    request.method == HttpMethod.Post && path.endsWith("/session") -> {
                        val made = LiveSession("s${sessions.size + 1}", path.split('/').dropLast(1).last()).also { sessions += it }
                        answer(made.wire(), HttpStatusCode.Created)
                    }
                    request.method == HttpMethod.Delete -> {
                        sessions.first { path.endsWith("/${it.id}") }.end = "stopped"
                        respond("", HttpStatusCode.NoContent)
                    }
                    else -> {
                        val session = sessions.first { path.endsWith("/${it.id}") || path.contains("/${it.id}/") }
                        if (session.end != null && path.endsWith("/heartbeat")) {
                            answer("""{"type":"tv_session_ended","title":"","status":410,"detail":""}""", HttpStatusCode.Gone)
                        } else answer(session.wire())
                    }
                }
            }
        }
    }

    private fun MockRequestHandleScope.answer(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))

    private val api = LiveTvV2Api(
        http,
        object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = owner
        },
        ApiV2Gate.Unrestricted,
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val guideServer = LiveTvTestServer()
    private val store = LiveTvStore(guideServer, NoTvSettings, scope, { CLOCK }, { emptyFlow() })
    private val scheduled = LiveTvChannelViewModel(store, now = { CLOCK })
    private val liveActivity = LiveStreamActivity()
    private val stream = LiveStreamPlayer(OkHttpDataSource.Factory(mediaClient), liveActivity)
    private val viewer = LiveViewer()
    private val window = MutableStateFlow(false)

    /** Set as on a TV, which closes the channel when the app goes and shows it in the guide. */
    private var onLeft: ((String) -> Unit)? = null

    /** Whether the server answered the stop of the other kind of channel. */
    private var awaitStopped: suspend () -> Boolean = { true }
    private val app = Robolectric.buildActivity(Page::class.java).setup()
    private val activity: Page = app.get()

    private fun live(id: String) = TvChannel(id, "Live $id", mode = "live")

    private fun show(recomposer: Recomposer? = null) {
        val page = ComposeView(activity)
        recomposer?.let(page::setParentCompositionContext)
        page.setContent {
            BindLiveViewer(viewer, stream, api, store, scheduled, activity, onLeft, { awaitStopped() }, window)
            val state by scheduled.state.collectAsState()
            if (viewer.channel?.mode != "live" && state.play == null) ScheduledChannelWaiting(viewer, scheduled) {}
        }
        activity.setContentView(page)
        rest()
    }

    private fun pick(channel: TvChannel) {
        viewer.watch(channel, GuideUiState()) { it() }
        rest()
    }

    private fun home() {
        app.pause().stop()
        rest()
    }

    private fun back() {
        app.restart().start().resume()
        rest()
    }

    /** Lets everything that was set off come to rest. */
    private fun rest(seconds: Int = 1) = repeat(seconds * 20) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        if (it % 4 == 0) Thread.sleep(2)
    }

    @AfterTest
    fun close() {
        app.pause().stop().destroy()
        stream.stop()
        scheduled.session.close()
        rest()
        scope.cancel()
        http.close()
        mediaClient.dispatcher.executorService.shutdownNow()
        mediaClient.connectionPool.evictAll()
        media.shutdown()
    }

    @Test
    fun aLiveChannelPausedBeforeHomeStartsNothingUntilPlay() {
        show()
        pick(live("A"))
        assertEquals(listOf("A"), starts)
        stream.toggle()
        home()
        assertEquals("stopped", sessions.single().end)
        back()
        assertTrue(stream.state.value.paused)
        assertIs<LiveSessionState.Playing>(stream.state.value.live)
        assertEquals(listOf("A"), starts)

        stream.toggle()
        rest()
        assertEquals(listOf("A", "A"), starts)
    }

    @Test
    fun speedTestsWaitForALiveChannelAndNotForAPausedOrStoppedOne() {
        // What the speed test asks before it starts, and what stops one that runs.
        val mediaActive = PlayerMediaActivity(ActivePlayerHolder(), liveActivity, scope).active
        show()
        assertFalse(mediaActive.value)
        viewer.watch(live("A"), GuideUiState()) { it() }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(mediaActive.value, "It opens")
        rest()
        stream.toggle()
        rest()
        assertFalse(mediaActive.value, "A paused channel is like a paused film")
        stream.toggle()
        rest()
        assertTrue(mediaActive.value)

        // The page behind opens a channel of its own just before this one goes.
        liveActivity.report("another player", opensOrPlays = true)
        viewer.close()
        rest()
        assertTrue(mediaActive.value)
        liveActivity.report("another player", opensOrPlays = false)
        rest()
        assertFalse(mediaActive.value)

        pick(live("B"))
        assertTrue(mediaActive.value)
        sessions.last().end = "stopped_by_admin"
        rest(16)
        assertIs<LiveSessionState.Stopped>(stream.state.value.live)
        assertFalse(mediaActive.value, "It says why it stopped")
    }

    @Test
    fun aLiveChannelThatPlayedComesBackByItself() {
        show()
        pick(live("A"))
        home()
        back()
        assertEquals(listOf("A", "A"), starts)
        assertEquals("A", viewer.channel?.id)
    }

    @Test
    fun aScheduledChannelPausedBeforeHomePlaysNothingUntilPlay() {
        guideServer.tuneAnswer = {
            ApiResult.Success(
                TvTune(
                    "on_air", serverTime = iso(0), lineupRevision = "r", fileId = "7", mediaItemId = "film",
                    startPositionSeconds = 60.0, slotEndAt = iso(3_600), program = TvProgram("p", title = "Film"),
                ),
            )
        }
        show()
        pick(TvChannel("1", "Cinema", mode = "scheduled"))
        assertNotNull(scheduled.state.value.play)
        // As the library's player reports a pause.
        viewer.scheduledStatus = StreamStatus(loading = false, paused = true)
        home()
        back()
        assertNull(scheduled.state.value.play)
        assertEquals("p", scheduled.state.value.program?.id)
        assertEquals(StreamStatus(loading = false, paused = true), viewer.scheduledStatus)

        assertNotNull(viewer.scheduledToggle).invoke()
        rest()
        assertNotNull(scheduled.state.value.play)
        // "Go to live" is offered as well, and does the same.
        viewer.scheduledStatus = StreamStatus(loading = false, paused = true)
        home()
        back()
        assertNull(scheduled.state.value.play)
        assertNotNull(viewer.scheduledLive).invoke()
        rest()
        assertNotNull(scheduled.state.value.play)
        // Playing when the app goes away, it plays again on return.
        viewer.scheduledStatus = StreamStatus(loading = false)
        home()
        assertNull(scheduled.state.value.play)
        back()
        assertNotNull(scheduled.state.value.play)
    }

    @Test
    fun aChannelBetweenTwoPlayersIsTuningAndNotBroken() {
        guideServer.tuneAnswer = {
            ApiResult.Success(
                TvTune(
                    "on_air", serverTime = iso(0), lineupRevision = "r", fileId = "7", mediaItemId = "film",
                    startPositionSeconds = 0.0, slotEndAt = iso(3_600), program = TvProgram("p", title = "Film"),
                ),
            )
        }
        val page = ComposeView(activity)
        page.setContent {
            BindLiveViewer(viewer, stream, api, store, scheduled, activity, onLeft = onLeft, inWindow = window)
            // The player of the program before has just gone, and the next one is not in the tree yet.
            if (viewer.channel != null) ScheduledChannelWaiting(viewer, scheduled) {}
        }
        activity.setContentView(page)
        pick(TvChannel("1", "Cinema", mode = "scheduled"))
        assertNotNull(scheduled.state.value.play)
        assertEquals(StreamStatus(loading = true), viewer.scheduledStatus)
    }

    @Test
    fun aTvReturnsToTheGuideOnTheChannelThatPlayedAlsoWhenItsPlayerClosedFirst() {
        val shown = mutableListOf<String>()
        onLeft = { shown += it }
        show()
        pick(live("A"))
        home()
        back()
        assertNull(viewer.channel)
        // The library's player leaves on the same event, and hears it first.
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) viewer.close() })
        pick(TvChannel("1", "Cinema", mode = "scheduled"))
        pick(TvChannel("2", "Drama", mode = "scheduled"))
        home()
        back()
        assertNull(viewer.channel)
        // Closed by the viewer, it is not where they were when the app goes away again.
        home()
        assertEquals(listOf("A", "2"), shown)
    }

    @Test
    fun closingTheSmallWindowClosesTheChannel() {
        show()
        pick(live("A"))
        @Suppress("DEPRECATION")
        activity.enterPictureInPictureMode()
        window.value = true
        rest()
        home()
        assertEquals("A", viewer.channel?.id)
        window.value = false
        rest()
        assertNull(viewer.channel)
        back()
        assertEquals(listOf("A"), starts)
    }

    @Test
    fun aChannelThatWasStoppedStaysSoUntilTheViewerPicksIt() {
        show()
        pick(live("A"))
        sessions.single().end = "stopped_by_admin"
        rest(16)
        val stopped = LiveSessionState.Stopped("A", LiveStop.StoppedByAdmin, started = false)
        assertEquals(stopped, stream.state.value.live)
        home()
        back()
        assertEquals(stopped, stream.state.value.live)
        // A change of text size builds the page anew. The player stays.
        activity.rebuilding = true
        show()
        activity.rebuilding = false
        assertEquals(stopped, stream.state.value.live)
        assertEquals(listOf("A"), starts)

        pick(live("A"))
        assertEquals(listOf("A", "A"), starts)
    }

    /** An account may have one stream only. */
    @Test
    fun aChannelOfTheOtherKindStartsOnceTheOneBeforeHasStopped() {
        val cinema = TvChannel("1", "Cinema", mode = "scheduled")
        show()
        pick(live("A"))
        val answer = CompletableDeferred<Boolean>()
        awaitStopped = { answer.await() }
        pick(cinema)
        assertNull(scheduled.state.value.channelId)
        answer.complete(true)
        rest()
        assertEquals("1", scheduled.state.value.channelId)

        // The server is out of reach, so nobody knows whether the stream is free.
        awaitStopped = { false }
        pick(live("B"))
        assertEquals(listOf("A"), starts)
        assertIs<LiveSessionState.Stopped>(stream.state.value.live)
        // Nor for the next one.
        pick(live("C"))
        assertEquals(listOf("A"), starts)
        awaitStopped = { true }
        pick(live("D"))
        assertEquals(listOf("A", "D"), starts)
    }

    @Test
    fun aRefusalThatArrivesAsTheViewerMovesOnDoesNotStopTheNextChannel() {
        val frames = BroadcastFrameClock()
        val recomposer = Recomposer(Dispatchers.Main + frames)
        scope.launch(Dispatchers.Main + frames) { recomposer.runRecomposeAndApplyChanges() }
        show(recomposer)
        fun draw() = repeat(3) {
            frames.sendFrame(System.nanoTime())
            rest()
        }
        viewer.watch(live("refused"), GuideUiState()) { it() }
        draw()

        // The page has yet to be drawn for the next channel when the refusal of this one is heard.
        viewer.watch(live("B"), GuideUiState()) { it() }
        refusal.complete(Unit)
        rest()
        assertIs<LiveSessionState.Stopped>(stream.state.value.live)
        assertFalse(viewer.liveStopped)
        draw()
        assertEquals(listOf("B"), starts)
    }

    @Test
    fun aPickAfterALongPauseStartsOnlyTheChannelPicked() {
        show()
        pick(live("A"))
        stream.toggle()
        sessions.single().end = "expired"
        rest(16)
        assertEquals(listOf("A"), starts)
        pick(live("B"))
        assertEquals(listOf("A", "B"), starts)
        assertEquals(1, capabilityReads)

        stream.toggle()
        home()
        back()
        pick(live("C"))
        assertEquals(listOf("A", "B", "C"), starts)
        assertEquals(2, capabilityReads)
        assertFalse(stream.state.value.paused)
    }

    @Test
    fun aLinkOpensItsChannelOnceAlsoAfterAndroidKilledTheApp() {
        val lookups = mutableListOf<String>()
        guideServer.lookup = { id -> ApiResult.Success(live(id).also { lookups += id }) }
        val catalog = CatalogRepository(CatalogApi(http))
        val guide = org.siloserver.silo.viewmodel.LiveTvGuideViewModel(store, catalog)
        fun page(state: Bundle?) = Robolectric.buildActivity(ComponentActivity::class.java).create(state).start().resume()
        fun viewerOf(page: org.robolectric.android.controller.ActivityController<ComponentActivity>) =
            ViewModelProvider(page.get())[LiveViewer::class.java]

        val first = page(null)
        val watched = viewerOf(first)
        watched.openInitialChannel("A", store, guide) { it() }
        rest()
        assertEquals("A", watched.channel?.id)
        watched.close()
        val saved = Bundle()
        first.pause().stop().saveInstanceState(saved).destroy()

        val second = page(saved)
        val restored = viewerOf(second)
        assertTrue(restored !== watched)
        restored.openInitialChannel("A", store, guide) { error("nobody asked for it") }
        rest()
        assertNull(restored.channel)
        assertNull(restored.linkState)
        assertEquals(listOf("A"), lookups)
        second.pause().stop().destroy()
    }

    private companion object {
        const val CLOCK = 1_800_000_000_000L

        fun iso(seconds: Long) = Instant.ofEpochMilli(CLOCK).plusSeconds(seconds).toString()
    }
}
