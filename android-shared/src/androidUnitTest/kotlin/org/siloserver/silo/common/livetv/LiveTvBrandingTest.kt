package org.siloserver.silo.common.livetv

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.network.HttpException
import coil3.network.NetworkResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.siloserver.silo.model.livetv.TvChannel
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A logo the server is still fetching answers 503 at first. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveTvBrandingTest {
    class Page : ComponentActivity()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var answers = emptyList<Int>()
    private var asked = 0
    private var onScreen by mutableStateOf(true)
    private lateinit var page: ComposeView

    @AfterTest
    fun close() {
        SingletonImageLoader.reset()
        scope.cancel()
    }

    @Test
    fun aLogoTheServerIsStillFetchingIsAskedForAgainWhileItsTileIsOnScreen() {
        show(503, 429, 200)
        assertEquals(1, asked)
        rest(1)
        assertEquals(1, asked)
        rest(3)
        assertEquals(2, asked)
        rest(7)
        assertEquals(3, asked)
        rest(60)
        assertEquals(3, asked)
    }

    @Test
    fun aLogoThatNeverComesIsGivenUpAndOneThatIsMissingIsNotAskedForAgain() {
        show(503)
        rest(60)
        assertEquals(4, asked)
        asked = 0
        show(404)
        rest(60)
        assertEquals(1, asked)
    }

    @Test
    fun aTileThatLeftTheScreenAsksNoMore() {
        show(503)
        onScreen = false
        rest(60)
        assertEquals(1, asked)
    }

    /** The server answers with [codes] in turn, and goes on with the last one. */
    private fun show(vararg codes: Int) {
        answers = codes.toList()
        val activity = Robolectric.buildActivity(Page::class.java).setup().get()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(activity).coroutineContext(Dispatchers.Main).components {
                add(Fetcher.Factory<Uri> { _, _, _ ->
                    Fetcher {
                        val code = answers.getOrElse(asked++) { answers.last() }
                        if (code != 200) throw HttpException(NetworkResponse(code))
                        ImageFetchResult(ColorImage(), isSampled = false, DataSource.NETWORK)
                    }
                })
            }.build(),
        )
        // A composition's waits run on the wall clock by default. These follow the test's clock.
        val clock = Dispatchers.Main + checkNotNull(AndroidUiDispatcher.Main[MonotonicFrameClock])
        val recomposer = Recomposer(clock)
        scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        page = ComposeView(activity)
        page.setParentCompositionContext(recomposer)
        page.setContent {
            if (onScreen) LiveTvChannelTile(TvChannel("1", "One", logoUrl = "https://silo.test/logo.webp"), 40.dp)
        }
        activity.setContentView(page)
        rest(1)
    }

    private fun rest(seconds: Int) = repeat(seconds * 20) {
        // Nothing is drawn here, so an image that was swapped in is laid out only when asked, and loads after that.
        page.getChildAt(0)?.requestLayout()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        if (it % 4 == 0) Thread.sleep(2)
    }
}
