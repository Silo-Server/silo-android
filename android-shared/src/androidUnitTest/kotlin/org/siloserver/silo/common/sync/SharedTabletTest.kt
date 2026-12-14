package org.siloserver.silo.common.sync

import java.io.IOException
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

class SharedTabletTest {
    @Test
    fun personalTransferDisconnectsAfterAuthenticatedTabletHello() = runBlocking {
        withTimeout(5_000) {
            val vault = object : RecordVault {
                override fun write(doc: JsonObject) = error("Unexpected personal list write")
                override fun lockAppKey(item: String) = error("Unexpected key access")
                override fun newWrapKey() = error("Unexpected key creation")
                override fun wrapKey(info: JsonObject) = error("Unexpected key access")
            }
            val offline = SyncTransport { error("Unexpected store or relay request") }
            val transfer = SyncTransfer(vault, offline, SyncStore(vault, offline, "phone"), "phone")
            SyncLanListener(InetAddress.getByName("127.0.0.1")).use { listener ->
                val code = PairCode(endpoint = listener.endpoint)
                val tablet = async {
                    listener.accept().use { socket ->
                        val peer = SyncRelay(offline, code, receiver = true, direct = socket)
                        val nonce = peer.receive().str("nonce")
                        peer.send("hello", emptyBody.set("intent", "tv").set("selectNonce", nonce))
                        // No deviceInfo request, listKey or listChunk can follow this hello.
                        assertFailsWith<IOException> { peer.receive() }
                    }
                }
                assertFailsWith<IllegalArgumentException> { transfer.prepare(code.link) }
                tablet.await()
                Unit
            }
        }
    }
}
