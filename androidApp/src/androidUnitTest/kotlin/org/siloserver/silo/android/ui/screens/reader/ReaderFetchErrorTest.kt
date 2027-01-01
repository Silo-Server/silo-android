package org.siloserver.silo.android.ui.screens.reader

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.TokenManager
import org.siloserver.silo.network.TokenManagerImpl

/** What a reader shows when the book can't be fetched: never the exception's words, which name the server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReaderFetchErrorTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun unreachableServerShowsTheNetworkText() {
        show(fetchFailure { throw ConnectException("Failed to connect to /192.0.2.10:8096") })

        compose.onNodeWithText("Network error. Check your connection.").assertIsDisplayed()
    }

    @Test
    fun connectionThatStallsMidBookShowsTheTimeoutText() {
        show(
            fetchFailure { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(failingBody(SocketTimeoutException("timeout"))).build()
            },
        )

        compose.onNodeWithText("The server took too long to respond. Try again.").assertIsDisplayed()
    }

    @Test
    fun answerFromTheServerKeepsItsReason() {
        show(
            fetchFailure { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                    .body(failingBody(IOException("unread"))).build()
            },
        )

        compose.onNodeWithText("Could not open book: HTTP 404 fetching reader file").assertIsDisplayed()
    }

    private fun show(failure: Throwable) = compose.setContent { Text(readerLoadErrorMessage(failure)) }

    private fun fetchFailure(answer: (Interceptor.Chain) -> Response): Throwable {
        val scope = AuthScopeSnapshot("server", "profile", "http://192.0.2.10:8096", null)
        val tokens = object : TokenManager by TokenManagerImpl() {
            override suspend fun snapshotCurrentScope() = scope
        }
        return assertFailsWith<Throwable> {
            runBlocking {
                resolveReaderFile(
                    context = ApplicationProvider.getApplicationContext(),
                    okHttp = OkHttpClient.Builder().addInterceptor(Interceptor { answer(it) }).build(),
                    url = "/api/v2/ebooks/book/files/7/read",
                    serverUrl = scope.serverUrl,
                    extension = "pdf",
                    authority = DurableLoginAuthority("login", scope),
                    tokenManager = tokens,
                )
            }
        }
    }

    private fun failingBody(failure: IOException) = object : ResponseBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength() = -1L
        override fun source(): BufferedSource = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long = throw failure
        }.buffer()
    }
}
