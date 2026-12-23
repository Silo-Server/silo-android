package org.siloserver.silo.common.player

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerFetchLogTest {
    private var clock = 1_000L
    private val lines = mutableListOf<String>()
    private val fetchLog = PlayerFetchLog(now = { clock }, log = { lines += it })

    /** Answers every request itself with 100 bytes, 40 ms after it was sent. */
    private fun client() =
        OkHttpClient.Builder()
            .addInterceptor(fetchLog)
            .addInterceptor { chain ->
                clock += 40
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(206)
                    .message("Partial Content")
                    .body(ByteArray(100).toResponseBody(null))
                    .build()
            }
            .build()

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
}
