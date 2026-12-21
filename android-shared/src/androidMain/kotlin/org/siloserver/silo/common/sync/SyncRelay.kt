package org.siloserver.silo.common.sync

import java.io.IOException
import java.nio.ByteBuffer
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class PairExpired : IOException()

/** The longest a relay session lives: the open window plus the connected window. */
private const val SESSION_LIFETIME_SECONDS = 420L
class WrongPairPurpose : IllegalArgumentException()

enum class PairPurpose(internal val wire: String) { Tv("tv"), Device("device"), Page("page") }

sealed interface PairRequest {
    fun disconnect()
}

/** End the selected conversation even when its Compose effect was cancelled. */
suspend fun PairRequest.endPairing() {
    when (this) {
        is TvPairingRequest -> (relay as? SyncRelay)?.endSelection()
        is DevicePairRequest -> channel.endSelection(if (declined) "declined" else "user-cancelled")
        is PagePairRequest -> relay.endSelection()
    }
}

class PagePairRequest internal constructor(internal val relay: SyncRelay) : PairRequest {
    override fun disconnect() = relay.disconnect()
}

internal class PairCode(val id: ByteArray = random(16), val key: ByteArray = random(), val endpoint: SyncLanEndpoint? = null) {
    val link = "$PREFIX${id.b64()}.${key.b64()}.${endpoint?.address.orEmpty()}"

    companion object {
        private const val PREFIX = "https://siloserver.org/pair#v2."
        fun parse(link: String): PairCode {
            require(link.startsWith(PREFIX) && link.encodeToByteArray().size <= 213)
            val parts = link.removePrefix(PREFIX).split('.', limit = 3)
            require(parts.size == 3)
            return PairCode(parts[0].raw(16), parts[1].raw(32), SyncLanEndpoint.parse(parts[2]))
        }
    }
}

/** A new QR code must not bypass a previous refusal from the same relay. */
internal class RelayOpenDelay(private val now: () -> Long = System::nanoTime) {
    private val deadlines = mutableMapOf<String, Long>()

    @Synchronized
    fun remaining(base: String): Long {
        val nanos = (deadlines[base] ?: return 0) - now()
        if (nanos <= 0) deadlines.remove(base)
        return if (nanos > 0) TimeUnit.NANOSECONDS.toSeconds(nanos - 1) + 1 else 0
    }

    @Synchronized
    fun refused(base: String, retrySeconds: Long?) {
        val seconds = retrySeconds?.takeIf { it >= 0 }?.coerceIn(1, 86_400) ?: 60
        val instant = now()
        val interval = TimeUnit.SECONDS.toNanos(seconds)
        deadlines.entries.removeAll { it.value - instant <= 0 }
        val current = deadlines[base]
        if (current == null || current - instant < interval) deadlines[base] = instant + interval
    }
}

private val relayOpenDelay = RelayOpenDelay()

