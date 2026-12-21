package org.siloserver.silo.common.direct

import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.siloserver.direct.Reading
import org.siloserver.silo.common.network.TestCertificate
import org.siloserver.silo.common.player.http11Only

/** Contract v1 step 8 `regular_sample`, and `require_http11` on the app's own stack. */
class DirectRegularSamplerTest {
    private val server = MockWebServer()
    private val certificate by lazy { TestCertificate("127.0.0.1") }
    private val client by lazy { trusting(certificate) }

    @AfterTest
    fun tearDown() = server.shutdown()

    private fun start(http2: Boolean = false): String {
        server.useHttps(certificate.serverSocketFactory(), false)
        server.protocols = if (http2) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) else listOf(Protocol.HTTP_1_1)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        return "https://127.0.0.1:${server.port}"
    }

    private fun bytes(count: Int) = Buffer().write(ByteArray(count))

    @Test
    fun `one GET of the media URL with the regular headers, at most max_bytes`() = runBlocking {
        val origin = start()
        server.enqueue(MockResponse().setResponseCode(206).setBody(bytes(50_000)))
        val sample = assertNotNull(
            DirectRegularSampler(client).sample(
                "$origin/base/api/v2/stream/s1",
                mapOf("Authorization" to "Bearer bearer-1", "X-Silo-Device-Id" to "device-1"),
                maxBytes = 10_000,
                maxMs = 5_000,
                http11 = false,
            ),
        )
        assertEquals(10_000, sample.bytes)
        assertTrue(sample.ms in 1..5_000)
        assertEquals(Reading.HttpProtocol.H1, sample.protocol)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/base/api/v2/stream/s1", request.path)
        assertEquals("bytes=0-9999", request.getHeader("Range"))
        assertEquals("Bearer bearer-1", request.getHeader("Authorization"))
        assertEquals("device-1", request.getHeader("X-Silo-Device-Id"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a regular sample never sends credentials over HTTP`() = runBlocking {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.enqueue(MockResponse().setBody("ok"))
        val headers = mapOf("Authorization" to "Bearer bearer-1", "X-Profile-Token" to "profile-1", "X-Silo-Device-Id" to "device-1")
        val sampler = DirectRegularSampler(OkHttpClient())
        assertNull(sampler.sample("http://127.0.0.1:${server.port}/s", headers, 1_000, 1_000, false))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a sample is timed from the first body byte, so the wait for it does not lower the reading`() = runBlocking {
        val origin = start()
        server.enqueue(MockResponse().setBody(bytes(20_000)).setBodyDelay(600, TimeUnit.MILLISECONDS))
        val sample = assertNotNull(DirectRegularSampler(client).sample("$origin/s", emptyMap(), 20_000, 5_000, false))
        assertEquals(20_000, sample.bytes)
        assertTrue(sample.ms < 400, "timed from the first byte, not the request: ${sample.ms} ms")
    }

    @Test
    fun `a sample uses a connection of its own, never the player's pool`() {
        val player = OkHttpClient()
        val sampler = DirectRegularSampler(player)
        for (http11 in listOf(false, true)) {
            val client = sampler.clientFor(maxMs = 1_000, http11 = http11)
            assertTrue(client.connectionPool !== player.connectionPool)
            assertTrue(!client.retryOnConnectionFailure)
        }
        assertEquals(listOf(Protocol.HTTP_1_1), sampler.clientFor(1_000, http11 = true).protocols)
    }

    @Test
    fun `a sample stops at max_ms and keeps what arrived in it`() = runBlocking {
        val origin = start()
        server.enqueue(MockResponse().setBody(bytes(1_000_000)).throttleBody(16_384, 100, TimeUnit.MILLISECONDS))
        val sample = assertNotNull(DirectRegularSampler(client).sample("$origin/s", emptyMap(), 1_000_000, 400, false))
        assertTrue(sample.bytes in 1 until 1_000_000, "${sample.bytes}")
        assertTrue(sample.ms <= 400, "${sample.ms}")
    }

    @Test
    fun `cancelling while waiting for headers or more body bytes cancels the call and releases the connection`() = runBlocking {
        val origin = start()
        for (waitingForBody in listOf(false, true)) {
            // Leave the socket open without answering, or after one byte of a two-byte response.
            server.enqueue(
                if (waitingForBody) MockResponse().setBody("a").setHeader("Content-Length", 2)
                else MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE),
            )
            val firstByte = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Call>()
            val observed = client.newBuilder().eventListener(object : EventListener() {
                override fun connectionReleased(call: Call, connection: Connection) {
                    released.complete(call)
                }
            }).build()
            val sampler = DirectRegularSampler(observed, nowUnixMs = {
                firstByte.complete(Unit)
                1L
            })
            val taking = launch(Dispatchers.IO) { sampler.sample("$origin/s", emptyMap(), 1_000, 30_000, false) }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                if (waitingForBody) firstByte.await()
                taking.cancelAndJoin()
                assertTrue(released.await().isCanceled())
            }
        }
    }

    @Test
    fun `an invalid plan header or URL yields no sample and sends no request`() = runBlocking {
        val origin = start()
        val sampler = DirectRegularSampler(client)
        assertNull(sampler.sample("$origin/s", mapOf("bad name" to "value"), 1_000, 1_000, false))
        assertNull(sampler.sample("$origin/s", mapOf("X-Plan" to "bad\nvalue"), 1_000, 1_000, false))
        assertNull(sampler.sample("invalid", emptyMap(), 1_000, 1_000, false))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a failed, empty or unreachable GET is no sample`() = runBlocking {
        val origin = start()
        val sampler = DirectRegularSampler(client)
        server.enqueue(MockResponse().setResponseCode(500).setBody("nope"))
        assertNull(sampler.sample("$origin/s", emptyMap(), 1_000, 1_000, false))
        server.enqueue(MockResponse().setResponseCode(200))
        assertNull(sampler.sample("$origin/s", emptyMap(), 1_000, 1_000, false))
        // Never follows a redirect off the saved address.
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "$origin/elsewhere"))
        assertNull(sampler.sample("$origin/s", emptyMap(), 1_000, 1_000, false))
        assertEquals(3, server.requestCount)
        server.shutdown()
        assertNull(sampler.sample("$origin/s", emptyMap(), 1_000, 1_000, false))
    }

    @Test
    fun `the media URL is the plan's, on the saved address, never loopback or another origin`() {
        fun plan(url: String) = """{"plan_id":"p","stream":{"url":"$url"}}"""
        assertEquals("https://silo.example/base/api/v2/stream/s1", regularMediaUrl(plan("/api/v2/stream/s1"), "https://silo.example/base"))
        assertEquals("https://silo.example/base/x", regularMediaUrl(plan("https://silo.example/base/x"), "https://silo.example/base"))
        assertNull(regularMediaUrl(plan("/api/v2/stream/s1"), "http://silo.example/base"))
        assertNull(regularMediaUrl(plan("http://silo.example/base/x"), "http://silo.example/base"))
        assertNull(regularMediaUrl(plan("https://proxy.example/x"), "https://silo.example/base"))
        assertNull(regularMediaUrl(plan("http://127.0.0.1:41234/d/T/x"), "https://silo.example/base"))
        assertNull(regularMediaUrl("""{"plan_id":"p"}""", "https://silo.example/base"))
    }

    // require_http11

    private fun trusting(certificate: TestCertificate): OkHttpClient {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("test", certificate.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            .trustManagers.single() as X509TrustManager
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    @Test
    fun `the HTTP 1_1 transport never negotiates HTTP 2 where the default one does`() {
        val origin = start(http2 = true)
        repeat(2) { server.enqueue(MockResponse().setBody("ok")) }
        client.newCall(Request.Builder().url("$origin/a").build()).execute().use { assertEquals(Protocol.HTTP_2, it.protocol) }
        http11Only(client).newCall(Request.Builder().url("$origin/b").build()).execute().use { assertEquals(Protocol.HTTP_1_1, it.protocol) }
    }

    @Test
    fun `a sample honors require_http11 and records the protocol it negotiated`() = runBlocking {
        val origin = start(http2 = true)
        repeat(2) { server.enqueue(MockResponse().setBody(bytes(4_096))) }
        val sampler = DirectRegularSampler(client)
        assertEquals(Reading.HttpProtocol.H1, sampler.sample("$origin/s", emptyMap(), 1_000, 5_000, http11 = true)?.protocol)
        assertEquals(Reading.HttpProtocol.H2, sampler.sample("$origin/s", emptyMap(), 1_000, 5_000, http11 = false)?.protocol)
    }
}
