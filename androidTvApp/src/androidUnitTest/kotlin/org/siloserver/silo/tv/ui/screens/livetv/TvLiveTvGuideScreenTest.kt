package org.siloserver.silo.tv.ui.screens.livetv

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.common.livetv.LiveSpan
import org.siloserver.silo.common.livetv.LiveStreamPlayer
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.LiveViewerLayout
import org.siloserver.silo.common.livetv.StreamStatus
import org.siloserver.silo.common.player.DisplayModeSwitchGuard
import org.siloserver.silo.common.player.SleepTimerController
import org.siloserver.silo.livetv.GuideView
import org.siloserver.silo.livetv.PlayerRows
import org.siloserver.silo.livetv.RecentChannelIds
import org.siloserver.silo.livetv.GuideViewPreference
import org.siloserver.silo.livetv.LiveTvSettings
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.TvFrame
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvChannelList
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvCollectionList
import org.siloserver.silo.model.livetv.TvGroupList
import org.siloserver.silo.model.livetv.TvGuideCell
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvGuideRow
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvListPosition
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvOnNowSlot
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.network.apiv2.LiveTvApi
import org.siloserver.silo.network.apiv2.LiveTvV2Api
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.tv.ui.shell.TvLiveNavigation
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.LiveTvChannelViewModel
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val HALF_HOUR = 30 * 60_000L

/** Ten past a half hour on the server, whatever the machine's clock says. */
private const val OPENED_AT = 1_767_290_400_000L + 10 * 60_000L

