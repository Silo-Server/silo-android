package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubtitleDragTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val drags = mutableListOf<Offset>()

    private fun showPicture() = composeRule.setContent {
        Box(
            Modifier.size(300.dp).testTag("picture")
                .pointerInput(Unit) { detectSubtitleDrag(onStart = { drags.clear() }, onDrag = { drags += it }) },
        )
    }

    @Test
    fun `a sideways drag has no height, however unsteady the finger`() {
        showPicture()
        composeRule.onNodeWithTag("picture").performTouchInput {
            down(Offset(50f, 100f))
            for (step in 1..20) moveTo(Offset(50f + step * 5, 100f + step % 4))
            up()
        }
        assertTrue(drags.last().x > 60f, "$drags")
        assertEquals(setOf(0f), drags.map { it.y }.toSet())
    }

    @Test
    fun `a drag up and across follows the finger both ways`() {
        showPicture()
        composeRule.onNodeWithTag("picture").performTouchInput {
            down(Offset(100f, 200f))
            for (step in 1..20) moveTo(Offset(100f + step * 2, 200f - step * 5))
            up()
        }
        assertTrue(drags.last().x in 20f..40f && drags.last().y in -100f..-70f, "$drags")
    }

    @Test
    fun `a quick drag that arrives as one movement moves the text both ways`() {
        showPicture()
        composeRule.onNodeWithTag("picture").performTouchInput {
            down(Offset(100f, 200f))
            moveTo(Offset(100f, 100f))
            up()
        }
        assertTrue(drags.last().y in -100f..-70f, "$drags")
    }

    @Test
    fun `a second finger doesn't take the drag over`() {
        showPicture()
        composeRule.onNodeWithTag("picture").performTouchInput {
            down(0, Offset(50f, 100f))
            for (step in 1..10) moveTo(0, Offset(50f + step * 5, 100f))
            down(1, Offset(200f, 200f))
            up(0)
        }
        val before = drags.last()
        composeRule.onNodeWithTag("picture").performTouchInput {
            for (step in 1..10) moveTo(1, Offset(200f - step * 10, 200f - step * 10))
            up(1)
        }
        assertEquals(before, drags.last())
    }

    @Test
    fun `the second tap of a double tap on Done stops short of the player`() {
        var ended by mutableStateOf(true)
        var taps = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            Box(Modifier.size(300.dp).testTag("player")) {
                Box(Modifier.size(300.dp).clickable { taps++ })
                if (ended) SubtitleMoveJustEnded { ended = false }
            }
        }
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.onNodeWithTag("player").performTouchInput { click() }
        composeRule.mainClock.advanceTimeBy(100)
        assertEquals(0, taps)

        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithTag("player").performTouchInput { click() }
        composeRule.mainClock.advanceTimeBy(100)
        assertEquals(1, taps)
    }
}
