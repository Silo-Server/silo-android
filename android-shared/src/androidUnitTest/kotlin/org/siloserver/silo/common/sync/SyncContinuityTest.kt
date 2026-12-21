package org.siloserver.silo.common.sync

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.siloserver.silo.model.server.buildAccountGroups
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.ServerEntry

class SyncContinuityTest {
    private val device = random(16).b64()
    private val time = stamp()
    private val member = SyncAccount("deployment", "7", "Office", "Rae")
    private val edit = emptyBody.set("server_id", member.serverId).set("account_id", member.accountId)
        .set("name", member.name).set("device_kid", random(16).b64()).set("tls_pin", random().b64())
        .set("address", "https://media.example.com").set("server_name", member.server).set("at", time)
        .set("person_key", SyncSigningKey.seed().b64()).with("uses_profiles" to JsonPrimitive(true))
    private val doc = initialList(device, "Android", time).applyAccount(edit, device)
    private val saved = emptyBody.set("server", "local").set("account", "slot").set("login", "original").set("join", time)
    private val state = emptyBody.set("vault_version", PHONE_VAULT_VERSION).set("id", device).set("record", random(16).b64()).set("version", 4)
        .set("store", "https://sync.example.test").set("token", random().b64()).set("epoch", 1).set("key", random().b64())
        .with("doc" to doc, "accounts" to emptyBody.with(member.key() to saved))

    private class Vault : RecordVault {
        var state = emptyBody
        override fun write(doc: JsonObject) { state = doc }
        override fun read() = state
        override fun lockAppKey(item: String) = error("unexpected")
        override fun newWrapKey() = error("unexpected")
        override fun wrapKey(info: JsonObject) = error("unexpected")
    }

    @Test
    fun firstPersistedRemovalIncludesTheOriginalLoginBeforeAnyNetworkRequest() = runTest {
        val vault = Vault()
        val store = SyncStore(vault, SyncTransport { error("unexpected network") }, "Phone", capture = { job ->
            assertTrue(vault.read().isEmpty())
            assertEquals("original", job.value("saved").str("login"))
            job.set("auth", "Bearer original").set("refresh", "refresh").set("address", "https://media.example.com")
        })
        store.persistRemoval(state.requestLeave(member, time))
        val restart = vault.read().toString().encodeToByteArray().json()
        val departure = restart.objects("departures").single()
        assertEquals("Bearer original", departure.str("auth"))
        assertEquals("refresh", departure.str("refresh"))
        assertFalse("detached" in departure)
        assertFalse(restart.book().toString().contains("Bearer original"))
        assertEquals("leave", restart.objects("edits").single().str("type"))
    }

    @Test
    fun stoppingWithKeysRetainsLoginAndDeparturesButEndsProfileParticipation() {
        val work = JsonArray(listOf(emptyBody.set("id", "pending")))
        val stopped = state.with("departures" to work).detached(keepKeys = true, stop = true)
        assertEquals(work, stopped["departures"])
        assertEquals(saved, stopped.value("accounts").value(member.key()))
        val row = stopped.book().server("deployment")!!.account("7")!!
        assertTrue("person_key" in row)
        assertTrue(profileFields.none { it in row || it in row.value("changed") })
        assertEquals(noItems, stopped.book().value("profiles")["items"])
        assertTrue("uses_profiles" in state.detached().book().server("deployment")!!.account("7")!!)
    }

    @Test
    fun lostDeleteNeverReplaysAndStaleReviewNeverDeletes() = runTest {
        val vault = Vault()
        var deletes = 0
        val store = SyncStore(vault, SyncTransport { request ->
            if (request.method == "DELETE") {
                assertEquals("\"4\"", request.header("If-Match"))
                deletes++
                throw IOException()
            }
            SyncResponse(emptyBody, 304, null)
        }, "Test")
        assertFailsWith<SyncReviewChanged> { store.delete(state, 3) }
        assertEquals(0, deletes)
        assertFailsWith<IOException> { store.delete(state, 4) }
        val saved = store.refresh(vault.read())
        assertTrue("pending_delete" in saved)
        assertEquals(1, deletes)
        assertTrue("review_again" in saved.set("version", 5).reconcileWrites())
    }

