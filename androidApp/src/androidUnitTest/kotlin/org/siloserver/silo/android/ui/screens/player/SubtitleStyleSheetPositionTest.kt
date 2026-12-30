package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.FixedSubtitlePlace
import org.siloserver.silo.common.player.SubtitleHeight
import org.siloserver.silo.common.player.SubtitlePositionControls
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class SubtitleStyleSheetPositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val picked = mutableListOf<SubtitlePositionPreset>()

    private fun show(offersMove: Boolean, fixedPlace: FixedSubtitlePlace? = null) = composeRule.setContent {
        SubtitleStyleSheet(
            isVisible = true,
            appearance = SubtitleAppearance(),
            onUpdate = {},
            onDismiss = {},
            position = SubtitlePositionControls(
                SubtitlePlacement(), SubtitleHeight(0), offersMove, fixedPlace,
                canReset = false, onPreset = { picked += it }, onMove = {}, onReset = {},
            ),
        )
    }

    private fun pickTop() {
        composeRule.onNodeWithText("Top").performScrollTo().performClick()
        assertEquals(listOf(SubtitlePositionPreset.Top), picked)
    }

    @Test
    fun `a server that can't store a move still offers the presets`() {
        show(offersMove = false)
        pickTop()
        composeRule.onNodeWithContentDescription("Move up").assertDoesNotExist()
    }

    @Test
    fun `an image subtitle still offers the presets`() {
        show(offersMove = true, fixedPlace = FixedSubtitlePlace.Image)
        pickTop()
        composeRule.onNodeWithText("Image subtitles can’t be moved freely. Choose a position instead.").assertExists()
        composeRule.onNodeWithContentDescription("Move up").assertIsNotEnabled()
    }

    @Test
    fun `text that can be moved offers the presets and the steppers`() {
        show(offersMove = true)
        pickTop()
        composeRule.onNodeWithContentDescription("Move up").assertIsEnabled()
    }
}
