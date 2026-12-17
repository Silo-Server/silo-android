package org.siloserver.silo.common.player

import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerFetchLogTest {
    private var clock = 1_000L
    private val lines = mutableListOf<String>()
    private val fetchLog = PlayerFetchLog(now = { clock }, log = { lines += it })

    /** Answers every request itself: [chunks] pieces of [chunkBytes], each arriving [chunkMs] after the last. */
    private fun client(chunks: Int = 1, chunkBytes: Long = 100, chunkMs: Long = 0, headersMs: Long = 40) =
        OkHttpClient.Builder()
            .addInterceptor(fetchLog)
            .addInterceptor { chain ->
                clock += headersMs
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .body(Timed(chunks, chunkBytes, chunkMs))
                    .build()
            }
            .build()

    private inner class Timed(private var chunks: Int, private val chunkBytes: Long, private val chunkMs: Long) : ResponseBody() {
        private val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (chunks == 0) return -1
                chunks--
                clock += chunkMs
                sink.write(ByteArray(chunkBytes.toInt()))
                return chunkBytes
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() = Unit
        }.buffer()

        override fun contentType(): MediaType? = null

        override fun contentLength(): Long = -1

        override fun source(): BufferedSource = source
    }

    private fun fetch(client: OkHttpClient, url: String, range: String? = "bytes=0-") {
        val request = Request.Builder().url(url).apply { if (range != null) header("Range", range) }.build()
        client.newCall(request).execute().use { it.body!!.source().readAll(okio.blackholeSink()) }
    }

    @Test
    fun logsARequestWithItsTimesAndNeverItsUrl() {
        fetchLog.mounted(7)
        clock += 15

        fetch(client(), "https://media.example/st/secret-token/file.mkv?st=another-secret")

        assertEquals(
            "fetch mount=7 n=1 remote sent=+15ms range=bytes=0- status=206 first_byte_ms=40 protocol=http/1.1",
            lines.first(),
        )
        assertEquals("fetch mount=7 n=1 ended bytes=100 ms=0", lines.last())
        assertTrue(lines.none { "secret" in it || "media.example" in it || "://" in it }, lines.toString())
    }

    @Test
    fun namesALoopbackHostTheGatewayWithoutItsToken() {
        fetchLog.mounted(1)

        fetch(client(), "http://127.0.0.1:41777/token-abc/plan/stream", range = null)

        assertTrue(lines.first().startsWith("fetch mount=1 n=1 gateway sent=+0ms range=none "), lines.toString())
        assertTrue(lines.none { "token-abc" in it || "41777" in it }, lines.toString())
    }

    @Test
    fun countsTheBytesReadAtEachMark() {
        fetchLog.mounted(2)

        // 300 ms per piece of 1,000 bytes: 0 bytes by 250 ms, 1,000 by 500 ms, 3,000 by 1 s, 6,000 by 2 s.
        fetch(client(chunks = 8, chunkBytes = 1_000, chunkMs = 300), "https://media.example/file")

        assertEquals("fetch mount=2 n=1 read at_250ms=0 at_500ms=1000 at_1000ms=3000 at_2000ms=6000", lines[1])
        assertEquals("fetch mount=2 n=1 ended bytes=8000 ms=2400", lines[2])
    }

    @Test
    fun aShortRequestLogsOnlyTheMarksItReached() {
        fetchLog.mounted(3)

        fetch(client(chunks = 2, chunkBytes = 1_000, chunkMs = 300), "https://media.example/file")

        assertEquals("fetch mount=3 n=1 read at_250ms=0 at_500ms=1000", lines[1])
        assertEquals("fetch mount=3 n=1 ended bytes=2000 ms=600", lines[2])
    }

    @Test
    fun logsNothingBeforeAMountAfterItsWindowOrPastItsCount() {
        val client = client()
        fetch(client, "https://media.example/file")
        assertEquals(emptyList(), lines)

        fetchLog.mounted(4)
        repeat(PlayerFetchLog.MAX_REQUESTS + 3) { fetch(client, "https://media.example/file") }
        assertEquals(PlayerFetchLog.MAX_REQUESTS, lines.count { " sent=+" in it })

        lines.clear()
        fetchLog.mounted(5)
        clock += PlayerFetchLog.WINDOW_MS + 1
        fetch(client, "https://media.example/file")
        assertEquals(emptyList(), lines)
    }

    @Test
    fun aNewMountStartsItsOwnCount() {
        val client = client()
        fetchLog.mounted(8)
        fetch(client, "https://media.example/file")
        fetchLog.mounted(9)
        fetch(client, "https://media.example/file")

        assertTrue(lines.any { it.startsWith("fetch mount=8 n=1 ") } && lines.any { it.startsWith("fetch mount=9 n=1 ") }, lines.toString())
    }
}
