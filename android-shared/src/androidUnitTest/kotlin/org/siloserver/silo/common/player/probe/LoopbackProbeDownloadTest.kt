package org.siloserver.silo.common.player.probe

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.siloserver.silo.common.direct.DirectProbeUrl
import org.siloserver.silo.network.apiv2.BandwidthProbeResponseV2
import org.siloserver.silo.network.apiv2.ProbeHttpProtocol

/** The Direct leg's own `GET` of the gateway's one-shot probe URL. */
class LoopbackProbeDownloadTest {
    private val server = MockWebServer()

    @AfterTest
    fun tearDown() = server.shutdown()

    private fun probeUrl(): DirectProbeUrl {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        return DirectProbeUrl("http://127.0.0.1:${server.port}/p/secret-token")
    }

    /** A client of the app's own that adds what the app sends: none of it may reach the probe. */
    private val appClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("Authorization", "Bearer app-bearer")
                    .header("X-Profile-Id", "profile-1")
                    .header("X-Silo-Device-Id", "device-1")
                    .build(),
            )
        }
        .build()

    /** What [read] was handed: the response, and the bytes it read to the end. */
    private class Answer(val response: BandwidthProbeResponseV2, val bytes: Long)

    private suspend fun fetch(probe: DirectProbeUrl, base: OkHttpClient = appClient): Answer? {
        var answer: Answer? = null
        LoopbackProbeDownload(base).download(probe) { response ->
            var bytes = 0L
            if (response is BandwidthProbeResponseV2.Body) {
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = response.read(buffer)
                    if (count < 0) break
                    bytes += count
                }
            }
            answer = Answer(response, bytes)
            BandwidthProbeResult.TooLittleData
        }
        return answer
    }

    @Test
    fun `the probe request carries nothing of the app's, and the receipt and protocol come back`() = runBlocking {
        val probe = probeUrl()
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(20_000))).setHeader("Silo-Connection-Receipt", " direct-receipt "))
        val answer = fetch(probe)!!
        val body = assertIs<BandwidthProbeResponseV2.Body>(answer.response)
        assertEquals("direct-receipt", body.connectionReceipt)
        assertEquals(ProbeHttpProtocol.H1, body.protocol)
        assertEquals(20_000, answer.bytes)

        val request = server.takeRequest()
        assertEquals("/p/secret-token", request.path)
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("X-Profile-Id"))
        assertNull(request.getHeader("X-Silo-Device-Id"))
        assertTrue(request.headers.names().none { it.startsWith("X-Silo", ignoreCase = true) || it.startsWith("X-Profile", ignoreCase = true) })
    }

    @Test
    fun `a redirect is not followed and a 429 keeps its wait`() = runBlocking {
        val probe = probeUrl()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:${server.port}/elsewhere"))
        assertEquals(BandwidthProbeResponseV2.Unavailable(302), fetch(probe)!!.response)
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "42"))
        assertEquals(BandwidthProbeResponseV2.RateLimited(42), fetch(probe)!!.response)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `only a gateway URL on the IPv4 loopback address is fetched`() = runBlocking {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        for (url in listOf("https://127.0.0.1:${server.port}/p/t", "http://localhost:${server.port}/p/t", "http://silo.example:${server.port}/p/t")) {
            assertEquals(BandwidthProbeResponseV2.Unavailable(0), fetch(DirectProbeUrl(url))!!.response)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a failed request names no URL`() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val failure = runCatching { fetch(DirectProbeUrl("http://127.0.0.1:$closedPort/p/secret-token")) }.exceptionOrNull()
        assertIs<ProbeDownloadFailed>(failure)
        assertTrue("secret-token" !in failure.toString() && failure.cause == null)
    }

    @Test
    fun `the probe goes to no proxy, whatever the device's selector would answer`() = runBlocking {
        val probe = probeUrl()
        val asked = mutableListOf<URI>()
        // The device's proxy, which does not exclude loopback: it would get the URL and its token.
        val proxied = appClient.newBuilder().proxySelector(
            object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    asked += uri
                    return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9)))
                }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
            },
        ).build()
        assertEquals(Proxy.NO_PROXY, LoopbackProbeDownload(proxied).clientFor(probe.url).proxy)
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(1_000))))
        assertIs<BandwidthProbeResponseV2.Body>(fetch(probe, proxied)!!.response)
        assertEquals("/p/secret-token", server.takeRequest().path, "straight to the gateway")
        assertTrue(asked.isEmpty(), "the device's selector was asked for $asked")
    }

    @Test
    fun `the client it uses has no interceptor of the app's`() {
        val client = LoopbackProbeDownload(appClient).clientFor("http://127.0.0.1:1/p/t")
        assertTrue(client.interceptors.isEmpty())
        assertEquals(1, client.networkInterceptors.size)
        assertTrue(!client.followRedirects)
        assertEquals(TimeUnit.SECONDS.toMillis(5), client.connectTimeoutMillis.toLong())
    }
}
