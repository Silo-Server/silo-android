package org.siloserver.silo.common.sync

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assume.assumeTrue

class SiloSyncStoreTest {
    private class MemoryVault : RecordVault {
        var saved = emptyBody
        override fun read() = saved
        override fun write(doc: JsonObject) { saved = doc }
        override fun lockAppKey(item: String) = item
        override fun newWrapKey() = emptyBody.set("seed", SyncKemKey.seed().b64())
        override fun wrapKey(info: JsonObject) = SyncKemKey.fromSeed(info.str("seed").raw(KEM_SEED_LENGTH))
    }

    private fun local(): JsonObject {
        val id = random(16).b64()
        return emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", id).with("doc" to initialList(id, "Android test", stamp()))
    }

    @Test
    fun lostCreationReadsTheAcceptedRecordWithoutReplayingOrLosingTheBackup() = runBlocking {
        val record = random(16).b64()
        for (failure in listOf(IOException(), SyncProblem(503, null, null), SyncProblem(403, null, null), CancellationException())) {
            val vault = MemoryVault()
            val clean = local()
            val calls = mutableListOf<String>()
            val store = SyncStore(vault, SyncTransport { request ->
                calls += request.method
                when {
                    request.url.encodedPath.endsWith("/options") -> SyncResponse(
                        emptyBody.set("record_id", record).set("challenge", random().b64()), 200, null)
                    request.method == "POST" -> throw failure
                    else -> {
                        val staged = vault.read().value("creating")
                        assertEquals(staged.str("token"), request.header("Sync-Device-Token"))
                        val doc = staged.book()
                        val opened = OpenedList(doc, staged.str("key").raw(32), record.raw(16), 1)
                        val wrap = opened.device(doc.publicDevice(staged.str("id"))).str("wrapped")
                        val body = emptyBody.set("record_id", record).set("version", 1).set("key_epoch", 1)
                            .set("device_wrapped", wrap).set("sealed_list", opened.seal()).with("openers" to doc.getValue("openers"))
                        SyncResponse(body, 200, "\"1\"")
                    }
                }
            }, "Test", "https://store.example.org")
            if (failure is CancellationException || failure is SyncProblem && failure.status == 403) {
                assertEquals(failure, assertFails { store.create(clean) })
                assertEquals(listOf("POST", "POST"), calls)
                if (failure is CancellationException) assertTrue("creating" in vault.read()) else assertEquals(clean, vault.read())
            } else {
                val recovered = store.create(clean)
                assertEquals(listOf("POST", "POST", "GET"), calls)
                assertEquals(record, recovered.str("record"))
                assertTrue("backup_pending" in recovered && recovered == vault.read())
            }
        }
    }

    @Test
    fun lostRecoveryWriteChecksTheActualOpenerAndDefiniteDeleteRefusalClearsIntent() = runBlocking {
        val record = random(16).b64()
        val vault = MemoryVault()
        val calls = mutableListOf<String>()
        val base = "https://store.example.org"
        var accepted: SyncResponse? = null
        val store = SyncStore(vault, SyncTransport { request ->
            calls += request.method
            when {
                request.url.encodedPath.endsWith("/options") -> SyncResponse(
                    emptyBody.set("record_id", record).set("challenge", random().b64()), 200, null)
                request.method == "POST" -> SyncResponse(
                    emptyBody.set("record_id", record).set("version", 1).set("key_epoch", 1), 201, null)
                request.method == "PUT" -> {
                    val sealed = okio.Buffer().apply { requireNotNull(request.body).writeTo(this) }.readByteArray().json().str("sealed_list")
                    val key = vault.read().str("key").raw(32)
                    val doc = SyncRecord.open(sealed, key, record.raw(16), 1)
                    val wrapped = OpenedList(doc, key, record.raw(16), 1).device(doc.publicDevice(vault.read().str("id")))
                    val body = emptyBody.set("record_id", record).set("version", 2).set("key_epoch", 1)
                        .set("device_wrapped", wrapped.str("wrapped")).set("sealed_list", sealed).with("openers" to doc.getValue("openers"))
                    accepted = SyncResponse(body, 200, "\"2\"")
                    throw IOException()
                }
                request.method == "DELETE" -> throw SyncProblem(403, null, null)
                else -> accepted ?: SyncResponse(emptyBody, 304, null)
            }
        }, "Test", base)
        val recovered = store.recovery(store.create(local()), SyncKit.create(base, record), null)
        assertTrue("recovery_confirmed" in recovered && "pending_recovery" !in recovered)
        assertEquals(listOf("POST", "POST", "GET", "PUT", "GET"), calls)
        accepted = null
        assertEquals(403, assertIs<SyncProblem>(assertFails { store.delete(recovered, 2) }).status)
        assertEquals(recovered, vault.read())
        assertEquals(listOf("GET", "DELETE"), calls.takeLast(2))
    }