internal class SyncRelay(
    private val http: SyncTransport,
    private val code: PairCode,
    private val receiver: Boolean,
    private val base: String = SyncDefaults.relay,
    private var direct: SyncLanSocket? = null,
    private val openDelay: RelayOpenDelay = relayOpenDelay,
) : SyncChannel {
    private val session = mapOf("Pair-Session" to code.id.b64())
    private val receiverToken = code.key.derive(code.id, "relay r")
    private val senderToken = code.key.derive(code.id, "relay s")
    private val headers = session + ("Pair-Token" to if (receiver) receiverToken.b64() else senderToken.b64())
    private val sending = SyncFrames(code.key, code.id, if (receiver) "r2s" else "s2r")
    private val reading = SyncFrames(code.key, code.id, if (receiver) "s2r" else "r2s")
    @Volatile private var sent = 0L
    @Volatile private var received = 0L
    private var selectedRelay = false
    private var sentDeviceInfo = false
    private var acknowledged = 0L
    private var position = 0L
    private val pending = ArrayDeque<JsonObject>()

    @Volatile private var deadline = Long.MAX_VALUE

    private fun updateExpiry(response: SyncResponse) {
        if ("expires_in" !in response.body) return
        val seconds = response.body.number("expires_in").coerceAtMost(300)
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    }

    fun remainingMillis(): Long {
        if (deadline == Long.MAX_VALUE) return 300_000
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).also {
            if (it <= 0) throw PairExpired()
        }
    }

    suspend fun open() {
        require(receiver)
        val remaining = openDelay.remaining(base)
        if (remaining > 0) throw SyncProblem(429, "limit_reached", remaining)
        try {
            updateExpiry(http.request("$base/v1/open", "POST", buildJsonObject {
                put("receiver", receiverToken.hash().b64())
                put("sender", senderToken.hash().b64())
            }, session))
        } catch (e: SyncProblem) {
            if (e.status != 429) throw e
            openDelay.refused(base, e.retrySeconds)
            throw SyncProblem(429, e.problem, openDelay.remaining(base))
        }
    }

    override suspend fun send(type: String, fields: JsonObject) {
        remainingMillis()
        if (type == "done" || type == "cancel") selectedRelay = false
        val message = fields.set("type", type).set("v", 2).set("ack", received)
        val frame = sending.seal(++sent, message.toString().encodeToByteArray())
        sentDeviceInfo = type == "deviceInfo"
        require(frame.size <= 16_384)
        direct?.let { return it.send(frame) }
        val body = emptyBody.set("frame", frame.b64())
        try {
            http.request("$base/v1/send", "POST", body, headers)
        } catch (e: IOException) {
            if (e is SyncProblem) {
                if (e.status == 404 || e.status == 410) throw PairExpired()
                throw e
            }
            currentCoroutineContext().ensureActive()
            http.request("$base/v1/send", "POST", body, headers)
        }
    }

    private suspend fun relayFrame(): ByteArray {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (pending.isEmpty()) {
                val response = try {
                    withTimeoutOrNull(remainingMillis()) {
                        http.request("$base/v1/receive", headers = headers + ("Pair-After" to position.toString()))
                    } ?: throw PairExpired()
                } catch (e: SyncProblem) {
                    if (e.status == 404 || e.status == 410) throw PairExpired()
                    if (e.status != 429) throw e
                    // A throttled poll keeps its position. A relay session lasts at most seven
                    // minutes, so a sender that hasn't heard its expiry yet assumes that bound.
                    if (deadline == Long.MAX_VALUE) deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SESSION_LIFETIME_SECONDS)
                    val wait = TimeUnit.SECONDS.toMillis((e.retrySeconds ?: 60L).coerceAtLeast(1L))
                    if (wait >= remainingMillis()) throw PairExpired()
                    delay(wait)
                    continue
                }
                updateExpiry(response)
                pending.addAll(response.body.objects("frames"))
                if (pending.isEmpty()) continue
            }
            val row = pending.removeFirst()
            val cursor = row.number("position")
            if (cursor <= position) continue
            position = cursor
            val blob = runCatching { row.str("frame").raw() }.getOrNull() ?: continue
            if (blob.size !in 72..16_384) continue
            return blob
        }
    }

    override suspend fun receive(): JsonObject {
        while (true) {
            val socket = direct
            val blob = socket?.read() ?: relayFrame()
            val seq = ByteBuffer.wrap(blob).long
            val plain = try {
                reading.open(blob, seq)
            } catch (e: Exception) {
                if (socket != null) throw e
                continue
            }
            if (receiver && received == 0L) {
                val select = runCatching {
                    val message = plain.json()
                    require(seq == 1L && message.number("v") == 2L && message.number("ack") == 0L)
                    require(message.str("type") == "select" && message.number("version") == 2L)
                    require(message.str("route") == if (socket == null) "relay" else "qr")
                    message.str("nonce").raw(16)
                    message
                }.getOrNull()
                if (select == null) {
                    require(socket == null)
                    continue
                }
                received = seq
                return select
            }
            if (seq <= received) continue
            val message = plain.json()
            val ack = message.number("ack")
            require(seq == received + 1 && message.number("v") == 2L && ack in acknowledged..sent)
            if (message.str("type") in setOf("done", "cancel")) selectedRelay = false
            if (message.str("type") == "cancel") {
                // Only a verified decline covering our last deviceInfo lets us discard the mailbox.
                if (receiver && socket == null && sentDeviceInfo && ack == sent && message.optional("reason") == "declined") {
                    withTimeoutOrNull(1_000) {
                        try {
                            close()
                        } catch (_: IOException) {
                            // Expiry will release the slot. The decline is final.
                        }
                    }
                }
                throw IllegalArgumentException("Pairing cancelled")
            }
            if (message.str("type") == "done") require(ack == sent)
            acknowledged = ack
            received = seq
            return message
        }
    }

    suspend fun select(intent: String?): JsonObject {
        require(!receiver)
        code.endpoint?.let { endpoint ->
            val socket = SyncLanSocket(Socket())
            var accepted = false
            try {
                if (withTimeoutOrNull(3000) { socket.connect(endpoint) } != null) {
                    direct = socket
                    val hello = withTimeoutOrNull(5000) { handshake(intent, "qr") }
                    if (hello == null) throw PairExpired()
                    accepted = true
                    return hello
                }
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                // Once select may have reached the receiver, it can already
                // have committed to QR and stopped listening on the relay.
                if (sent != 0L) throw PairExpired()
            } finally {
                if (!accepted) {
                    socket.close()
                    direct = null
                }
            }
        }
        return handshake(intent, "relay")
    }

    private suspend fun handshake(intent: String?, route: String): JsonObject {
        val nonce = random(16).b64()
        send("select", emptyBody.set("version", 2).set("route", route).set("nonce", nonce))
        val hello = receive()
        require(hello.str("type") == "hello" && hello.str("selectNonce") == nonce && acknowledged == 1L)
        selectedRelay = route == "relay"
        val purpose = hello.str("intent")
        // App grants require the player and key material in a separate /allow link.
        val allowed = if (intent == null) PairPurpose.entries.any { it.wire == purpose } else purpose == intent
        if (!allowed) throw WrongPairPurpose()
        return hello
    }

    override suspend fun finish() {
        require(!receiver)
        send("done")
        require(receive().str("type") == "done")
        close()
    }

    fun disconnect() {
        direct?.close()
    }

    suspend fun endSelection(reason: String = "user-cancelled") {
        disconnect()
        if (!selectedRelay) return
        selectedRelay = false
        withContext(NonCancellable) {
            // Leave unacknowledged frames readable until expiry.
            withTimeoutOrNull(2_000) {
                try {
                    send("cancel", emptyBody.set("reason", reason))
                } catch (_: IOException) {
                    // An expired relay may already have removed the session.
                }
            }
        }
    }

    suspend fun close() {
        if (direct != null) return disconnect()
        http.request("$base/v1/close", "POST", emptyBody, headers)
        selectedRelay = false
    }
}
