package org.siloserver.silo.tv.ui.screens.livetv

import android.app.Application
import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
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
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.common.livetv.LiveListChoice
import org.siloserver.silo.common.livetv.LiveTvList
import org.siloserver.silo.common.livetv.LiveViewer
import org.siloserver.silo.common.livetv.rememberLiveTvFormat
import org.siloserver.silo.livetv.LiveTvSettings
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.PlayerRows
import org.siloserver.silo.livetv.RecentChannelIds
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvChannelList
import org.siloserver.silo.model.livetv.TvChannelQuery
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.model.livetv.TvCollectionList
import org.siloserver.silo.model.livetv.TvGroupList
import org.siloserver.silo.model.livetv.TvGuidePage
import org.siloserver.silo.model.livetv.TvGuideQuery
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvListPosition
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.model.livetv.TvOnNowSlot
import org.siloserver.silo.model.livetv.TvProgram
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.model.livetv.TvTune
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.CatalogApi
import org.siloserver.silo.network.apiv2.LiveTvApi
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.util.formatEpochMillisRfc3339
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.LiveTvGuideViewModel
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val MINUTE = 60_000L
private const val START = 1_767_290_400_000L

/** The list beside the TV player's picture, driven by keys over a lineup of thousands of channels. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w960dp-h540dp-land-television")
class TvChannelListScreenTest {
    @get:Rule(order = 0)
    val keysNotTouch = object : ExternalResource() {
        override fun before() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    }

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private var clock by mutableLongStateOf(START)
    private val api = Api()
    private val settings = object : LiveTvSettings {
        override suspend fun effective(keys: List<String>) = ApiResult.Success(emptyMap<String, EffectiveSettingValue>())
        override suspend fun writeLastChannel(channelId: String) = ApiResult.Success(Unit)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = LiveTvStore(api, settings, scope, { clock }, { emptyFlow() })
    private val client = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
    private val holder = ViewModelStore()
    private val viewer = LiveViewer()
    private val picked = mutableListOf<String>()
    private lateinit var backPresses: OnBackPressedDispatcher

    @After
    fun close() {
        holder.clear()
        scope.cancel()
        client.close()
    }

    @Test
    fun itOpensOnTheChannelPlayingWithOthersAboveAndBelow() {
        open("c2000")
        assertOn("Chan2000")
        assertTrue(shows("Chan1998"), "above")
        assertTrue(shows("Chan2002"), "below")
        press(Key.DirectionDown, times = 3)
        assertOn("Chan2003")
        press(Key.DirectionCenter)
        assertEquals(listOf("c2003"), picked)
    }

    @Test
    fun theRemoteStopsWhereTheRowsAreNotReadYet() {
        open("c1")
        val answer = CompletableDeferred<Unit>()
        api.gate = answer
        press(Key.DirectionDown, times = 45)
        assertOn("Chan40")
        answer.complete(Unit)
        settle()
        press(Key.DirectionDown)
        assertOn("Chan41")
    }

    @Test
    fun searchTakesFocusEachTimeItIsChosenAndItsResultsKeepIt() {
        open("c1")
        press(Key.DirectionLeft)
        press(Key.DirectionUp, times = 3)
        press(Key.DirectionCenter)
        assertTrue(fieldHasFocus(), "first time: ${focused()}")
        rule.onAllNodes(hasSetTextAction()).onFirst().performTextInput("news")
        settle()
        press(Key.DirectionDown)
        assertOn("Chan1")
        // The field is still there. The menu gives it focus again.
        press(Key.DirectionLeft)
        assertOn("Search")
        press(Key.DirectionCenter)
        assertTrue(fieldHasFocus(), "again: ${focused()}")
    }

    @Test
    fun aTypeNarrowsTheListAndAllTypesLeadsOutOfAnEmptyOne() {
        open("c1")
        press(Key.DirectionLeft)
        press(Key.DirectionDown)
        assertOn("Program type")
        press(Key.DirectionCenter)
        assertOn("All types")
        press(Key.DirectionDown, times = 4)
        assertOn("News")
        press(Key.DirectionCenter)
        assertEquals(TvProgramKind.News, api.lists.last().programKind)
        assertOn("Chan1")
        assertEquals(LiveListChoice(GuideFilter.All, kind = TvProgramKind.News), viewer.listChoice)

        // Another section keeps the type.
        press(Key.DirectionLeft)
        assertOn("All channels")
        press(Key.DirectionUp)
        press(Key.DirectionCenter)
        assertEquals(true to TvProgramKind.News, api.lists.last().let { it.favoritesOnly to it.programKind })
        assertTrue(shows("Nothing of this type is on now"))
        assertOn("All types")
        press(Key.DirectionCenter)
        assertEquals(true to null, api.lists.last().let { it.favoritesOnly to it.programKind })
    }

    @Test
    fun aLaterProgramCanBeWatchedOnceItHasStarted() {
        open("c1")
        press(Key.DirectionDown)
        press(Key.DirectionRight)
        assertOn("Now c2")
        press(Key.DirectionDown)
        assertOn("Later c2 1")
        press(Key.DirectionCenter)
        assertEquals(emptyList(), picked)

        clock += 31 * MINUTE
        settle()
        assertOn("Later c2 1")
        press(Key.DirectionCenter)
        assertEquals(listOf("c2"), picked)
    }

    @Test
    fun aScheduleThatCouldNotBeReadIsReadOnTheNextVisit() {
        api.failsOne = true
        open("c1")
        assertEquals(1, api.ones.size)
        api.failsOne = false
        press(Key.DirectionDown)
        press(Key.DirectionUp)
        press(Key.DirectionRight)
        assertTrue(shows("Later c1 5"))
        assertEquals(setOf<Int?>(5), api.ones.map { it.upcoming }.toSet())
    }

    @Test
    fun aCollectionTakenAwayGivesWayToAllChannels() {
        api.collections = listOf(TvCollection("col", "Mine", listOf("c1", "c2")))
        viewer.listChoice = LiveListChoice(GuideFilter.Collection("col"))
        open("c1")
        assertTrue(shows("Mine"))
        api.collections = emptyList()
        rule.runOnIdle { store.reloadLineup() }
        settle()
        assertTrue(shows("All channels"))
        assertEquals(null, api.lists.last().collectionId)
        assertEquals(LiveListChoice(GuideFilter.All), viewer.listChoice)
        assertOn("Chan1")
    }

    @Test
    fun inAMirroredLanguageTheMenuIsOnTheRightAndTheScheduleOnTheLeft() {
        open("c1", LayoutDirection.Rtl)
        press(Key.DirectionLeft)
        assertOn("Now c1")
        press(Key.DirectionRight)
        assertOn("Chan1")
        press(Key.DirectionRight)
        assertOn("All channels")
        rule.runOnIdle { backPresses.onBackPressed() }
        settle()
        assertOn("Chan1")
    }

    private fun open(playing: String, direction: LayoutDirection = LayoutDirection.Ltr) {
        val guide = LiveTvGuideViewModel(store, CatalogRepository(CatalogApi(client)), { clock }).also { holder.put("guide", it) }
        rule.runOnIdle { guide.paused() }
        val rows = PlayerRows(store, object : RecentChannelIds {
            override fun load() = emptyList<String>()
            override fun save(ids: List<String>) = Unit
        }, scope)
        val tip = TvListTip(ApplicationProvider.getApplicationContext()) { null }
        rule.setContent {
            backPresses = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Box(Modifier.fillMaxSize()) {
                    val host = LiveTvList(station(playing), clock, rememberLiveTvFormat(null), { picked += it.id }, { picked += "closed" })
                    TvChannelList(host, viewer, store, guide, rows, tip)
                }
            }
        }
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

    private fun settle() = repeat(8) {
        shadowOf(Looper.getMainLooper()).idle()
        rule.mainClock.advanceTimeBy(100)
        rule.waitForIdle()
    }

    private fun texts(matches: List<androidx.compose.ui.semantics.SemanticsNode>): List<String> = matches.map { node ->
        fun words(of: androidx.compose.ui.semantics.SemanticsNode): List<String> =
            of.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                of.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + of.children.flatMap(::words)
        words(node).joinToString()
    }

    private fun focused(): List<String> = texts(rule.onAllNodes(isFocused(), useUnmergedTree = true).fetchSemanticsNodes())

    private fun fieldHasFocus() = rule.onAllNodes(isFocused(), useUnmergedTree = true).fetchSemanticsNodes()
        .any { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.SetText) != null }

    private fun shows(text: String) = texts(rule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes()).any { text in it }

    private fun assertOn(text: String) = assertTrue(focused().any { text in it }, "expected $text, was ${focused()}")

    private fun station(id: String) = TvChannel(id = id, name = "Chan${id.drop(1)}", number = id.drop(1), mode = "live")

    private inner class Api : LiveTvApi {
        val lists = mutableListOf<TvOnNowQuery>()
        val ones = mutableListOf<TvOnNowQuery>()
        var failsOne = false
        var collections = emptyList<TvCollection>()

        /** Holds the answers of lists. */
        var gate: CompletableDeferred<Unit>? = null
        private val missing = ApiResult.Error(404, "not_found", "")
        private fun iso(ms: Long) = formatEpochMillisRfc3339(ms)
        private fun slot(id: String, title: String, half: Int) = TvOnNowSlot(
            TvProgram(
                "$id-$half", id, iso(START + half * 30 * MINUTE), iso(START + (half + 1) * 30 * MINUTE), title,
                description = "About $title", kind = "news",
            ),
        )

        override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> {
            val one = query.channelId
            fun item(id: String): TvOnNowItem {
                val later = (1..5).map { slot(id, "Later $id $it", it) }
                return TvOnNowItem(station(id), slot(id, "Now $id", 0), later.first(), later.takeIf { query.upcoming == 5 })
            }
            if (one != null) {
                ones += query
                if (failsOne) return ApiResult.Error(500, "internal", "")
                return ApiResult.Success(TvOnNowPage(listOf(item(one)), "rev", iso(clock), position = TvListPosition(0, 1)))
            }
            lists += query
            gate?.await()
            val total = if (query.favoritesOnly) 0 else if (query.search.isNotEmpty() || query.collectionId != null) 2 else 5_000
            val at = query.around?.drop(1)?.toInt()
            if (at != null && at > total) return missing
            val offset = at?.let { (it - 1 - query.limit / 2).coerceAtLeast(0) } ?: query.offset
            val items = (offset until minOf(offset + query.limit, total)).map { item("c${it + 1}") }
            return ApiResult.Success(TvOnNowPage(items, "rev", iso(clock), position = TvListPosition(offset, total)))
        }

        override suspend fun capabilities() = ApiResult.Success(TvCapabilities("available", true))
        override suspend fun homeRows() = ApiResult.Success(TvHomeRows())
        override suspend fun channels(query: TvChannelQuery) = ApiResult.Success(TvChannelList(listOf(station("c1")), "rev"))
        override suspend fun groups() = ApiResult.Success(TvGroupList(emptyList(), "rev"))
        override suspend fun channel(channelId: String) = missing
        override suspend fun collections(includeHidden: Boolean) = ApiResult.Success(TvCollectionList(collections, "rev"))
        override suspend fun guide(query: TvGuideQuery): ApiResult<TvGuidePage> = missing
        override suspend fun program(programId: String, backdropWidth: Int?): ApiResult<TvProgram> = missing
        override suspend fun tune(channelId: String): ApiResult<TvTune> = missing
        override suspend fun setFavorite(channelId: String, favorite: Boolean) = ApiResult.Success(Unit)
        override suspend fun setCollectionHidden(collectionId: String, hidden: Boolean) = ApiResult.Success(Unit)
    }
}
