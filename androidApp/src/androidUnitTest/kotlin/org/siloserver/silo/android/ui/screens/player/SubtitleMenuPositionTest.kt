package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.FixedSubtitlePlace
import org.siloserver.silo.common.player.SubtitleHeight
import org.siloserver.silo.common.player.SubtitlePositionControls
import org.siloserver.silo.common.player.rememberSubtitlePositionControls
import org.siloserver.silo.common.settings.OwnedSubtitlePlacement
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.SubtitlePositionEditor
import org.siloserver.silo.common.settings.UnsavedSettings
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

/** The position controls of a player menu, as the player makes them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubtitleMenuPositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val placement = MutableStateFlow(OwnedSubtitlePlacement("me", SubtitlePlacement()))
    private val editor by lazy { SubtitlePositionEditor(Store(placement), scope) }
    private var measured = SubtitleHeight(1)
    private lateinit var controls: SubtitlePositionControls

    private fun openMenu(fixedPlace: FixedSubtitlePlace? = null) {
        composeRule.setContent {
            controls = rememberSubtitlePositionControls(
                editor, menu = true, fixedPlace = fixedPlace,
                heightOf = { shown -> shown.y?.let { SubtitleHeight(it) } ?: measured }, onMoveOnPicture = {},
            )
        }
        composeRule.waitForIdle()
    }

    @After
    fun end() = scope.cancel()

    @Test
    fun `a step starts from where the text is by then, not from where it was when the menu opened`() {
        openMenu()
        measured = SubtitleHeight(30)
        composeRule.runOnIdle { controls.step(up = 1) }
        assertEquals(31, editor.placement.value.y)
    }

    @Test
    fun `a line that fills the height by then isn't moved up or down`() {
        openMenu()
        measured = SubtitleHeight(0, canChange = false)
        composeRule.runOnIdle { controls.step(up = 1) }
        assertEquals(SubtitlePlacement(), editor.placement.value)
    }

    @Test
    fun `a picture subtitle shows where its preset has it, not the place kept for text`() {
        placement.value = OwnedSubtitlePlacement("me", SubtitlePlacement(SubtitlePositionPreset.Top, x = 7, y = 40))
        measured = SubtitleHeight(99)
        openMenu(FixedSubtitlePlace.Image)
        assertEquals(SubtitlePositionPreset.Top, controls.preset)
        assertEquals(99 to 0, controls.shownHeight to controls.shownShift)
    }

    private class Store(override val subtitlePlacementFlow: MutableStateFlow<OwnedSubtitlePlacement>) : PlayerSettingsStore by unused {
        override val subtitlePlaceSupportedFlow = MutableStateFlow(true)
        override val unsavedSettingsFlow = MutableStateFlow(UnsavedSettings())
    }

    private companion object {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader,
            arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> error("unexpected ${method.name}") } as PlayerSettingsStore
    }
}
