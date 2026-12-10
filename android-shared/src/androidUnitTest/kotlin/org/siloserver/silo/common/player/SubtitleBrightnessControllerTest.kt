package org.siloserver.silo.common.player

import java.lang.reflect.Proxy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.settings.SubtitleBrightness
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class SubtitleBrightnessControllerTest {

    @Test
    fun `a server known to predate subtitle brightness draws subtitles at full brightness`() = runTest {
        // Saved while the server's revision was unknown; the controls are
        // hidden once it is known to be older, so the value must stop applying.
        val supported = MutableStateFlow(true)
        val controller = SubtitleBrightnessController(
            scope = backgroundScope,
            store = store(SubtitleBrightness(sdr = 50, hdr = 40, dolbyVision = 30), supported),
            mount = flowOf(SubtitleBrightnessController.Mount(key = 1L, plannedHdrFormat = "hdr10")),
        )
        runCurrent()
        assertEquals(40, controller.effectiveBrightness.value)

        supported.value = false
        runCurrent()
        assertEquals(SubtitleBrightness.MAX, controller.effectiveBrightness.value)
    }

    private fun store(brightness: SubtitleBrightness, supported: Flow<Boolean>): PlayerSettingsStore {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader,
            arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as PlayerSettingsStore
        return object : PlayerSettingsStore by unused {
            override val subtitleBrightnessFlow = flowOf(brightness)
            override val subtitleBrightnessDeviceOverrideFlow = flowOf(false)
            override val subtitleBrightnessSupportedFlow = supported
            override val subtitleMatchesDeviceFlow = flowOf(false)
        }
    }
}
