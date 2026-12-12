package org.siloserver.silo.common.player

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.siloserver.silo.network.ANONYMOUS_USER_AGENT
import org.siloserver.silo.network.SiloUserAgent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PlayerTransportUserAgentTest {
    private val origin = MockWebServer()
    private val elsewhere = MockWebServer()

    @AfterTest
    fun tearDown() {
        origin.shutdown()
        elsewhere.shutdown()
    }

    // A cross-origin redirect already loses credentials and X-Silo-* headers;
    // the full agent names the device, so it goes with them.
    @Test
    fun crossOriginRedirectCarriesOnlyTheProductName() {
        SiloUserAgent.install(product = "Silo-Android", version = "9.9.9", build = "42", channel = "release")
        elsewhere.enqueue(MockResponse().setBody("media"))
        origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/media").toString()))

        buildPlayerOkHttpClient().newCall(Request.Builder().url(origin.url("/stream")).build()).execute().close()

        assertEquals(SiloUserAgent.value, origin.takeRequest().getHeader("User-Agent"))
        assertEquals(ANONYMOUS_USER_AGENT, elsewhere.takeRequest().getHeader("User-Agent"))
    }
}