    @Test
    fun aDifferentEpochOrRecordCannotUseTheSameWrap() {
        val key = SyncKemKey.fromSeed(SyncKemKey.seed())
        val record = random(16)
        val secret = random()
        val list = random()
        val wrapped = SyncKemKey.wrap(record, 2, secret, key.publicKey, list).raw(WRAPPED_LIST_KEY_LENGTH)
        assertTrue(list.contentEquals(key.unwrap(record, 2, secret, wrapped)))
        assertFails { key.unwrap(record, 1, secret, wrapped) }
        assertFails { key.unwrap(random(16), 2, secret, wrapped) }
        assertFails { key.unwrap(record, 2, random(), wrapped) }
    }

    @Test
    fun weakAndStrongTagsMustMatchTheResponseVersion() {
        val body = emptyBody.set("version", 3)
        for (tag in listOf("\"3\"", "W/\"3\"")) assertEquals(3L, checkedTag(SyncResponse(body, 200, tag)))
        for (bad in listOf("3", "\"03\"", "W/\"4\"", "*", "\"3\", \"4\"", null)) {
            assertFails { checkedTag(SyncResponse(body, 200, bad)) }
        }
    }

    @Test
    fun pairingRegistrationRebuildsTheWriteOnConflictAndChecksLostReplies() = runBlocking {
        for (lostReply in listOf(false, true)) {
            val vault = MemoryVault()
            val wrap = vault.newWrapKey()
            val token = random()
            val key = random()
            val record = random(16)
            val base = local()
            val device = base.book().publicDevice(base.str("id")).set("token_hash", token.hash().b64())
                .set("wrap_key", vault.wrapKey(wrap).publicKey.b64())
            val target = newDevice(random(16).b64(), "Recipient", stamp()).set("token_hash", random().hash().b64())
                .set("wrap_key", vault.wrapKey(vault.newWrapKey()).publicKey.b64())
            val doc = base.book().replaceRow("devices", device)
            val state = base.set("token", token.b64()).set("record", record.b64()).set("store", SyncDefaults.store)
                .set("version", 1).set("epoch", 1).set("key", key.b64()).with("doc" to doc, "wrap" to wrap)
            vault.write(state)
            val calls = mutableListOf<String>()
            var accepted: JsonObject? = null
            val http = SyncTransport { request ->
                calls += request.method
                if (request.method == "GET") {
                    val fresh = if (lostReply) requireNotNull(accepted) else doc.set("concurrent", "kept").bump()
                    val opened = OpenedList(fresh, key, record, 1)
                    val body = emptyBody.set("record_id", record.b64()).set("version", 2).set("key_epoch", 1)
                        .set("device_wrapped", opened.device(device).str("wrapped")).set("sealed_list", opened.seal())
                        .with("openers" to noItems)
                    SyncResponse(body, 200, "\"2\"")
                } else {
                    assertEquals("PUT", request.method)
                    val body = okio.Buffer().apply { requireNotNull(request.body).writeTo(this) }.readByteArray().json()
                    assertEquals(target.str("token_hash"), body.objects("add_devices").single().str("token_hash"))
                    val submitted = SyncRecord.open(body.str("sealed_list"), key, record, 1)
                    assertEquals(target, submitted.publicDevice(target.str("id")))
                    if (calls.size == 1) {
                        assertEquals("\"1\"", request.header("If-Match"))
                        if (lostReply) {
                            accepted = submitted
                            throw IOException()
                        }
                        throw SyncProblem(412, null, null)
                    }
                    assertEquals("\"2\"", request.header("If-Match"))
                    assertEquals("kept", submitted.str("concurrent"))
                    SyncResponse(emptyBody.set("version", 3), 200, "\"3\"")
                }
            }
            val result = SyncTransfer(vault, http, SyncStore(vault, http, "Owner"), "Owner").register(state, target)
            assertEquals(if (lostReply) listOf("PUT", "GET") else listOf("PUT", "GET", "PUT"), calls)
            assertTrue(result == vault.read() && result.book().publicDevice(target.str("id")) == target)
        }
    }

