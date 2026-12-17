package org.siloserver.silo.common.player

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * The player transport's proxies: none for a loopback host, so a Silo Direct
 * gateway URL, whose path carries a token, never goes to a system or Wi-Fi
 * HTTP proxy; [fallback]'s answer, read at each request, for every other host,
 * so ordinary media keeps using the device's proxy.
 */
internal class LoopbackDirectProxySelector(
    private val fallback: () -> ProxySelector? = ProxySelector::getDefault,
) : ProxySelector() {
    override fun select(uri: URI): List<Proxy> =
        if (isLoopbackHost(uri.host)) NO_PROXY else fallback()?.select(uri) ?: NO_PROXY

    override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {
        fallback()?.connectFailed(uri, address, failure)
    }

    private companion object {
        val NO_PROXY = listOf(Proxy.NO_PROXY)

        /** `127.0.0.1`, `::1` (bracketed or not, as a URI may give it) or `localhost`. */
        fun isLoopbackHost(host: String?): Boolean = when (host?.lowercase()?.removeSurrounding("[", "]")) {
            "127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost" -> true
            else -> false
        }
    }
}
