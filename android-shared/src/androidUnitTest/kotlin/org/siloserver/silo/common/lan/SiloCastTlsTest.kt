package org.siloserver.silo.common.lan

import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.common.cast.SiloCastDialer
import org.siloserver.silo.common.cast.SiloCastNsdBrowser
import org.siloserver.silo.common.cast.SiloCastTarget
import org.bouncycastle.tls.BasicTlsPSKIdentity
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto

class SiloCastTlsTest {
    @Test
    fun scopedLocalAddressLeadsWithoutLosingOtherRoutes() {
        val ipv4 = InetAddress.getByName("192.0.2.1")
        val local = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1").address, 7)
        assertEquals(
            listOf(local.hostAddress, ipv4.hostAddress),
            SiloCastNsdBrowser.orderedHosts(listOf(ipv4, local, ipv4)),
        )
    }

    /**
     * BouncyCastle zeroes the PSK buffer after a TLS 1.2 handshake. The server
     * once handed it a shared key array, so one TLS 1.2 client wiped the key
     * for the process and every later handshake failed.
     */
    @Test
    fun tls12ClientCannotWipeTheReceiversKey() {
        val listener = ServerSocket(0, 3, InetAddress.getByName("127.0.0.1"))
        val servers = Collections.synchronizedList(mutableListOf<SiloCastTlsSession>())
        val worker = thread(isDaemon = true, name = "silocast-tls-test-server") {
            repeat(3) { runCatching { servers += SiloCastTls.accept(listener.accept()) } }
        }
        try {
            repeat(2) {
                val socket = Socket("127.0.0.1", listener.localPort)
                val protocol = TlsClientProtocol(socket.getInputStream(), socket.getOutputStream())
                // Offers only TLS 1.2, so a completed handshake is a TLS 1.2 one.
                protocol.connect(Tls12PskClient(BcTlsCrypto(SecureRandom())))
                protocol.close()
                socket.close()
            }
            // An ordinary (TLS 1.3) client still gets through afterwards.
            val target = SiloCastTarget("tv", "TV", "127.0.0.2", listener.localPort, 2, alternateHosts = listOf("127.0.0.1"))
            SiloCastDialer.dial(target, pairingKey = null, connectTimeoutMs = 5_000).close()
        } finally {
            // The last server-side handshake can still be finishing.
            worker.join(5_000)
            listener.close()
            synchronized(servers) { servers.toList() }.forEach { it.close() }
        }
    }

    private class Tls12PskClient(crypto: BcTlsCrypto) : PSKTlsClient(
        crypto,
        BasicTlsPSKIdentity("silo-cast".toByteArray(), "silo-cast-v1".toByteArray()),
    ) {
        override fun getSupportedCipherSuites(): IntArray = intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)

        override fun getSupportedVersions(): Array<ProtocolVersion> = arrayOf(ProtocolVersion.TLSv12)
    }
}