    @Test
    fun pairingRegistrationReconcilesFinalLostReplyWithoutExtraWrite() = runBlocking {
        for (outcome in listOf("landed", "absent", "mismatched")) {
            val vault = MemoryVault()
            val wrap = vault.newWrapKey()
            val token = random()
            val key = random()
            val record = random(16)
            val base = local()
            val device = base.book().publicDevice(base.str("id")).set("token_hash", token.hash().b64())
                .set("wrap_key", vault.wrapKey(wrap).publicKey.b64())
            val target = newDevice(random(16).b64(), "Recipient", stamp()).set("token_hash", random().hash().b64())
                .set("wrap_key", vault.wrapKey(vault.newWrapKey()).publicKey.b64())
            val doc = base.book().replaceRow("devices", device)
            val state = base.set("token", token.b64()).set("record", record.b64()).set("store", SyncDefaults.store)
                .set("version", 1).set("epoch", 1).set("key", key.b64()).with("doc" to doc, "wrap" to wrap)
            vault.write(state)
            val calls = mutableListOf<String>()
            var version = 1L
            var currentDoc = doc
            val http = SyncTransport { request ->
                calls += request.method
                if (request.method == "GET") {
                    if (outcome == "absent" && calls.size == 6) {
                        SyncResponse(emptyBody, 304, null)
                    } else {
                        val opened = OpenedList(currentDoc, key, record, 1)
                        val body = emptyBody.set("record_id", record.b64()).set("version", version).set("key_epoch", 1)
                            .set("device_wrapped", opened.device(device).str("wrapped")).set("sealed_list", opened.seal())
                            .with("openers" to noItems)
                        SyncResponse(body, 200, "\"$version\"")
                    }
                } else {
                    assertEquals("PUT", request.method)
                    val body = okio.Buffer().apply { requireNotNull(request.body).writeTo(this) }.readByteArray().json()
                    assertEquals(target.str("token_hash"), body.objects("add_devices").single().str("token_hash"))
                    val submitted = SyncRecord.open(body.str("sealed_list"), key, record, 1)
                    assertEquals(target, submitted.publicDevice(target.str("id")))
                    val putIndex = calls.count { it == "PUT" }
                    assertEquals("\"$version\"", request.header("If-Match"))
                    if (putIndex < 3) {
                        version += 1
                        currentDoc = currentDoc.set("peer_$putIndex", "kept").bump()
                        throw SyncProblem(412, null, null)
                    }
                    when (outcome) {
                        "landed" -> {
                            version += 1
                            currentDoc = submitted
                        }
                        "mismatched" -> {
                            version += 1
                            val other = target.set("wrap_key", vault.wrapKey(vault.newWrapKey()).publicKey.b64())
                            currentDoc = currentDoc.replaceRow("devices", other).bump()
                        }
                    }
                    throw IOException()
                }
            }
            val transfer = SyncTransfer(vault, http, SyncStore(vault, http, "Owner"), "Owner")
            when (outcome) {
                "landed" -> {
                    val result = transfer.register(state, target)
                    assertEquals(listOf("PUT", "GET", "PUT", "GET", "PUT", "GET"), calls)
                    assertEquals(4L, result.number("version"))
                    assertTrue(result == vault.read() && result.book().publicDevice(target.str("id")) == target)
                    assertEquals("kept", result.book().str("peer_1"))
                    assertEquals("kept", result.book().str("peer_2"))
                }
                "absent" -> {
                    assertIs<IOException>(assertFails { transfer.register(state, target) })
                    assertEquals(listOf("PUT", "GET", "PUT", "GET", "PUT", "GET"), calls)
                }
                else -> {
                    assertIs<IllegalArgumentException>(assertFails { transfer.register(state, target) })
                    assertEquals(listOf("PUT", "GET", "PUT", "GET", "PUT", "GET"), calls)
                }
            }
        }
    }

