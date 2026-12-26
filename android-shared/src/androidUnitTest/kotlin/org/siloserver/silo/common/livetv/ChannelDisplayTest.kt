package org.siloserver.silo.common.livetv

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.media3.datasource.DefaultHttpDataSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.siloserver.silo.common.player.HdrDisplayController
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.viewmodel.GuideUiState
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

private const val NOW = 1_767_290_400_000L

/** The TV's own mode, and those of films with 23.976, 24 and 25 pictures a second. */
private const val OWN = 60
private const val FILM = 23
private const val FILM_24 = 24
private const val FILM_25 = 25

/** The rate of [FILM] in the TV's 1080p mode, which a film of that size asks for by itself. */
private const val FILM_HD = 123

/** A film that does not say its rate. */
private const val UNKNOWN = 0

/** What a channel screen asks of the TV's display mode. The TV here needs a second and a half for each change. */
@RunWith(RobolectricTestRunner::class)
// SDK 29 for the display, as in HdrDisplayControllerTest.
@Config(sdk = [29])
class ChannelDisplayTest {
    class Page : ComponentActivity() {
        /** Every change of mode asked for. */
        val asked = mutableListOf<Int>()
        private var wanted = OWN

        override fun onWindowAttributesChanged(params: WindowManager.LayoutParams) {
            super.onWindowAttributesChanged(params)
            val mode = params.preferredDisplayModeId.takeIf { it != 0 } ?: OWN
            if (mode == wanted) return
            wanted = mode
            asked += mode
            Handler(Looper.getMainLooper()).postDelayed({ if (wanted == mode) showMode(mode) }, 1_500)
        }
    }

    /** The films of each channel, one after the other. */
    private val films = mapOf("1" to listOf(FILM, FILM, FILM_24), "2" to listOf(FILM), "3" to listOf(FILM_25), "4" to listOf(UNKNOWN), "5" to listOf(FILM_HD))
    private var filmSeconds = 3_600L
    private val opened = SystemClock.elapsedRealtime()
    private fun now() = NOW + SystemClock.elapsedRealtime() - opened
    /** Whether a live channel is refused at once. It tunes for ever otherwise. */
    private var refusesLive = false
    private val http = HttpClient(MockEngine) {
        engine {
            // On the test's clock. A thread of its own could answer after the time a refusal has.
            dispatcher = Dispatchers.Main
            addHandler {
                if (!refusesLive) awaitCancellation()
                respondError(HttpStatusCode.NotFound)
            }
        }
    }
    private val account = object : TokenManager by TokenManagerImpl() {
        override suspend fun snapshotCurrentScope() = AuthScopeSnapshot("s", "p", "http://127.0.0.1", null, identityGeneration = 1)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val server = LiveTvTestServer().apply {
        tuneAnswer = { id ->
            val turn = (now() - NOW) / 1_000 / filmSeconds
            val film = films[id]?.let { it.getOrElse(turn.toInt()) { _ -> it.last() } }
            if (film == null) ApiResult.Error(404, "not_found", "") else ApiResult.Success(
                TvTune(
                    "on_air", serverTime = iso(now()), lineupRevision = "r", fileId = "7", mediaItemId = "film-$film",
                    startPositionSeconds = 60.0, slotEndAt = iso(NOW + (turn + 1) * filmSeconds * 1_000),
                    program = TvProgram("$id-$turn", title = "Film"),
                ),
            )
        }
    }
    private val store = LiveTvStore(server, NoTvSettings, scope, ::now, { emptyFlow() })
    private val scheduled = LiveTvChannelViewModel(store, now = ::now)
    private val stream = LiveStreamPlayer(DefaultHttpDataSource.Factory())
    private val viewer = LiveViewer()
    private val app = Robolectric.buildActivity(Page::class.java)
    private val activity: Page = app.get()

    private fun iso(ms: Long) = formatEpochMillisRfc3339(ms)

    private fun show() {
        ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY, *listOf(OWN to 60f, FILM to 23.976f, FILM_24 to 24f, FILM_25 to 25f, FILM_HD to 23.976f).map { (id, rate) -> mode(id, rate) }.toTypedArray())
        showMode(OWN)
        app.setup()
        // A composition's waits run on the wall clock by default. These follow the test's clock.
        val clock = Dispatchers.Main + checkNotNull(AndroidUiDispatcher.Main[MonotonicFrameClock])
        val recomposer = Recomposer(clock)
        scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val page = ComposeView(activity)
        page.setParentCompositionContext(recomposer)
        page.setContent {
            // As on a TV, where the channel closes when the app goes.
            BindLiveViewer(viewer, stream, LiveTvV2Api(http, account, ApiV2Gate.Unrestricted), store, scheduled, activity, onLeft = {})
            val display = rememberChannelDisplay(viewer, scheduled)
            val state by scheduled.state.collectAsState()
            val station = viewer.channel
            if (station != null && station.mode != "live") {
                // A player for each program. It learns the film's picture rate a moment after it starts.
                val play = state.play?.takeIf { state.channelId == station.id }
                if (play == null) ScheduledChannelWaiting(viewer, scheduled) {} else key(play.mountKey) {
                    LaunchedEffect(Unit) {
                        delay(300)
                        val (width, height) = if (play.contentId == "film-$FILM_HD") 1920 to 1080 else 3840 to 2160
                        display.applyForMedia(width, height, RATES.getValue(play.contentId))
                        viewer.scheduledStatus = StreamStatus(loading = false)
                    }
                }
            }
        }
        activity.setContentView(page)
        rest()
    }

