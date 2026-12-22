package org.siloserver.silo.android.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HeldListPositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var heroHeight by mutableStateOf(600.dp)
    private var feedHeight by mutableStateOf(400.dp)
    private lateinit var listState: LazyListState
    private lateinit var held: HeldListPosition

    private fun setFeed() {
        composeRule.setContent {
            // The row sits mid-screen, the hero's top scrolled away above it.
            listState = rememberLazyListState(initialFirstVisibleItemIndex = 0, initialFirstVisibleItemScrollOffset = 1000)
            held = rememberHeldListPosition(listState)
            LazyColumn(state = listState, modifier = Modifier.height(feedHeight).testTag("feed")) {
                item(key = "hero") { Box(Modifier.fillMaxWidth().height(heroHeight)) }
                item(key = "row") { Box(Modifier.fillMaxWidth().height(50.dp).testTag("row")) }
                item(key = "rest") { Box(Modifier.fillMaxWidth().height(2000.dp)) }
            }
        }
        composeRule.waitForIdle()
    }

    private fun rowTop(): Dp = composeRule.onNodeWithTag("row").getUnclippedBoundsInRoot().top

    private fun assertNear(expected: Dp, actual: Dp) =
        assertTrue(abs((expected - actual).value) < 1f, "row top $actual, expected $expected")

    /**
     * The season row stays where it was tapped while the hero above it
     * shrinks, then grows back, even past the bottom of the screen.
     */
    @Test
    fun aHeldRowKeepsItsPlaceWhileTheItemAboveChangesHeight() {
        heroHeight = 1300.dp
        setFeed()
        val tapped = rowTop()
        composeRule.runOnUiThread { held.hold("row") }

        heroHeight = 1000.dp
        composeRule.waitForIdle()
        assertNear(tapped, rowTop())

        heroHeight = 1300.dp
        composeRule.waitForIdle()
        assertNear(tapped, rowTop())

        heroHeight = 1700.dp
        composeRule.waitForIdle()
        assertNear(tapped, rowTop())
    }

    /**
     * On a wide screen the season row sits inside the hero itself, below the
     * part that changes height: the row, not the hero's top, stays put.
     */
    @Test
    fun aHeldRowInsideTheItemThatChangesHeightKeepsItsPlace() {
        heroHeight = 1300.dp
        composeRule.setContent {
            listState = rememberLazyListState(initialFirstVisibleItemIndex = 0, initialFirstVisibleItemScrollOffset = 1000)
            held = rememberHeldListPosition(listState)
            LazyColumn(state = listState, modifier = Modifier.height(400.dp).testTag("feed")) {
                item(key = "hero") {
                    Column {
                        Box(Modifier.fillMaxWidth().height(heroHeight))
                        Box(Modifier.fillMaxWidth().height(50.dp).holdAnchor(held).testTag("row"))
                    }
                }
                item(key = "rest") { Box(Modifier.fillMaxWidth().height(2000.dp)) }
            }
        }
        composeRule.waitForIdle()
        val tapped = rowTop()
        composeRule.runOnUiThread { held.hold("hero") }

        heroHeight = 1100.dp
        composeRule.waitForIdle()
        assertNear(tapped, rowTop())

        heroHeight = 1500.dp
        composeRule.waitForIdle()
        assertNear(tapped, rowTop())
    }

    /** Once the user scrolls, the row moves with the content again. */
    @Test
    fun scrollingLetsTheRowGo() {
        heroHeight = 1300.dp
        setFeed()
        composeRule.runOnUiThread { held.hold("row") }
        composeRule.onNodeWithTag("feed").performTouchInput {
            // Slow enough not to fling the row off screen.
            swipeUp(startY = bottom - 10f, endY = bottom - 150f, durationMillis = 1000)
        }
        composeRule.waitForIdle()
        val afterScroll = rowTop()

        heroHeight = 1200.dp
        composeRule.waitForIdle()
        assertNear(afterScroll - 100.dp, rowTop())
    }

    /**
     * Rotating or unfolding the device resizes the list and rebuilds the page
     * in another layout: a hold taken before then no longer means anything,
     * so the row moves with the content instead of jumping the page.
     */
    @Test
    fun resizingTheListLetsTheRowGo() {
        heroHeight = 1300.dp
        setFeed()
        composeRule.runOnUiThread { held.hold("row") }

        feedHeight = 350.dp
        heroHeight = 1000.dp
        composeRule.waitForIdle()
        // The hero's top stays scrolled 1000dp away, so the row now starts at the top.
        assertNear(0.dp, rowTop())
    }
}