    @Test
    fun phoneTransferRechecksTheRegisteredDeviceBeforeAcknowledgingAnImport() = runBlocking {
        for (scenario in listOf("conflict", "lost", "removed", "limited")) {
            val vault = MemoryVault()
            val local = local()
            vault.write(local)
            val wrap = vault.newWrapKey()
            val pair = vault.wrapKey(wrap)
            try {
                val token = random()
                val record = random(16)
                val firstKey = random()
                val secondKey = random()
                val recipient = newDevice(random(16).b64(), "Recipient", stamp()).set("token_hash", token.hash().b64())
                    .set("wrap_key", pair.publicKey.b64())
                val initial = initialList("owner", "Owner", stamp())
                    .set("wrap_secret", local.book().str("wrap_secret")).replaceRow("devices", recipient)
                val sent = mutableListOf<String>()
                var accepted: JsonObject? = null
                val channel = object : SyncChannel {
                    var first = true
                    override suspend fun send(type: String, fields: JsonObject) {
                        if (type == "done") {
                            val saved = vault.read()
                            assertTrue("record" in saved)
                            assertTrue(saved.book().member("devices", local.str("id")) != null)
                            if (scenario == "lost") {
                                assertEquals(requireNotNull(accepted), saved.book())
                            } else {
                                assertEquals("kept", saved.book().str("concurrent"))
                            }
                        }
                        sent += type
                    }
                    override suspend fun receive(): JsonObject {
                        if (!first) return emptyBody.set("type", "done")
                        first = false
                        return emptyBody.set("type", "listKey").set("listKey", firstKey.b64()).set("keyEpoch", 1)
                            .set("storeURL", SyncDefaults.store).set("recordId", record.b64())
                            .set("wrapSecret", initial.str("wrap_secret"))
                    }
                    override suspend fun finish() = error("Receiver must not close the relay")
                }
                val calls = mutableListOf<String>()
                val http = SyncTransport { request ->
                    calls += request.method
                    assertEquals(token.b64(), request.header("Sync-Device-Token"))
                    if (request.method == "GET") {
                        val later = calls.size > 1
                        val rotate = later && scenario == "conflict"
                        val doc = when {
                            !later -> initial
                            scenario == "removed" -> initial.with("devices" to noItems).bump()
                            else -> accepted ?: initial.set("concurrent", "kept").bump()
                        }
                        val opened = OpenedList(doc, if (rotate) secondKey else firstKey, record, if (rotate) 2 else 1)
                        val version = if (later) 3L else 2L
                        var body = emptyBody.set("record_id", record.b64()).set("version", version)
                            .set("key_epoch", opened.epoch).set("sealed_list", opened.seal())
                        if (rotate) body = body.set("device_wrapped", opened.device(recipient).str("wrapped"))
                        SyncResponse(body, 200, "\"$version\"")
                    } else {
                        assertEquals("PUT", request.method)
                        val body = okio.Buffer().apply { requireNotNull(request.body).writeTo(this) }.readByteArray().json()
                        if (calls.size == 2) {
                            assertEquals("\"2\"", request.header("If-Match"))
                            if (scenario == "limited") throw SyncProblem(429, null, 30)
                            if (scenario != "lost") throw SyncProblem(412, null, null)
                            accepted = SyncRecord.open(body.str("sealed_list"), firstKey, record, 1)
                            throw IOException()
                        }
                        assertEquals("\"3\"", request.header("If-Match"))
                        val doc = SyncRecord.open(body.str("sealed_list"), secondKey, record, 2)
                        assertEquals("kept", doc.str("concurrent"))
                        assertTrue(doc.member("devices", local.str("id")) != null)
                        SyncResponse(emptyBody.set("version", 4), 200, "\"4\"")
                    }
                }
                val receiver = SyncTransfer(vault, http, SyncStore(vault, http, "Recipient"), "Recipient")
                suspend fun accept() = receiver.accept(local, channel, emptyBody.set("nonce", random(16).b64()), token, wrap, pair, null)
                if (scenario == "removed" || scenario == "limited") {
                    assertFails { accept() }
                    assertTrue(vault.read() == local)
                    assertEquals(listOf("hello", "deviceInfo"), sent)
                    assertEquals(if (scenario == "limited") listOf("GET", "PUT") else listOf("GET", "PUT", "GET"), calls)
                } else {
                    val result = accept()
                    assertEquals(listOf("hello", "deviceInfo", "done"), sent)
                    assertTrue(result == vault.read() && result.str("token") == token.b64() && result.value("wrap") == wrap)
                    assertTrue(result.book().member("devices", local.str("id")) != null)
                    assertEquals(if (scenario == "lost") listOf("GET", "PUT", "GET") else listOf("GET", "PUT", "GET", "PUT"), calls)
                }
            } finally {
                pair.destroy()
            }
        }
    }

    @Test
    fun incompleteTransferNeverYieldsPlaintext() {
        val chunks = TransferChunks()
        val bytes = random(8192)
        assertFails { chunks.add(1, bytes) }
        chunks.add(0, bytes)
        assertFails { chunks.add(0, bytes) }
        assertFails { chunks.finish(1, bytes.hash().b64()) }
        assertFails { chunks.bytes() }
        for (i in 1L..7) chunks.add(i, bytes)
        assertFails { chunks.finish(8, bytes.hash().b64()) }
        assertFails { chunks.bytes() }
    }

