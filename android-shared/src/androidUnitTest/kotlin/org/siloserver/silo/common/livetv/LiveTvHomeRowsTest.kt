package org.siloserver.silo.common.livetv

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.TvFrame
import org.siloserver.silo.model.livetv.TvCapabilities
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.model.livetv.TvHomeRows
import org.siloserver.silo.model.livetv.TvOnNowItem
import org.siloserver.silo.model.livetv.TvOnNowPage
import org.siloserver.silo.model.livetv.TvOnNowQuery
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.LiveTvApi
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveTvHomeRowsTest {
    class Home : ComponentActivity()

    private var online = true
    private var station = "One"
    private val server = object : LiveTvApi by LiveTvTestServer() {
        override suspend fun capabilities() = ApiResult.Success(TvCapabilities("available", true, homeRows = true))
        override suspend fun homeRows(): ApiResult<TvHomeRows> = answer(
            TvHomeRows(listOf(TvHomeRow("row", "favorites", 4, available = true, hidden = false))),
        )
        override suspend fun onNow(query: TvOnNowQuery): ApiResult<TvOnNowPage> =
            answer(TvOnNowPage(listOf(TvOnNowItem(TvChannel("1", station))), lineupRevision = "rev"))

        private fun <T> answer(value: T): ApiResult<T> =
            if (online) ApiResult.Success(value) else ApiResult.NetworkError(Exception("offline"))
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = LiveTvStore(server, NoTvSettings, scope, System::currentTimeMillis, { emptyFlow() })
    private var shown = emptyList<String>()

    @AfterTest
    fun close() = scope.cancel()

    @Test
    fun theRowsStayThroughAFailedReadAndAreReadAgainByThemselves() {
        runBlocking { store.refreshCapability() }
        val activity = Robolectric.buildActivity(Home::class.java).setup().get()
        // A composition's waits run on the wall clock by default. These follow the test's clock.
        val clock = Dispatchers.Main + checkNotNull(AndroidUiDispatcher.Main[MonotonicFrameClock])
        val recomposer = Recomposer(clock)
        scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val page = ComposeView(activity)
        page.setParentCompositionContext(recomposer)
        page.setContent {
            val rows = rememberLiveTvHomeRows(store, "profile", emptyList())
            shown = rows.placements.values.flatten().flatMap { row -> row.onNow.items.map { it.channel.name } }
        }
        activity.setContentView(page)
        rest(1)
        assertEquals(listOf("One"), shown)

        // The schedule changes while the device has no network.
        online = false
        station = "Two"
        runBlocking { store.onFrame(TvFrame(TvFrame.Kind.Event, TvFrame.GUIDE_CHANGED, null)) }
        rest(40)
        assertEquals(listOf("One"), shown)

        online = true
        rest(16)
        assertEquals(listOf("Two"), shown)

        // A long wait ends when the network is back.
        online = false
        station = "Three"
        store.networkReturned()
        rest(60)
        assertEquals(listOf("Two"), shown)
        online = true
        store.networkReturned()
        rest(1)
        assertEquals(listOf("Three"), shown)
    }

    private fun rest(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
}