    private fun pick(id: String, mode: String = "scheduled", rest: Boolean = true) {
        viewer.watch(TvChannel(id, "Channel $id", mode = mode), GuideUiState()) { it() }
        if (rest) rest(3) else rest(millis = 100)
    }

    private fun rest(seconds: Int = 1, millis: Int = seconds * 1_000) = repeat(millis / 50) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        if (it % 4 == 0) Thread.sleep(2)
    }

    @AfterTest
    fun close() {
        viewer.close()
        rest()
        app.pause().stop().destroy()
        scheduled.session.close()
        stream.stop()
        rest()
        scope.cancel()
        http.close()
    }

    @Test
    fun aStepKeepsTheModeOrChangesItOnce() {
        show()
        pick("1")
        assertEquals(listOf(FILM), activity.asked)
        pick("2")
        assertEquals(listOf(FILM), activity.asked)
        pick("3")
        assertEquals(listOf(FILM, FILM_25), activity.asked)
        viewer.close()
        rest(3)
        assertEquals(listOf(FILM, FILM_25, OWN), activity.asked)
    }

    @Test
    fun aSmallerFilmOfTheSameRateKeepsTheModeAndALargerOneGetsItsOwn() {
        show()
        pick("1")
        pick("5")
        assertEquals(listOf(FILM), activity.asked)
        viewer.close()
        rest(3)
        pick("5")
        pick("1")
        assertEquals(listOf(FILM, OWN, FILM_HD, FILM), activity.asked)
        pick("5")
        assertEquals(listOf(FILM, OWN, FILM_HD, FILM), activity.asked)
    }

    @Test
    fun theNextProgramOfAChannelKeepsItToo() {
        filmSeconds = 10
        show()
        pick("1")
        assertEquals("1-0", scheduled.state.value.program?.id)
        rest(10)
        assertEquals("1-1", scheduled.state.value.program?.id)
        assertEquals(listOf(FILM), activity.asked)
        rest(10)
        assertEquals("1-2", scheduled.state.value.program?.id)
        assertEquals(listOf(FILM, FILM_24), activity.asked)
        viewer.close()
        rest(3)
        assertEquals(listOf(FILM, FILM_24, OWN), activity.asked)
    }

    @Test
    fun aStartThatFailsInPassingKeepsItUntilTheNextTry() {
        show()
        pick("1")
        val play = checkNotNull(scheduled.state.value.play)
        scheduled.session.playerStartFailed(play, transient = true)
        rest(8)
        assertEquals(play.playKey, scheduled.state.value.play?.playKey)
        assertEquals(listOf(FILM), activity.asked)
        // One that can't work gives it back.
        scheduled.session.playerStartFailed(checkNotNull(scheduled.state.value.play), transient = false)
        rest(2)
        assertEquals(listOf(FILM, OWN), activity.asked)
    }

    @Test
    fun aLiveChannelGetsTheTvsOwnModeButPassingOneDoesNot() {
        show()
        pick("1")
        pick("L", mode = "live", rest = false)
        pick("2")
        assertEquals(listOf(FILM), activity.asked)
        pick("L", mode = "live")
        assertEquals(listOf(FILM, OWN), activity.asked)
    }

    @Test
    fun aRefusedChannelGivesItBackUnlessTheViewerIsBackOnTheOneBefore() {
        refusesLive = true
        show()
        pick("1")
        // Refused at once: the channel before plays on.
        pick("L", mode = "live")
        assertEquals("1", viewer.channel?.id)
        assertEquals(listOf(FILM), activity.asked)
        pick("9")
        assertEquals("9", viewer.channel?.id)
        assertEquals(listOf(FILM, OWN), activity.asked)
    }

    @Test
    fun aFilmOfUnknownRateIsShownInTheTvsOwnMode() {
        show()
        pick("1")
        pick("4")
        assertEquals(listOf(FILM, OWN), activity.asked)
        pick("1")
        assertEquals(listOf(FILM, OWN, FILM), activity.asked)
    }

    @Test
    fun leavingTheAppGivesItBackAtOnce() {
        show()
        pick("1")
        app.pause().stop()
        assertEquals(listOf(FILM, OWN), activity.asked)
        app.restart().start().resume()
        rest(3)
        assertEquals(listOf(FILM, OWN), activity.asked)
    }

    @Test
    fun aFilmThatEndedJustBeforeIsNotTakenForTheTvsOwnMode() {
        show()
        val film = HdrDisplayController().apply { attach(activity); applyForMedia(3840, 2160, 25f) }
        rest(3)
        film.restore()
        // The TV still shows the film's mode when the channel's picture is there.
        pick("1", rest = false)
        rest(millis = 1_200)
        viewer.close()
        rest(3)
        assertEquals(listOf(FILM_25, OWN, FILM, OWN), activity.asked)
    }

    private companion object {
        val RATES = mapOf("film-$FILM" to 23.976f, "film-$FILM_24" to 24f, "film-$FILM_25" to 25f, "film-$UNKNOWN" to 0f, "film-$FILM_HD" to 23.976f)

        // Display.Mode has no public constructor.
        fun mode(id: Int, rate: Float): Display.Mode = ReflectionHelpers.callConstructor(
            Display.Mode::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, id),
            ClassParameter.from(Int::class.javaPrimitiveType, if (id == FILM_HD) 1920 else 3840),
            ClassParameter.from(Int::class.javaPrimitiveType, if (id == FILM_HD) 1080 else 2160),
            ClassParameter.from(Float::class.javaPrimitiveType, rate),
        )

        /** What the display itself says it runs in. */
        fun showMode(id: Int) {
            val type = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val global = ReflectionHelpers.callStaticMethod<Any>(type, "getInstance")
            val info = ReflectionHelpers.callInstanceMethod<Any>(global, "getDisplayInfo", ClassParameter.from(Int::class.javaPrimitiveType, Display.DEFAULT_DISPLAY))
            ReflectionHelpers.setField(info, "modeId", id)
            ReflectionHelpers.callInstanceMethod<Any>(
                Shadow.extract<Any>(global), "changeDisplay",
                ClassParameter.from(Int::class.javaPrimitiveType, Display.DEFAULT_DISPLAY), ClassParameter.from(info.javaClass, info),
            )
        }
    }
}
