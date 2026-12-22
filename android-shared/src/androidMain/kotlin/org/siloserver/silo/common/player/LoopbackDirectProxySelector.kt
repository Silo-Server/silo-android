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
        if (isLoopbackHost(uri.host)) NO_PROXY else device()?.select(uri) ?: NO_PROXY

    override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {
        device()?.connectFailed(uri, address, failure)
    }

    /** [fallback]'s selector, unless that is this one: asking itself would never return. */
    private fun device(): ProxySelector? = fallback()?.takeIf { it !== this }

    private companion object {
        val NO_PROXY = listOf(Proxy.NO_PROXY)

        /**
         * An IPv4 literal in `127.0.0.0/8`, `::1` (bracketed or not, as a URI
         * may give it) or `localhost`, with or without a trailing dot.
         */
        fun isLoopbackHost(host: String?): Boolean = when (val name = host?.lowercase()?.removeSurrounding("[", "]")) {
            null -> false
            "::1", "0:0:0:0:0:0:0:1", "localhost", "localhost." -> true
            else -> isLoopbackIpv4(name)
        }

        /** Four decimal numbers, each 0 to 255, the first 127: `127.example.com` is a name. */
        fun isLoopbackIpv4(name: String): Boolean {
            val parts = name.split('.')
            return parts.size == 4 &&
                parts.all { it.length in 1..3 && it.all { c -> c in '0'..'9' } && it.toInt() <= 255 } &&
                parts[0].toInt() == 127
        }
    }
}
