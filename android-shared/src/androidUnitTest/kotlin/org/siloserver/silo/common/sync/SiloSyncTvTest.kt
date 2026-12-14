package org.siloserver.silo.common.sync

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import org.junit.Assume.assumeTrue

class SiloSyncTvTest {
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val scoped = emptyBody.set("serverId", "service").set("accountId", "account")
        .set("joinId", "2026-11-25T00:00:00.000Z").set("issuedAt", "2026-12-01T00:00:00.000Z")

    @Test
    fun delayedRemovalOnlyTouchesOneJoinAndPendingOfferHoldsAck() {
        val slot = tvSlot("one").addSecrets()
        val offer = scoped.set("type", "addServer").set("expiresAt", "2026-12-31T00:00:00.000Z")
            .set("deviceCode", "synthetic").set("fingerprint", slot.rows("secrets").first().str("id"))
            .with("endpoints" to JsonArray(listOf(emptyBody.set("url", "https://media.example.com"))))
        val pending = slot.mail(offer, 1, 1, now)
        assertEquals(0, pending.ackThrough())
        assertEquals(1, pending.rows("offers").size)
        val other = pending.mail(scoped.set("type", "removeServer").set("accountId", "someone-else"), 2, 2, now)
        assertEquals(0, other.ackThrough())
        assertEquals(2, other.number("cursor"))
        val removed = other.mail(scoped.set("type", "removeServer"), 3, 4, now.plusSeconds(3_000_000))
        assertEquals(4, removed.ackThrough())
        assertTrue(removed.rows("offers").isEmpty())
        assertTrue(removed.mail(offer, 4, 5, now).rows("offers").isEmpty())
        val rejoined = offer.set("joinId", "2026-11-26T00:00:00.000Z")
        val fresh = removed.mail(rejoined, 5, 6, now)
        assertEquals(1, fresh.rows("offers").size)
        assertEquals(5, fresh.ackThrough())
        assertEquals(fresh, fresh.mail(scoped.set("type", "removeServer"), 4, 7, now))
        assertTrue(slot.mail(offer, 1, 1, Instant.parse("2026-12-31T00:00:00Z")).rows("offers").isEmpty())
    }

    @Test
    fun accountRemovalRecordsEveryInboxAndLeavesOtherMembersIntact() {
        val id = random(16).b64()
        val now = stamp()
        val doc = initialList(id, "Android", now)
        val edit = emptyBody.set("server_id", "s").set("account_id", "a").set("device_kid", random(16).b64())
            .set("tls_pin", random().b64()).set("address", "https://media.example.com").set("server_name", "Media").set("at", now)
        val both = doc.applyAccount(edit, id).applyAccount(edit.set("account_id", "b"), id)
        val withTv = both.replaceRow("devices", emptyBody.set("id", random(16).b64()).set("kind", "tv")
            .with("inbox" to emptyBody.set("id", random().b64())))
        val result = withTv.withoutAccount("s", "a", now)
        assertEquals("b", result.server("s")!!.objects("accounts").single().str("account_id"))
        val notice = result.value("removed").member("accounts", "s/a")!!.objects("tv_notices").single()
        assertEquals(now, notice.str("join_id"))
        assertEquals("a", notice.str("account_id"))
        assertFalse(notice.containsKey("settled_at"))
        assertEquals(result, result.applyAccount(edit, id))
    }

    @Test
    fun developmentRelayChecksNonceIntentAndDone() = runBlocking {
        assumeTrue(System.getenv("SILO_SYNC_ANDROID_DEV_TEST") == "1")
        withTimeout(60_000) {
            val http = SyncHttp()
            val key = PairCode()
            val server = SyncRelay(http, key, true, "https://pair.dev.siloserver.org")
            val sender = SyncRelay(http, PairCode.parse(key.link), false, "https://pair.dev.siloserver.org")
            server.open()
            val peer = async {
                val select = server.receive()
                server.send("hello", emptyBody.set("intent", "tv").set("selectNonce", select.str("nonce")))
                assertEquals("done", server.receive().str("type"))
                server.send("done")
            }
            assertEquals("tv", sender.select("tv").str("intent"))
            sender.finish()
            peer.await()
        }
    }
}
