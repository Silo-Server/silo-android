package org.siloserver.silo.common.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.avi.AviExtractor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.siloserver.silo.network.TokenManagerImpl

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class DirectPlayResponseHeadersTest {
    @Test
    fun directPlayHandsTheServersContentTypeToTheExtractors() {
        val server = MockWebServer(); server.start()
        val client = buildPlayerOkHttpClient()
        try {
            val stream = Uri.parse(server.url("/stream/session-1").toString())
            server.enqueue(MockResponse().setHeader("Content-Type", "video/x-msvideo").setBody("RIFF"))
            val tokens = TokenManagerImpl()
            runBlocking { tokens.setServerUrl(server.url("/").toString()) }
            val policy = SiloMediaLoadErrorHandlingPolicy({ it == stream }, { 0L })
            val source = policy.trackDirectPlayReads(
                AuthenticatedDataSourceFactory(
                    RuntimeEnvironment.getApplication(),
                    OkHttpDataSource.Factory(client),
                    MediaAuthSession(tokens, client),
                    serverUrlProvider = { server.url("/").toString() },
                ),
            ).createDataSource()

            source.open(DataSpec(stream))

            // ProgressiveMediaPeriod hands these headers to the extractors factory. An AVI
            // whose CBR MP3 audio also sniffs as MP3 must still open as AVI.
            assertEquals(listOf("video/x-msvideo"), source.responseHeaders["Content-Type"])
            val first = DefaultExtractorsFactory().createExtractors(stream, source.responseHeaders).first()
            assertEquals<Class<*>>(AviExtractor::class.java, first.underlyingImplementation.javaClass)
            source.close()
        } finally {
            client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll(); server.shutdown()
        }
    }
}
