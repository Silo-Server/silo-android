package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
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
}
