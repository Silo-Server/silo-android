package org.siloserver.silo.common.pairing

import android.net.nsd.NsdServiceInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.siloserver.silo.pairing.PairingMessage
import org.siloserver.silo.pairing.PairingMessageCodec
import org.siloserver.silo.pairing.PairingReceiverState

class CompanionPairingNsdBrowserTest {
    @Test
    fun aRokuRecordReadsTheSameTxtKeysAndIsMarkedRoku() {
        val txt = mapOf("v" to "1", "name" to "Den Roku", "id" to "roku-1", "sid" to "s-1", "st" to "login", "srv" to "S-HOME")
        val roku = assertNotNull(pairingTargetFromRecord("192.168.1.20", 52827, "Silo-0123abcd", txt, isRoku = true))
        assertEquals("roku-1", roku.deviceId)
        assertEquals("Den Roku", roku.name)
        assertEquals("s-1", roku.sessionId)
        assertEquals("S-HOME", roku.serverIdentity)
        assertTrue(roku.isSignedOutTv)
        assertTrue(roku.isOfferable)
        assertTrue(roku.isRoku)
        assertTrue(roku.keepsOneServer)

        val tv = assertNotNull(pairingTargetFromRecord("192.168.1.21", 4711, "Living Room", txt, isRoku = false))
        assertFalse(tv.isRoku)
        assertFalse(tv.keepsOneServer)
        assertNull(pairingTargetFromRecord("192.168.1.21", 0, "Living Room", txt, isRoku = false))
    }

    /** A Roku's pairing frames over plain TCP: hello first, then the phone's push. */
    @Test
    fun aRokuIsReachedOverPlainTcp() = runBlocking {
        val listener = ServerSocket(0)
        val pushed = CompletableFuture<String>()
        val worker = thread(isDaemon = true, name = "silopair-roku-test") {
            runCatching {
                listener.accept().use { socket ->
                    val hello = PairingMessageCodec.encode(
                        PairingMessage.Hello(
                            tvName = "Den Roku",
                            tvDeviceId = "roku-1",
                            state = PairingReceiverState.Setup,
                            supportedVersions = listOf(1),
                        ),
                    ).toByteArray()
                    DataOutputStream(socket.getOutputStream()).apply {
                        writeInt(hello.size)
                        write(hello)
                        flush()
                    }
                    val input = DataInputStream(socket.getInputStream())
                    pushed.complete(String(ByteArray(input.readInt()).also(input::readFully)))
                }
            }.onFailure(pushed::completeExceptionally)
        }
        val roku = CompanionPairingTarget("roku-1", "Den Roku", "127.0.0.1", listener.localPort, isRoku = true)
        val transport = CompanionPairingTransports.connect(roku)
        // Collected as the coordinator does: the read blocks until the transport closes.
        val inbox = Channel<PairingMessage>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.IO) { transport.incoming.collect { inbox.send(it) } }
        try {
            assertIs<PlainPairingClientTransport>(transport)
            val hello = assertIs<PairingMessage.Hello>(withTimeout(5_000) { inbox.receive() })
            assertEquals("Den Roku", hello.tvName)
            transport.send(PairingMessage.PushServer(serverURL = "https://home.example", serverName = "Home"))
            val push = assertIs<PairingMessage.PushServer>(PairingMessageCodec.decode(pushed.get(5, TimeUnit.SECONDS)))
            assertEquals("https://home.example", push.serverURL)
        } finally {
            transport.close()
            collector.join()
            listener.close()
            worker.join(5_000)
        }
    }

    private fun found(name: String, roku: Boolean) = PairingResolve(NsdServiceInfo(), roku, serviceName = name)

    /** Everyone on the network can read the record, so it names the request and nothing else about it. */
    @Test
    fun aTvAskingForAPinNamesOnlyItsServerAndRequest() {
        val request = "0b0f6a52-6f0e-4d0c-9d53-2f6f3c1d7a10"
        val identity = PairingDeviceIdentity(name = "Living Room", deviceId = "tv-1")
        val txt = pairingTxtRecord(PairingAdvertisement.pin("S-HOME", request), identity, "sid-1")
        assertEquals(
            mapOf("v" to "1", "name" to "Living Room", "id" to "tv-1", "sid" to "sid-1", "st" to "pin", "srv" to "S-HOME", "req" to request),
            txt,
        )

        val tv = assertNotNull(pairingTargetFromRecord("192.168.1.21", 4711, "SiloPair-1", txt, isRoku = false))
        assertTrue(tv.isPinTv)
        assertFalse(tv.isOfferable, "it can't be set up or signed in")
        listOf(txt - "srv", txt - "req", txt + ("req" to "../../profiles"), txt + ("st" to "login")).forEach {
            assertFalse(assertNotNull(pairingTargetFromRecord("192.168.1.21", 4711, "SiloPair-1", it, isRoku = false)).isPinTv)
        }
    }

    /** The setup and sign-in records are unchanged. */
    @Test
    fun setupAndSignInTvsAnnounceWhatTheyAlwaysDid() {
        val identity = PairingDeviceIdentity(name = "Den", deviceId = "tv-1")
        val common = mapOf("v" to "1", "name" to "Den", "id" to "tv-1", "sid" to "s")
        assertEquals(common + mapOf("st" to "setup", "acct" to "1"), pairingTxtRecord(PairingAdvertisement.Setup, identity, "s"))
        val login = PairingAdvertisement(PairingReceiverState.Login, serverIdentity = "S-HOME", serverUrl = "https://home.example")
        assertEquals(common + mapOf("st" to "login", "srv" to "S-HOME"), pairingTxtRecord(login, identity, "s"))
    }

    /** Legacy NsdManager resolves one service at a time, across both pairing types. */
    @Test
    fun aTvAndARokuFoundTogetherResolveOneAtATime() {
        val queue = PairingResolveQueue()
        val tv = found("Living Room", roku = false)
        val roku = found("Den Roku", roku = true)
        assertSame(tv, queue.enqueue(tv))
        assertNull(queue.enqueue(roku), "the Roku waits while the TV holds the slot")
        assertNull(queue.enqueue(found("Living Room", roku = false)), "a repeat of a resolving service is dropped")
        assertTrue(queue.shouldPublish(tv))
        assertSame(roku, queue.finish(tv))
        assertNull(queue.finish(tv), "a second callback for the same resolve starts nothing")
        assertNull(queue.finish(roku))
    }
}
