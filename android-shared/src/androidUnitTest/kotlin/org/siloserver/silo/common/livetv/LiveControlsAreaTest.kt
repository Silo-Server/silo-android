package org.siloserver.silo.common.livetv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

private const val STATUS_BAR = 40
private const val NAVIGATION_BAR = 20

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi")
class LiveControlsAreaTest {
    class Page : ComponentActivity()

    private var inline by mutableStateOf(true)
    private lateinit var area: Rect

    @Test
    fun theControlsStandRightUnderThePictureAlsoAfterTheWholeScreen() {
        val activity = Robolectric.buildActivity(Page::class.java).setup().get()
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val page = ComposeView(activity)
        page.setContent {
            Box(Modifier.controlsArea(inline, pictureEnd = 265.dp)) {
                Box(Modifier.matchParentSize().onGloballyPositioned { area = it.boundsInWindow() })
            }
        }
        activity.setContentView(page)
        val bars = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_BAR, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, NAVIGATION_BAR))
            .build()
        fun drawn(): Pair<Int, Int> {
            repeat(5) {
                ViewCompat.dispatchApplyWindowInsets(page.getChildAt(0), bars)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
                // Compose lays out again as it draws.
                page.draw(Canvas(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)))
            }
            return area.top.toInt() to page.height - area.bottom.toInt()
        }
        assertEquals(265 to NAVIGATION_BAR, drawn())
        // Leaving the small window, and folding, pass through the layout of the whole screen.
        inline = false
        assertEquals(STATUS_BAR to NAVIGATION_BAR, drawn())
        inline = true
        assertEquals(265 to NAVIGATION_BAR, drawn())
    }
}
