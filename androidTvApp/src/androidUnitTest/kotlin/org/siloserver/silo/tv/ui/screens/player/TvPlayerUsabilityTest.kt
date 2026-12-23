package org.siloserver.silo.tv.ui.screens.player

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class TvPlayerUsabilityTest {
    private val playerLayout = File(
        "src/androidMain/res/layout/tv_player_view.xml",
    ).takeIf { it.exists() }?.readText().orEmpty()

    @Test
    fun playerUsesSurfaceViewSoHdrFramesReachTheDisplay() {
        assertTrue(playerLayout.contains("app:surface_type=\"surface_view\""))
    }
}
