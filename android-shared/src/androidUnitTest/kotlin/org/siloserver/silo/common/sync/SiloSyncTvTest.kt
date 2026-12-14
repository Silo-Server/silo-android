package org.siloserver.silo.common.sync

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okio.Buffer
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
            .set("fingerprint", removed.rows("secrets").first().str("id"))
        val fresh = removed.mail(rejoined, 5, 6, now)
        assertEquals(1, fresh.rows("offers").size)
        assertEquals(5, fresh.ackThrough())
        assertEquals(fresh, fresh.mail(scoped.set("type", "removeServer"), 4, 7, now))
        assertTrue(slot.mail(offer, 1, 1, Instant.parse("2026-12-31T00:00:00Z")).rows("offers").isEmpty())
    }

    @Test
    fun ambiguousInboxRoutesDeclineOnlyTheirOwnFingerprintAndAllowLaterEntries() {
        val initial = tvSlot("one").addSecrets()
        val prints = initial.rows("secrets").map { it.str("id") }
        val approved = emptyBody.set("url", "https://media.example.com")
        val other = emptyBody.set("url", "https://other.example.com")
        val cleartext = emptyBody.set("url", "http://local.example.com")
        val offer = scoped.set("type", "addServer").set("expiresAt", "2026-12-31T00:00:00.000Z")
            .set("deviceCode", "synthetic")
        var current = initial
        val invalid = listOf(noItems, JsonArray(listOf(cleartext)), JsonArray(listOf(approved, other)),
            JsonArray(listOf(cleartext, approved)), JsonArray(listOf(approved, emptyBody)))
        for ((i, endpoints) in invalid.withIndex()) {
            val position = i + 1L
            current = current.mail(offer.set("fingerprint", prints[i]).with("endpoints" to endpoints), position, position, now)
            assertTrue(current.rows("offers").isEmpty())
            assertEquals(null, current.offerSecret(prints[i]))
            assertEquals(position, current.ackThrough())
        }
        assertEquals(prints.take(invalid.size), current.stringList("declined"))
        val next = invalid.size + 1L
        val valid = offer.set("fingerprint", prints[invalid.size]).with("endpoints" to JsonArray(listOf(approved)))
        val pending = current.mail(valid, next, next, now)
        val held = pending.rows("offers").single()
        assertEquals(approved.str("url"), held.savedInvitationEndpoint())
        assertEquals(next - 1, pending.ackThrough())
        val ambiguous = offer.set("fingerprint", prints.last()).with("endpoints" to JsonArray(listOf(approved, other)))
        assertEquals(held, pending.mail(ambiguous, next + 1, next + 1, now).rows("offers").single())
    }

    @Test
    fun accountRemovalRecordsEveryInboxAndLeavesOtherMembersIntact() {
        val id = random(16).b64()
        val now = stamp()
        val doc = initialList(id, "Android", now)
        val edit = emptyBody.set("server_id", "s").set("account_id", "a").set("device_kid", random(16).b64())
            .set("tls_pin", random().b64()).set("address", "https://media.example.com").set("server_name", "Media").set("at", now)
        val both = doc.applyAccount(edit, id).applyAccount(edit.set("account_id", "b"), id)
        val inboxes = List(2) { random().b64() }
        val withTv = inboxes.fold(both) { book, inbox ->
            book.replaceRow("devices", emptyBody.set("id", random(16).b64()).set("kind", "tv")
                .with("inbox" to emptyBody.set("id", inbox)))
        }
        val result = withTv.withoutAccount("s", "a", now)
        assertEquals("b", result.server("s")!!.objects("accounts").single().str("account_id"))
        val notices = result.value("removed").member("accounts", "s/a")!!.objects("tv_notices")
        assertEquals(inboxes.sorted(), notices.map { it.str("inbox_id") }.sorted())
        for (notice in notices) {
            assertEquals(now, notice.str("join_id"))
            assertEquals("a", notice.str("account_id"))
            assertFalse(notice.containsKey("settled_at"))
        }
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
    @Test
    fun badCiphertextMalformedPlaintextAndReplayCannotHideLaterRemoval() = runBlocking {
        val key = random()
        val id = random()
        val frames = SyncFrames(key, id, "entry")
        val reader = emptyBody.set("inboxId", id.b64()).set("inboxKey", key.b64())
            .set("readerToken", random().b64()).set("storeURL", "https://custom.example.com")
        val slot = tvSlot("tv").with("inbox" to reader).addSecrets()
        val bytes = scoped.set("type", "removeServer").toString().padEnd(1983).encodeToByteArray()
        val blobs = listOf(
            SyncFrames(random(), id, "entry").seal(999, bytes),
            frames.seal(888, "{".padEnd(1983).encodeToByteArray()),
            frames.seal(1, bytes),
            frames.seal(1, bytes),
        )
        val entries = blobs.mapIndexed { i, blob -> emptyBody.set("position", i + 1L).set("entry", blob.b64()) }
        val inbox = TvInbox { request ->
            assertEquals("custom.example.com", request.url.host)
            SyncResponse(emptyBody.with("entries" to JsonArray(entries)), 200, null)
        }
        var saved = slot
        val result = inbox.read(slot) { saved = it }
        assertEquals(saved, result)
        assertEquals(4, saved.ackThrough())
        assertEquals(1, saved.number("entry"))
        assertTrue(saved.rows("withdrawn").single().sameJoin(scoped))
    }

    @Test
    fun refreshProtectsEarlierAndLaterOffersAndDeclinePublishesWhileAckIsHeld() = runBlocking {
        val key = random()
        val id = random()
        val reader = emptyBody.set("inboxId", id.b64()).set("inboxKey", key.b64())
            .set("readerToken", random().b64()).set("storeURL", "https://store.example.com")
        val slot = tvSlot("tv").with("inbox" to reader).addSecrets()
        val prints = slot.rows("secrets").map { it.str("id") }
        val now = System.currentTimeMillis()
        val timed = scoped.set("issuedAt", stamp(now)).set("expiresAt", stamp(now + 60_000))
        fun add(i: Int) = timed.set("type", "addServer").set("accountId", "account-$i")
            .set("fingerprint", prints[i]).set("deviceCode", "test-$i")
            .with("endpoints" to JsonArray(listOf(emptyBody.set("url", "https://server.example.com"))))
        val refresh = timed.set("type", "refreshFingerprints").with("fingerprints" to prints.asStrings())
        val frames = SyncFrames(key, id, "entry")
        val entries = listOf(add(0), refresh, add(1)).mapIndexed { index, item ->
            val blob = frames.seal(index + 1L, item.toString().padEnd(1983).encodeToByteArray())
            emptyBody.set("position", index + 1L).set("entry", blob.b64())
        }
        val notes = mutableListOf<String>()
        val inbox = TvInbox { request ->
            if (request.method == "GET") SyncResponse(emptyBody.with("entries" to JsonArray(entries)), 200, null)
            else {
                val body = Buffer().also { request.body!!.writeTo(it) }.readByteArray().json()
                assertEquals(0, body.number("through"))
                notes.add(body.str("note"))
                if (notes.size == 1) throw java.io.IOException()
                SyncResponse(emptyBody, 204, null)
            }
        }
        var durable = slot
        inbox.read(slot) { durable = it }
        assertEquals(prints.take(2), durable.rows("secrets").map { it.str("id") })
        assertFailsWith<java.io.IOException> { inbox.ack(durable) { durable = it } }
        val declined = durable.rows("offers").last()
        durable = durable.retireOffer(declined, declined = true)
        inbox.ack(durable) { durable = it }
        assertEquals(3, notes.size)
        assertEquals(notes[0], notes[1])
        val inventory = emptyBody.set("id", id.b64()).set("key", key.b64()).set("last_note", 0)
        val note = requireNotNull(emptyBody.set("note", notes.last()).tvNote(inventory))
        assertEquals(listOf(prints[1]), note.stringList("declined"))
        assertEquals(16, note.stringList("fingerprints").size)
        assertEquals(listOf(prints.first()), note.stringList("fingerprints").filter { it in prints })
        assertEquals(1, durable.rows("offers").size)
        val delayed = durable.mail(add(2), 4, 4, Instant.now())
        assertEquals(2, delayed.rows("offers").size)
        assertEquals(prints[2], delayed.offerSecret(prints[2])?.str("id"))
        val retired = delayed.closeReader()
        assertTrue(retired.rows("retiredSecrets").isEmpty())
        assertTrue(retired.rows("offers").isEmpty() && retired.rows("secrets").isEmpty() && "inbox" !in retired)
    }

    @Test
    fun retirementAtCapacityResumesOnEmptyReadsAndKeepsOnlyOutstandingStock() = runTest {
        val reader = emptyBody.set("inboxId", random().b64()).set("inboxKey", random().b64())
            .set("readerToken", random().b64()).set("storeURL", "https://store.example.com")
        val slot = tvSlot("tv").with("inbox" to reader).addSecrets()
        val now = System.currentTimeMillis()
        val retired = List(64) { emptyBody.set("id", random().b64()).set("until", stamp(now + 60_000)) }
        val spent = slot.rows("secrets").take(2).map { it.str("id") }
        val original = slot.with("retiredSecrets" to JsonArray(retired),
            "refresh" to (spent + random().b64() + retired[0].str("id")).asStrings())
        val inbox = TvInbox { SyncResponse(emptyBody.with("entries" to noItems), 200, null) }
        var durable = original
        inbox.read(original) { durable = it }
        assertEquals(spent.sorted(), durable.stringList("refresh"))
        assertEquals(64, durable.rows("retiredSecrets").size)
        assertFalse("refresh" in durable.closeReader())
        val expired = retired.mapIndexed { i, row -> if (i < 2) row.set("until", stamp(now - 1)) else row }
        inbox.read(durable.with("retiredSecrets" to JsonArray(expired))) { durable = it }
        assertFalse("refresh" in durable)
        assertEquals(64, durable.rows("retiredSecrets").size)
        for (hash in spent) {
            assertTrue(durable.member("retiredSecrets", hash) != null)
            assertEquals(null, durable.member("secrets", hash))
        }
    }

    @Test
    fun otherPhoneWithdrawsOnlyTheMatchingApprovalAndChecksAgain() = runBlocking {
        val target = random().b64()
        val id = java.util.UUID.randomUUID().toString()
        val other = emptyBody.set("binding", random().b64()).set("id", java.util.UUID.randomUUID().toString())
        val match = emptyBody.set("binding", target).set("id", id)
        val methods = mutableListOf<String>()
        val route = SyncRoute("https://server.example.com", "server", true, null) { request ->
            methods.add(request.method)
            if (request.method == "DELETE") {
                assertEquals(id, request.url.pathSegments.last())
                throw SyncProblem(404, "not_found", null)
            }
            val rows = if (methods.size == 1) listOf(match, other) else listOf(other)
            SyncResponse(emptyBody.with("items" to JsonArray(rows)), 200, null)
        }
        withdrawTvApprovals(route, emptyMap(), setOf(target))
        assertEquals(listOf("GET", "DELETE", "GET"), methods)
    }

    @Test
    fun logoutRetryUsesOnlyTheRetiredSessionAndCheckpointsRotation() = runBlocking {
        var pending = emptyBody.set("url", "https://server.example.com").set("access", "expired").set("refresh", "first")
        val http = SyncTransport { request ->
            if (request.url.pathSegments.last() == "refresh") {
                SyncResponse(emptyBody.set("access_token", "new").set("refresh_token", "next"), 200, null)
            } else {
                if (request.header("Authorization") == "Bearer expired") throw SyncProblem(401, null, null)
                assertEquals("next", pending.str("refresh"))
                assertEquals("Bearer new", request.header("Authorization"))
                SyncResponse(emptyBody, 204, null)
            }
        }
        finishTvLogout(http, pending) { pending = it }
    }

    @Test
    fun lostFingerprintReplyLeavesReaderHashAndInboxKeyForRecovery() = runBlocking {
        val local = emptyBody.set("store", "https://store.example.com").set("record", random(16).b64())
            .set("token", random().b64())
        val id = random().b64()
        var opening: String? = null
        var durable: JsonObject? = null
        val store = SyncTransport { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readByteArray().json()
            assertEquals(body.str("reader_token_hash"), opening)
            SyncResponse(emptyBody.set("inbox_id", id), 201, null)
        }
        val relay = object : SyncChannel {
            override suspend fun send(type: String, fields: JsonObject) {
                assertEquals("tvInbox", type)
                val inbox = requireNotNull(durable)
                assertEquals(id, inbox.str("id"))
                assertEquals(fields.str("inboxKey"), inbox.str("key"))
                assertEquals(fields.str("readerToken").raw(32).hash().b64(), inbox.str("reader_token_hash"))
            }
            override suspend fun receive(): JsonObject = throw java.io.IOException()
            override suspend fun finish() = error("No reply")
        }
        assertFailsWith<java.io.IOException> {
            store.handoffInbox(local, relay) { inbox, hash -> opening = hash; durable = inbox }
        }
        assertTrue(requireNotNull(durable).stringList("fingerprints").isEmpty())
    }

    @Test
    fun cancellingAndResumingAnOfferNeverDeclinesItAndAClosedSiblingRetires() = runTest {
        val id = random().b64()
        val reader = emptyBody.set("inboxId", id).set("inboxKey", random().b64())
            .set("readerToken", random().b64()).set("storeURL", "https://store.example.com")
        val first = tvSlot("one").with("inbox" to reader).addSecrets()
        val now = System.currentTimeMillis()
        val offer = scoped.set("type", "addServer").set("issuedAt", stamp(now)).set("expiresAt", stamp(now + 120_000))
            .set("fingerprint", first.rows("secrets").first().str("id")).set("deviceCode", "test")
            .with("endpoints" to JsonArray(listOf(emptyBody.set("url", "https://server.example.com"))))
        val pending = first.mail(offer, 1, 1, Instant.now())
        val inbox = TvInbox { request ->
            if (request.url.pathSegments.last() == id) throw SyncProblem(404, "not_found", null)
            SyncResponse(emptyBody.with("entries" to noItems), 200, null)
        }
        val prompt = MutableStateFlow<TvSyncApproval?>(null)
        val stopped = async { prompt.awaitOffer(pending.rows("offers").single()) }
        val stale = requireNotNull(prompt.first { it != null })
        stopped.cancelAndJoin()
        assertEquals(null, prompt.value)
        val retired = inbox.refresh(pending, {}) { it }
        assertTrue(retired.rows("offers").isEmpty())
        val other = pending.set("id", "two").with("inbox" to reader.set("inboxId", random().b64()))
        val active = inbox.refresh(other, {}) { it }.rows("offers").single()
        stale.answer(false)
        assertEquals(OfferDecision.Timeout, prompt.awaitOffer(active))
        val resumed = async { prompt.awaitOffer(active) }
        requireNotNull(prompt.first { it != null }).answer(true)
        assertEquals(OfferDecision.Accept, resumed.await())
    }
}
