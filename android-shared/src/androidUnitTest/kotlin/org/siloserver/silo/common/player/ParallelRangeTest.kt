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
    private val clients = mutableListOf(client)

    @AfterTest
    fun close() {
        clients.forEach {
            it.dispatcher.cancelAll()
            it.connectionPool.evictAll()
            it.dispatcher.executorService.shutdown()
        }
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

    /**
     * Reads the whole file from a stream opened with [sent], while [session]
     * answers the session's `Authorization` for a URL. Returns what each range
     * request carried, by its first byte.
     */
    private fun authorizationByRange(
        sent: String?,
        session: (String) -> String?,
        afterOpen: () -> Unit = {},
    ): Map<Int, String> {
        val seen = java.util.concurrent.ConcurrentHashMap<Int, String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                val from = range.substringAfter('=').substringBefore('-').toInt()
                val to = range.substringAfter('-').toInt()
                seen[from] = request.getHeader("Authorization") ?: NO_AUTHORIZATION
                return MockResponse().setResponseCode(206)
                    .setHeader("ETag", "\"one\"")
                    .setHeader("Content-Range", "bytes $from-$to/${bytes.size}")
                    .setBody(Buffer().write(bytes, from, to - from + 1))
            }
        }
        val ranged = parallelRangeClient(base, session).also { clients += it }
        val url = server.url("/movie").newBuilder().host("media.example").build()
        val request = Request.Builder().url(url).apply { if (sent != null) header("Authorization", sent) }.build()
        // The first range answers the open. Later ones are issued as the body is read.
        val response = ranged.newCall(request).execute()
        afterOpen()
        assertContentEquals(bytes, response.use { it.body!!.bytes() })
        assertEquals(setOf(0, chunk, 2 * chunk, 3 * chunk, 4 * chunk), seen.keys)
        return seen
    }

    @Test
    fun slicesIssuedAfterATokenRefreshCarryTheNewBearer() {
        var current: String? = "Bearer first"
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val seen = authorizationByRange(sent = "Bearer first", session = { asked += it; current }) {
            current = "Bearer second"
        }
        assertEquals("Bearer first", seen[0])
        assertEquals(setOf("Bearer second"), (seen - 0).values.toSet())
        // Only ever about the stream's own URL.
        assertEquals(setOf(server.url("/movie").newBuilder().host("media.example").build().toString()), asked.toSet())
    }

    @Test
    fun aCredentialTheSessionDidNotIssueIsCopiedUnchanged() {
        // The plan's own credential is not the session's to replace.
        val planned = authorizationByRange(sent = "Signed route-7", session = { "Bearer session" })
        assertEquals(setOf("Signed route-7"), planned.values.toSet())
        // A stream opened without one, such as a signed URL, gains none.
        val signed = authorizationByRange(sent = null, session = { "Bearer session" })
        assertEquals(setOf(NO_AUTHORIZATION), signed.values.toSet())
        // Once the session's bearer no longer belongs on the URL, slices keep what opened the stream.
        var current: String? = "Bearer first"
        val ended = authorizationByRange(sent = "Bearer first", session = { current }) { current = null }
        assertEquals(setOf("Bearer first"), ended.values.toSet())
        // Without a session answer the transport behaves as before.
        val unmanaged = authorizationByRange(sent = "Bearer first", session = { null })
        assertEquals(setOf("Bearer first"), unmanaged.values.toSet())
    }

    @Test
    fun onlyRemoteOpenEndedReadsCanSplit() {
        val spec = DataSpec(Uri.parse("https://media.example/movie"))
        assertTrue(spec.canSplitRanges())
        assertFalse(spec.buildUpon().setLength(200).build().canSplitRanges())
        assertFalse(spec.buildUpon().setHttpMethod(DataSpec.HTTP_METHOD_HEAD).build().canSplitRanges())
        assertFalse(spec.withAdditionalHeaders(mapOf(LocalRouteHeaders.MEDIA to "7")).canSplitRanges())
        assertFalse(spec.withAdditionalHeaders(mapOf(LocalRouteHeaders.REQUIRE_LOCAL to "1")).canSplitRanges())
        assertTrue(spec.withAdditionalHeaders(mapOf(LocalRouteHeaders.REQUIRE_LOCAL to "0")).canSplitRanges())
        for (host in listOf("localhost", "127.0.0.1", "[::1]", "192.168.1.3", "10.0.0.2", "[fd00::7]", "box.local")) {
            assertFalse(DataSpec(Uri.parse("http://$host/movie")).canSplitRanges(), host)
        }
    }

    @Test
    fun weakValidatorFallsBackToUnsplitRequest() {
        assertContentEquals(bytes, download(0) { _, response -> response.setHeader("ETag", "W/\"one\"") })
        assertEquals(2, server.requestCount)
    }

    private companion object {
        const val NO_AUTHORIZATION = "<none>"
    }
}