    @Test
    fun unavailableRecordDoesNotProveDeletionOrDiscardReviewedLocalChoices() = runTest {
        for (replyLost in listOf(false, true)) {
            val vault = Vault().also { it.write(state) }
            var deletes = 0
            val store = SyncStore(vault, SyncTransport { request ->
                if (request.method == "DELETE") {
                    deletes++
                    if (replyLost) throw IOException()
                    throw SyncProblem(404, "not_found", null)
                }
                if (deletes > 0) throw SyncProblem(404, "not_found", null)
                SyncResponse(emptyBody, 304, null)
            }, "Test")
            assertFailsWith<IOException> { store.delete(state, 4, keepKeys = false, stop = true) }
            val restart = vault.read().toString().encodeToByteArray().json()
            assertEquals(state["record"], restart["record"])
            assertEquals(state["accounts"], restart["accounts"])
            assertTrue("unavailable" in restart)
            assertEquals(JsonPrimitive(true), restart.value("pending_delete")["stop"])
            assertEquals(JsonPrimitive(false), restart.value("pending_delete")["keep"])
            assertFailsWith<SyncProblem> { store.refresh(restart) }
            store.turnOff(vault.read())
            assertFalse("record" in vault.read() || "pending_delete" in vault.read())
            assertTrue(vault.read().book().members().isEmpty())
            assertTrue(vault.read().value("accounts").isEmpty())
            assertEquals(1, deletes)
        }
        val vault = Vault().also { it.write(state) }
        val store = SyncStore(vault, SyncTransport { request ->
            SyncResponse(emptyBody, if (request.method == "DELETE") 204 else 304, null)
        }, "Test")
        val done = store.delete(state, 4, keepKeys = false, stop = true)
        assertTrue("record" !in done && "pending_delete" !in done && done.book().members().isEmpty())
        assertEquals(done, vault.read())
    }

    @Test
    fun localExitUsesTheLastReviewedKeepAndProfileChoicesWhenDeleteLosesAccess() = runTest {
        for (stop in listOf(true, false)) {
            val vault = Vault().also { it.write(state) }
            var deletes = 0
            val store = SyncStore(vault, SyncTransport { request ->
                if (request.method == "DELETE") {
                    deletes++
                    throw SyncProblem(404, "not_found", null)
                }
                SyncResponse(emptyBody, 304, null)
            }, "Test")
            assertFailsWith<SyncProblem> { store.delete(state, 4, keepKeys = false, stop = true) }
            // The store is reachable again. The person reviews the same version with a new choice.
            assertFailsWith<SyncProblem> { store.delete(vault.read(), 4, keepKeys = true, stop = stop) }
            val restart = vault.read().toString().encodeToByteArray().json()
            assertTrue("unavailable" in restart)
            assertEquals(JsonPrimitive(true), restart.value("pending_delete")["keep"])
            assertEquals(JsonPrimitive(stop), restart.value("pending_delete")["stop"])
            store.turnOff(restart)
            val retained = vault.read()
            assertEquals(saved, retained.value("accounts").value(member.key()))
            val account = retained.book().server(member.serverId)!!.account(member.accountId)!!
            assertTrue("person_key" in account)
            assertEquals(!stop, "uses_profiles" in account)
            assertEquals(2, deletes)
        }
    }

    @Test
    fun interruptedReplacementChecksWhichOpenerActuallyWon() = runTest {
        val recovery = emptyBody.set("type", "recovery").set("id", random(16).b64())
        val current = state.with("doc" to doc.replaceRow("openers", recovery))
        val store = SyncStore(Vault(), SyncTransport { request ->
            assertEquals("GET", request.method)
            SyncResponse(emptyBody, 304, null)
        }, "Test")
        assertFailsWith<SyncReviewChanged> { store.recovery(current, null, null, "recovery/stale") }
        val intent = emptyBody.set("id", recovery.openerKey()).set("version", 3)
        val uncertain = current.with("pending_recovery" to intent)
        assertTrue("pending_recovery" in uncertain.set("version", 3).reconcileWrites())
        assertTrue("recovery_confirmed" in uncertain.reconcileWrites())
        assertTrue("review_again" in uncertain.with("doc" to doc).reconcileWrites())
    }

