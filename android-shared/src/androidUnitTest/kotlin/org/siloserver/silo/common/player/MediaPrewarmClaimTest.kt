package org.siloserver.silo.common.player

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals

class MediaPrewarmClaimTest {
    @Test fun probesThatCloseTheirConnectionGiveTheOriginBack() = runBlocking {
        val server = MockWebServer()
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503).setHeader("Connection", "close")) }
        repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
        server.start()
        try {
            val client = OkHttpClient()
            val origin = server.url("/").toString()
            // Both probes leave no reusable socket, so the next start must try again.
            prewarmMediaConnections(client, origin, count = 2)
            prewarmMediaConnections(client, origin, count = 2)
            assertEquals(4, server.requestCount)
            // The second warmup reached a reusable connection and holds the claim.
            prewarmMediaConnections(client, origin, count = 2)
            assertEquals(4, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
