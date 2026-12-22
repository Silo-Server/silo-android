package org.siloserver.silo.common.player

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    @Test fun aRemoteFilesFirstRangeReadUsesAWarmedConnection() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("{}")
        }
        server.start()
        try {
            val client = OkHttpClient.Builder().dns(object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress())
            }).build()
            val origin = "http://media.example:${server.port}/"
            prewarmMediaConnections(client, origin)
            repeat(server.requestCount) { server.takeRequest() }

            parallelRangeClient(client).newCall(Request.Builder().url(origin + "film.mkv").build()).execute().close()

            assertTrue(server.takeRequest().sequenceNumber > 0, "the range read opened a new connection")
        } finally {
            server.shutdown()
        }
    }
}
