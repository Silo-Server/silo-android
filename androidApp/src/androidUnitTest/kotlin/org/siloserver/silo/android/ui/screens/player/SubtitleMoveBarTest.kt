package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.subtitlePlacementLabel
import org.siloserver.silo.model.settings.SubtitlePlacement
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SubtitleMoveBarTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `done fits on a narrow phone at the largest text size`() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                Box(Modifier.requiredWidth(336.dp).testTag("bar")) {
                    SubtitleMoveBar(
                        value = "Höhe 100, rechts 20",
                        canReset = true,
                        canMoveUpAndDown = true,
                        onStep = {},
                        onReset = {},
                        onDone = {},
                    )
                }
            }
        }
        val bar = composeRule.onNodeWithTag("bar").getUnclippedBoundsInRoot()
        for (label in listOf("Reset position", "Done")) {
            val button = composeRule.onNodeWithText(label).getUnclippedBoundsInRoot()
            // 20 dp of it is padding; squeezed, the word breaks into letters.
            assertTrue(button.width >= 70.dp, "$label $button")
            assertTrue(button.left >= bar.left && button.right <= bar.right, "$label $button")
        }
    }

    @Test
    fun `the arrows stay under the finger while the place changes`() = checkArrowsStay()

    @Test
    @Config(qualifiers = "de-w411dp-h891dp")
    fun `the arrows stay under the finger in a language with longer words`() = checkArrowsStay()

    private fun checkArrowsStay() {
        var placement by mutableStateOf(SubtitlePlacement())
        var fontScale by mutableStateOf(1f)
        var width by mutableStateOf(387)
        lateinit var left: String
        composeRule.setContent {
            left = stringResource(CommonR.string.player_subtitles_move_left)
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                Box(Modifier.requiredWidth(width.dp), contentAlignment = Alignment.TopCenter) {
                    SubtitleMoveBar(subtitlePlacementLabel(placement), canReset = true, canMoveUpAndDown = true, onStep = {}, onReset = {}, onDone = {})
                }
            }
        }
        for (scale in listOf(1f, 2f)) for (room in listOf(336, 387, 850)) {
            fontScale = scale
            width = room
            val seen = listOf(
                SubtitlePlacement(), SubtitlePlacement(y = 7), SubtitlePlacement(x = -1, y = 7),
                SubtitlePlacement(x = -20, y = 88), SubtitlePlacement(x = 20, y = 100),
            ).map {
                placement = it
                composeRule.waitForIdle()
                composeRule.onNodeWithContentDescription(left).getUnclippedBoundsInRoot()
            }
            assertEquals(1, seen.toSet().size, "$scale $room $seen")
        }
    }
}
