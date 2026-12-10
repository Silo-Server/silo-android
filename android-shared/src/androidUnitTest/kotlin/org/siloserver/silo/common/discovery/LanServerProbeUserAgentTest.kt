package org.siloserver.silo.common.discovery

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.siloserver.silo.network.ANONYMOUS_USER_AGENT
import org.siloserver.silo.network.SiloUserAgent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class LanServerProbeUserAgentTest {
    private val server = MockWebServer()

    @AfterTest
    fun tearDown() = server.shutdown()

    // An address that only advertised itself must not learn the app version or
    // device, which the app's full User-Agent carries.
    @Test
    fun probesSendOnlyTheProductName() = runTest {
        SiloUserAgent.install(product = "Silo-Android", version = "9.9.9", build = "42", channel = "release")
        server.enqueue(MockResponse().setBody("""{"server_id":"abc"}"""))

        LanServerProbe().identity(server.url("/").toString())

        assertEquals(ANONYMOUS_USER_AGENT, server.takeRequest().getHeader("User-Agent"))
    }
}
