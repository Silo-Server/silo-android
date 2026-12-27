package org.siloserver.silo.common.cast

import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import org.siloserver.silo.common.lan.SealedSiloCastConnection
import org.siloserver.silo.common.lan.SiloCastConnection
import org.siloserver.silo.common.lan.SiloCastSealed
import org.siloserver.silo.common.lan.SiloCastTls
import org.siloserver.silo.common.lan.StreamSiloCastConnection
import org.siloserver.silo.common.lan.asConnection

/** A sealed Roku refused this phone's pairing key: it was reset, or never matched. */
class SiloCastPairingRefusedException : IOException("The TV refused the pairing key.")

/**
 * Opens a receiver's control channel over the transport its discovery record
 * fixed ([SiloCastTarget.transport]). There is no fallback between them: a
 * TLS-PSK TV that fails the handshake is never retried in plain text.
 * Blocking; call on IO.
 */
object SiloCastDialer {
    private const val HANDSHAKE_TIMEOUT_MS = 10_000

    fun dial(target: SiloCastTarget, pairingKey: ByteArray?, connectTimeoutMs: Int): SiloCastConnection =
        when (target.transport) {
            SiloCastTransport.TlsPsk -> SiloCastTls.connect(connectSocket(target, connectTimeoutMs)).asConnection()
            SiloCastTransport.Plain -> plain(target, connectTimeoutMs).second
            SiloCastTransport.Sealed -> sealed(
                target,
                connectTimeoutMs,
                requireNotNull(pairingKey) { "A sealed TV needs its pairing key." },
            )
        }

    // Only retry TCP establishment. A receiver that answered owns the handshake.
    private fun connectSocket(target: SiloCastTarget, timeoutMs: Int): Socket {
        val hosts = listOf(target.host) + target.alternateHosts
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        for ((index, host) in hosts.withIndex()) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            val attemptMs = (remainingMs / (hosts.size - index)).coerceAtLeast(1).toInt()
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, target.port), attemptMs)
                return socket
            } catch (e: Throwable) {
                runCatching { socket.close() }
                if (e !is IOException || index == hosts.lastIndex || System.nanoTime() >= deadline) throw e
            }
        }
        error("A target always has a host")
    }

    private fun plain(target: SiloCastTarget, connectTimeoutMs: Int): Pair<Socket, SiloCastConnection> {
        val socket = connectSocket(target, connectTimeoutMs)
        try {
            socket.tcpNoDelay = true
            return socket to StreamSiloCastConnection(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                isOpen = { socket.isConnected && !socket.isClosed },
                onClose = { runCatching { socket.close() } },
            )
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    /**
     * The `sealed_hello` exchange (silo-roku `docs/silocontrol.md` section
     * 9.2): the phone's plain frame first, then the Roku's. A Roku that does
     * not know the key answers `close unauthorized` in plain text instead.
     */
    private fun sealed(target: SiloCastTarget, connectTimeoutMs: Int, key: ByteArray): SiloCastConnection {
        val (socket, plain) = plain(target, connectTimeoutMs)
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val keyId = SiloCastSealed.keyId(key)
            val nonce = SiloCastSealed.newNonce()
            plain.writeFrame(SiloCastSealed.helloText(keyId, nonce).encodeToByteArray())
            val reply = plain.readFrame() ?: throw EOFException("The TV closed the connection during pairing.")
            val hello = SiloCastSealed.readHello(reply.decodeToString())
            if (hello == null || hello.keyId != keyId) throw SiloCastPairingRefusedException()
            socket.soTimeout = 0
            return SealedSiloCastConnection(plain, SiloCastSealed.sessionKeys(key, nonce, hello.nonce))
        } catch (t: Throwable) {
            plain.close()
            throw t
        }
    }
}
