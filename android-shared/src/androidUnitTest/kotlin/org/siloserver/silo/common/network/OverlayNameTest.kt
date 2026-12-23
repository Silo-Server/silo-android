package org.siloserver.silo.common.network

import java.net.InetAddress
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/** A bare machine name completed by an overlay network's redirect, over real connections to a local stand-in. */
class OverlayNameTest {
    private val asked = mutableListOf<String>()
    private var target = "https://silo.tailnet.example"
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val origin = request.getHeader("X-Origin").orEmpty().also { asked += it }
                return if (origin.startsWith("http://")) {
                    MockResponse().setResponseCode(307).setHeader("Location", target + request.path)
                } else {
                    MockResponse().setBody("""{"server_id":"srv"}""")
                }
            }
        }
        start()
    }

    @AfterTest fun tearDown() = server.shutdown()

    /** Sends every request to [server], which is told the origin that was asked for. [overlay] answers for each hop. */
    private fun resolver(vararg overlay: Boolean): SecureOriginResolver {
        val hops = overlay.iterator()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val standIn = request.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
            val origin = "${request.url.scheme}://${request.url.host}"
            val answer = chain.proceed(request.newBuilder().url(standIn).header("X-Origin", origin).build())
            answer.newBuilder().request(request).build()
        }.build()
        val overOverlay: (Socket) -> Boolean = { hops.next() }
        return SecureOriginResolver(client, overOverlay)
    }

    /** Elsewhere, whoever answers for the name could send the sign-in to a server of their own. */
    @Test
    fun aNameIsCompletedOnlyWhenBothStepsRanOverTheOverlay() = runBlocking {
        assertEquals("https://silo.tailnet.example", resolver(true, true).secureOrigin("http://silo"))
        assertNull(resolver(true, false).secureOrigin("http://silo"))
        asked.clear()
        assertNull(resolver(false, true).secureOrigin("http://silo"))
        assertEquals(listOf("http://silo"), asked, "the address it was sent to must not be asked")
    }

    /** Nobody typed that name, so whoever answers to it elsewhere isn't sent a request. */
    @Test
    fun aNameTheAppLooksForByItselfIsAskedOnTheOverlayOnly() = runBlocking {
        assertNull(resolver(false, true).overlayServer("silo"))
        assertEquals(emptyList(), asked)
        assertNull(resolver(true, false).overlayServer("silo"))
        assertEquals(listOf("http://silo"), asked)
    }

    @Test
    fun aRedirectToAnotherMachineOrPastAFullNameIsRefused() = runBlocking {
        target = "https://other.tailnet.example"
        assertNull(resolver(true, true).secureOrigin("http://silo"))
        target = "https://silo.example.evil.test"
        assertNull(resolver(true, true).secureOrigin("http://silo.example"))
        // Its own name over HTTPS is a server behind a proxy, not one found on the overlay.
        target = "https://silo"
        assertNull(resolver(true, true).overlayServer("silo"))
    }

    @Test
    fun onlyOverlayRangesCount() {
        fun v4(first: Int, second: Int) = InetAddress.getByAddress(byteArrayOf(first.toByte(), second.toByte(), 0, 1))
        fun v6(prefix: String) = InetAddress.getByName("$prefix::1")
        val inside = listOf(v4(100, 64), v4(100, 127), v6("fd7a:115c:a1e0"), v6("fd7a:115c:a1e0:ab12"))
        val outside = listOf(v4(100, 63), v4(100, 128), v4(192, 168), v4(10, 0), v6("fd7a:115c:a1e1"), v6("fe80"), v6(""))
        assertEquals(inside, (inside + outside).filter(::isOverlayAddress))
    }
}