    @Test
    fun queuedRemovalSurvivesConflictAndCannotRemoveALaterJoin() = runTest {
        val queued = state.requestLeave(member, time)
        assertTrue(queued.book().members().isEmpty())
        assertEquals("original", queued.rows("departures").single().value("saved").str("login"))
        assertFailsWith<SyncExitPending> { queued.detached() }
        val later = initialList(device, "Android", time).applyAccount(edit.set("at", "2070-01-01T00:00:00.000Z"), device)
        assertEquals(listOf(member), queued.with("doc" to later).book().members())
        val vault = Vault().apply { write(queued) }
        var puts = 0
        val store = SyncStore(vault, SyncTransport { req ->
            if (req.method == "GET") SyncResponse(emptyBody, 304, null)
            else {
                if (++puts == 1) throw SyncProblem(412, "version_mismatch", null)
                SyncResponse(emptyBody.set("version", 5), 200, "\"5\"")
            }
        }, "Test")
        val done = store.refresh(vault.read())
        assertEquals(2, puts)
        assertTrue(done.rows("edits").isEmpty())
        assertTrue(done.rows("departures").isNotEmpty())
    }

    @Test
    fun restoreQueuesEachEligibleAccountAndLeavesRemovedWorkOutOfLaterJoins() {
        val phone = random(16).b64()
        val blank = emptyBody.set("id", phone).with("doc" to initialList(phone, "Other", time))
        val adopted = blank.adopt(state, null)
        assertEquals(AccountAccess.Waiting, adopted.access(member))
        val pending = adopted.accessStatus(member, AccountAccess.Approval)
        assertEquals(AccountAccess.Approval, pending.introductions().access(member))
        assertNull(pending.with("doc" to doc.withoutAccount("deployment", "7", time)).introductions().access(member))
    }

    @Test
    fun localSlotsWinOverAnAlternateAddressForTheSameServer() {
        val lan = ServerEntry("local", "https://lan.test", verifiedServerId = "deployment")
        val wan = ServerEntry("wan", "https://public.test", verifiedServerId = "deployment")
        val saved = listOf(AccountEntry("slot", lan.id, "7"), AccountEntry("other", wan.id, "8"))
        assertEquals(lan, verifiedEntry(listOf(lan), saved, "deployment", "8", wan.url))
        assertEquals(lan, verifiedEntry(listOf(lan, wan), saved, "deployment", "7", wan.url))
        assertEquals(wan, verifiedEntry(listOf(lan, wan), saved, "deployment", "8", lan.url))
        assertNull(verifiedEntry(listOf(lan), saved, "different", "7", lan.url))
        assertNull(verifiedEntry(listOf(lan, wan), saved, "deployment", "7", lan.url, "missing"))
        assertNull(verifiedEntry(listOf(lan), saved, "deployment", "7", lan.url, "other"))
        val explicit = lan.copy(url = "https://lan.test:443/")
        assertEquals(explicit, verifiedEntry(listOf(explicit, wan), saved, "deployment", "7", lan.url, "slot"))
        assertEquals(lan.url, explicit.url.savedSyncAddress())
        assertFailsWith<IllegalArgumentException> { serverAddress("https://lan.test:443") }
        val grouped = buildAccountGroups(listOf(lan, wan), saved, "wan", "other").groupVerifiedServers()
        assertEquals(wan.id, grouped.single().server.id)
        assertEquals(setOf("slot", "other"), grouped.single().accounts.map { it.account.localAccountId }.toSet())
        assertEquals(wan.id, grouped.single().accounts.single { it.isCurrent }.account.serverId)
        assertEquals(2, buildAccountGroups(listOf(lan, wan.copy(verifiedServerId = null)), saved, null, null)
            .groupVerifiedServers().size)
    }

    @Test
    fun stagedAliasPreservesRecoveryAndDepartureUntilSuccessfulCommit() {
        val owner = saved.set("alias", "old")
        val local = state.with("accounts" to emptyBody.with(member.key() to owner))
        val staged = local.stageAlias(member.key(), "new", time).toString().encodeToByteArray().json()
        assertEquals(owner, staged.value("accounts").value(member.key()))
        assertEquals("new", staged.signInAlias(member.key(), time))
        assertNull(staged.signInAlias(member.key(), stamp(0)))
        val leaving = staged.requestLeave(member, time)
        assertTrue(leaving.value("pending_aliases").isEmpty())
        assertEquals("original", leaving.objects("departures").single().value("saved").str("login"))
        val committed = staged.commitOwner(member.key(), saved.set("alias", "new").set("login", "new-login"))
        assertTrue(committed.value("pending_aliases").isEmpty())
        assertEquals("new-login", committed.value("accounts").value(member.key()).str("login"))
    }

