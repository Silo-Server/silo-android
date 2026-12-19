package org.siloserver.silo.common.sync

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl

internal interface SyncChannel {
    suspend fun send(type: String, fields: JsonObject = emptyBody)
    suspend fun receive(): JsonObject
    suspend fun finish()
}

internal data class SyncLanEndpoint(val host: String, val port: Int) {
    val address = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        fun parse(text: String): SyncLanEndpoint? = runCatching {
            require(text.all { it.code in 33..126 })
            val port = text.substringAfterLast(':').toInt()
            require(port in 1..65535)
            val host = text.substringBeforeLast(':')
            val url = httpsAddress("https://${host.lowercase()}").toHttpUrl()
            val endpoint = SyncLanEndpoint(url.host, port)
            require(endpoint.address == text.lowercase())
            if (':' in endpoint.host) {
                val first = endpoint.host.substringBefore(':').toInt(16)
                require(first in 0x2000..0x3fff || first in 0xfc00..0xfdff)
            }
            endpoint
        }.getOrNull()
    }
}

private fun localAddress(): InetAddress? = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback }
    .flatMap { it.inetAddresses.toList() }
    .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
    .sortedBy { if (it is Inet4Address) 0 else 1 }
    .firstOrNull {
        val first = it.address.first().toInt() and 0xff
        it is Inet4Address || (it is Inet6Address && (first in 0x20..0x3f || first in 0xfc..0xfd))
    }

// Closing the socket also interrupts a blocking read, write or accept when the screen leaves.
private suspend fun <T> Closeable.socketIo(block: () -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching { close() } }
    Dispatchers.IO.dispatch(continuation.context) {
        try {
            val result = block()
            continuation.resume(result) { _, value, _ -> (value as? Closeable)?.close() }
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        }
    }
}

internal class SyncLanSocket(private val socket: Socket) : Closeable {
    suspend fun connect(endpoint: SyncLanEndpoint) = socket.socketIo {
        socket.connect(InetSocketAddress(endpoint.host, endpoint.port), 3000)
    }

    suspend fun send(frame: ByteArray) = socket.socketIo {
        val output = DataOutputStream(socket.getOutputStream())
        output.writeInt(frame.size)
        output.write(frame)
        output.flush()
    }

    suspend fun read(): ByteArray = socket.socketIo {
        val input = DataInputStream(socket.getInputStream())
        val length = input.readInt()
        require(length in 72..16_384)
        ByteArray(length).also(input::readFully)
    }

    override fun close() = socket.close()
}

internal class SyncLanListener(address: InetAddress) : Closeable {
    private val server = ServerSocket(0, 16, address)
    val endpoint = SyncLanEndpoint(
        okhttp3.HttpUrl.Builder().scheme("https").host(address.hostAddress!!.substringBefore('%')).build().host,
        server.localPort,
    )

    suspend fun accept() = SyncLanSocket(server.socketIo { server.accept() })

    override fun close() = server.close()
}

internal const val MAX_PAIR_CANDIDATES = 8

private data class Selected(val channel: SyncRelay, val message: JsonObject)

internal suspend fun <T : Any> receivePair(
    http: SyncTransport,
    advertise: (String?) -> Unit,
    listener: SyncLanListener? = runCatching { localAddress()?.let(::SyncLanListener) }.getOrNull(),
    exchange: suspend (SyncRelay, JsonObject) -> T,
): T = coroutineScope {
    val key = PairCode(endpoint = listener?.endpoint)
    val selected = CompletableDeferred<Selected>()
    val opened = CompletableDeferred<Unit>()
    val relay = SyncRelay(http, key, receiver = true)
    val attempts = Job(currentCoroutineContext()[Job])
    try {
        launch(attempts + Dispatchers.IO) {
            try {
                relay.open()
                opened.complete(Unit)
                val first = relay.receive()
                selected.complete(Selected(relay, first))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (listener == null || e is PairExpired) selected.completeExceptionally(e)
                // Without a direct listener, a refused open has no usable QR code.
                if (listener == null) opened.completeExceptionally(e) else opened.complete(Unit)
            }
        }
        if (listener != null) launch(attempts + Dispatchers.IO) {
            val candidates = Semaphore(MAX_PAIR_CANDIDATES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val socket = try { listener.accept() } catch (_: IOException) { break }
                if (!candidates.tryAcquire()) {
                    socket.close()
                    continue
                }
                launch(start = CoroutineStart.UNDISPATCHED) candidate@{
                    var won = false
                    try {
                        val direct = SyncRelay(http, key, receiver = true, direct = socket)
                        val first = withTimeoutOrNull(10_000) { direct.receive() } ?: return@candidate
                        won = selected.complete(Selected(direct, first))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A bad first frame disqualifies only this socket.
                    } finally {
                        candidates.release()
                        if (!won) socket.close()
                    }
                }
            }
        }
        // Let a fast relay register the session before a second device can scan.
        // A slow or unavailable relay must still leave local pairing usable.
        if (listener == null) opened.await() else withTimeoutOrNull(1500) { opened.await() }
        advertise(key.link)
        val first = withTimeoutOrNull(120_000) { selected.await() } ?: throw PairExpired()
        attempts.cancel()
        listener?.close()
        advertise(null)
        withTimeoutOrNull(first.channel.remainingMillis()) {
            exchange(first.channel, first.message)
        } ?: throw PairExpired()
    } finally {
        attempts.cancel()
        // Cancel an undecided race before collecting the winner. A failed
        // selection has no socket, and must not replace the original error.
        selected.cancel()
        try {
            withContext(NonCancellable) {
                val winner = runCatching { selected.await() }.getOrNull()
                try { winner?.channel?.disconnect() } finally { listener?.close() }
            }
        } finally {
            advertise(null)
        }
    }
}

internal fun Exception.pairDiagnostic() {
    if (org.siloserver.silo.common.BuildConfig.DEBUG) {
        val at = stackTrace.firstOrNull { it.className.startsWith("org.siloserver.silo.common.sync.") }
        android.util.Log.d("SyncPair", "${javaClass.simpleName} ${at?.fileName}:${at?.lineNumber}")
    }
}
