package org.siloserver.silo.network.apiv2

import kotlin.test.*

class ThemeMusicV2ApiTest {
    @Test fun grantNeverPrintsItsUrl() {
        val grant = ThemePlaybackGrantV2(url = "https://proxy.example/theme/7?token=secret", delivery = "original")
        assertFalse("secret" in grant.toString())
    }
}
