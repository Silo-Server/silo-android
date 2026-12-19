package org.siloserver.silo.common.sync

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SiloSyncProtocolTest {
    private val vectors = checkNotNull(javaClass.getResourceAsStream("/silo-sync/fixtures.json")).use { it.readBytes().json() }

    @Test
    fun externalPairingRequiresAnIntentAndUsesTheSelectedService() {
        val page = serviceOrigin("https://sync.example.net/")
        val pair = PairCode().link
        val route = SyncPanelRequest.fromLink(pair, page)
        assertEquals(pair, route.pairing)
        assertEquals(null, route.join)
        assertEquals(null, route.page)
        val grant = "$page/allow#v1.request"
        assertEquals(grant, SyncPanelRequest.fromLink(grant, page).page)
        assertFails { SyncPanelRequest.fromLink(grant, "https://sync.siloserver.org") }
        assertFails { SyncPanelRequest.fromLink(pair.replace("/pair#", "/pair/other#"), page) }
        assertFails { SyncPanelRequest.fromLink(pair.dropLast(2), page) }
        assertFails { serviceOrigin("https://sync.example.net/path") }
        assertFails { serviceOrigin("http://sync.example.net") }
    }

    @Test
    fun repliesMustAuthenticateBeforeReadingTokens() {
        for (v in vectors.objects("replies")) {
            val key = SyncKemKey.fromSeed(v.str("reply_private_key").raw(KEM_SEED_LENGTH))
            assertEquals(v.str("reply_public_key"), key.publicKey.b64())
            fun read() = key.reply(v.str("challenge").raw(32), v.getValue("sealed").jsonObject)
            if (v.getValue("valid").jsonPrimitive.boolean) {
                assertEquals(v.str("plaintext_json"), read().toString())
            } else {
                assertFails(v.str("name")) { read() }
            }
        }
    }

    @Test
    fun relayAndInboxMatchWireBytesAndRejectReplays() {
        for (v in vectors.objects("frames") + vectors.objects("mailbox")) {
            val inbox = v.containsKey("inbox_id")
            val frames = if (inbox) SyncFrames(v.str("inbox_key").raw(), v.str("inbox_id").raw(), v.str("kind"))
                else SyncFrames(v.str("qr_key").raw(), v.str("session_id").raw(), v.str("direction"))
            val blob = v.str(if (inbox) "blob" else "frame").raw()
            val seq = ByteBuffer.wrap(blob).long
            val plain = frames.open(blob, seq)
            assertEquals(v.str("plaintext_json").trimEnd(), plain.decodeToString().trimEnd())
            assertContentEquals(blob, frames.seal(seq, plain, v.str("iv").raw(16)))
            assertFails { frames.open(blob, seq + 1) }
            blob[14]++
            assertFails { frames.open(blob, seq) }
        }
    }

    @Test
    fun recoveryPreservesWhitespaceAndNormalizesThePassword() {
        for (v in vectors.objects("recovery")) {
            val id = v.str("record_id").raw(16)
            val secret = recoverySecret(id, v.str("key").raw(32), v.optional("password"))
            assertEquals(v.str("secret"), secret.b64())
            assertEquals(v.str("recovery_token"), secret.derive(id, "silo-sync-v1.recovery.token").b64())
        }
        assertFails { recoverySecret(random(16), random(), "  ") }
        assertFails { recoverySecret(random(16), random(), "\ud800") }
    }

    @Test
    fun fixedSizeV2MatchesPackedVectorAndRejectsTrailingBytesAndUnknownRefs() {
        val v = vectors.getValue("v2").jsonObject
        val json = v.str("list_json").encodeToByteArray()
        val packed = v.str("packed").raw()
        val compressed = v.str("compressed").raw()
        assertContentEquals(packed, SyncRecord.pack(json))
        val plain = ByteBuffer.allocate(131_044).putInt(0x534c3032).putInt(compressed.size).putInt(packed.size)
            .putInt(json.size).put(compressed).array()
        assertEquals(v.str("padded_sha256"), plain.hash().b64())
        val id = v.str("record_id").raw(16)
        val key = v.str("list_key").raw(32)
        val encrypted = key.seal(plain, aad("silo-sync-v1.list", id, 3), v.str("nonce").raw(12))
        assertEquals(v.str("sealed_sha256"), encrypted.hash().b64())
        // The compression fixture is a fragment. Test its exact payload independently of list validation.
        assertContentEquals(json, SyncRecord.unpad(key.open(encrypted, aad("silo-sync-v1.list", id, 3))))
        assertFails { SyncRecord.open(encrypted.b64(), key, id, 3) }
        assertFails { SyncRecord.open(encrypted.b64(), key, id, 2) }
        val sealed = SyncRecord.seal(json.json(), key, id, 3)
        assertEquals(131_072, sealed.raw().size)
        val restored = SyncRecord.unpad(key.open(sealed.raw(), aad("silo-sync-v1.list", id, 3)))
        assertContentEquals(json.json().canonical().encodeToByteArray(), restored)
        ByteBuffer.wrap(plain).putInt(4, compressed.size + 1)
        assertFails { SyncRecord.unpad(plain) }
        assertFails { SyncRecord.unpack(byteArrayOf(-1, 0, 0), 24) }
        assertFails { SyncRecord.unpack(byteArrayOf(-1, -1, -1, 0), 24) }
    }

    @Test
    fun joinLinksAndScanCodesCheckAddressAndCodeBeforeContact() {
        val code = "2t5oNw5THx0tyCc3SnhX0kz2PYJup7MIdr0Mmx9ps0o"
        val address = "https://media.example.com"
        val scan = "SILOSCANA NKNOGIDHAOFDBPBNCNMICHDHEKHIFHNCEMPGDNICGOKHLDAIHGLNAMJLBPGJLDEK GIHEHEHAHDDKCPCPGNGFGEGJGBCOGFHIGBGNHAGMGFCOGDGPGN"
        assertEquals(code, SyncJoin.parse(scan).code)
        assertEquals(address, SyncJoin.parse(scan).address)
        val link = "silo://join#v1.${address.encodeToByteArray().b64()}.$code"
        assertEquals(code, SyncJoin.parse(link).code)
        assertFails { SyncJoin.parse(link + "=") }
        assertEquals("http://host", SyncJoin.parse(code, "http://host").address)
        for (u in listOf("ftp://host", "https://bad@host", "https://host/a/../b", "https://host:00", "https://127.1")) {
            assertFails { SyncJoin.parse(code, u) }
        }
    }

    @Test
    fun duplicateKeysAndExcessiveNestingAreRejectedBeforeAdoption() {
        assertFails { readListBytes("""{"a":1,"\u0061":2}""".encodeToByteArray()) }
        assertFails { readListBytes(("""{"a":""" + "[".repeat(32) + "]".repeat(32) + "}").encodeToByteArray()) }
        assertFails { readListBytes("""{"a":-1}""".encodeToByteArray()) }
        assertFails { readListBytes("""{"a":1.3}""".encodeToByteArray()) }
        val parsed = readListBytes("""{"n":1e2,"message":"{\"id\":1}"}""".encodeToByteArray())
        assertEquals(100L, parsed.number("n"))
        assertEquals("""{"message":"{\"id\":1}","n":100}""", parsed.canonical())
    }
}