    @Test
    fun reopenedKeyIsOwedOnATieAndRevocationHasReservedSpace() {
        val marks = emptyBody.set("kid", time)
        assertTrue(emptyBody.with("settled" to marks, "reopened" to marks).effectiveMarks().isEmpty())
        val large = doc.set("extension", "x".repeat(920_000))
        val record = random(16)
        val key = random()
        assertFailsWith<SyncListFull> { SyncRecord.seal(large, key, record, 1) }
        assertEquals(131_072, SyncRecord.seal(large, key, record, 1, revoking = true).raw().size)
        assertFalse(doc.pendingCleanup())
    }

    @Test
    fun staleDeleteReopensReviewAndMissingHostedTokenLeavesLocalExitAvailable() = runTest {
        val vault = Vault().also { it.write(state) }
        var deletes = 0
        var absent = false
        val store = SyncStore(vault, SyncTransport { req ->
            if (req.method == "DELETE") {
                deletes++
                throw SyncProblem(412, "version_mismatch", null)
            }
            if (absent) throw SyncProblem(404, "not_found", null)
            SyncResponse(emptyBody, 304, null)
        }, "Test")
        assertFailsWith<SyncReviewChanged> { store.delete(state, 4) }
        assertEquals(1, deletes)
        assertFalse("pending_delete" in vault.read())
        absent = true
        assertFailsWith<SyncProblem> { store.refresh(vault.read()) }
        assertTrue("unavailable" in vault.read())
        assertEquals(listOf(member), vault.read().detached().book().members())
    }

    @Test
    fun anImportedPersonalRemovalForcesRotationAndPreservesEveryHistoricalId() {
        val retired = random(16).b64()
        val forgotten = random(16).b64()
        val server = doc.server("deployment")!!
        val user = server.account("7")!!.with("retired_person_key_ids" to listOf(retired).asStrings())
        val previous = doc.replaceRow("servers", server.with("accounts" to JsonArray(listOf(user)))) { it.str("server_id") }
            .with("removed" to doc.value("removed").replaceRow("accounts", emptyBody.set("id", "old/42")
                .set("at", time).with("person_key_ids" to listOf(forgotten).asStrings())))
        val tomb = previous.withoutDevice(device, time)
        assertTrue(tomb.requiresRekeySince(previous))
        assertFalse(tomb.requiresRekeySince(tomb))
        assertEquals(setOf(retired, forgotten, user.personId()!!),
            tomb.value("removed").objects("devices").single().stringList("person_key_ids").toSet())
        val tv = previous.replaceRow("devices", emptyBody.set("id", "living-room").set("kind", "tv"))
        assertFalse(tv.withoutDevice("living-room", time).requiresRekeySince(previous))
    }

    @Test
    fun restoredKeyOnOnlyOneAccountReopensItsPastAndRemovedDeviceMarks() {
        val key = doc.publicDevice(device).objects("keys").single().set("settled_at", time)
        val kid = key.str("kid")
        val known = doc.publicDevice(device).with("past_keys" to JsonArray(listOf(key)))
        val retired = emptyBody.set("id", "retired").with("keys" to JsonArray(listOf(key)),
            "settled" to emptyBody.set(kid, time))
        val marked = doc.replaceRow("devices", known).with("removed" to doc.value("removed").replaceRow("devices", retired))
        val unchanged = marked.reopenRetired(member.copy(accountId = "other"), setOf(kid), time)
        assertFalse(unchanged.pendingCleanup())
        val reopened = marked.reopenRetired(member, setOf(kid), time)
        assertTrue(reopened.pendingCleanup())
        assertTrue(reopened.value("removed").objects("devices").single().effectiveMarks().isEmpty())
        assertEquals(time, reopened.publicDevice(device).objects("past_keys").single().str("reopened_at"))
    }
}