    private suspend fun pair(source: JsonObject, transport: SyncHttp, first: SyncStore, owner: MemoryVault) = coroutineScope {
        val vault = MemoryVault()
        val receiver = SyncTransfer(vault, transport, SyncStore(vault, transport, "Android recipient"), "Android recipient")
        val sender = SyncTransfer(owner, transport, first, "Android owner")
        val qr = CompletableDeferred<String>()
        val incoming = async { receiver.receive(local()) { if (it != null) qr.complete(it) } }
        val offer = sender.prepare(qr.await())
        sender.send(source, offer)
        val transferred = incoming.await()
        assertTrue(transferred == vault.saved)
        assertEquals(source.book().objects("devices").size + 1, transferred.book().objects("devices").size)
        assertTrue(source.book().str("wrap_secret") == transferred.book().str("wrap_secret"))
    }

    @Test
    fun disposableDevelopmentRecord() = runBlocking {
        assumeTrue(System.getenv("SILO_SYNC_ANDROID_DEV_TEST") == "1")
        val url = "https://syncstore.dev.siloserver.org"
        val transport = SyncHttp()
        val vault = MemoryVault()
        val first = SyncStore(vault, transport, "Android A", url)
        val clean = local()
        try {
            val started = first.create(clean)
            val kit = SyncKit.create(url, started.str("record"), protected = true)
            val password = random().b64()
            val saved = first.recovery(started, kit, password)
            assertEquals(2L, saved.number("version"))
            repeat(2) {
                val other = SyncStore(MemoryVault(), transport, "Android B", url)
                val restored = other.restore(local(), SyncKit.parse(kit.item), password)
                assertEquals(it + 2, restored.book().objects("devices").size)
            }
            val current = first.refresh(saved)
            assertEquals(3, current.book().objects("devices").size)
            val next = SyncKit.create(url, started.str("record"))
            val replaced = first.recovery(current, next, null)
            assertEquals(2L, replaced.number("epoch"))
            val other = SyncStore(MemoryVault(), transport, "Android C", url)
            assertIs<SyncProblem>(assertFails { other.restore(local(), kit, password) })
            val restored = other.restore(local(), next, null)
            assertEquals(4, restored.book().objects("devices").size)
            assertEquals(2L, restored.number("epoch"))
            val updated = first.refresh(replaced)
            assertTrue(updated.book() == restored.book())
            withTimeout(90_000) {
                pair(updated, transport, first, vault)
                pair(local(), transport, first, MemoryVault())
            }
            val reader = random()
            val opened = transport.request(updated.recordPath() + "/inboxes", "POST",
                emptyBody.set("reader_token_hash", reader.hash().b64()), updated.deviceHeaders())
            val inboxId = opened.body.str("inbox_id")
            val key = random()
            val tv = tvSlot("synthetic").addSecrets().with("inbox" to emptyBody
                .set("storeURL", url).set("inboxId", inboxId).set("inboxKey", key.b64()).set("readerToken", reader.b64()))
            val notice = emptyBody.set("type", "removeServer").set("serverId", "server")
                .set("accountId", "a").set("joinId", stamp()).set("issuedAt", stamp())
            val blob = SyncFrames(key, inboxId.raw(32), "entry").seal(1, notice.toString().padEnd(1983).encodeToByteArray())
            val endpoint = "$url/v1/inboxes/$inboxId"
            transport.request("$endpoint/entries", "PUT", emptyBody.set("entry", blob.b64()).set("retention", "until_ack"), updated.deviceHeaders())
            val inbox = TvInbox(transport)
            var durable = tv
            val delivery = inbox.read(tv) { durable = it }
            assertTrue(durable == delivery && delivery.rows("withdrawn").single().sameJoin(notice))
            inbox.ack(delivery) { durable = it }
            assertEquals(1L, durable.number("acked"))
            val status = transport.request("$endpoint/status", headers = updated.deviceHeaders()).body
            assertEquals(0L, status.number("waiting"))
            val note = status.str("note").raw(2040)
            assertTrue(SyncFrames(key, inboxId.raw(32), "note").open(note, 1).json().getValue("fingerprints") == tv.fingerprints())
        } finally {
            val last = vault.saved
            val state = if ("creating" in last) last.value("creating") else last
            if ("record" in state) {
                val headers = state.deviceHeaders()
                val path = state.recordPath()
                val current = checkedTag(transport.request(path, headers = headers))
                val result = transport.request(path, "DELETE", headers = headers + ("If-Match" to "\"$current\""))
                assertEquals(204, result.status)
                assertEquals(404, assertIs<SyncProblem>(assertFails { transport.request(path, headers = headers) }).status)
            }
        }
    }
}
