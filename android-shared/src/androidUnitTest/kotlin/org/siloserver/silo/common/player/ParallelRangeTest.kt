package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.localroute.LocalRouteHeaders

@RunWith(RobolectricTestRunner::class)
class ParallelRangeTest {
    private val chunk = 4 * 1024 * 1024
    private val bytes = kotlin.random.Random(47).nextBytes(chunk * 4 + 23)
    private val server = MockWebServer()
    private val base = OkHttpClient.Builder().dns(object : okhttp3.Dns {
        override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress())
    }).build()
    private val client = parallelRangeClient(base)

    @AfterTest
    fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        base.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    private fun download(start: Int, media3: Boolean = false, customize: (Int, MockResponse) -> MockResponse): ByteArray {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setBody(Buffer().write(bytes))
                val from = range.substringAfter('=').substringBefore('-').toInt()
                val to = range.substringAfter('-').toIntOrNull() ?: bytes.lastIndex
                if (from > start && request.getHeader("If-Range") != "\"one\"") return MockResponse().setResponseCode(412)
                val response = MockResponse().setResponseCode(206)
                    .setHeader("ETag", "\"one\"")
                    .setHeader("Content-Range", "bytes $from-$to/${bytes.size}")
                    .setBody(Buffer().write(bytes, from, to - from + 1))
                return customize(from, response)
            }
        }
        val url = server.url("/movie").newBuilder().host("media.example").build()
        if (media3) {
            val source = RefreshingHttpDataSource(
                factory = OkHttpDataSource.Factory(base),
                authSession = MediaAuthSession(TokenManagerImpl(), base),
                isResumableDirectPlayUri = { true },
                rangeFactory = OkHttpDataSource.Factory(client),
            )
            try {
                val spec = DataSpec.Builder().setUri(url.toString()).setPosition(start.toLong()).build()
                assertEquals((bytes.size - start).toLong(), source.open(spec))
                val out = ByteArray(bytes.size - start)
                var pos = 0
                while (pos < out.size) {
                    val n = source.read(out, pos, minOf(37_123, out.size - pos))
                    assertTrue(n > 0)
                    pos += n
                }
                assertEquals(-1, source.read(out, 0, 1))
                return out
            } finally {
                source.close()
            }
        }
        val request = Request.Builder().url(url).apply {
            if (start != 0) header("Range", "bytes=$start-")
        }.build()
        return client.newCall(request).execute().use { it.body!!.bytes() }
    }

    @Test
    fun concurrentRangesAfterSeekRemainOrderedThroughShortTail() {
        val later = CountDownLatch(1)
        val overlapped = AtomicBoolean()
        val result = download(17) { from, response ->
            if (from == 17 + chunk) overlapped.set(later.await(5, TimeUnit.SECONDS))
            if (from == 17 + 2 * chunk) later.countDown()
            response
        }
        assertTrue(overlapped.get())
        assertEquals(5, server.requestCount)
        assertEquals(4, client.dispatcher.maxRequestsPerHost)
        assertEquals("bytes=17-4194320", server.takeRequest().getHeader("Range"))
        assertContentEquals(bytes.copyOfRange(17, bytes.size), result)
    }

    @Test
    fun changedEntityIsNeverSplicedIn() {
        assertFailsWith<EntityChangedException> {
            download(0) { from, response ->
                if (from == chunk) response.setHeader("ETag", "\"two\"") else response
            }
        }
    }

    @Test
    fun invalidRangeRestartsAtFirstUnconsumedByte() {
        assertSingleStreamRecovery { it.setHeader("Content-Range", "bytes 0-10/11") }
    }

    @Test
    fun errorResponseEtagDoesNotReplaceMediaValidator() {
        assertSingleStreamRecovery {
            MockResponse().setResponseCode(503).setHeader("ETag", "\"error\"").setBody("Try again")
        }
    }

    private fun assertSingleStreamRecovery(fail: (MockResponse) -> MockResponse) {
        val bad = AtomicBoolean(true)
        assertContentEquals(bytes, download(0, media3 = true) { from, response ->
            if (from == chunk && bad.getAndSet(false)) fail(response) else response
        })
        assertFalse(bad.get())
        val requests = List(server.requestCount) { server.takeRequest() }
        val resumed = requests.single { it.getHeader("Range") == "bytes=4194304-" }
        assertEquals("\"one\"", resumed.getHeader("If-Range"))
    }

    @Test
    fun onlyRemoteOpenEndedReadsCanSplit() {
        val spec = DataSpec(Uri.parse("https://media.example/movie"))
        assertTrue(spec.canSplitRanges())
        assertFalse(spec.buildUpon().setLength(200).build().canSplitRanges())
        assertFalse(spec.buildUpon().setHttpMethod(DataSpec.HTTP_METHOD_HEAD).build().canSplitRanges())
        assertFalse(spec.withAdditionalHeaders(mapOf(LocalRouteHeaders.MEDIA to "7")).canSplitRanges())
        for (host in listOf("localhost", "127.0.0.1", "[::1]", "192.168.1.3", "10.0.0.2", "[fd00::7]", "box.local")) {
            assertFalse(DataSpec(Uri.parse("http://$host/movie")).canSplitRanges(), host)
        }
    }

    @Test
    fun weakValidatorFallsBackToUnsplitRequest() {
        assertContentEquals(bytes, download(0) { _, response -> response.setHeader("ETag", "W/\"one\"") })
        assertEquals(2, server.requestCount)
    }
}
