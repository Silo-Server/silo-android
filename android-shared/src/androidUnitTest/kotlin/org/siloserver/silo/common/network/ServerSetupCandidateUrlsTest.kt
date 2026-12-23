package org.siloserver.silo.common.network

import kotlin.test.Test
import kotlin.test.assertEquals

class ServerSetupCandidateUrlsTest {
    @Test
    fun autoModeTriesHttpsHttpAndDefaultSiloPort() {
        val candidates = buildServerSetupCandidateUrls(
            rawInput = "media.example.com",
            selectedScheme = ServerSetupScheme.Auto,
            port = "",
        )

        assertEquals(
            listOf(
                "https://media.example.com",
                "http://media.example.com",
                "http://media.example.com:8090",
            ),
            candidates,
        )
    }
}