/** Where the remote is in the guide of a TV: the real screen, driven by keys, over a lineup of thousands of channels. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w960dp-h540dp-land-television")
class TvLiveTvGuideScreenTest {
    // In touch mode a button does not take focus. Set before the window opens.
    @get:Rule(order = 0)
    val keysNotTouch = object : ExternalResource() {
        override fun before() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    }

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private var serverMs = OPENED_AT
    private val api = Api()
    private var zone: String? = null
    private val settings = object : LiveTvSettings {
        override suspend fun effective(keys: List<String>) = ApiResult.Success(
            zone?.let { mapOf("tv.timezone" to EffectiveSettingValue("tv.timezone", JsonPrimitive(it), source = "profile")) }.orEmpty(),
        )

        override suspend fun writeLastChannel(channelId: String) = ApiResult.Success(Unit)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = LiveTvStore(api, settings, scope, System::currentTimeMillis, { emptyFlow() })
    private val client = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
    private val holder = ViewModelStore()
    private var viewModel by mutableStateOf<LiveTvGuideViewModel?>(null)
    private val restoration = StateRestorationTester(rule)

    @Before
    fun menuOfTheShell() {
        val entry = MutableStateFlow<ServerEntry?>(null)
        val registry = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, _ ->
            check(method.name == "getActiveEntry") { method.name }
            entry
        } as ServerRegistry
        startKoin { modules(module { single<ServerRegistry> { registry } }) }
    }

    @After
    fun close() {
        holder.clear()
        scope.cancel()
        client.close()
        stopKoin()
    }

    @Test
    fun theHalfHourLeavesTheRemoteOnTheProgramItWasOn() {
        open(GuideView.FullGuide)
        press(Key.DirectionDown, times = 3)
        assertOn("Chan3.", "Film")

        // The film began before the hours now shown. It is still the one before what comes next.
        serverMs += HALF_HOUR
        guideChanged()
        assertOn("Chan3.", "Film")
        press(Key.DirectionRight)
        assertOn("Chan3.", "Show 0")
    }

    /** In Arabic and Hebrew the hours run from right to left, as in the phone's guide. */
    @Test
    fun inAMirroredLayoutLeftGoesToLaterPrograms() {
        direction = LayoutDirection.Rtl
        open(GuideView.FullGuide)
        press(Key.DirectionDown, times = 3)
        press(Key.DirectionLeft)
        assertOn("Chan3.", "Show 0")
        press(Key.DirectionRight)
        assertOn("Chan3.", "Film")
    }

    @Test
    fun everyPressCountsWhenTheyComeFasterThanTheScreenIsDrawn() {
        open(GuideView.FullGuide)
        rule.onAllNodes(isRoot()).onFirst().performKeyInput { repeat(25) { pressKey(Key.DirectionDown) } }
        settle()
        assertOn("Chan25.")
    }

    @Test
    fun aChannelLookedUpLateDoesNotTakeBackThePressesSince() {
        open(GuideView.FullGuide)
        press(Key.DirectionDown, times = 10)
        val lookup = CompletableDeferred<Unit>()
        api.lookupGate = lookup
        api.revision = "changed"
        var at = 10
        while (api.guides.last().around == null && at < 60) {
            press(Key.DirectionDown)
            at++
        }
        press(Key.DirectionDown, times = 8)
        lookup.complete(Unit)
        settle()
        assertOn("Chan${at + 8}.")
    }

    @Test
    fun theRemoteReturnsToAListThatWasReadAnewUnderIt() {
        for (view in GuideView.entries) {
            open(view)
            press(Key.DirectionDown)
            val before = focused()
            assertTrue(before.any { "Chan" in it }, "$before")

            // The profile's time zone arrives after the first rows: both lists are opened again.
            val rows = CompletableDeferred<Unit>()
            api.gate = rows
            zone = if (zone == null) "Europe/Berlin" else "Asia/Tokyo"
            store.reloadLineup()
            settle()
            assertTrue(focused().none { "Chan" in it }, "${focused()}")
            api.gate = null
            rows.complete(Unit)
            settle()
            assertOn(before.first { "Chan" in it }.substringBefore('.') + ".")
        }
    }

    @Test
    fun theRemoteGoesToTheFiltersWhenTheLastFavoriteLeavesUnderIt() {
        for (view in GuideView.entries) {
            api.favorites = 1
            open(view)
            viewModel!!.setFilter(GuideFilter.Favorites)
            settle()
            assertOn("Chan0.")

            api.favorites = 0
            guideChanged()
            // The way out of the empty list, which leads to the first channel of all.
            assertOn("Clear")
            press(Key.DirectionCenter)
            assertOn("Chan0.")
        }
    }

    @Test
    fun clearLeadsToTheFirstChannelUnlessTheViewerGoesOn() {
        for (view in GuideView.entries) {
            api.favorites = 3
            open(view)
            viewModel!!.setFilter(GuideFilter.Favorites)
            settle()
            goBack()
            press(Key.DirectionRight, times = if (view == GuideView.OnNow) 1 else 2)
            assertOn("Clear")
            val rows = CompletableDeferred<Unit>()
            api.gate = rows
            press(Key.DirectionCenter)
            press(Key.DirectionUp)
            assertOn("Live")
            rows.complete(Unit)
            api.gate = null
            settle()
            assertOn("Live")

            // A search that finds nothing within an empty list: Clear takes the one, then the other.
            api.favorites = 0
            viewModel!!.setFilter(GuideFilter.Favorites)
            viewModel!!.search("nothing")
            settle()
            press(Key.DirectionDown)
            press(Key.DirectionRight, times = if (view == GuideView.OnNow) 1 else 2)
            assertOn("Clear search")
            press(Key.DirectionCenter)
            assertOn("Clear")
            press(Key.DirectionCenter)
            assertOn("Chan0.")
            assertEquals(GuideFilter.All, viewModel!!.state.value.filter)
        }
    }

    @Test
    fun aFailedReadLeadsToRetryAndFromThereToTheChannels() {
        for (view in GuideView.entries) {
            api.fails = false
            open(view)
            viewModel!!.setFilter(GuideFilter.Favorites)
            settle()
            goBack()
            press(Key.DirectionRight, times = if (view == GuideView.OnNow) 1 else 2)
            assertOn("Clear")
            api.fails = true
            press(Key.DirectionCenter)
            rule.onNodeWithText("Retry").assertIsFocused()
            api.fails = false
            press(Key.DirectionCenter)
            settle()
            assertOn("Chan0.")
        }
    }

    @Test
    fun theRemoteGoesAlongWhenTheGuideJumpsToAChannel() {
        for (view in GuideView.entries) {
            open(view)
            press(Key.DirectionDown)
            // Held already, and far away.
            for (channel in listOf(20, 900)) {
                viewModel!!.goTo("c$channel")
                settle()
                assertOn("Chan$channel.")
            }
        }
        // Choosing the guide starts it over, though the rows held begin far down the lineup.
        viewModel!!.setView(GuideView.FullGuide)
        settle()
        goBack()
        press(Key.DirectionCenter)
        assertOn("Chan0.", "Film")
    }

    @Test
    fun backLeadsToTheControlsAndDownFromThereToTheSameChannel() {
        open(GuideView.FullGuide)
        press(Key.DirectionDown, times = 12)
        goBack()
        assertOn("Guide")
        press(Key.DirectionDown)
        assertOn("Chan12.")

        // Choosing the view on screen starts it over: the first channel, at now.
        press(Key.DirectionRight, times = 3)
        assertOn("Chan12.", "Show 2")
        goBack()
        press(Key.DirectionCenter)
        assertOn("Chan0.", "Film")

        // Nothing lies between the first channel and the controls.
        press(Key.DirectionUp)
        assertOn("Guide")
        press(Key.DirectionDown)
        assertOn("Chan0.", "Film")

        press(Key.DirectionUp)
        press(Key.DirectionRight)
        assertOn("On Now")
        press(Key.DirectionCenter)
        assertEquals(GuideView.OnNow, viewModel!!.state.value.view)
        assertOn("Chan")
        press(Key.DirectionUp)
        assertOn("On Now")
        goBack()
        assertOn("Live")
    }

    @Test
    fun theGuideOpensWhereItWasAfterTheSystemEndedTheApp() {
        open(GuideView.FullGuide)
        viewModel!!.setFilter(GuideFilter.Favorites)
        viewModel!!.setFilter(GuideFilter.All)
        settle()
        press(Key.DirectionDown, times = 30)
        assertOn("Chan30.")

        viewModel = newViewModel(GuideView.FullGuide)
        restoration.emulateSavedInstanceStateRestore()
        settle()
        assertOn("Chan30.")
    }

    @Test
    fun aHeldLeftStopsAtNowThoughNothingOnTheWayIsRead() {
        open(GuideView.FullGuide)
        press(Key.DirectionRight, times = 12)
        assertOn("Chan0.", "Show 11")
        val hours = CompletableDeferred<Unit>()
        api.gate = hours
        rule.onAllNodes(isRoot()).onFirst().performKeyInput {
            keyDown(Key.DirectionLeft)
            advanceEventTime(4_000)
            keyUp(Key.DirectionLeft)
        }
        settle()
        api.gate = null
        hours.complete(Unit)
        settle()
        // On the program, not on the channel beside it and not in yesterday.
        assertOn("Chan0.", "Film", "on now")
        press(Key.DirectionLeft)
        assertTrue(focused().none { "Film" in it }, "${focused()}")
    }

    @Test
    fun lettingGoOfAHeldSelectLeavesTheDetailsOpen() {
        for (view in GuideView.entries) {
            watched.clear()
            open(view)
            select(KeyEvent.ACTION_DOWN)
            select(KeyEvent.ACTION_DOWN, repeat = 1)
            settle()
            rule.onNodeWithText("Watch channel").assertIsFocused()

            // The key is still down, and its repeats and release reach the details.
            select(KeyEvent.ACTION_DOWN, repeat = 2)
            select(KeyEvent.ACTION_UP)
            settle()
            assertTrue(watched.isEmpty(), "$view tuned $watched")
            rule.onNodeWithText("Watch channel").assertIsFocused()

            select(KeyEvent.ACTION_DOWN)
            select(KeyEvent.ACTION_UP)
            settle()
            assertEquals(listOf("c0"), watched, "$view")
        }
    }

    @Test
    fun theFirstSelectCountsInDetailsTheMenuKeyOpened() {
        open(GuideView.FullGuide)
        press(Key.Menu)
        rule.onNodeWithText("Watch channel").assertIsFocused()
        select(KeyEvent.ACTION_DOWN)
        select(KeyEvent.ACTION_UP)
        settle()
        assertEquals(listOf("c0"), watched)
    }

    @Test
    fun aSearchThatIsNotFinishedSaysSoInsteadOfNoResults() {
        for (view in GuideView.entries) {
            api.searching = true
            open(view)
            viewModel!!.search("comet")
            settle()
            rule.onNodeWithText("Checking program titles…").assertExists()
            rule.onNodeWithText("No results").assertDoesNotExist()

            api.searching = false
            rule.waitUntil(timeoutMillis = 5_000) {
                settle()
                rule.onAllNodesWithText("Checking program titles…").fetchSemanticsNodes().isEmpty()
            }
            rule.onNodeWithText("No results").assertExists()
        }
    }

    @Test
    fun aLiveBroadcastIsMarkedWhereItIsNamed() {
        api.mark = { it.copy(isLive = true, isNew = true) }
        open(GuideView.OnNow)
        assertOn("Chan0.", "Film, Live")
        open(GuideView.FullGuide)
        assertOn("Chan0.", "Film, Live")
        // Above the grid. The menu's own tab is called Live too.
        val liveMark = hasText("Live") and hasClickAction().not()
        rule.onNode(liveMark).assertExists()
        press(Key.DirectionRight)
        assertOn("Show 0, New")
        rule.onNodeWithText("New").assertExists()
        rule.onNode(liveMark).assertDoesNotExist()
    }

    @Test
    fun thePauseKeyOpensTheControlsWhichStayUntilBackAndThenSayPaused() {
        openPlayer()
        rule.onNodeWithContentDescription("Pause").assertDoesNotExist()
        pressPause()
        assertTrue(paused)
        rule.onNodeWithContentDescription("Play").assertIsFocused()
        // Longer than they stay over a channel that plays.
        rule.mainClock.advanceTimeBy(20_000)
        settle()
        rule.onNodeWithContentDescription("Play").assertIsFocused()

        goBack()
        rule.onNodeWithContentDescription("Play").assertDoesNotExist()
        rule.onNodeWithText("Paused").assertExists()
        // The press that opens the controls presses nothing in them.
        press(Key.DirectionCenter)
        assertTrue(paused)
        rule.onNodeWithContentDescription("Play").assertIsFocused()
        press(Key.DirectionCenter)
        assertTrue(!paused && !viewer.drawer, "paused $paused, channels ${viewer.drawer}")
    }

    @Test
    fun aScheduledChannelOnItsWayHasNoControlsYet() {
        tuning = true
        openPlayer()
        press(Key.DirectionCenter)
        rule.onNodeWithContentDescription("Pause").assertDoesNotExist()
        tuning = false
        settle()
        press(Key.DirectionCenter)
        rule.onNodeWithContentDescription("Pause").assertIsFocused()
    }

    @Test
    fun aHeldLeftOverThePictureRunsUntilOkAndOnlyThenGoesThere() {
        span = LiveSpan(start = 0.0, live = 600.0, position = 300.0, lag = LiveSpan.SCHEDULED_LAG)
        openPlayer()
        remote(KeyEvent.KEYCODE_DPAD_LEFT, hold = true)
        assertTrue(seeks.isEmpty(), "A hold skipped first: $seeks")
        rule.onNodeWithText("-1×").assertExists()
        rule.onNodeWithContentDescription("Pause").assertDoesNotExist()
        // Pressed again, it changes speed. Up and Down do nothing.
        remote(KeyEvent.KEYCODE_DPAD_LEFT)
        rule.onNodeWithText("-2×").assertExists()
        remote(KeyEvent.KEYCODE_DPAD_UP)
        rule.onNodeWithText("-2×").assertExists()

        goBack()
        rule.onNodeWithText("-2×").assertDoesNotExist()
        assertTrue(seeks.isEmpty() && viewer.channel != null, "Back only drops the run")

        remote(KeyEvent.KEYCODE_DPAD_LEFT, hold = true)
        remote(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1, seeks.size)
        rule.onNodeWithContentDescription("Pause").assertIsFocused()

        goBack()
        remote(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(290.0, seeks.last(), "A tap skips by the profile's step")
    }

    @Test
    fun theChaptersOfAScheduledProgramOpenAtTheCurrentOneAndFollowTheClock() {
        span = LiveSpan(start = 0.0, live = 250.0, position = 250.0, lag = LiveSpan.SCHEDULED_LAG)
        picture.chapters = List(4) { VersionChapter(index = it, title = "Part ${it + 1}", startSeconds = it * 100.0) }
        openPlayer()
        press(Key.DirectionCenter)
        press(Key.DirectionRight, times = 2)
        assertOn("Playback")
        press(Key.DirectionCenter)
        assertOn("Chapters")
        press(Key.DirectionCenter)
        assertOn("Part 3")
        press(Key.DirectionRight)
        assertOn("Part 4", "Not aired yet")
        span = span!!.copy(live = 310.0)
        rule.mainClock.advanceTimeBy(1_500)
        settle()
        assertOn("Part 4")
        assertTrue(focused().none { "Not aired yet" in it }, "${focused()}")

        // Back leads one level up at a time.
        goBack()
        assertOn("Chapters")
        press(Key.DirectionCenter)
        press(Key.DirectionLeft)
        press(Key.DirectionCenter)
        assertEquals(listOf(100.0), seeks)
        assertOn("Playback")
    }

    @Test
    fun aLiveBroadcastIsNotMarkedBesideThePlayersOwnLive() {
        api.mark = { it.copy(isLive = true) }
        openPlayer()
        press(Key.DirectionCenter)
        rule.onNodeWithText("Film", useUnmergedTree = true).assertExists()
        rule.onAllNodesWithText("Live", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun thePlayersTitleNamesTheTypeOfProgramAlsoWithoutAnotherLine() {
        api.mark = { it.copy(kind = "movie") }
        openPlayer()
        press(Key.DirectionCenter)
        rule.onNodeWithText("Movie", useUnmergedTree = true).assertExists()
    }

    @Test
    fun aDisplayModeSwitchDoesNotPauseTheChannelAndTheRemoteStillDoes() {
        openPlayer()
        fun pause(device: Int) = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0, 0, device, 0)
        rule.runOnIdle {
            DisplayModeSwitchGuard.setSoloPlaybackActive(true)
            try {
                DisplayModeSwitchGuard.markSwitched()
                assertTrue(transport(pause(KeyCharacterMap.VIRTUAL_KEYBOARD)))
                assertFalse(paused, "nobody pressed Pause")
                transport(pause(device = 3))
                assertTrue(paused, "the viewer did")
            } finally {
                DisplayModeSwitchGuard.setSoloPlaybackActive(false)
            }
        }
    }

    @Test
    fun leavingThePlayerClosesTheChannelAndTheGuideStandsOnIt() {
        openPlayer("c40")
        goBack()
        assertNull(viewer.channel)
        assertOn("Chan40")

        rule.runOnIdle { viewer.watch(TvChannel("c90", "Chan90", "90", mode = "scheduled"), viewModel!!.state.value) { it() } }
        settle()
        rule.runOnIdle { transport(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_GUIDE)) }
        settle()
        assertNull(viewer.channel)
        assertEquals(GuideView.FullGuide, viewModel!!.state.value.view)
        assertOn("Chan90")
    }

    private lateinit var backPresses: OnBackPressedDispatcher

    private fun goBack() {
        rule.runOnIdle { backPresses.onBackPressed() }
        settle()
    }

    private var paused by mutableStateOf(false)
    private var tuning by mutableStateOf(false)
    private var transport: (KeyEvent) -> Boolean = { false }
    private var span: LiveSpan? = null
    private val seeks = mutableListOf<Double>()
    private val picture = TvChannelPicture()

    /** A key as the activity hands it to the player, before what has focus. */
    private fun remote(key: Int, hold: Boolean = false) {
        val at = SystemClock.uptimeMillis()
        rule.runOnIdle { transport(KeyEvent(at, at, KeyEvent.ACTION_DOWN, key, 0)) }
        if (hold) settle()
        rule.runOnIdle { transport(KeyEvent(at, at, KeyEvent.ACTION_UP, key, 0)) }
        settle()
    }

    private fun pressPause() {
        rule.runOnIdle { transport(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)) }
        settle()
    }

    /** The TV player on a scheduled channel, whose picture is only a state here. */
    private fun openPlayer(id: String = "c1") {
        store.noteClockOffset(serverMs - System.currentTimeMillis())
        viewModel = newViewModel(GuideView.FullGuide)
        val scheduled = LiveTvChannelViewModel(store).also { holder.put("scheduled", it) }
        val stream = LiveStreamPlayer(DefaultHttpDataSource.Factory()).also { holder.put("stream", it) }
        val sleepTimer = SleepTimerController(scope)
        val rows = PlayerRows(store, object : RecentChannelIds {
            override fun load() = emptyList<String>()
            override fun save(ids: List<String>) = Unit
        }, scope)
                viewer.watch(TvChannel(id, "Chan${id.drop(1)}", id.drop(1), mode = "scheduled"), viewModel!!.state.value) { it() }
        rule.setContent {
            backPresses = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            LiveViewerLayout(
                tv = true, viewer = viewer, stream = stream,
                api = LiveTvV2Api(client, TokenManagerImpl(), ApiV2Gate.Unrestricted),
                store = store, guide = viewModel!!, scheduled = scheduled, owner = LocalLifecycleOwner.current,
                requestPlay = { it() }, onExit = {}, backHandler = { enabled, action -> BackHandler(enabled, action) },
                onClosePlayer = { viewer.leave(viewModel!!) }, onOpenGuide = { viewer.leave(viewModel!!, GuideView.FullGuide) },
                listing = { watch -> TvLiveTvGuideScreen(viewModel!!, {}, watch, {}, TvLiveNavigation(), true, {}) },
                scheduledVideo = {
                    val status = StreamStatus(loading = tuning, paused = paused)
                    SideEffect {
                        viewer.scheduledToggle = { paused = !paused }
                        viewer.scheduledSpan = { span }
                        viewer.scheduledSeek = { seeks += it }
                        viewer.scheduledStatus = status
                    }
                },
                bindTransport = { transport = it },
                tvControls = { TvChannelControls(it, picture, rows, store, sleepTimer, 10, 30) },
            )
        }
        settle()
    }

    /** Counts the screens opened. One restored after the app ended is the same screen with another view model. */
    private var screen by mutableIntStateOf(0)
    private val viewer = LiveViewer()
    private val watched = mutableListOf<String>()
    private var direction = LayoutDirection.Ltr

    private fun open(view: GuideView) {
        store.noteClockOffset(serverMs - System.currentTimeMillis())
        viewModel = newViewModel(view)
        screen += 1
        if (screen == 1) restoration.setContent {
            backPresses = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                key(screen) { TvLiveTvGuideScreen(viewModel!!, {}, { watched += it }, {}, TvLiveNavigation(), true, {}) }
            }
        }
        settle()
    }

    private fun newViewModel(view: GuideView): LiveTvGuideViewModel {
        val preference = object : GuideViewPreference {
            override fun read() = view
            override fun write(view: GuideView) = Unit
        }
        return LiveTvGuideViewModel(store, CatalogRepository(CatalogApi(client)), System::currentTimeMillis, preference)
            .also { holder.put("guide", it) }
    }

    /** The server says its programs or channels changed. */
    private fun guideChanged() {
        store.noteClockOffset(serverMs - System.currentTimeMillis())
        runBlocking { store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, api.revision)) }
        settle()
    }

    private fun press(key: Key, times: Int = 1) {
        repeat(times) {
            rule.onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(key) }
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
        }
        settle()
    }

    /** One event of the Select key, for the window in front. */
    private fun select(action: Int, repeat: Int = 0) {
        val event = KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_DPAD_CENTER, repeat)
        rule.onAllNodes(isRoot()).onLast().performKeyPress(androidx.compose.ui.input.key.KeyEvent(event))
    }

    private fun settle() = repeat(6) {
        shadowOf(Looper.getMainLooper()).idle()
        rule.mainClock.advanceTimeBy(100)
        rule.waitForIdle()
    }

    /** What a screen reader would name as focused. */
    private fun focused(): List<String> = rule.onAllNodes(isFocused(), useUnmergedTree = true).fetchSemanticsNodes().map { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString()
            ?: node.children.joinToString { it.config.getOrNull(SemanticsProperties.Text)?.joinToString().orEmpty() }
    }

    private fun assertOn(vararg words: String) =
        assertTrue(focused().any { name -> words.all { it in name } }, "expected ${words.toList()}, was ${focused()}")

    private inner class Api : LiveTvApi {
        var revision = "first"
        var favorites = 3

        /** Holds every list answer, or only the ones that say where a channel is now. */
        var gate: CompletableDeferred<Unit>? = null
        var lookupGate: CompletableDeferred<Unit>? = null
        val guides = mutableListOf<TvGuideQuery>()

        /** Every list answer is an error. */
        var fails = false

        /** A search finds nothing, and the server is still looking. */
        var searching = false
        var mark: (TvProgram) -> TvProgram = { it }

        private val total = 5_000
        private val filmStart = OPENED_AT - OPENED_AT % HALF_HOUR - 4 * HALF_HOUR
        private val filmEnd = filmStart + 8 * HALF_HOUR

        private fun channel(index: Int) = TvChannel(id = "c$index", name = "Chan$index", number = "$index", mode = "live")
        private fun iso(ms: Long) = formatEpochMillisRfc3339(ms)
        private fun countOf(favoritesOnly: Boolean, search: String?) = when {
            !search.isNullOrBlank() -> 0
            favoritesOnly -> favorites
            else -> total
        }

        override suspend fun guide(query: TvGuideQuery): ApiResult<TvGuidePage> {
            if (fails) return ApiResult.Error(500, "internal", "")
            guides += query
            val count = countOf(query.favoritesOnly, query.search)
            val offset = query.around?.let { (it.drop(1).toInt() - query.limit / 2).coerceAtLeast(0) } ?: query.offset
            // One film for four hours, then shows of an hour each.
            val programs = listOf("Film" to (filmStart to filmEnd)) +
                List(24) { "Show $it" to (filmEnd + it * 2 * HALF_HOUR to filmEnd + (it + 1) * 2 * HALF_HOUR) }
            val rows = (offset until minOf(offset + query.limit, count)).map { index ->
                val gap = TvGuideCell(iso(query.startMs), iso(filmStart), TvGuideCell.STATUS_UNAVAILABLE).takeIf { query.startMs < filmStart }
                TvGuideRow(channel(index), listOfNotNull(gap) + programs.filter { (_, span) ->
                    span.second > query.startMs && span.first < query.endMs
                }.map { (title, span) ->
                    val (start, end) = span
                    TvGuideCell(
                        iso(maxOf(start, query.startMs)), iso(minOf(end, query.endMs)), TvGuideCell.STATUS_PROGRAM,
                        mark(TvProgram("$index-$start", "c$index", iso(start), iso(end), title)),
                    )
                })
            }
            val page = TvGuidePage(
                rows, lineupRevision = revision, start = iso(query.startMs), end = iso(query.endMs),
                serverTime = iso(serverMs), position = TvListPosition(offset, count), searchPartial = searching,
            )
            gate?.await()
            if (query.around != null) lookupGate?.await()
            return ApiResult.Success(page)
        }

        override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> {
            if (fails) return ApiResult.Error(500, "internal", "")
            val count = countOf(query.favoritesOnly, query.search)
            val offset = query.around?.let { (it.drop(1).toInt() - query.limit / 2).coerceAtLeast(0) } ?: query.offset
            val items = (offset until minOf(offset + query.limit, count)).map {
                TvOnNowItem(channel(it), TvOnNowSlot(mark(TvProgram("n$it", "c$it", iso(filmStart), iso(filmEnd), "Film"))))
            }
            val page = TvOnNowPage(
                items, lineupRevision = revision, serverTime = iso(serverMs), position = TvListPosition(offset, count), searchPartial = searching,
            )
            gate?.await()
            return ApiResult.Success(page)
        }

        override suspend fun capabilities() = ApiResult.Success(TvCapabilities("available", true))
        override suspend fun homeRows() = ApiResult.Success(TvHomeRows())
        override suspend fun channels(query: TvChannelQuery) =
            ApiResult.Success(TvChannelList(listOf(channel(0)), revision, position = TvListPosition(0, total)))
        override suspend fun groups() = ApiResult.Success(TvGroupList(emptyList(), revision))
        override suspend fun channel(channelId: String) = missing
        override suspend fun collections(includeHidden: Boolean) = ApiResult.Success(TvCollectionList(emptyList(), revision))
        override suspend fun program(programId: String) = missing
        override suspend fun tune(channelId: String) = ApiResult.Success(
            TvTune(
                "on_air", serverTime = iso(serverMs), lineupRevision = revision, fileId = "7", mediaItemId = "film", slotEndAt = iso(filmEnd),
                program = mark(TvProgram("n1", channelId, iso(filmStart), iso(filmEnd), "Film")),
            ),
        )
        override suspend fun setFavorite(channelId: String, favorite: Boolean) = ApiResult.Success(Unit)
        override suspend fun setCollectionHidden(collectionId: String, hidden: Boolean) = ApiResult.Success(Unit)

        private val missing = ApiResult.Error(404, "not_found", "")
    }
}
