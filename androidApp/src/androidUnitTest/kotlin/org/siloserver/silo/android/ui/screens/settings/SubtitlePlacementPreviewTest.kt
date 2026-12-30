package org.siloserver.silo.android.ui.screens.settings

import android.app.Application
import android.view.View.MeasureSpec
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.player.AndroidSubtitlePresentation
import org.siloserver.silo.common.player.SubtitleManager
import org.siloserver.silo.common.player.SubtitlePlacementPreview
import org.siloserver.silo.common.player.SubtitlePositionSettings
import org.siloserver.silo.common.player.rememberSubtitlePositionSettings
import org.siloserver.silo.common.settings.OwnedSubtitlePlacement
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.SubtitlePositionEditor
import org.siloserver.silo.common.settings.UnsavedSettings
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    /** The preview on the phone's settings page, for a player that has the preset at [presetInPlayer]. */
    @Composable
    private fun PagePreview(placement: SubtitlePlacement, presetInPlayer: Int) = PinnedSubtitlePreview(
        SubtitleAppearance.DEFAULT, placement, presetInPlayer, brightness = 100,
        previewRange = SubtitleDynamicRange.Sdr, onPreviewRangeChanged = {}, showRangeChips = false,
    )

    private fun pageSampleTop(): Float {
        val text = ApplicationProvider.getApplicationContext<Application>().getString(CommonR.string.settings_subtitles_preview)
        return composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top.value
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-port-420dpi")
    fun `presets keep their distance to the edges a moved text reaches`() {
        composeRule.setContent { PagePreview(placement, presetInPlayer = 50) }
        fun top(shown: SubtitlePlacement): Float {
            placement = shown
            composeRule.waitForIdle()
            return pageSampleTop()
        }
        val highest = top(SubtitlePlacement(y = 100))
        val room = top(SubtitlePlacement(y = 0)) - highest
        for ((preset, height) in listOf(
            SubtitlePositionPreset.Bottom to 0.07f, SubtitlePositionPreset.LowerThird to 0.2f, SubtitlePositionPreset.Top to 0.99f,
        )) {
            assertEquals(6f + (1f - height) * (room - 12f), top(SubtitlePlacement(preset)) - highest, 0.5f, "$preset")
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-port-420dpi")
    fun `a step in Settings on an upright phone`() = assertStepsFromEachPreset()

    @Test
    @Config(qualifiers = "w914dp-h411dp-land-420dpi")
    fun `a step in Settings on a phone held sideways`() = assertStepsFromEachPreset()

    @Test
    @Config(qualifiers = "w800dp-h1280dp-port-xhdpi")
    fun `a step in Settings on an upright tablet`() = assertStepsFromEachPreset()

    @Test
    @Config(qualifiers = "w841dp-h701dp-420dpi")
    fun `a step in Settings on an unfolded phone`() = assertStepsFromEachPreset()

    /**
     * It is stored one step from where a player held sideways has the preset,
     * and the preview goes the way it was asked for without a jump.
     */
    private fun assertStepsFromEachPreset() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val editor = SubtitlePositionEditor(FakeStore(), scope)
        lateinit var position: SubtitlePositionSettings
        composeRule.setContent {
            position = rememberSubtitlePositionSettings(editor, AndroidSubtitlePresentation.Phone, SubtitleAppearance.DEFAULT.fontSize)
            PagePreview(position.controls.placement, position.presetHeight)
        }
        for (preset in SubtitlePositionPreset.entries) for (up in listOf(1, -1)) {
            composeRule.runOnIdle { editor.usePreset(preset) }
            val before = composeRule.runOnIdle { position.controls }.shownHeight
            val inPlayer = heightInSidewaysPlayer(preset)
            assertTrue(abs(before - inPlayer) <= 1, "$preset: $before, in the player $inPlayer")
            val topBefore = pageSampleTop()
            composeRule.runOnIdle { position.controls.step(up = up) }
            assertEquals(before + up, composeRule.runOnIdle { editor.placement.value }.y)
            // One step of the preview is 0.8 dp, more or less on the short side of a preset, and drawn on whole pixels.
            // At the edge a step also crosses what the preset kept free.
            val raised = (topBefore - pageSampleTop()) * up
            assertTrue(raised in 0f..if (before + up in 1..99) 2.1f else 7.5f, "$preset by $up: $raised dp")
            composeRule.runOnIdle { position.controls.step(up = up * 4) }
            assertTrue((topBefore - pageSampleTop()) * up > 0.3f, "$preset by ${up * 5}")
        }
        scope.cancel()
    }

    @OptIn(UnstableApi::class)
    private fun heightInSidewaysPlayer(preset: SubtitlePositionPreset): Int = composeRule.runOnIdle {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val screen = context.resources.displayMetrics
        val width = maxOf(screen.widthPixels, screen.heightPixels)
        val height = minOf(screen.widthPixels, screen.heightPixels)
        val view = PlayerView(context).apply { useController = false }
        view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame).setAspectRatio(16f / 9f)
        val manager = SubtitleManager()
        repeat(2) {
            view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            manager.applyAppearance(view, SubtitleAppearance(position = preset), 100)
            manager.syncSubtitleVideoBounds(view)
        }
        manager.heightOf(SubtitlePlacement(preset), view).value
    }

    private class FakeStore : PlayerSettingsStore by unused {
        override val subtitlePlacementFlow = MutableStateFlow(OwnedSubtitlePlacement("me", SubtitlePlacement()))
        override val subtitlePlaceSupportedFlow = MutableStateFlow(true)
        override val unsavedSettingsFlow = MutableStateFlow(UnsavedSettings())

        override suspend fun moveSubtitles(owner: String, placement: SubtitlePlacement): Boolean = show(placement)

        override suspend fun pickSubtitlePreset(owner: String, preset: SubtitlePositionPreset, keepMove: Boolean): Boolean =
            show(SubtitlePlacement(preset))

        private fun show(placement: SubtitlePlacement): Boolean {
            subtitlePlacementFlow.value = OwnedSubtitlePlacement("me", placement)
            return true
        }
    }

    private companion object {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader, arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> error("not expected here: ${method.name}") } as PlayerSettingsStore
    }
}
