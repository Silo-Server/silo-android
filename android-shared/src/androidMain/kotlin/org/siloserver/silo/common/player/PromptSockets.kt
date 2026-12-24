package org.siloserver.silo.common.player

import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Sockets that send each request at once. OkHttp leaves Nagle's algorithm on, which holds back a
 * second short request on a connection until the server has confirmed the first. Over HTTP/2, all but
 * one of the parts [FilmParts] asks for together would arrive a round trip late.
 */
internal object PromptSockets : SocketFactory() {
    override fun createSocket() = Socket().apply { tcpNoDelay = true }

    override fun createSocket(host: String, port: Int) = Socket(host, port).apply { tcpNoDelay = true }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int) =
        Socket(host, port, localHost, localPort).apply { tcpNoDelay = true }

    override fun createSocket(host: InetAddress, port: Int) = Socket(host, port).apply { tcpNoDelay = true }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int) =
        Socket(address, port, localAddress, localPort).apply { tcpNoDelay = true }
}
