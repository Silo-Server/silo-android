package org.siloserver.silo.common.downloads

import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.siloserver.silo.network.createPlatformHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadHttpTest {
    /** One that was open before can lead over mobile data. */
    @Test
    fun `no download request uses a connection that was open before`() = runBlocking {
        MockWebServer().use { server ->
            repeat(4) { server.enqueue(MockResponse().setBody("ok")) }
            val url = server.url("/").toString()
            createPlatformHttpClient().get(url)
            createPlatformHttpClient(http1Only = true).get(url)
            val downloads = createPlatformHttpClient(http1Only = true).withNewConnections()
            repeat(2) { downloads.get(url) }

            // The place of each request on its connection.
            assertEquals(listOf(0, 0, 0, 0), List(4) { server.takeRequest().sequenceNumber })
        }
    }
}
