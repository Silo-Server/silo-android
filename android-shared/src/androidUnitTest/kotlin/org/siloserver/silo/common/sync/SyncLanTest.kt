package org.siloserver.silo.common.sync

import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import okhttp3.Request
import okio.Buffer
import org.siloserver.silo.common.pairing.PairingTransport
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingMessageCodec

class SyncLanTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val offline = SyncTransport { throw IOException() }

    @Test
    fun invalidAddressKeepsRelayCode() {
        val link = PairCode().link
        for (text in listOf("127.1:2", "server.1:99", "010.0.0.1:9", "[fe80::1]:123", "[::ffff:abcd:1234]:123",
            "[2001:0000::2]:99", "host:0003", "host:0", "example.:123", "ø:12", "host:65536", "host/path:12")) {
            assertNull(PairCode.parse(link + text).endpoint, text)
        }
        for (text in listOf("192.168.1.1:443", "host:2", "[FD00::A]:123", "[2001:db8::1]:456")) {
            assertEquals(text.lowercase(), PairCode.parse(link + text).endpoint?.address)
        }
    }

    @Test
    fun directWorksWithOfflineRelayAndCompetingConnections() = runBlocking {
        withTimeout(10_000) {
            val code = CompletableDeferred<PairCode>()
            val receiver = async(Dispatchers.IO) {
                receivePair(offline, { if (it != null) code.complete(PairCode.parse(it)) }, SyncLanListener(loopback)) { peer, select ->
                    assertEquals("qr", select.str("route"))
                    peer.send("hello", emptyBody.set("intent", "device").set("selectNonce", select.str("nonce")))
                    assertEquals("done", peer.receive().str("type"))
                    peer.send("done")
                }
            }
            val key = code.await()
            val port = requireNotNull(key.endpoint).port
            Socket(loopback, port).use { idle ->
                idle.soTimeout = 3000
                Socket(loopback, port).use { invalid ->
                    invalid.soTimeout = 3000
                    DataOutputStream(invalid.getOutputStream()).writeInt(16_385)
                    assertEquals(-1, invalid.getInputStream().read())
                }
                val sender = SyncRelay(offline, key, false)
                sender.select("device")
                sender.finish()
                receiver.await()
                assertEquals(-1, idle.getInputStream().read())
            }
        }
    }

    internal class Mailboxes : SyncTransport {
        private val boxes = mutableMapOf<String, Channel<ByteArray>>()
        private lateinit var tokens: List<String>
        override suspend fun execute(request: Request): SyncResponse {
            val body = request.body?.let { Buffer().apply { it.writeTo(this) }.readByteArray().json() }
            val token = request.header("Pair-Token")?.raw()?.hash()?.b64()
            fun answer(data: kotlinx.serialization.json.JsonObject) = SyncResponse(data, 200, null)
            return when (request.url.encodedPath) {
                "/v1/open" -> {
                    tokens = listOf(body!!.str("sender"), body.str("receiver"))
                    tokens.forEach { boxes[it] = Channel(Channel.UNLIMITED) }
                    answer(emptyBody.set("expires_in", 120))
                }
                "/v1/send" -> {
                    boxes.getValue(tokens.single { it != token }).send(body!!.str("frame").raw())
                    answer(emptyBody)
                }
                "/v1/receive" -> {
                    val frame = boxes.getValue(requireNotNull(token)).receive()
                    val row = emptyBody.set("position", request.header("Pair-After")!!.toLong() + 1).set("frame", frame.b64())
                    answer(emptyBody.with("frames" to JsonArray(listOf(row))))
                }
                else -> answer(emptyBody)
            }
        }
    }

    @Test
    fun onlyADeclineAcknowledgingDeviceInfoClosesTheRelay() = runBlocking {
        withTimeout(5_000) {
            for (acknowledged in listOf(false, true)) {
                val mailboxes = Mailboxes()
                var closes = 0
                val service = SyncTransport {
                    if (it.url.encodedPath == "/v1/close") {
                        closes++
                        throw IOException("lost close response")
                    }
                    mailboxes.execute(it)
                }
                val key = PairCode()
                val receiver = SyncRelay(service, key, receiver = true)
                receiver.open()
                val sender = SyncRelay(service, key, receiver = false)
                val peer = async {
                    sender.select("device")
                    if (acknowledged) assertEquals("deviceInfo", sender.receive().str("type"))
                    sender.send("cancel", emptyBody.set("reason", "declined"))
                }
                val select = receiver.receive()
                receiver.send("hello", emptyBody.set("intent", "device").set("selectNonce", select.str("nonce")))
                receiver.send("deviceInfo", emptyBody)
                assertFailsWith<IllegalArgumentException> { receiver.receive() }
                peer.await()
                assertEquals(if (acknowledged) 1 else 0, closes)
                if (!acknowledged) assertEquals("deviceInfo", sender.receive().str("type"))
            }
        }
    }

    @Test
    fun decliningADeviceRequestLetsTheReceiverCloseTheRelay() = runBlocking {
        withTimeout(5_000) {
            for (declined in listOf(false, true)) {
                val mailboxes = Mailboxes()
                var closes = 0
                val service = SyncTransport {
                    if (it.url.encodedPath == "/v1/close") closes++
                    mailboxes.execute(it)
                }
                val key = PairCode()
                val receiver = SyncRelay(service, key, receiver = true)
                receiver.open()
                val sender = SyncRelay(service, key, receiver = false)
                val peer = async {
                    sender.select("device")
                    assertEquals("deviceInfo", sender.receive().str("type"))
                    val request = DevicePairRequest(sender, emptyBody.set("name", "Tablet"))
                    if (declined) request.decline()
                    request.endPairing()
                }
                val select = receiver.receive()
                receiver.send("hello", emptyBody.set("intent", "device").set("selectNonce", select.str("nonce")))
                receiver.send("deviceInfo", emptyBody)
                assertFailsWith<IllegalArgumentException> { receiver.receive() }
                peer.await()
                assertEquals(if (declined) 1 else 0, closes)
            }
        }
    }

    @Test
    fun aThrottledReceiveWaitsForTheRelayDelay() = runBlocking {
        withTimeout(10_000) {
            val mailboxes = Mailboxes()
            var throttled = 0
            val service = SyncTransport {
                // The receiver polls first, so only its first receive is refused.
                if (it.url.encodedPath == "/v1/receive" && throttled++ == 0) throw SyncProblem(429, "rate_limited", 1)
                mailboxes.execute(it)
            }
            val key = PairCode()
            val receiver = SyncRelay(service, key, receiver = true)
            receiver.open()
            val started = System.nanoTime()
            val sender = async { SyncRelay(service, key, receiver = false).select("tv") }
            assertEquals("relay", receiver.receive().str("route"))
            assert(System.nanoTime() - started >= 900_000_000L) { "the retry ignored Retry-After" }
            sender.cancelAndJoin()
        }
    }

    @Test
    fun aThrottleLongerThanTheSessionEndsThePairing() = runBlocking {
        withTimeout(5_000) {
            var reads = 0
            val service = SyncTransport {
                if (it.url.encodedPath == "/v1/receive") {
                    reads++
                    throw SyncProblem(429, "rate_limited", 500)
                }
                SyncResponse(emptyBody, 200, null)
            }
            val sender = SyncRelay(service, PairCode(), receiver = false)
            assertFailsWith<PairExpired> { sender.select("tv") }
            assertEquals(1, reads)
        }
    }

    @Test
    fun disposingAnAccountPickerOrMismatchedPurposeEndsTheSelectedRelay() = runBlocking {
        withTimeout(5_000) {
            for (purpose in listOf("tv", "device")) {
                val http = Mailboxes()
                val key = PairCode()
                val receiver = SyncRelay(http, key, receiver = true)
                receiver.open()
                val server = async {
                    val select = receiver.receive()
                    receiver.send("hello", emptyBody.set("intent", "tv").set("selectNonce", select.str("nonce"))
                        .set("tvName", "Office"))
                    assertFailsWith<IllegalArgumentException> { receiver.receive() }
                }
                val sender = SyncRelay(http, key, receiver = false)
                if (purpose == "tv") {
                    val request = TvPairingRequest(sender, sender.select(purpose))
                    val review = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { request.endPairing() }
                    }
                    review.cancelAndJoin()
                } else {
                    assertFailsWith<WrongPairPurpose> { sender.select(purpose) }
                    sender.endSelection()
                }
                server.await()
            }
        }
    }

    @Test
    fun relayFallbackAfterClosedSocket() = runBlocking {
        withTimeout(5000) {
            val http = Mailboxes()
            val port = ServerSocket(0, 1, loopback).use { it.localPort }
            val key = PairCode(endpoint = SyncLanEndpoint("127.0.0.1", port))
            val receiver = SyncRelay(http, key, receiver = true)
            receiver.open()
            val server = async {
                val select = receiver.receive()
                assertEquals("relay", select.str("route"))
                receiver.send("hello", emptyBody.set("intent", "tv").set("selectNonce", select.str("nonce")))
                assertEquals("done", receiver.receive().str("type"))
                receiver.send("done")
            }
            val sender = SyncRelay(http, key, receiver = false)
            sender.select("tv")
            sender.finish()
            server.await()
        }
    }

    @Test
    fun lostHelloAfterLanSelectionRequiresFreshCode() = runBlocking {
        withTimeout(5_000) {
            val http = SyncTransport { error("Receiver has already stopped polling the relay") }
            SyncLanListener(loopback).use { listener ->
                val key = PairCode(endpoint = listener.endpoint)
                val server = async {
                    listener.accept().use { socket ->
                        val first = SyncRelay(http, key, receiver = true, direct = socket).receive()
                        assertEquals("qr", first.str("route"))
                    }
                }
                assertFailsWith<PairExpired> { SyncRelay(http, key, receiver = false).select("tv") }
                server.await()
            }
        }
    }

    @Test
    fun failedSelectionClearsAdvertisementAndPreservesError() = runBlocking {
        val links = mutableListOf<String?>()
        val failure = IOException("offline")
        val cause = assertFailsWith<IOException> {
            receivePair(SyncTransport { throw failure }, { links.add(it) }, null) { _, _ -> error("No winner") }
        }
        assertEquals(failure.message, cause.message)
        assertEquals(listOf<String?>(null), links)
    }

    @Test
    fun relayRefusalSurvivesCodeRotationAndExpiresWithoutBlockingOtherOrigins() = runBlocking {
        var now = 0L
        val wait = RelayOpenDelay { now }
        var opens = 0
        val service = SyncTransport {
            opens++
            if (opens == 1) throw SyncProblem(429, "limit_reached", 7)
            SyncResponse(emptyBody.set("expires_in", 120), 201, null)
        }
        suspend fun open(base: String) = SyncRelay(service, PairCode(), true, base, openDelay = wait).open()
        val origin = "https://relay.example"
        assertEquals(7L, assertFailsWith<SyncProblem> { open(origin) }.retrySeconds)
        now = 6_999_000_000
        assertEquals(1L, assertFailsWith<SyncProblem> { open(origin) }.retrySeconds)
        assertEquals(1, opens)
        open("https://other.example")
        now = 7_000_000_000
        open(origin)
        assertEquals(3, opens)
        wait.refused(origin, null)
        wait.refused(origin, 1)
        wait.refused("https://other.example", 1)
        assertEquals(60L, wait.remaining(origin))
        now += 1_000_000_000
        assertEquals(0L, wait.remaining("https://other.example"))
        assertEquals(59L, wait.remaining(origin))
    }

    @Test
    fun cancellingSelectedPairClosesWinnerAndWithdrawsCode() = runBlocking {
        withTimeout(5000) {
            val code = CompletableDeferred<PairCode>()
            val selected = CompletableDeferred<Unit>()
            val links = mutableListOf<String?>()
            val receiver = async(Dispatchers.IO) {
                receivePair(offline, {
                    links.add(it)
                    if (it != null) code.complete(PairCode.parse(it))
                }, SyncLanListener(loopback)) { _, _ ->
                    selected.complete(Unit)
                    awaitCancellation()
                }
            }
            val key = code.await()
            val socket = SyncLanSocket(Socket())
            socket.use {
                socket.connect(requireNotNull(key.endpoint))
                val phone = SyncRelay(offline, key, receiver = false, direct = socket)
                phone.send("select", emptyBody.set("version", 2).set("route", "qr").set("nonce", random(16).b64()))
                selected.await()
                receiver.cancelAndJoin()
                assertNull(links.last())
                assertFailsWith<IOException> { socket.read() }
            }
            Unit
        }
    }

    @Test
    fun excessIdleCandidatesAreClosedBeforeReading() = runBlocking {
        withTimeout(5000) {
            val code = CompletableDeferred<PairCode>()
            val receiver = async(Dispatchers.IO) {
                receivePair(offline, { if (it != null) code.complete(PairCode.parse(it)) }, SyncLanListener(loopback)) { _, _ ->
                    error("No authenticated candidate")
                }
            }
            val port = requireNotNull(code.await().endpoint).port
            val clients = List(MAX_PAIR_CANDIDATES) { Socket(loopback, port) }
            try {
                Socket(loopback, port).use { extra ->
                    extra.soTimeout = 2000
                    assertEquals(-1, extra.getInputStream().read())
                }
                receiver.cancelAndJoin()
                clients.forEach {
                    it.soTimeout = 2000
                    assertEquals(-1, it.getInputStream().read())
                }
            } finally {
                clients.forEach { it.close() }
            }
        }
    }

    @Test
    fun wrongIntentOrNonceEndsDirectPairing() = runBlocking {
        withTimeout(5_000) {
            for (intent in listOf("tv", "device")) {
                val noRelay = SyncTransport { error("Never fall back after an authenticated hello") }
                SyncLanListener(loopback).use { listener ->
                    val key = PairCode(endpoint = listener.endpoint)
                    val server = async {
                        listener.accept().use { socket ->
                            val peer = SyncRelay(noRelay, key, receiver = true, direct = socket)
                            val nonce = peer.receive().str("nonce")
                            val echo = if (intent == "tv") random(16).b64() else nonce
                            peer.send("hello", emptyBody.set("intent", intent).set("selectNonce", echo))
                        }
                    }
                    val sender = SyncRelay(noRelay, key, receiver = false)
                    assertFailsWith<IllegalArgumentException> { sender.select("tv") }
                    server.await()
                }
            }
        }
    }

    @Test
    fun discoveryDropsDuplicatesAndRejectsGapsAndWrongAcknowledgements() = runBlocking {
        val queue = Channel<PairingMessage>(16)
        val replies = Channel<PairingMessage>(16)
        fun transport(destination: Channel<PairingMessage>) = object : PairingTransport {
            override val incoming = emptyFlow<PairingMessage>()
            override suspend fun send(message: PairingMessage) {
                destination.send(PairingMessageCodec.decode(PairingMessageCodec.encode(message)))
            }
            override fun close() = Unit
        }
        val sender = SyncLanFound(transport(queue), false) { replies.receive() }
        val receiver = SyncLanFound(transport(replies), true) { queue.receive() }
        sender.send("select", emptyBody.set("route", "found").set("version", 2))
        val first = receiver.receive()
        assertEquals(1L to 1L, first.number("seq") to first.number("ack"))
        queue.send(PairingMessage.Found(first))
        sender.send("pushServer")
        val push = receiver.receive()
        assertEquals("pushServer", push.str("type"))
        assertEquals(2L to 1L, push.number("seq") to push.number("ack"))
        queue.send(PairingMessage.Found(push.set("seq", 4)))
        assertFailsWith<IllegalArgumentException> { receiver.receive() }
        queue.send(PairingMessage.Found(push.set("seq", 3).set("ack", 3)))
        assertFailsWith<IllegalArgumentException> { receiver.receive() }
        suspend fun frame(from: SyncLanFound, to: SyncLanFound, type: String, seq: Long, ack: Long) {
            from.send(type)
            val received = to.receive()
            assertEquals(type, received.str("type"))
            assertEquals(seq to ack, received.number("seq") to received.number("ack"))
        }
        frame(receiver, sender, "deviceStarted", 2, 2)
        frame(receiver, sender, "serverResult", 3, 2)
        frame(sender, receiver, "tvInbox", 3, 3)
        frame(receiver, sender, "tvFingerprints", 4, 3)
        frame(sender, receiver, "done", 4, 4)
        frame(receiver, sender, "done", 5, 4)
    }
}
