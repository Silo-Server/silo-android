package org.siloserver.silo.android.ui.screens.settings

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.SubtitlePlacementPreview
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SubtitlePlacementPreviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var placement by mutableStateOf(SubtitlePlacement())
    private var sampleHeight by mutableStateOf(40.dp)

    private fun assertSample(expected: SubtitlePlacement, top: Dp) {
        placement = expected
        composeRule.waitForIdle()
        assertEquals(top.value, composeRule.onNodeWithTag("sample").getUnclippedBoundsInRoot().top.value, 1f, "$expected")
    }

    @Test
    fun `the sample goes from edge to edge of the preview`() {
        composeRule.setContent {
            SubtitlePlacementPreview(placement, Modifier.size(200.dp, 100.dp)) {
                Box(Modifier.size(DpSize(80.dp, sampleHeight)).testTag("sample"))
            }
        }
        assertSample(SubtitlePlacement(y = 0), 60.dp)
        assertSample(SubtitlePlacement(y = 50), 30.dp)
        assertSample(SubtitlePlacement(y = 100), 0.dp)

        assertSample(SubtitlePlacement(), 54.dp)
        assertSample(SubtitlePlacement(y = 11), 53.4.dp)
        assertSample(SubtitlePlacement(SubtitlePositionPreset.LowerThird), 42.dp)
        assertSample(SubtitlePlacement(SubtitlePositionPreset.Top), 1.dp)

        // As tall as the preview: there is nowhere to go.
        sampleHeight = 100.dp
        assertSample(SubtitlePlacement(), 0.dp)
    }
}
