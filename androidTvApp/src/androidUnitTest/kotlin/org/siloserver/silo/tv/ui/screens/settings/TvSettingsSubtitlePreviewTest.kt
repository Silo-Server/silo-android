package org.siloserver.silo.tv.ui.screens.settings

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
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
import org.siloserver.silo.common.player.SubtitlePositionSettings
import org.siloserver.silo.common.player.rememberSubtitlePositionSettings
import org.siloserver.silo.common.settings.OwnedSubtitlePlacement
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.SubtitlePositionEditor
import org.siloserver.silo.common.settings.UnsavedSettings
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w960dp-h540dp-land-television-xhdpi")
class TvSettingsSubtitlePreviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a step from each preset moves the preview the way it was asked for`() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val editor = SubtitlePositionEditor(FakeStore(), scope)
        val appearance = SubtitleAppearance.DEFAULT
        lateinit var position: SubtitlePositionSettings
        composeRule.setContent {
            position = rememberSubtitlePositionSettings(
                editor, AndroidSubtitlePresentation.Television, appearance.fontSize, titleSafe = 0.05f,
            )
            Box(Modifier.width(224.dp)) {
                TvSettingsSubtitlePreview(appearance, position.controls.placement, position.presetHeight)
            }
        }
        val text = ApplicationProvider.getApplicationContext<Application>().getString(CommonR.string.settings_subtitles_preview)
        fun top() = composeRule.onNodeWithText(text).getUnclippedBoundsInRoot().top.value
        for (preset in SubtitlePositionPreset.entries) for (up in listOf(1, -1)) {
            composeRule.runOnIdle { editor.usePreset(preset) }
            val before = composeRule.runOnIdle { position.controls }.shownHeight
            val topBefore = top()
            composeRule.runOnIdle { position.controls.step(up = up) }
            assertEquals(before + up, composeRule.runOnIdle { editor.placement.value }.y)
            // One step of the preview is about 1 dp, two pixels.
            val raised = (topBefore - top()) * up
            assertTrue(raised in 0.5f..2f, "$preset by $up: $raised dp")
        }
        scope.cancel()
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
