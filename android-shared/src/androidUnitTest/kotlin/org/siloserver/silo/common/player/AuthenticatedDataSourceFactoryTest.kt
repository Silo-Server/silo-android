package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.CleartextOriginConsent
import org.siloserver.silo.network.CleartextOriginNotApprovedException
import org.siloserver.silo.common.io.ContentLimitExceeded
import androidx.media3.datasource.DataSource

@RunWith(RobolectricTestRunner::class)
class AuthenticatedDataSourceFactoryTest {
    private val closeables = mutableListOf<OkHttpClient>()

    @AfterTest
    fun tearDown() {
        closeables.forEach { client ->
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `unapproved cleartext stream is rejected before explicit plan headers reach transport`() {
        val transport = FakeHttpDataSource()
        val client = OkHttpClient().also { closeables += it }
        val tokens = TokenManagerImpl()
        runBlocking { tokens.setServerUrl("https://silo.example") }
        val source = RefreshingHttpDataSource(
            factory = FakeHttpDataSourceFactory(ArrayDeque(listOf(transport))),
            authSession = MediaAuthSession(
                tokenManager = tokens,
                refreshClient = client,
                cleartextOriginConsent = object : CleartextOriginConsent {
                    override suspend fun isApproved(origin: String): Boolean = false
                },
            ),
        )
        val plan = DataSpec.Builder()
            .setUri(Uri.parse("http://cdn.example/video"))
            .setHttpRequestHeaders(
                mapOf(
                    "Authorization" to "Bearer stream-plan",
                    "X-Stream-Signature" to "secret",
                ),
            )
            .build()

        assertFailsWith<CleartextOriginNotApprovedException> {
            source.open(plan)
        }
        assertEquals(emptyList(), transport.openedDataSpecs)
    }

    @Test
    fun sessionHeadersRequireExactSchemeHostAndPort() {
        val sessionHeaders = mapOf(
            "Authorization" to "Bearer silo-session",
            "X-Profile-Id" to "profile-1",
            "X-Profile-Token" to "profile-token",
        )
        listOf(
            "https://cdn.silo.example/video",
            "https://silo.example:444/video",
            "http://silo.example/video",
            "file:///tmp/video",
            "://malformed",
        ).forEach { requestUrl ->
            assertEquals(
                emptyMap(),
                authenticatedHeadersFor(
                    serverUrl = "https://silo.example",
                    requestUrl = requestUrl,
                    sessionHeaders = sessionHeaders,
                    explicitHeaders = emptyMap(),
                ),
                "Session credentials leaked to $requestUrl",
            )
        }
    }

    @Test
    fun `ranged reopen with prior etag rejects 200 without matching etag`() {
        val initial = FakeHttpDataSource(responseHeaders = mapOf("ETag" to listOf("\"v1\"")))
        val full = FakeHttpDataSource(responseCode = 200)
        val source = refreshingSource(initial, full)
        val uri = Uri.parse("https://cdn.example/video.mp4")

        source.open(DataSpec(uri))
        source.close()

        assertFailsWith<EntityChangedException> {
            source.open(DataSpec.Builder().setUri(uri).setPosition(8_192L).build())
        }
        assertTrue(full.closed)
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
    }

    private fun refreshingSource(
        vararg dataSources: FakeHttpDataSource,
    ): RefreshingHttpDataSource {
        val client = OkHttpClient().also {
            closeables += it
        }
        return RefreshingHttpDataSource(
            factory = FakeHttpDataSourceFactory(ArrayDeque(dataSources.toList())),
            authSession = MediaAuthSession(TokenManagerImpl(), client),
            isResumableDirectPlayUri = { true },
        )
    }

    private class FakeHttpDataSourceFactory(
        private val dataSources: ArrayDeque<FakeHttpDataSource>,
    ) : HttpDataSource.Factory {
        override fun createDataSource(): HttpDataSource = dataSources.removeFirst()

        override fun setDefaultRequestProperties(
            defaultRequestProperties: Map<String, String>,
        ): HttpDataSource.Factory = this
    }

    private class FakeHttpDataSource(
        private val responseHeaders: Map<String, List<String>> = emptyMap(),
        private val responseCode: Int = 200,
    ) : HttpDataSource {
        val openedDataSpecs = mutableListOf<DataSpec>()
        var closed = false

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            openedDataSpecs += dataSpec
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = openedDataSpecs.lastOrNull()?.uri

        override fun getResponseCode(): Int = responseCode

        override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

        override fun setRequestProperty(name: String, value: String) = Unit

        override fun clearRequestProperty(name: String) = Unit

        override fun clearAllRequestProperties() = Unit

        override fun close() {
            closed = true
        }
    }

    @Test
    fun subripNormalizationRejectsStreamedLimitPlusOneAndClosesUpstream() {
        val upstream = ByteArrayDataSource(
            bytes = byteArrayOf(1, 2, 3, 4, 5),
        )
        val source = SubripNormalizingDataSource(upstream, maxBytes = 4)

        assertFailsWith<ContentLimitExceeded> {
            source.open(subripDataSpec())
        }
        assertTrue(upstream.closed)
    }

    private fun subripDataSpec(): DataSpec =
        DataSpec(Uri.parse("https://silo.example/subtitles/1.srt"))

    private class ByteArrayDataSource(
        private val bytes: ByteArray,
    ) : DataSource {
        private var position = 0
        var closed = false

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long = C.LENGTH_UNSET.toLong()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == bytes.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        override fun getUri(): Uri = Uri.parse("https://silo.example/subtitles/1.srt")

        override fun close() {
            closed = true
        }
    }
}
