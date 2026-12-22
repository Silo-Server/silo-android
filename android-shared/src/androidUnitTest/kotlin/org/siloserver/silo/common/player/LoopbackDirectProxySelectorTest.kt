package org.siloserver.silo.common.player

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The player transport sends a Silo Direct gateway URL to no proxy, and everything else as the device says. */
class LoopbackDirectProxySelectorTest {
    private val deviceProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example", 3128))

    private class Device(val answer: List<Proxy>) : ProxySelector() {
        val asked = mutableListOf<URI>()
        val failures = mutableListOf<Triple<URI, SocketAddress, IOException>>()
        override fun select(uri: URI): List<Proxy> = answer.also { asked += uri }
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {
            failures += Triple(uri, sa, ioe)
        }
    }

    @Test
    fun `a loopback host gets no proxy and the device's selector is not asked`() {
        val device = Device(listOf(deviceProxy))
        val selector = LoopbackDirectProxySelector { device }
        for (url in listOf("http://127.0.0.1:41234/d/token/", "http://[::1]:41234/d/token/", "http://localhost:41234/d/token/", "http://LOCALHOST:1/")) {
            assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI(url)), url)
        }
        assertTrue(device.asked.isEmpty())
    }

    @Test
    fun `every IPv4 literal in 127 slash 8 and localhost with a trailing dot are loopback`() {
        val device = Device(listOf(deviceProxy))
        val selector = LoopbackDirectProxySelector { device }
        for (url in listOf("http://127.0.0.2:41234/d/token/", "http://127.255.255.254/", "http://127.1.2.3/", "http://localhost.:41234/d/token/")) {
            assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI(url)), url)
        }
        assertTrue(device.asked.isEmpty())
    }

    @Test
    fun `a name or literal that only looks like loopback goes to the device's selector`() {
        val device = Device(listOf(deviceProxy))
        val selector = LoopbackDirectProxySelector { device }
        val urls = listOf("http://127.example.com/", "http://127.0.0.1.example.com/", "http://128.0.0.1/", "http://localhost.example/")
        for (url in urls) {
            assertEquals(listOf(deviceProxy), selector.select(URI(url)), url)
        }
        assertEquals(urls.map(::URI), device.asked)
    }

    @Test
    fun `a default selector that is this one is never asked`() {
        lateinit var selector: LoopbackDirectProxySelector
        selector = LoopbackDirectProxySelector { selector }
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("https://silo.example/")))
        selector.connectFailed(URI("https://silo.example/"), InetSocketAddress.createUnresolved("proxy.example", 3128), IOException("refused"))
    }

    @Test
    fun `another host gets what the device's selector says`() {
        val device = Device(listOf(deviceProxy))
        val selector = LoopbackDirectProxySelector { device }
        assertEquals(listOf(deviceProxy), selector.select(URI("https://silo.example/stream/v3/a")))
        assertEquals(listOf(deviceProxy), selector.select(URI("http://192.168.1.10:8096/media")))
        assertEquals(listOf(URI("https://silo.example/stream/v3/a"), URI("http://192.168.1.10:8096/media")), device.asked)
        // No device selector: no proxy.
        assertEquals(listOf(Proxy.NO_PROXY), LoopbackDirectProxySelector { null }.select(URI("https://silo.example/")))
    }

    @Test
    fun `a failure report is passed on`() {
        val device = Device(listOf(deviceProxy))
        val failure = IOException("refused")
        val address = InetSocketAddress.createUnresolved("proxy.example", 3128)
        LoopbackDirectProxySelector { device }.connectFailed(URI("https://silo.example/"), address, failure)
        assertEquals(listOf(Triple(URI("https://silo.example/"), address as SocketAddress, failure)), device.failures)
    }

    @Test
    fun `the player transport and the clients built from it use it`() {
        val transport = buildPlayerOkHttpClient()
        assertIs<LoopbackDirectProxySelector>(transport.proxySelector)
        assertIs<LoopbackDirectProxySelector>(http11Only(transport).proxySelector)
        assertIs<LoopbackDirectProxySelector>(transport.withSidecarSubtitleTimeouts().proxySelector)
        assertIs<LoopbackDirectProxySelector>(http11Only(transport.withSidecarSubtitleTimeouts()).proxySelector)
        assertIs<LoopbackDirectProxySelector>(parallelRangeClient(transport).proxySelector)
        assertEquals(null, transport.proxy)
    }
}
