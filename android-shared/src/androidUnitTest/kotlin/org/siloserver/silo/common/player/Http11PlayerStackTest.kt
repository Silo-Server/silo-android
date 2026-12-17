package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.net.InetAddress
import java.security.KeyStore
import java.util.Collections
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.network.TestCertificate

/**
 * `require_http11` on the player's own stack: while the attempt's flag is set,
 * the player's media requests go out on HTTP/1.1 against a server that offers
 * HTTP/2, through the same factories the player is built with.
 */
@RunWith(RobolectricTestRunner::class)
class Http11PlayerStackTest {
    private val server = MockWebServer()

    @AfterTest
    fun tearDown() = server.shutdown()

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test
    fun `the player's data sources use the HTTP 1_1 client exactly while the attempt's flag is set`() {
        val certificate = TestCertificate("127.0.0.1")
        server.useHttps(certificate.serverSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        repeat(2) { server.enqueue(MockResponse().setBody("media")) }

        val negotiated = Collections.synchronizedList(mutableListOf<Protocol?>())
        val transport = trusting(certificate).newBuilder()
            .addNetworkInterceptor { chain -> negotiated += chain.connection()?.protocol(); chain.proceed(chain.request()) }
            .build()
        var flag = true
        // As SiloPlayerFactory builds it from PlayerModule's two factories.
        val factory = Http11SwitchingDataSourceFactory(
            OkHttpDataSource.Factory(auxiliaryAwareCallFactory(transport)),
            http11DataSourceFactory(transport),
        ) { flag }

        fun read() = factory.createDataSource().run {
            open(DataSpec(Uri.parse("https://127.0.0.1:${server.port}/api/v2/stream/s1")))
            close()
        }
        read()
        flag = false
        read()
        assertEquals(listOf<Protocol?>(Protocol.HTTP_1_1, Protocol.HTTP_2), negotiated)
    }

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
}
